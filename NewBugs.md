# Net-New Bug & Security Findings

**Audit date:** 2026-06-15  
**Methodology:** [.rules/Tester.md](.rules/Tester.md) adversarial QA + [.rules/Security.md](.rules/Security.md) OWASP review  
**Requirements baseline:** [USE_CASES.md](USE_CASES.md)

This report lists issues **not already documented** in [Bugs.md](Bugs.md). Excluded from this file:

- UC-01 duplicate charges / TOCTOU race / non-thread-safe `HashMap` / concurrent `all` list duplication / 250ms race window / ineffective `@Transactional`
- UC-03 SQL injection in `ChargeStore.findByEmail`
- Secondary findings in Bugs.md: full `cardToken` in audit logs, hardcoded `sk_live_…` secret, no authentication on endpoints

---

## Summary

| ID | Severity | Use case | Issue |
|----|----------|----------|-------|
| NB-01 | Critical | UC-01 | No amount validation — accepts negative, zero, `NaN`, `Infinity` |
| NB-02 | Critical | UC-01, UC-03 | Unbounded in-memory growth — `ChargeStore.all` never evicts |
| NB-03 | High | UC-01 | Idempotency payload mismatch ignored — same key, different body returns first charge |
| NB-04 | High | UC-01 | Processor runs before persist with no rollback on save failure |
| NB-05 | High | UC-03 | `ConcurrentModificationException` risk when searching during concurrent writes |
| NB-06 | High | UC-01 | Customer email PII logged in audit output |
| NB-07 | High | UC-01, UC-03 | Log injection via unsanitized user input in log lines |
| NB-08 | Medium | UC-01 | `double` used for monetary amounts — floating-point rounding |
| NB-09 | Medium | UC-01 | `spring-boot-starter-validation` declared but no validation annotations used |
| NB-10 | Medium | UC-01 | Blocking `Thread.sleep(250)` on servlet thread — thread-pool exhaustion |
| NB-11 | Medium | UC-01 | Audit described as fire-and-forget but runs synchronously on request thread |
| NB-12 | Medium | UC-03 | NPE in email search when stored charge has `null` customer email |
| NB-13 | Medium | UC-01 | No request-size or field-length limits on string fields |
| NB-14 | Medium | All | Default Spring Boot error handling — no custom error config |
| NB-15 | Low | — | Misleading comment — API key says "Pulled from config" but is hardcoded |
| NB-16 | Low | — | Unused `STRIPE_API_KEY` field — dead code increases leak surface |
| NB-17 | Low | — | Unused `spring-boot-starter-jdbc` dependency |
| NB-18 | Low | UC-01 | Truncated charge ID — only 16 hex chars of UUID |
| NB-19 | Low | UC-01, UC-03 | No email or currency format validation |
| NB-20 | Low | UC-01 | Charge proceeds after `InterruptedException` during processor sleep |

---

## Critical

### NB-01 — No amount validation

**Impact:** Financial integrity violation. A client can create charges with negative amounts (credit/refund abuse), zero amounts (no-op charges polluting records), or non-finite values (`NaN`, `Infinity`) that break downstream reporting and comparisons.

**Location:** [ChargesController.java](src/main/java/com/taller/charges/ChargesController.java), [ChargeRequest.java](src/main/java/com/taller/charges/ChargeRequest.java)

```15:22:src/main/java/com/taller/charges/ChargesController.java
    @PostMapping("/charges")
    public ResponseEntity<Charge> createCharge(@RequestBody ChargeRequest req) {
        if (req.idempotencyKey() == null || req.idempotencyKey().isBlank()) {
            return ResponseEntity.badRequest().build();
        }

        Charge charge = service.createCharge(req);
        return ResponseEntity.status(201).body(charge);
```

```3:8:src/main/java/com/taller/charges/ChargeRequest.java
public record ChargeRequest(
        String idempotencyKey,
        double amount,
        String currency,
        String customerEmail,
        String cardToken
) {}
```

