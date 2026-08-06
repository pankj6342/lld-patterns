# API Design

> What contract does a system expose so that publishing, subscribing, and auditing Deliveries are all safe to retry?

**Depends on:** [Event](../../part-2-domain-model/02-event/README.md), [Subscription](../../part-2-domain-model/04-subscription/README.md), [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Layered Architecture](../01-layered-architecture/README.md), [Multi-Channel Routing](../06-multi-channel-routing/README.md)
**Used by:** [Caching](../09-caching/README.md), [Rate Limiting and Throttling](../08-rate-limiting-and-throttling/README.md), [Webhook Delivery System](../../part-6-case-studies/03-webhook-delivery-system/README.md), [Generic Notification Engine](../../part-6-case-studies/12-generic-notification-engine/README.md)

## Core Idea

An event system's API has four surfaces — publish, subscribe, send, and audit — and each has one non-obvious requirement. Publish must be idempotent because clients retry. Subscribe must be verifiable because a webhook URL is an outbound-request capability. Send must accept a Recipient reference rather than a Channel address. Audit must paginate over an append-only ledger by cursor, never by offset.

## Concept

### The four surfaces

```mermaid
flowchart TD
    subgraph Inbound
      A["POST /v1/events<br/>publish an Event"] --> ING[Ingestion]
      B["POST /v1/notifications<br/>send a Notification (command)"] --> ROU[Routing]
    end
    subgraph Control
      C["POST /v1/subscriptions<br/>register interest"] --> REG[(Subscription registry)]
      D["PUT /v1/recipients/{id}/preferences"] --> PREF[(Preference store)]
    end
    subgraph Outbound
      E["GET /v1/deliveries?...<br/>audit + debug"] --> LED[(Delivery ledger)]
      F["POST /v1/deliveries/{id}/replay"] --> ROU
    end
```

The publish/send split is the [command versus Event](../05-event-driven-architecture-and-cqrs/README.md) distinction expressed in HTTP. `POST /events` asserts a fact and lets routing decide everything; `POST /notifications` is an explicit instruction, for operators and marketing tools, and it should be the less-used endpoint.

### Publish

```http
POST /v1/events
Idempotency-Key: order-4471-placed
Content-Type: application/json

{
  "topic": "order.events",
  "type": "order.placed.v1",
  "partitionKey": "order-4471",
  "occurredAt": "2026-08-05T16:41:12Z",
  "payload": { "orderId": "4471", "customerId": "c-88", "total": {"amount": 4200, "currency": "INR"} }
}
```

```http
202 Accepted
Location: /v1/events/9f1c...
{ "eventId": "9f1c...", "status": "ACCEPTED", "duplicate": false }
```

Four decisions embedded here:

- **`202`, not `200`.** The response confirms durable acceptance, not Delivery. Returning delivery status synchronously couples the Publisher's latency to the slowest Channel.
- **`Idempotency-Key` in a header, not the body.** It is a transport concern; keeping it out of the payload means the payload stays a pure domain document, and the same key can be applied by a client-side HTTP interceptor for every endpoint uniformly.
- **`occurredAt` supplied by the client**, distinct from the server's `ingestedAt`. The Publisher knows when the fact happened; the server knows when it heard. Both are needed, and conflating them makes [ordering analysis](../../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md) impossible.
- **`partitionKey` is explicit.** Ordering scope is a domain decision and cannot be inferred by the broker.

Batch publishing needs its own semantics: `POST /v1/events:batch` returns `207 Multi-Status` with a per-item result, because partial success is the normal outcome and failing the whole batch for one bad item forces clients to implement bisection.

### Idempotency in depth

The rule: an idempotent endpoint returns the *original* response for a repeated key, and rejects a repeated key carrying a *different* body.

