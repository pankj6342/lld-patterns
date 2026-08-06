# API Checklist

REST API design checklist for the four surfaces an event system exposes — publish, subscribe, send, and audit — where every mutating call must be safe to retry and every outbound webhook must be verifiable.

Consolidated from [Part III, Chapter 7](../part-3-architecture/07-api-design/README.md). The organising fact: clients retry, so every endpoint is called more than once, and an API that is not idempotent is an API that duplicates Notifications.

---

## The four surfaces are present and separated

- [ ] `POST /v1/events` — publish an Event (a fact; routing decides everything downstream)
- [ ] `POST /v1/notifications` — send a Notification (a command; the deliberately less-used endpoint)
- [ ] `POST /v1/subscriptions` — register interest
- [ ] `PUT /v1/recipients/{id}/preferences` — Recipient consent, quiet hours, addresses
- [ ] `GET /v1/deliveries` — audit and debug over the Delivery ledger
- [ ] `POST /v1/deliveries/{id}/replay` — operator-driven replay
- [ ] Publish and send kept as **separate endpoints**, because the Event-versus-Command distinction is a contract difference, not a flag — [I.7](../part-1-foundations/07-message-vs-event-vs-notification/README.md)

## Publish surface

- [ ] Returns **`202 Accepted`**, not `200` — the response confirms durable acceptance, never Delivery
- [ ] Response body returns the assigned `eventId` and a `duplicate` boolean
- [ ] `occurredAt` accepted from the client and stored **separately** from the server's ingestion timestamp — [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md)
- [ ] `partitionKey` explicit in the request — Ordering scope is a domain decision the broker cannot infer — [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md)
- [ ] `type` carries its own version (`order.placed.v1`), independent of the URL path version
- [ ] Batch endpoint (`POST /v1/events:batch`) returns **`207 Multi-Status`** with per-item results, so one bad item does not force clients to bisect the batch
- [ ] `503` returned when the broker or outbox cannot durably record — never a silent `202` for an Event that was not persisted
- [ ] Publish authorization scoped **per Topic**; a Topic name is a capability, not a label — [II.3](../part-2-domain-model/03-topic-and-channel/README.md)

## Idempotency

- [ ] `Idempotency-Key` accepted on **every** mutating endpoint (POST/PUT/PATCH)
- [ ] Key carried in a **header**, not the body, so the payload stays a pure domain document and a client interceptor can apply it uniformly
- [ ] A repeated key with a **matching** body replays the stored response, flagged `duplicate: true`
- [ ] A repeated key with a **different** body is rejected `422 Unprocessable Entity` — silently ignoring it hides a client bug
- [ ] The **in-flight** case handled: a concurrent second request with the same key gets `409 Conflict` with retry guidance, not a second execution and not a silent drop
- [ ] `IN_PROGRESS` status stored under a unique constraint, which gives the in-flight case for free
- [ ] Key scope is `(tenant, endpoint, key)` — never a global key namespace
- [ ] Retention ≥ the longest client retry window: 24 hours default, 7 days if any client is a batch job
- [ ] Distinguished clearly from Event-level Deduplication, which is keyed on the fact and lives in the consumer — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)

```mermaid
flowchart TD
    R["Request with Idempotency-Key"] --> L{"Key seen?"}
    L -->|no| S["Store key + request hash,<br/>process, store response"] --> OK["202, duplicate=false"]
    L -->|yes| M{"Request hash matches?"}
    M -->|yes| C{"Original completed?"}
    C -->|yes| REP["Replay stored response,<br/>duplicate=true"]
    C -->|no| INF["409 Conflict:<br/>in flight, retry later"]
    M -->|no| MIS["422: key reused<br/>with a different payload"]
```

## Subscribe surface

