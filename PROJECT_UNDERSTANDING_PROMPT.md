# Project Understanding Prompt

Copy the block below into Cursor, ChatGPT, or another AI assistant to get a guided walkthrough of this codebase.

---

## Prompt (copy from here)

You are helping me understand the **Charges API** — a small Java / Spring Boot payments service in this repository.

### Context

- **Stack:** Java 17, Spring Boot 3.3, Maven, in-memory storage (no database).
- **Purpose:** Expose HTTP endpoints to create payment charges, look them up, and search by customer email.
- **README hint:** Customers report duplicate charges for the same purchase, and security flagged something on an endpoint. The existing tests pass but may not cover real failure modes.

### What I want from you

Walk me through the project in this order:

1. **Big picture**
   - What problem does this service solve?
   - Who are the actors (API clients, support team, payment processor)?

2. **Project layout**
   - Explain each file under `src/main/java/com/taller/charges/` and how they relate.

3. **API surface**
   - For each endpoint (`POST /charges`, `GET /charges/{id}`, `GET /customers/search?email=`), document:
     - Request shape and validation rules
     - Success and error responses
     - Which classes handle the logic

4. **Domain model**
   - Explain `ChargeRequest` and `Charge` records and every field.
   - What does idempotency mean here, and how is it implemented?

5. **Core flows (step by step)**
   - Trace `ChargesController.createCharge` → `ChargesService.createCharge` → `PaymentProcessor` → `ChargeStore`.
   - Trace `GET /charges/{id}` and `GET /customers/search`.
   - Explain what `AuditLog` does and when it runs.

6. **Concurrency and transactions**
   - Is the idempotency check safe under concurrent requests with the same key?
   - What does `@Transactional` on `persist` actually protect given in-memory `HashMap` storage?

7. **Security review**
   - Find hardcoded secrets, sensitive data in logs, injection risks, and missing auth.
   - Map each finding to the endpoint or class where it lives.

8. **Known bugs vs. tests**
   - Why might duplicate charges still happen despite idempotency?
   - What do `ChargesControllerTest` tests prove, and what do they *not* prove?


### Constraints for your answers

- Reference real class and method names from the repo.
- Use short code citations when explaining non-obvious behavior.
- Call out trade-offs (e.g. fire-and-forget audit, simulated payment latency).
- End with a **one-page cheat sheet**: endpoints, main classes, and top 3 risks to fix first.

### Optional deep dives (ask me which I want)

- Fix idempotency under concurrency (locking, DB unique constraint, etc.).
- Harden `/customers/search` against injection.
- Move secrets to environment variables and redact PCI-related fields in logs.
- Add integration tests for duplicate-key and concurrent POST scenarios.

When I ask for fixing, give me a fixing candidate to review.

---

## How to use this prompt

1. Open this repo in your editor.
2. Paste the prompt above into a new chat with the workspace as context.
3. Follow up with: *"Start with section 1"* or *"Focus on security (section 7)"*.
4. Run `mvn spring-boot:run` and try the README `curl` while you read the flow explanation.

## Quick self-check (without AI)

After exploring, you should be able to answer:

| Question | Where to look |
|----------|----------------|
| What fields are required to create a charge? | `ChargeRequest`, `ChargesController` |
| How is duplicate payment prevented? | `ChargesService.createCharge`, `ChargeStore.findByKey` |
| Where is customer email searched? | `ChargeStore.findByEmail`, `ChargesController.searchCustomers` |
| What gets logged on each charge? | `AuditLog.logCharge` |
| What's simulated vs. real? | `PaymentProcessor.charge` (sleep + UUID) |

See [USE_CASES.md](./USE_CASES.md) for formal application use cases.