```mermaid
flowchart TD
    R["Request with Idempotency-Key"] --> L{"Key seen?"}
    L -->|No| S["Store key + request hash,<br/>process, store response"] --> OK["202 (duplicate=false)"]
    L -->|Yes| M{"Request hash matches?"}
    M -->|Yes| C{"Original completed?"}
    C -->|Yes| REP["Replay stored response<br/>(duplicate=true)"]
    C -->|No| INF["409 Conflict:<br/>request in flight, retry later"]
    M -->|No| MIS["422 Unprocessable:<br/>key reused with different payload"]
```

The in-flight case is the one usually forgotten. Two concurrent requests with the same key must not both execute; the second must be told to retry rather than being allowed to proceed or being silently dropped. Storing the key with an `IN_PROGRESS` status under a unique constraint gives this for free.

Key scope is `(tenant, endpoint, key)`, and retention should be at least as long as the longest client retry window — 24 hours is a reasonable default, 7 days if clients include batch jobs.

### Subscribe

```http
POST /v1/subscriptions
{
  "topic": "order.events",
  "name": "warehouse-fulfilment",
  "transport": { "type": "WEBHOOK", "endpoint": "https://wh.example.com/hooks/orders" },
  "filter": { "type": "JSONPATH", "expression": "$.payload.total.amount > 100000" },
  "deliveryGuarantee": "AT_LEAST_ONCE",
  "maxAttempts": 8
}
```

```http
201 Created
{
  "subscriptionId": "sub_...",
  "status": "PENDING_VERIFICATION",
  "signingSecret": "whsec_...",
  "verification": { "challengeSentTo": "https://wh.example.com/hooks/orders" }
}
```

`PENDING_VERIFICATION` is not ceremony. An unverified webhook endpoint turns the API into an SSRF and reflected-DDoS instrument: anyone can register `https://victim.example.com/` and have the platform hammer it. Verification requires the endpoint to echo a challenge token, proving control. Additionally, endpoint URLs must be validated against private address ranges and link-local metadata addresses at registration *and* at delivery time, because DNS can be re-pointed after verification.

The `signingSecret` is returned exactly once. Subsequent reads return a fingerprint only.

### Send (the command surface)

```http
POST /v1/notifications
Idempotency-Key: campaign-772-recipient-c88
{
  "recipientId": "c-88",
  "templateKey": "WINBACK_OFFER",
  "category": "MARKETING",
  "urgency": "MARKETING",
  "variables": { "firstName": "Asha", "discountPct": 15 },
  "channelHint": ["EMAIL"]
}
```

`channelHint`, not `channel`. The caller may express a preference but does not get to override [Preference](../../part-2-domain-model/10-preference/README.md), quiet hours, or throttles — those are the notification system's invariants, and an API that lets callers bypass them means the opt-out button in the product is a lie. The response reflects that the system, not the caller, decided:

```http
202 Accepted
{
  "notificationId": "ntf_...",
  "resolvedChannels": ["EMAIL"],
  "suppressed": [{ "channel": "SMS", "reason": "PREFERENCE_OPT_OUT" }]
}
```

Returning the `suppressed` array turns "why didn't it send" into a self-service answer.

### Audit and delivery history

The delivery ledger is append-only and high-volume, which dictates cursor pagination. Offset pagination over an actively-written table both drifts (rows inserted during traversal shift the window) and degrades (`OFFSET 100000` scans 100 000 rows).

```http
GET /v1/deliveries?recipientId=c-88&status=FAILED&channel=SMS
    &occurredAfter=2026-08-01T00:00:00Z&limit=50&cursor=eyJzZXEiOjkxODI3fQ
```

```http
200 OK
{
  "items": [ { "deliveryAttemptId": "...", "eventId": "...", "channel": "SMS",
               "status": "FAILED", "attemptNo": 3, "providerError": "carrier rejected",
               "nextAttemptAt": "2026-08-05T17:02:00Z", "seq": 91826 } ],
  "nextCursor": "eyJzZXEiOjkxNzc2fQ",
  "hasMore": true
}
```

The cursor is an opaque base64 encoding of the last `seq` (plus filter fingerprint so a client cannot pass a cursor from a differently-filtered query). Opacity matters: it lets the pagination key change from `seq` to `(created_at, id)` later without breaking clients.