- [ ] New Subscriptions start in **`PENDING_VERIFICATION`**; no Delivery occurs before the endpoint proves control by echoing a challenge — [III.7](../part-3-architecture/07-api-design/README.md)
- [ ] Endpoint URLs validated against private, loopback, and link-local metadata address ranges at **registration and again at delivery time**, because DNS can be re-pointed after verification
- [ ] `signingSecret` returned exactly once; subsequent reads expose a fingerprint only
- [ ] Secret rotation supported with an overlap window (two active secrets), so rotation is not an outage
- [ ] Subscription request carries the Delivery contract explicitly: transport, filter, `deliveryGuarantee`, `maxAttempts` — [II.4](../part-2-domain-model/04-subscription/README.md)
- [ ] Filter expressions validated at registration and rejected `400` with a position, not accepted and failed at Delivery time
- [ ] Subscription disable is a state change, not a delete — history and in-flight Deliveries must remain explicable
- [ ] `GET /v1/subscriptions/{id}` exposes health: recent failure rate, Circuit Breaker state, DLQ count — [V.10](../part-5-design-patterns/10-circuit-breaker-pattern/README.md)

## Send (command) surface

- [ ] Accepts a **`recipientId`**, not a raw Channel address — the system owns address resolution — [II.8](../part-2-domain-model/08-notification/README.md)
- [ ] Accepts `channelHint`, never a binding `channel`: callers may express a preference but cannot override Preference, quiet hours, or throttles — otherwise the product's opt-out button is a lie — [II.10](../part-2-domain-model/10-preference/README.md)
- [ ] Response returns `resolvedChannels` **and** a `suppressed` array with a machine-readable reason per Channel, turning "why didn't it send?" into a self-service answer
- [ ] `category` and `urgency` required, since they drive routing, fatigue caps, and load-shedding priority — [III.6](../part-3-architecture/06-multi-channel-routing/README.md)
- [ ] Template referenced by **key**, with variables as structured data — never pre-rendered body text from the caller, which is a template-injection vector — [II.9](../part-2-domain-model/09-template/README.md)
- [ ] Returns `202 Accepted`; synchronous Delivery status is never promised
- [ ] Suppression returns success with a reason, not an error — a suppressed Notification is a correct outcome — [II.8](../part-2-domain-model/08-notification/README.md)

## Audit surface

- [ ] **Cursor pagination**, never `OFFSET` — the ledger is actively written, so offsets both drift and degrade
- [ ] Cursor is opaque (base64 of the last key plus a filter fingerprint), so the pagination key can change later without breaking clients
- [ ] A cursor from a differently-filtered query is rejected rather than silently misinterpreted
- [ ] `limit` has a documented default and a hard maximum
- [ ] Filters documented and indexed: `recipientId`, `eventId`, `subscriptionId`, `status`, `channel`, time range — [II.7](../part-2-domain-model/07-delivery-attempt/README.md)
- [ ] Each item exposes `attemptNo`, `providerMessageId`, `errorClass`, `providerError`, `nextAttemptAt` — everything needed to answer a support ticket without a database session
- [ ] `correlationId` queryable, so one flow can be traced across Topics and Channels — [II.2](../part-2-domain-model/02-event/README.md)
- [ ] Payloads redacted or access-scoped, since the ledger carries PII by construction
- [ ] Replay endpoint is itself idempotent, marks replays as replays, and re-runs Deduplication — [II.11](../part-2-domain-model/11-dead-letter/README.md)

## Outbound webhooks (the API you call, not the one you serve)

