# Bug Investigation Findings

Investigation applied [.rules/Tester.md](.rules/Tester.md) adversarial/QA methodology against [USE_CASES.md](USE_CASES.md).

## Reported problems

| # | Customer report | Primary use case |
|---|-----------------|------------------|
| 1 | Duplicate charges for the same purchase | UC-01 — Create charge (idempotent) |
| 2 | Security team flagged an endpoint | UC-03 — Search by email (`GET /customers/search`) |

---

## Bug 1: Duplicate charges

### UC violation

UC-01 requires one `idempotencyKey` to map to at most one charge, including under client retries and concurrent requests.

### Root cause: check-then-act race (TOCTOU)

**Location:** `ChargesService.createCharge` → `ChargeStore.findByKey` / `save`

```24:35:src/main/java/com/taller/charges/ChargesService.java
    public Charge createCharge(ChargeRequest req) {
        // Idempotency check
        Charge existing = store.findByKey(req.idempotencyKey());
        if (existing != null) {
            return existing;
        }
        // Process the charge
        Charge charge = processor.charge(req);
        // Persist
        persist(req.idempotencyKey(), charge);
```

Two threads with the same new key can both read `null`, both call `PaymentProcessor.charge` (250ms sleep), and both persist — creating duplicate charges.

### Amplifying factors

| Factor | Location | Effect |
|--------|----------|--------|
| 250ms processor latency | `PaymentProcessor.charge` | Widens overlap window for retries/timeouts |
| `save` always appends to `all` | `ChargeStore.save` L24-27 | `byKey` keeps last write; `all` retains every charge |
| Non-thread-safe `HashMap` | `ChargeStore` L16-18 | Undefined behavior under concurrent access |
| `@Transactional` on `persist` | `ChargesService` L43-45 | No real DB; does not serialize in-memory maps |

### Reproduction

**Automated:** `IdempotencyBugTest.concurrentSameIdempotencyKeyCreatesOnlyOneCharge` (fails today).

**Manual:**

```bash
# Terminal 1 & 2 — run simultaneously with the same idempotencyKey
curl -s -X POST http://localhost:8080/charges \
  -H "Content-Type: application/json" \
  -d '{"idempotencyKey":"race-demo","amount":12.50,"currency":"USD","customerEmail":"race@example.com","cardToken":"tok_visa"}'
```

Then verify duplicates:

```bash
curl -s "http://localhost:8080/customers/search?email=race@example.com"
```

---

## Bug 2: Security-flagged endpoint

### UC violation

UC-03 requires safe customer email lookup. Production comment in code indicates the same unsafe string is sent to SQL.

### Root cause: SQL injection via string concatenation

**Endpoint:** `GET /customers/search?email=`  
**Location:** `ChargeStore.findByEmail`

```34:37:src/main/java/com/taller/charges/ChargeStore.java
    public List<Charge> findByEmail(String email) {
        String query = "SELECT * FROM charges WHERE customer_email = '" + email + "'";
        log.info("running: " + query);
```

User-controlled `email` is embedded unsanitized. In-memory filtering masks impact locally; the comment on L39-40 states this string goes to the SQL adapter in production.

### Example attack

```
GET /customers/search?email=' OR '1'='1
```

Logged query: `SELECT * FROM charges WHERE customer_email = '' OR '1'='1'`

### Reproduction

**Automated:** `ChargeStoreTest.findByEmailDoesNotConcatenateUserInputIntoSqlQuery` (fails today).

**Manual:**

```bash
curl -s "http://localhost:8080/customers/search?email=%27%20OR%20%271%27%3D%271"
```

Inspect application logs for the concatenated SQL string.

### Secondary security findings

| Finding | Severity | Location | Endpoint |
|---------|----------|----------|----------|
| SQL injection pattern | Critical | `ChargeStore.findByEmail` | `GET /customers/search` |
| Full `cardToken` in logs | High | `AuditLog.logCharge` | `POST /charges` |
| Hardcoded `sk_live_...` secret | High | `ChargesService` L17-18 | Codebase |
| No authentication | High | `ChargesController` | All endpoints |

---

## Use-case compliance matrix

| Use case | Requirement | Status | Root cause |
|----------|-------------|--------|------------|
| UC-01 | Same key → same charge | Fails under concurrency | TOCTOU in `createCharge` |
| UC-01 | No duplicate payment | Fails | Two processor calls before `save` |
| UC-03 | Safe email lookup | Fails in production SQL path | Concatenated SQL in `findByEmail` |
| UC-03 | Support-only access | Fails | No auth on controller |

---

## Test coverage gap analysis

Existing [ChargesControllerTest.java](src/test/java/com/taller/charges/ChargesControllerTest.java) only covers happy-path POST and empty idempotency key. Passing tests do not disprove either bug.

| Tester.md scenario | Covered today? | Repro test added |
|--------------------|----------------|------------------|
| Valid fresh POST | Yes | `createChargeReturns201ForAFreshKey` |
| Empty idempotency key | Yes | `missingIdempotencyKeyReturns400` |
| Sequential idempotent replay | No | `IdempotencyBugTest.replaySameIdempotencyKeyReturnsSameChargeId` (passes) |
| Concurrent same key | No | `IdempotencyBugTest.concurrentSameIdempotencyKeyCreatesOnlyOneCharge` (**fails**) |
| SQL injection on search | No | `ChargeStoreTest.findByEmailDoesNotConcatenateUserInputIntoSqlQuery` (**fails**) |
| Post-race search duplicate check | No | Included in concurrent test (**fails**) |

### Verified repro test results (`mvn test`)

| Test | Result | Confirms |
|------|--------|----------|
| `ChargeStoreTest.findByEmailDoesNotConcatenateUserInputIntoSqlQuery` | **FAIL** | Bug 2 — raw user input in SQL log |
| `IdempotencyBugTest.concurrentSameIdempotencyKeyCreatesOnlyOneCharge` | **FAIL** (10 distinct charge ids from 10 threads) | Bug 1 — idempotency race |
| `IdempotencyBugTest.replaySameIdempotencyKeyReturnsSameChargeId` | PASS | Sequential replay works; race is concurrency-specific |
| `ChargesControllerTest` (2 tests) | PASS | Happy path only |

---

## Recommended fix direction

| Bug | Fix |
|-----|-----|
| Duplicate charges | Reserve idempotency key before calling processor (unique DB constraint, per-key lock, or `putIfAbsent`); use thread-safe store |
| SQL injection | Parameterized queries; never log raw interpolated SQL |
| Card token in logs | Redact or hash `cardToken` in `AuditLog` |
| Hardcoded secret | Load from environment / secret manager |
| Open endpoints | Add authentication and role checks per endpoint |

---

## Related docs

- [USE_CASES.md](USE_CASES.md) — intended behavior
- [.rules/Tester.md](.rules/Tester.md) — investigation methodology
- [.rules/Security.md](.rules/Security.md) — security review scope
