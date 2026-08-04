# API Design

> Concrete REST endpoints for Hold, Reservation, and Cancellation — with idempotency, status codes, and pagination done correctly, not just "RESTfully."

**Depends on:** [Part II — Reservation](../../part-2-domain-model/02-reservation/README.md), [Part II — State Machines](../../part-2-domain-model/12-state-machines/README.md)
**Used by:** Part VI case studies (all of them expose similar endpoints)

## Core Idea

The Reservation lifecycle (Part I, Chapter 2) maps directly onto REST resources and operations, but the domain's specific hazards — double-submission during checkout, transient holds, cancellation costs varying by state — require API design choices most generic REST tutorials never cover: idempotency keys are not optional, and status codes must distinguish "sold out" from "you made a mistake" from "try again."

## Concept

### Core endpoints

```
POST   /v1/holds                      create a time-boxed hold
POST   /v1/reservations                confirm a reservation (from a hold, or directly)
GET    /v1/reservations/{id}           retrieve reservation state
POST   /v1/reservations/{id}/cancel    cancel
GET    /v1/availability?category=&window=   search availability
```

### Idempotency on write operations

Every state-mutating POST must accept an `Idempotency-Key` header. Checkout flows retry on timeout, and without idempotency, a retried `POST /v1/reservations` risks creating two reservations, double-charging, or double-allocating — this is the API-layer surface of the same idempotency concern from [Part II, Chapter 11 (Payment)](../../part-2-domain-model/11-payment/README.md) and elaborated fully in [Part IV, Chapter 8](../../part-4-distributed-systems/08-failure-recovery-and-idempotency/README.md).

```
POST /v1/reservations
Idempotency-Key: 6b9f3a1e-...

{
  "holdId": "5e21...",
  "customerId": "c-991"
}
```

Server behavior: on first receipt, process normally and store the result keyed by `Idempotency-Key`. On a repeated request with the same key, return the stored result without reprocessing — never re-execute the underlying operation.

### Status codes that mean something specific

| Status | Meaning in this domain | Common mistake |
|---|---|---|
| `201 Created` | Hold/Reservation created | — |
| `409 Conflict` | Resource no longer available (lost the race) — distinct from validation failure | Returning `400` for this, which tells clients to fix a request that was actually fine |
| `410 Gone` | Hold expired | Returning a generic `404` loses the "it existed but expired" signal |
| `422 Unprocessable Entity` | Valid request shape, but violates a business rule (e.g., cancellation past the penalty-free window) | Conflating with `400` (malformed request) |
| `429 Too Many Requests` | Rate limiting on hot endpoints during flash-sale-style contention | Not implementing this at all, letting a thundering herd hit the availability check directly |

Distinguishing `409` (someone else won the race) from `422` (business rule violation) from `400` (malformed request) matters because clients handle each differently: `409` may warrant an automatic retry with a different unit; `422` should show the customer a specific message; `400` is a client bug.

### Pagination and filtering for list endpoints

```
GET /v1/reservations?customerId=c-991&status=CONFIRMED&limit=20&cursor=eyJpZCI6...
```

Cursor-based pagination (opaque cursor token, not page numbers) is preferred over offset-based pagination for reservation lists, because the underlying data mutates frequently (new reservations, cancellations) — offset-based pagination on a frequently-changing table produces skipped or duplicated results across pages, a subtle correctness bug offset pagination tutorials rarely mention.

### Versioning

Path-based versioning (`/v1/...`) is the pragmatic default for public booking APIs — it's visible, cacheable, and simple for API gateway routing rules, compared to header-based versioning which is more "correct" REST but harder to operate at the infrastructure layer (routing, caching, logging all need to inspect a header instead of the path).

## Model / Design

```java
@RestController
@RequestMapping("/v1")
public class ReservationController {

    @PostMapping("/holds")
    public ResponseEntity<HoldResponse> createHold(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody CreateHoldRequest request) {
        try {
            Hold hold = holdService.create(request.toCommand(), idempotencyKey);
            return ResponseEntity.status(201).body(HoldResponse.from(hold));
        } catch (AvailabilityException e) {
            return ResponseEntity.status(409).body(HoldResponse.conflict(e.getMessage()));
        }
    }

    @PostMapping("/reservations/{id}/cancel")
    public ResponseEntity<Void> cancel(@PathVariable ReservationId id) {
        try {
            reservationService.cancel(id, CancellationReason.CUSTOMER_REQUESTED);
            return ResponseEntity.noContent().build();
        } catch (CancellationNotAllowedException e) {
            return ResponseEntity.status(422).body(null);
        }
    }
}
```

## Database — idempotency key storage

```sql
CREATE TABLE idempotency_keys (
    key           VARCHAR(64) PRIMARY KEY,
    request_hash  VARCHAR(64) NOT NULL,   -- detect same key reused with different payload
    response_body JSONB NOT NULL,
    status_code   INT NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

Storing `request_hash` alongside the key lets the server detect and reject the (client bug) case where the same idempotency key is reused with a genuinely different request body — treated as an error, not silently replayed.

## Tradeoffs

| Decision | Path versioning (`/v1/`) | Header versioning |
|---|---|---|
| Operability | Simple for gateways/CDNs/logs | Requires header-aware infra everywhere |
| REST purity | Less "pure" | More aligned with REST theory |

| Decision | Offset pagination | Cursor pagination |
|---|---|---|
| Simplicity | Simpler to implement | Slightly more complex (opaque cursor encoding) |
| Correctness under mutation | Can skip/duplicate rows | Stable under concurrent inserts/deletes |

## Interview Angle

- Asked to design the booking API, proactively mention the `Idempotency-Key` header — it's one of the most commonly missed details by candidates who otherwise design a clean REST surface.
- Distinguishing `409` from `422` from `400` explicitly, with the domain-specific reasoning above, is a strong, concrete signal — most candidates only reach for `400`/`404`/`500`.
- "How would you paginate a customer's reservation history?" — naming cursor-based pagination and explaining why offset-based breaks under concurrent writes is a good, specific answer.

## Key Takeaways

- REST endpoints map directly onto the Part I lifecycle: `POST /holds`, `POST /reservations`, `POST /reservations/{id}/cancel`.
- Idempotency keys on all mutating endpoints are not optional for this domain — checkout retries are the norm, not the exception.
- Use `409` for lost-the-race conflicts, `422` for business-rule violations, `400` only for malformed requests — conflating these degrades client error handling.
- Cursor-based pagination is the correct default for reservation list endpoints because the underlying data mutates frequently.
- Next: [Search](../07-search/README.md) covers how availability queries are actually served at scale.