- [ ] **HMAC signature** over the exact raw request bytes, never over re-serialized JSON — [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md)
- [ ] Signature header includes a version prefix and a timestamp, and the timestamp is inside the signed material to prevent replay — [V.7](../part-5-design-patterns/07-decorator-pattern/README.md)
- [ ] Documented tolerance window for the timestamp (five minutes is typical), and documented that receivers should compare signatures in constant time
- [ ] Stable `eventId` and `deliveryAttemptId` headers so the receiver can deduplicate — the receiver's idempotency depends on the sender providing a key
- [ ] Delivery treated as at-least-once and documented as such; receivers are told to expect duplicates and out-of-order arrival — [IV.2](../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md)
- [ ] Success defined narrowly: `2xx` within the timeout. A `3xx` is not success, and a `200` with an error body is a receiver bug the sender must not accommodate
- [ ] Per-endpoint timeout, retry schedule, and Circuit Breaker documented publicly, so receivers can build to the contract — [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
- [ ] Source IP ranges published, so receivers can allow-list

## Error model

- [ ] One error shape everywhere, machine-readable `code` first, human `message` second
- [ ] `requestId` in every error response, correlatable to server logs
- [ ] `retryable` boolean included — redundant for well-behaved clients, invaluable for the rest, and self-documenting when a status code is ambiguous
- [ ] `details` carries the offending field path for validation errors
- [ ] Error codes are a documented, stable enumeration; clients branch on `code`, never on `message` text

```json
{ "code": "SUBSCRIPTION_FILTER_INVALID",
  "message": "JSONPath expression failed to compile at position 14",
  "requestId": "req_01J...",
  "retryable": false,
  "details": { "field": "filter.expression" } }
```

## Status codes

| Status | Used for | Retryable |
|---|---|---|
| `202 Accepted` | Event published; Notification queued | — |
| `201 Created` | Subscription created | — |
| `207 Multi-Status` | Batch publish with per-item outcomes | per item |
| `400 Bad Request` | Malformed request, invalid filter expression | No |
| `401` / `403` | Bad credentials; Topic not authorized | No |
| `404 Not Found` | Unknown subscription, notification, or delivery | No |
| `409 Conflict` | Idempotency key in flight; version conflict | Yes, after delay |
| `422 Unprocessable Entity` | Idempotency key reused with a different body; business rule violation | No |
| `429 Too Many Requests` | Rate limit exceeded — **`Retry-After` required** | Yes |
| `503 Service Unavailable` | Broker or outbox unavailable; ingestion cannot durably record | Yes |

- [ ] `400` reserved strictly for malformed requests, never for business rule violations
- [ ] `429` always accompanied by `Retry-After`; a rate limit with no retry guidance guarantees a retry storm — [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md)
- [ ] `503` used honestly: if the Event cannot be durably recorded, the client must know so it can retry — [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)

## Rate limiting on the API surface

- [ ] Limits keyed `(tenant, endpoint)` and enforced at the gateway or ingestion layer — [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md)
- [ ] Over-limit requests are **rejected**, not queued — queuing removes the Publisher's only signal that it is misbehaving
- [ ] `X-RateLimit-Limit` / `-Remaining` / `-Reset` headers exposed on every response, not only on rejections
- [ ] Publish limits separated from audit-read limits, so a runaway dashboard cannot throttle ingestion

## Versioning

- [ ] API surface versioned in the **URL path** (`/v1/...`) for operability with gateways, CDNs, and log analysis
- [ ] Event `type` versioned **independently** of the API path — transport contracts and payload schemas change on different schedules
- [ ] Within a version, changes are additive only: new optional fields, new enum values; clients documented to ignore unknown fields
- [ ] Removing a field or narrowing a type requires a new version, with both served in parallel during migration
- [ ] Deprecation communicated via `Sunset` / `Deprecation` headers before removal, not by breaking clients

## Documentation completeness

- [ ] Every endpoint documents request, response, error codes, idempotency behaviour, and rate limits
- [ ] The Delivery Guarantee and retry schedule for outbound webhooks stated in public docs — receivers cannot build idempotent handlers against an unstated contract — [IV.1](../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md)
- [ ] Ordering guarantee stated explicitly, including the honest "no ordering guarantee across Channels"
- [ ] Suppression reason codes enumerated, since they are the answer clients will ask for most often

---

Full reasoning: [Part III, Chapter 7](../part-3-architecture/07-api-design/README.md) for the four surfaces and error model, [Part III, Chapter 8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) for limits, [Part III, Chapter 3](../part-3-architecture/03-push-vs-pull-delivery/README.md) for webhook signing and push mechanics. Related: [Design Checklist](design-checklist.md), [Database Checklist](database-checklist.md), [Glossary](glossary.md).
