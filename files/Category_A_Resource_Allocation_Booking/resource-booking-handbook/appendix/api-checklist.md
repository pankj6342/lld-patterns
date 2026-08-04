# API Checklist

REST API design checklist, consolidated from [Part III, Chapter 6](../part-3-architecture/06-api-design/README.md).

## Idempotency

- [ ] Every mutating (POST/PUT/PATCH) endpoint accepts an `Idempotency-Key` header
- [ ] Server stores the result keyed by idempotency key, returning the stored result on retry rather than reprocessing
- [ ] `request_hash` stored alongside the key to detect and reject a reused key with a different payload

## Status codes

- [ ] `201 Created` for successful Hold/Reservation creation
- [ ] `409 Conflict` for lost-the-race availability failures (distinct from validation errors)
- [ ] `410 Gone` for expired holds (distinct from generic `404`)
- [ ] `422 Unprocessable Entity` for business rule violations (e.g., cancellation past penalty-free window)
- [ ] `400 Bad Request` reserved strictly for malformed requests
- [ ] `429 Too Many Requests` implemented for hot endpoints during high-contention periods

## Pagination and filtering

- [ ] List endpoints use cursor-based pagination, not offset-based, for any frequently-mutating resource
- [ ] Filter parameters documented explicitly (status, date range, customer ID)

## Versioning

- [ ] API versioned via URL path (`/v1/...`) for operability with gateways/CDNs/logging

## Endpoint completeness (per the universal lifecycle)

- [ ] `POST /holds` — create a time-boxed hold
- [ ] `POST /reservations` — confirm a reservation
- [ ] `GET /reservations/{id}` — retrieve state
- [ ] `POST /reservations/{id}/cancel` — cancel with reason
- [ ] `GET /availability` — search, backed by cached read model, never authoritative for commits

## Error response shape

- [ ] Error responses include a machine-readable error code, not just an HTTP status and message
- [ ] Conflict responses (409) indicate whether a retry with a different unit/time is worth attempting

Full reasoning: [Part III, Chapter 6](../part-3-architecture/06-api-design/README.md), [Part I, Chapter 2](../part-1-foundations/02-universal-booking-lifecycle/README.md).