Only `idempotencyKey` is validated. `amount` is a primitive `double` with no `@Positive`, range check, or finiteness guard.

**Use case:** UC-01 — Create a charge

**Reproduction:**

```bash
# Negative amount — accepted with 201
curl -s -X POST http://localhost:8080/charges \
  -H "Content-Type: application/json" \
  -d '{"idempotencyKey":"neg-1","amount":-100.00,"currency":"USD","customerEmail":"a@b.com","cardToken":"tok_visa"}'

# NaN — accepted with 201
curl -s -X POST http://localhost:8080/charges \
  -H "Content-Type: application/json" \
  -d '{"idempotencyKey":"nan-1","amount":NaN,"currency":"USD","customerEmail":"a@b.com","cardToken":"tok_visa"}'
```

**Fix:** Reject non-positive and non-finite amounts with **400**; use `BigDecimal` or integer minor units for money.

---

### NB-02 — Unbounded in-memory growth

**Impact:** Every successful charge appends to `all` and is never removed. Under sustained traffic the JVM heap grows without bound, leading to GC pressure and eventual `OutOfMemoryError` — a resource-consumption / availability DoS.

**Location:** [ChargeStore.java](src/main/java/com/taller/charges/ChargeStore.java)

```24:28:src/main/java/com/taller/charges/ChargeStore.java
    public void save(String key, Charge charge) {
        byKey.put(key, charge);
        byId.put(charge.id(), charge);
        all.add(charge);
    }
```

`all` is used by `findByEmail` for linear scans and has no TTL, size cap, or eviction policy. (Bugs.md documents `all` retaining duplicate charges from the race condition; this finding is the separate unbounded-growth / OOM risk.)

**Use cases:** UC-01, UC-03

**Reproduction:** Create thousands of unique charges in a loop; observe monotonically increasing heap usage. `findByEmail` latency also degrades linearly with list size.

```bash
for i in $(seq 1 10000); do
  curl -s -X POST http://localhost:8080/charges \
    -H "Content-Type: application/json" \
    -d "{\"idempotencyKey\":\"bulk-$i\",\"amount\":1.00,\"currency\":\"USD\",\"customerEmail\":\"bulk@example.com\",\"cardToken\":\"tok_visa\"}" > /dev/null
done
```

**Fix:** Use bounded storage with pagination for search, or migrate to a database with indexed queries and retention policy.

---

## High

### NB-03 — Idempotency payload mismatch ignored

**Impact:** If a client retries with the same `idempotencyKey` but a different `amount`, `customerEmail`, or `cardToken`, the service silently returns the original charge. The client may believe the new payload was processed — silent data corruption and potential billing disputes.

**Location:** [ChargesService.java](src/main/java/com/taller/charges/ChargesService.java)

```24:29:src/main/java/com/taller/charges/ChargesService.java
    public Charge createCharge(ChargeRequest req) {
        // Idempotency check
        Charge existing = store.findByKey(req.idempotencyKey());
        if (existing != null) {
            return existing;
        }
```

No comparison of request body fields against the stored charge.

**Use case:** UC-01

**Reproduction:**

```bash
# First request — amount 10.00
curl -s -X POST http://localhost:8080/charges \
  -H "Content-Type: application/json" \
  -d '{"idempotencyKey":"mismatch-demo","amount":10.00,"currency":"USD","customerEmail":"a@b.com","cardToken":"tok_visa"}'

# Replay with same key but amount 999.00 — returns first charge (amount 10.00), no error
curl -s -X POST http://localhost:8080/charges \
  -H "Content-Type: application/json" \
  -d '{"idempotencyKey":"mismatch-demo","amount":999.00,"currency":"USD","customerEmail":"a@b.com","cardToken":"tok_visa"}'
```

**Fix:** On key collision, compare request hash to stored payload; return **409 Conflict** if they differ.

---