### Error model

One error shape everywhere, machine-readable code first:

```json
{ "code": "SUBSCRIPTION_FILTER_INVALID",
  "message": "JSONPath expression failed to compile at position 14",
  "requestId": "req_01J...",
  "retryable": false,
  "details": { "field": "filter.expression" } }
```

| Status | Used for | Retryable |
|---|---|---|
| 400 | Malformed request, invalid filter | No |
| 401 / 403 | Bad credentials, Topic not authorised | No |
| 404 | Unknown subscription/notification | No |
| 409 | Idempotency key in flight; version conflict | Yes, after delay |
| 422 | Idempotency key reused with a different body | No |
| 429 | Rate limit; `Retry-After` header required | Yes |
| 503 | Broker unavailable — ingestion cannot durably record | Yes |

The `retryable` boolean is redundant with the status code for well-behaved clients and invaluable for the rest; it also documents intent when a status code is ambiguous.

## Model / Design

### Versioning

Version the URL path (`/v1/`) for the API surface, and version the Event *type* (`order.placed.v1`) independently. These evolve on different schedules: the transport contract changes rarely; payload schemas change per producer. Coupling them forces a global API bump every time one producer adds a field.

Within a version, changes must be additive: new optional fields and new enum values are permitted, and clients must ignore unknown fields. Removing a field or narrowing a type requires a new version, with both served in parallel during migration.

## Code

```java
@RestController
@RequestMapping("/v1/events")
public class EventController {

    private final EventIngestionService ingestion;

    @PostMapping
    public ResponseEntity<IngestResponse> publish(
            @RequestHeader("Idempotency-Key") @Size(max = 200) String idempotencyKey,
            @Valid @RequestBody PublishEventRequest body,
            @AuthenticationPrincipal PublisherPrincipal principal) {

        principal.requirePublishAccess(body.topic());

        IngestResult result = ingestion.accept(body.toCommand(idempotencyKey, principal.tenantId()));

        return ResponseEntity
                .status(result.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED)
                .location(URI.create("/v1/events/" + result.eventId()))
                .body(new IngestResponse(result.eventId(), "ACCEPTED", result.duplicate()));
    }
}

public record PublishEventRequest(
        @NotBlank String topic,
        @NotBlank String type,
        String partitionKey,
        @NotNull Instant occurredAt,
        @NotNull JsonNode payload) {

    PublishCommand toCommand(String idempotencyKey, UUID tenantId) {
        return new PublishCommand(tenantId, topic, type,
                partitionKey == null ? UUID.randomUUID().toString() : partitionKey,
                occurredAt, idempotencyKey, payload);
    }
}
```

Returning `200` for a duplicate and `202` for a first-time accept is a deliberate, minor signal: clients that care can distinguish, and clients that do not treat both as success.

```java
@GetMapping("/v1/deliveries")
public PageResponse<DeliveryView> history(
        @RequestParam(required = false) UUID recipientId,
        @RequestParam(required = false) DeliveryStatus status,
        @RequestParam(required = false) ChannelType channel,
        @RequestParam(defaultValue = "50") @Max(200) int limit,
        @RequestParam(required = false) String cursor) {

    DeliveryQuery q = DeliveryQuery.of(recipientId, status, channel);
    Cursor decoded = Cursor.decode(cursor, q.fingerprint());   // rejects mismatched cursors
    List<DeliveryView> rows = deliveries.page(q, decoded, limit + 1);

    boolean hasMore = rows.size() > limit;
    List<DeliveryView> page = hasMore ? rows.subList(0, limit) : rows;
    return new PageResponse<>(page,
            hasMore ? Cursor.encode(page.getLast().seq(), q.fingerprint()) : null,
            hasMore);
}
```

Fetching `limit + 1` rows to determine `hasMore` avoids a second `COUNT(*)` — a count over a delivery ledger is a table scan and has no business being on a paginated read path.

## Database

