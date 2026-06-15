# Application Use Cases — Charges API

Small payments service built with Spring Boot. Stores charges in memory and simulates an external payment processor.

## Actors

| Actor | Description |
|-------|-------------|
| **API Client** | Merchant app or backend that creates charges and reads charge status. |
| **Support Agent** | Internal user who looks up charges by customer email. |
| **Payment Processor** | External system (simulated by `PaymentProcessor`) that authorizes and returns a charge ID. |
| **Audit System** | Logging pipeline fed by `AuditLog` (application logs today). |

## Domain Objects

| Object | Description |
|--------|-------------|
| **ChargeRequest** | Input to create a charge: idempotency key, amount, currency, customer email, card token. |
| **Charge** | Persisted charge: id, amount, currency, customer email, status, created timestamp. |

---

## UC-01 — Create a charge (idempotent)

**Actor:** API Client  
**Endpoint:** `POST /charges`  
**Goal:** Charge a customer once per logical purchase, even if the client retries the request.

### Preconditions

- Service is running (`mvn spring-boot:run`, port 8080).
- Request body is valid JSON with a non-blank `idempotencyKey`.

### Main flow

1. Client sends `POST /charges` with JSON body:
   ```json
   {
     "idempotencyKey": "order-123-attempt-1",
     "amount": 12.50,
     "currency": "USD",
     "customerEmail": "customer@example.com",
     "cardToken": "tok_visa"
   }
   ```
2. `ChargesController` rejects the request with **400** if `idempotencyKey` is null or blank.
3. `ChargesService.createCharge` looks up the key in `ChargeStore`.
4. If a charge already exists for that key, the existing charge is returned (no new payment).
5. Otherwise `PaymentProcessor.charge` simulates processor latency (~250 ms), generates a charge id (`ch_…`), and returns status `succeeded`.
6. `ChargesService.persist` saves the charge keyed by idempotency key and charge id.
7. `AuditLog.logCharge` records charge details asynchronously (same thread today; described as fire-and-forget in code comments).
8. Controller responds with **201 Created** and the `Charge` body.

### Alternate flows

| Condition | Result |
|-----------|--------|
| Missing or empty `idempotencyKey` | **400 Bad Request**, empty body |
| Same `idempotencyKey` sent again after success | **201** with the **same** charge (intended idempotent replay) |
| Two concurrent requests with the **same** new key | Race: both may pass the idempotency check and create **duplicate** charges (known issue) |

### Postconditions

- Charge is stored in memory under idempotency key and charge id.
- Audit log entry may include email and full card token.

### Implementation map

`ChargesController.createCharge` → `ChargesService.createCharge` → `PaymentProcessor.charge` → `ChargeStore.save`

---

## UC-02 — Retrieve a charge by ID

**Actor:** API Client (or Support Agent)  
**Endpoint:** `GET /charges/{id}`  
**Goal:** Fetch the current state of a single charge after creation.

### Preconditions

- Caller knows the charge id returned from UC-01 (e.g. `ch_a1b2c3d4e5f67890`).

### Main flow

1. Client sends `GET /charges/{id}`.
2. `ChargesController.getCharge` calls `ChargeStore.findById(id)`.
3. If found, responds **200 OK** with the `Charge` JSON.
4. If not found, responds **404 Not Found**.

### Postconditions

- No data is modified.

### Implementation map

`ChargesController.getCharge` → `ChargeStore.findById`

---

## UC-03 — Search charges by customer email

**Actor:** Support Agent  
**Endpoint:** `GET /customers/search?email={email}`  
**Goal:** List all charges associated with a customer email for support investigations.

### Preconditions

- Service is running.
- `email` query parameter is provided.

### Main flow

1. Agent sends `GET /customers/search?email=customer@example.com`.
2. `ChargesController.searchCustomers` delegates to `ChargeStore.findByEmail(email)`.
3. Store builds a SQL-style filter string (logged), then filters the in-memory charge list by exact email match.
4. Returns **200 OK** with a JSON array of matching `Charge` objects (may be empty).

### Alternate flows

| Condition | Result |
|-----------|--------|
| No charges for email | Empty array `[]` |
| Malicious `email` parameter (e.g. SQL injection payload) | Logged query string is unsafe; in-memory filter may behave unexpectedly in a SQL-backed deployment (known security concern) |

### Postconditions

- Read-only; no charges created or updated.

### Implementation map

`ChargesController.searchCustomers` → `ChargeStore.findByEmail`

---

## UC-04 — Environment setup (developer)

**Actor:** Developer  
**Goal:** Prepare the project before running or interviewing.

### Main flow

1. Run `./setup.sh` once to verify Java/Maven, download dependencies, and compile.
2. Run `mvn spring-boot:run` to start the API on `http://localhost:8080`.
3. Smoke-test with the README `curl` example for `POST /charges`.

### Postconditions

- Dependencies cached; project compiles; API ready for manual or automated tests.

---

## Use case diagram (logical)

```mermaid
flowchart LR
    Client[API Client]
    Support[Support Agent]
    API[Charges API]
    Proc[Payment Processor]
    Store[(ChargeStore in-memory)]
    Audit[AuditLog]

    Client -->|UC-01 POST /charges| API
    Client -->|UC-02 GET /charges/id| API
    Support -->|UC-03 GET /customers/search| API
    API --> Proc
    API --> Store
    API --> Audit
```

## Endpoint summary

| Use case | Method | Path | Success | Auth |
|----------|--------|------|---------|------|
| UC-01 | POST | `/charges` | 201 + Charge | None |
| UC-02 | GET | `/charges/{id}` | 200 + Charge / 404 | None |
| UC-03 | GET | `/customers/search?email=` | 200 + Charge[] | None |

## Business rules

1. **Idempotency:** One idempotency key maps to at most one logical charge (intended; not guaranteed under concurrency).
2. **Amount:** `double` in code; no explicit minimum/maximum validation in the controller.
3. **Currency:** Opaque string (e.g. `USD`); not validated against a fixed set.
4. **Status:** New charges are always `succeeded` in the simulator; no failure or refund paths.
5. **Persistence:** In-memory only; data is lost on process restart.

## Out of scope (current codebase)

- Authentication and authorization
- Webhooks or async notification to clients
- Refunds, partial captures, or charge disputes
- Real Stripe or card network integration
- Database or distributed storage

## Related documentation

- [README.md](./README.md) — run instructions and reported production issues
- [PROJECT_UNDERSTANDING_PROMPT.md](./PROJECT_UNDERSTANDING_PROMPT.md) — AI-assisted learning prompt for this project