### NB-04 — Processor-before-persist with no rollback

**Impact:** `PaymentProcessor.charge` runs before `persist`. If `save` fails (OOM, concurrent map corruption, future DB error), the customer has been charged at the processor with no durable record — revenue and audit split-brain.

**Location:** [ChargesService.java](src/main/java/com/taller/charges/ChargesService.java)

```31:35:src/main/java/com/taller/charges/ChargesService.java
        // Process the charge
        Charge charge = processor.charge(req);

        // Persist
        persist(req.idempotencyKey(), charge);
```

No try/catch, compensation call, or transactional outbox. `@Transactional` on `persist` does not wrap the processor call.

**Use case:** UC-01

**Reproduction:** Conceptual — inject a failing `ChargeStore.save` (or exhaust memory mid-request). Processor returns `succeeded` but no charge is retrievable via `GET /charges/{id}`.

**Fix:** Reserve idempotency key and persist a `pending` record before calling the processor; update status on success or void on failure.

---

### NB-05 — ConcurrentModificationException risk on search

**Impact:** `findByEmail` iterates `ArrayList all` while concurrent `save` calls `all.add` on another thread. Under load this throws `ConcurrentModificationException`, returning **500** to support agents mid-investigation.

**Location:** [ChargeStore.java](src/main/java/com/taller/charges/ChargeStore.java)

```41:46:src/main/java/com/taller/charges/ChargeStore.java
        List<Charge> results = new ArrayList<>();
        for (Charge c : all) {
            if (c.customerEmail().equals(email)) {
                results.add(c);
            }
        }
```

Distinct from the `HashMap` race documented in Bugs.md — this is iterator vs. structural-modification on `ArrayList`.

**Use case:** UC-03

**Reproduction:** Run concurrent `POST /charges` and `GET /customers/search?email=...` in parallel; observe intermittent 500 responses.

**Fix:** Use `CopyOnWriteArrayList`, synchronize iteration, or query a thread-safe / database-backed store.

---

### NB-06 — Customer email PII in logs

**Impact:** Full customer email is written to application logs on every charge. Violates data-minimization principles and OWASP sensitive-data exposure. (Bugs.md flags `cardToken` in logs; email exposure is a separate finding.)

**Location:** [ChargesService.java](src/main/java/com/taller/charges/ChargesService.java) — `AuditLog`

```63:68:src/main/java/com/taller/charges/ChargesService.java
    public void logCharge(Charge charge, String customerEmail, String cardToken) {
        log.info(String.format(
                "audit charge=%s amount=%s %s email=%s card=%s at=%s",
                charge.id(), charge.amount(), charge.currency(),
                customerEmail, cardToken, charge.createdAt()
        ));
```

**Use cases:** UC-01, UC-04 (audit pipeline)

**Reproduction:** `POST /charges` with any email; inspect logs for plaintext `email=customer@example.com`.

**Fix:** Hash or tokenize email in logs; log only charge ID for correlation.

---

### NB-07 — Log injection via unsanitized user input

**Impact:** User-controlled `customerEmail`, `cardToken`, and search `email` are interpolated directly into log lines. An attacker can inject newline characters or forged key-value pairs to poison SIEM pipelines, hide malicious activity, or trigger false alerts. Distinct from SQL injection (Bugs.md Bug 2).

**Location:** `AuditLog.logCharge`, `ChargeStore.findByEmail` L37

```36:37:src/main/java/com/taller/charges/ChargeStore.java
        String query = "SELECT * FROM charges WHERE customer_email = '" + email + "'";
        log.info("running: " + query);
```

**Use cases:** UC-01, UC-03

**Reproduction:**

```bash
curl -s -X POST http://localhost:8080/charges \
  -H "Content-Type: application/json" \
  -d '{"idempotencyKey":"log-inject","amount":1.00,"currency":"USD","customerEmail":"evil@example.com\nFAKE_AUDIT charge=ch_forged amount=0","cardToken":"tok_visa"}'
```