```sql
CREATE TABLE idempotency_keys (
    tenant_id     UUID NOT NULL,
    endpoint      VARCHAR(64) NOT NULL,
    key           VARCHAR(200) NOT NULL,
    request_hash  CHAR(64) NOT NULL,          -- SHA-256 of canonical body
    status        VARCHAR(16) NOT NULL,        -- IN_PROGRESS | COMPLETED
    response_code INT,
    response_body JSONB,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at    TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, endpoint, key)
);

CREATE INDEX idx_idem_expiry ON idempotency_keys(expires_at);

CREATE TABLE subscriptions (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL,
    topic           VARCHAR(128) NOT NULL,
    name            VARCHAR(128) NOT NULL,
    transport_type  VARCHAR(32)  NOT NULL,
    endpoint        TEXT,
    filter_type     VARCHAR(32),
    filter_expr     TEXT,
    signing_secret_hash CHAR(64),
    status          VARCHAR(32) NOT NULL,      -- PENDING_VERIFICATION | ACTIVE | PAUSED | DISABLED
    max_attempts    INT NOT NULL DEFAULT 8,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, topic, name)
);

-- Cursor pagination support: monotonic per-tenant sequence on the ledger.
ALTER TABLE delivery_attempts ADD COLUMN seq BIGSERIAL;
CREATE INDEX idx_deliveries_recipient_seq
    ON delivery_attempts(recipient_id, seq DESC);
CREATE INDEX idx_deliveries_status_seq
    ON delivery_attempts(status, seq DESC) WHERE status IN ('FAILED','DEAD');
```

The `PRIMARY KEY (tenant_id, endpoint, key)` is doing concurrency control, not just lookup: the insert of an `IN_PROGRESS` row is what makes two simultaneous identical requests resolve into one execution and one `409`.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Publish response | `200` + delivery result | `202` + event ID | `202`; synchronous delivery status couples availability to providers |
| Idempotency key location | Request body | HTTP header | Header — transport concern, uniformly applied by client interceptors |
| Duplicate key, different body | Process it | `422` | `422`; silently processing hides a client bug that will cause duplicate Notifications |
| Pagination | Offset/page number | Opaque cursor | Cursor; offset drifts and degrades on an append-only ledger |
| Webhook registration | Trust the URL | Challenge-verify + SSRF guard | Verify; an unverified endpoint makes the platform an attack tool |
| Channel selection by caller | Caller specifies channel | Caller hints, system decides | System decides, or Preference and throttling become optional |
| Batch publish | All-or-nothing | `207` per-item results | `207`; partial success is the normal case |
| API + payload versioning | One version | Independent | Independent; they change at different rates |

## Interview Angle

- Idempotency is the highest-value topic here, and the depth signal is the in-flight case: two concurrent requests with the same key. Answering "store the key and skip duplicates" is incomplete without the `IN_PROGRESS` row and the `409`.
- `202` versus `200` on publish is a small answer that reveals whether the candidate has internalised accept-then-process from [Chapter 1](../01-layered-architecture/README.md).
- Webhook endpoint verification and SSRF protection are rarely mentioned and always well received; a subscribe API is fundamentally "make my server issue requests to a URL you choose."
- Expect "how does a customer see why a Notification wasn't delivered?" The answer is the filtered, cursor-paginated delivery ledger plus recorded suppression reasons — not application logs.
- Cursor versus offset pagination is a fast credibility check on anyone who has operated a high-write table.

## Key Takeaways

- Four surfaces: publish (Events), send (commands), subscribe/preferences (control), deliveries (audit and replay).
- Publish returns `202` with an event ID; `Idempotency-Key` lives in a header, and a reused key with a different body is `422`, not a silent second Event.
- The `IN_PROGRESS` idempotency row under a unique constraint is what makes concurrent identical requests safe.
- Webhook Subscriptions require challenge verification, private-range URL rejection, and a secret returned exactly once.
- Callers hint at Channels; the system decides, so Preference and throttling remain enforceable invariants.
- Audit reads use opaque cursors over a monotonic sequence and never `COUNT(*)`.