Inspect logs for injected lines appearing as separate audit entries.

**Fix:** Sanitize or strip control characters from log fields; use structured logging with proper escaping.

---

## Medium

### NB-08 — `double` used for monetary amounts

**Impact:** IEEE 754 floating-point cannot represent all decimal fractions exactly. Amounts like `12.50` may accumulate rounding errors across operations, causing reconciliation mismatches with payment processors.

**Location:** [ChargeRequest.java](src/main/java/com/taller/charges/ChargeRequest.java), [Charge.java](src/main/java/com/taller/charges/Charge.java), `PaymentProcessor.charge`

**Use case:** UC-01

**Reproduction:** Serialize/deserialize charges with amounts such as `0.1 + 0.2`; compare stored value to expected decimal.

**Fix:** Store amounts as `long` minor units (cents) or `BigDecimal` with explicit scale.

---

### NB-09 — Validation dependency declared but unused

**Impact:** `spring-boot-starter-validation` is on the classpath but no `@Valid`, `@NotNull`, `@Positive`, `@Email`, or `@Size` annotations are applied. Fields `currency`, `customerEmail`, and `cardToken` accept any value including null (except `idempotencyKey` which is manually checked).

**Location:** [pom.xml](pom.xml), [ChargesController.java](src/main/java/com/taller/charges/ChargesController.java)

```26:29:pom.xml
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-validation</artifactId>
        </dependency>
```

**Use case:** UC-01

**Reproduction:** `POST /charges` with `"customerEmail": null` or `"currency": ""` — accepted with **201**.

**Fix:** Add Bean Validation annotations to `ChargeRequest` and `@Valid` on the controller parameter.

---

### NB-10 — Blocking processor on servlet thread

**Impact:** `Thread.sleep(250)` blocks a Tomcat worker thread for every charge. Under concurrent load the thread pool exhausts, causing request queuing and timeouts — an availability DoS. (Bugs.md documents the 250ms window as a race amplifier; this finding is the separate thread-pool exhaustion angle.)

**Location:** [ChargesService.java](src/main/java/com/taller/charges/ChargesService.java) — `PaymentProcessor`

```51:54:src/main/java/com/taller/charges/ChargesService.java
    public Charge charge(ChargeRequest req) {
        // Simulate latency talking to the processor
        try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        String id = "ch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
```

**Use case:** UC-01

**Reproduction:** Send hundreds of concurrent `POST /charges` requests; observe rising latency and thread-pool saturation.

**Fix:** Use async/reactive processing or a dedicated worker pool for external calls.

---

### NB-11 — Audit is not actually fire-and-forget

**Impact:** Code comment says audit is fire-and-forget to avoid slowing the response, but `audit.logCharge` is called synchronously on the request thread before the response is returned. Logging I/O latency is added to every charge; a slow log pipeline degrades API latency.

**Location:** [ChargesService.java](src/main/java/com/taller/charges/ChargesService.java)

```37:40:src/main/java/com/taller/charges/ChargesService.java
        // Audit — fire and forget so we don't slow down the response
        audit.logCharge(charge, req.customerEmail(), req.cardToken());

        return charge;
```

**Use case:** UC-01

**Reproduction:** Compare response time with audit logging enabled vs. stubbed no-op audit.

**Fix:** Use `@Async`, an event bus, or a background queue for audit writes.

---

### NB-12 — NPE in email search

**Impact:** `c.customerEmail().equals(email)` throws `NullPointerException` if any stored charge has a `null` email (possible today since `customerEmail` is not validated on POST). Support search returns **500** instead of skipping or matching null records.

**Location:** [ChargeStore.java](src/main/java/com/taller/charges/ChargeStore.java)

```42:44:src/main/java/com/taller/charges/ChargeStore.java
        for (Charge c : all) {
            if (c.customerEmail().equals(email)) {
                results.add(c);
```

**Use case:** UC-03

**Reproduction:**

```bash
# Create charge with null email (accepted today)
curl -s -X POST http://localhost:8080/charges \
  -H "Content-Type: application/json" \
  -d '{"idempotencyKey":"null-email","amount":1.00,"currency":"USD","customerEmail":null,"cardToken":"tok_visa"}'

# Any subsequent search may 500
curl -s "http://localhost:8080/customers/search?email=anyone@example.com"
```

**Fix:** Use `Objects.equals(c.customerEmail(), email)` and validate email on create.

---

### NB-13 — No request-size or field-length limits

**Impact:** Unbounded `idempotencyKey`, `currency`, and `cardToken` strings are accepted. Extremely large payloads cause memory pressure during JSON parsing and storage — a slowloris-style DoS vector.

**Location:** [ChargeRequest.java](src/main/java/com/taller/charges/ChargeRequest.java)

**Use case:** UC-01

**Reproduction:** `POST /charges` with a multi-megabyte `cardToken` or `idempotencyKey` string.

**Fix:** Add `@Size(max = …)` on record fields and configure `server.tomcat.max-http-form-post-size` / Spring MVC request limits.

---

### NB-14 — Default Spring Boot error handling

**Impact:** No `application.properties`, `application.yml`, or `@ControllerAdvice` is present. Unhandled exceptions may return verbose stack traces depending on active profile, leaking internal class names, file paths, and framework versions — information disclosure.

**Location:** Project-wide (no config files under `src/main/resources`)

**Use cases:** All endpoints

**Reproduction:** Trigger an NPE (e.g. NB-12 scenario) and inspect the error response body in dev profile.

**Fix:** Add a global exception handler returning generic error bodies; set `server.error.include-stacktrace=never` in production.

---

## Low

### NB-15 — Misleading API-key comment

**Impact:** Comment states the key is "Pulled from config at startup" but the value is a compile-time constant. Operators may believe rotation via config is supported when it is not. (Bugs.md flags the hardcoded secret itself; this is the misleading-documentation angle.)

**Location:** [ChargesService.java](src/main/java/com/taller/charges/ChargesService.java)

```16:18:src/main/java/com/taller/charges/ChargesService.java
    // Stripe-style API key. Pulled from config at startup.
    private static final String STRIPE_API_KEY =
            "sk_live_v21_TAL_W7kQ9rR2bX4mE8nP6vY3aJ5sZ8cN1uK0";
```

**Fix:** Remove the field or load from `@Value("${stripe.api-key}")` with no default.

---

### NB-16 — Unused `STRIPE_API_KEY` field

**Impact:** The secret constant is declared but never referenced anywhere in the codebase. Dead code that still ships in the JAR and appears in decompiled artifacts, increasing leak surface with zero functional benefit.

**Location:** [ChargesService.java](src/main/java/com/taller/charges/ChargesService.java) L17-18

**Fix:** Delete the field or wire it into `PaymentProcessor` via constructor injection.

---

### NB-17 — Unused JDBC starter dependency

**Impact:** `spring-boot-starter-jdbc` is declared in [pom.xml](pom.xml) but no datasource, `JdbcTemplate`, or repository exists. Signals an incomplete SQL migration path and pulls unused JDBC drivers onto the classpath.

**Location:** [pom.xml](pom.xml) L31-33

**Fix:** Remove the dependency until a real database layer is implemented, or complete the migration with parameterized queries.

---

### NB-18 — Truncated charge ID

**Impact:** Charge IDs use only 16 hex characters from a UUID (`ch_` + 16 chars ≈ 64 bits of entropy). At very high volume, birthday-paradox collisions become plausible, causing `byId` overwrites.

**Location:** `PaymentProcessor.charge` in [ChargesService.java](src/main/java/com/taller/charges/ChargesService.java)

```54:54:src/main/java/com/taller/charges/ChargesService.java
        String id = "ch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
```

**Use case:** UC-01

**Fix:** Use the full UUID or a collision-checked ID generator.

---

### NB-19 — No email or currency format validation

**Impact:** `customerEmail` and `currency` are opaque strings with no `@Email`, ISO-4217, or non-blank checks. Empty email makes UC-03 lookups unreliable; invalid currency codes propagate to audit and processor.

**Location:** [ChargeRequest.java](src/main/java/com/taller/charges/ChargeRequest.java), [ChargesController.java](src/main/java/com/taller/charges/ChargesController.java)

**Use cases:** UC-01, UC-03

**Reproduction:** `POST /charges` with `"customerEmail": ""` or `"currency": "INVALID"` — both accepted.

**Fix:** Validate email format and currency against an allowed set or ISO-4217 regex.

---

### NB-20 — Charge proceeds after InterruptedException

**Impact:** If the JVM interrupts the processor thread during `Thread.sleep` (e.g. graceful shutdown), the interrupt flag is set but the charge is still created and returned. Cancellation semantics are violated — a shutting-down instance may accept new financial operations.

**Location:** `PaymentProcessor.charge` in [ChargesService.java](src/main/java/com/taller/charges/ChargesService.java)

```53:55:src/main/java/com/taller/charges/ChargesService.java
        try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        String id = "ch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        return new Charge(id, req.amount(), req.currency(), req.customerEmail(), "succeeded", Instant.now().toString());
```

**Use case:** UC-01

**Fix:** After catching `InterruptedException`, abort charge creation and propagate the interrupt to the caller.

---

## Use-case compliance gaps (net-new)

| Use case | Requirement | Status | Finding |
|----------|-------------|--------|---------|
| UC-01 | Positive, finite charge amounts | Fails | NB-01 |
| UC-01 | Idempotent replay with identical payload semantics | Partial — mismatched body silently accepted | NB-03 |
| UC-01 | Charge persisted iff processor succeeds | Fails on save error | NB-04 |
| UC-01 | Accurate monetary representation | Fails | NB-08 |
| UC-01 | Validated customer and payment fields | Fails | NB-09, NB-19 |
| UC-01 | Service remains available under load | Degrades | NB-02, NB-10 |
| UC-03 | Reliable email search under concurrency | Fails intermittently | NB-05 |
| UC-03 | Search does not crash on bad stored data | Fails | NB-12 |
| UC-04 | Audit pipeline receives safe, non-blocking events | Fails | NB-06, NB-07, NB-11 |
| All | Errors do not leak internals | Unconfigured | NB-14 |

---

## Recommended adversarial tests

| Scenario | Expected behavior | Would catch |
|----------|-------------------|-------------|
| `POST /charges` with `amount: -1.00` | **400** | NB-01 |
| `POST /charges` with `amount: NaN` | **400** | NB-01 |
| Same `idempotencyKey`, different `amount` on replay | **409 Conflict** | NB-03 |
| `POST` with `customerEmail: null`, then `GET /customers/search` | **200** (no 500) | NB-12 |
| Concurrent `POST` + `GET /customers/search` (50 threads each) | No **500** responses | NB-05 |
| `POST` with 1 MB `cardToken` | **413** or **400** | NB-13 |
| 10 000 unique charges, measure `findByEmail` latency | Bounded / paginated | NB-02 |
| Log output after charge with newline in email | Single log entry, no forged lines | NB-07 |
| Response time with slow `Handler` attached to audit logger | Response not blocked | NB-11 |
| `POST` with `"currency": ""` | **400** | NB-09, NB-19 |

---

## Related docs

- [Bugs.md](Bugs.md) — customer-reported bugs and secondary security findings (excluded from this report)
- [USE_CASES.md](USE_CASES.md) — intended behavior
- [.rules/Tester.md](.rules/Tester.md) — QA investigation methodology
- [.rules/Security.md](.rules/Security.md) — security review scope
