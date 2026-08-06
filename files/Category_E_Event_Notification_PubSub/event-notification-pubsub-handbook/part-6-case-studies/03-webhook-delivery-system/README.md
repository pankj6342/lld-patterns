# Webhook Delivery System

> When the Subscriber is a stranger's HTTP endpoint that may be slow, malicious, or gone forever, what does the full chain look like?

**Depends on:** [In-Process Pub-Sub Library](../02-in-process-pubsub-library/README.md), [Part I — Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md), [Part II — Subscription](../../part-2-domain-model/04-subscription/README.md), [Part II — Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Part II — Dead Letter](../../part-2-domain-model/11-dead-letter/README.md), [Part III — Push vs Pull Delivery](../../part-3-architecture/03-push-vs-pull-delivery/README.md), [Part III — API Design](../../part-3-architecture/07-api-design/README.md), [Part IV — Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), [Part IV — Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), [Part V — Circuit Breaker Pattern](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md)
**Used by:** [Multi-Channel Notification Service](../04-multi-channel-notification-service/README.md), [CI/CD Pipeline Event Notifications](../09-cicd-pipeline-event-notifications/README.md)

## Core Idea

A webhook system is the first configuration in which every link of the chain is fully load-bearing: Subscriptions are durable rows owned by external customers, Delivery is an outbound HTTP POST, Acknowledgment is a 2xx status code, failures are retried with exponential backoff, and permanently broken endpoints are disabled and dead-lettered. Two concerns absent from every earlier chapter dominate it: the Subscriber is untrusted in both directions — it must prove it owns its URL, and the receiver must prove the payload came from us — and the Subscriber's availability is entirely outside our control.

## Concept

### Requirements

| Functional | Detail |
|---|---|
| Subscription management | Customers register a callback URL, select Event types, receive a signing secret |
| Endpoint verification | A challenge handshake proves the registrant controls the URL before any Event flows |
| Push Delivery | HTTP POST with a signed JSON envelope |
| Acknowledgment | Any 2xx within the timeout; everything else is a failure |
| Retry | Exponential backoff with jitter, a bounded budget, over hours not seconds |
| DLQ + auto-disable | Endpoints failing persistently are suspended and the customer is told |
| Signature | HMAC-SHA256 over timestamp and body, with secret rotation support |
| Replay protection | Timestamped signature plus a delivery id the receiver can deduplicate on |
| Delivery log | Every attempt queryable by the customer; manual replay from the dashboard |
| Ordering | Best-effort per Subscription; explicit sequence numbers so receivers can detect reordering |

Non-functional: a slow customer endpoint must not degrade Delivery to any other Subscription; the system must survive a large customer's endpoint being down for a day without unbounded growth; and no outbound request may be used to reach internal infrastructure.

### Chain instantiation

| Chain link | Instantiation |
|---|---|
| **Event** | An immutable domain fact (`invoice.paid`) with a stable id, persisted before any Delivery is attempted |
| **Topic** | The Event type string, hierarchical (`invoice.*`), matched against each Subscription's filter |
| **Channel** | `WEBHOOK` — HTTPS POST |
| **Subscription** | A durable row: endpoint URL, Event type filter, secret, status, retry policy, owner |
| **Delivery** | One HTTP POST with a `delivery_id`, recorded as a `webhook_delivery_attempt` row |
| **Acknowledgment** | HTTP 2xx received before the response timeout |
| **Retry / DLQ** | Backoff schedule per attempt; exhaustion writes a dead letter and counts toward auto-disable |
| **Ordering** | Not guaranteed. A monotonic per-Subscription sequence number lets the receiver detect gaps and reordering |
| **Idempotency** | The receiver's responsibility, enabled by a stable `delivery_id` we promise to reuse across retries |

The delivery guarantee is **at-least-once**, and this must be stated in the public documentation, not just the design doc. A receiver that assumes exactly-once will double-charge a customer the first time our worker dies after the POST is accepted but before the attempt row is updated. Publishing the guarantee, publishing the `delivery_id`, and telling receivers to deduplicate on it is part of the product, not an implementation detail.

The `delivery_id` reuse rule deserves emphasis: the same logical Delivery keeps its id across all retry attempts, while `attempt_number` increments. A fresh id per retry makes receiver-side Deduplication impossible, which is the single most common defect in homegrown webhook systems.

### Architecture

```mermaid
flowchart TD
    subgraph Producer["Producer services"]
        DOM["Domain transaction"] --> OB["outbox table<br/>(same transaction)"]
    end
    OB --> REL["Outbox relay"]
    REL --> EV["events table"]
    EV --> MAT["Fan-out matcher"]
    MAT --> SUBS["subscriptions<br/>(type filter, status=ACTIVE)"]
    MAT --> DEL["webhook_deliveries<br/>one row per (event, subscription)"]
    DEL --> Q["Due-time queue<br/>next_attempt_at <= now()"]
    Q --> W1["Delivery worker 1"]
    Q --> W2["Delivery worker N"]
    W1 --> CB{"Circuit for<br/>this endpoint?"}
    CB -- open --> DEFER["Reschedule without calling"]
    CB -- closed --> HTTP["POST to customer endpoint<br/>signed, timeout 10s"]
    HTTP --> RES{"2xx?"}
    RES -- yes --> ACKED["Delivery = SUCCEEDED"]
    RES -- no --> CLASS["Classify: transient vs permanent"]
    CLASS --> BUD{"budget left?"}
    BUD -- yes --> SCH["next_attempt_at = now() + backoff(n)"]
    BUD -- no --> DLQ["dead_letters + failure streak++"]
    DLQ --> DIS{"streak >= threshold?"}
    DIS -- yes --> SUSP["Subscription = SUSPENDED,<br/>notify owner"]
```

Two structural decisions in that diagram carry most of the reliability.

The Event is persisted through the [Outbox pattern](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) inside the producing transaction, so a webhook is never sent for a transaction that rolled back — the failure mode where a customer receives `invoice.paid` for an invoice that does not exist. Fan-out then *materializes one Delivery row per (Event, Subscription)* rather than iterating Subscriptions at send time. That materialization is what makes per-Subscription retry state, per-Subscription backoff, and the customer-visible delivery log possible; iterating at send time forces one shared retry schedule for all Subscriptions of an Event, which means a single dead endpoint delays everyone.

Materialization is a write amplification: an Event with 500 matching Subscriptions writes 500 rows. That is the correct trade at webhook volumes — the alternative is losing per-Subscription state — but it does mean `webhook_deliveries` is the largest table in the system and must be partitioned.

### The verification handshake

Accepting a URL and immediately posting to it is an abuse vector: an attacker registers `https://victim.example.com/api` and uses our infrastructure to flood a third party with authenticated-looking traffic. The handshake closes it.

```mermaid
sequenceDiagram
    participant C as Customer
    participant API as Webhook API
    participant EP as Customer endpoint
    C->>API: POST /v1/webhook-subscriptions<br/>{url, eventTypes}
    API->>API: Validate URL: https, public IP,<br/>not internal CIDR, port allowed
    API->>API: Create Subscription (status=PENDING_VERIFICATION),<br/>generate secret + challenge token
    API-->>C: 201 {id, status: PENDING_VERIFICATION, secret}
    API->>EP: POST {type: "endpoint.verification",<br/>challenge: "tok_9f2a"} + signature
    EP-->>API: 200 {challenge: "tok_9f2a"}
    API->>API: Echo matches -> status=ACTIVE
    Note over API,EP: No Event Delivery occurs until ACTIVE.<br/>Unverified after 24h -> status=EXPIRED
```

The echo requirement is what makes the check meaningful. A liveness probe that accepts any 2xx proves only that *something* answers at that URL — a victim's health endpoint answers 200 too. Requiring the endpoint to return the challenge token proves the registrant can read our request body, which means they control the application, not merely that the host exists.

URL validation must happen at registration and again at every send, because DNS is mutable. A hostname that resolved to a public address at registration can be re-pointed at `169.254.169.254` afterwards — the classic cloud metadata SSRF. The defenses are: resolve the hostname, reject private, loopback, link-local, and metadata ranges, then connect to the *resolved and validated* address rather than re-resolving (closing the DNS-rebinding window); disallow redirects entirely, since a 302 to `http://localhost` bypasses the original check; require HTTPS with certificate validation; and route all webhook egress through a dedicated proxy with an allow-list-only network path so a bypass in application code still cannot reach internal services. This is the single highest-severity security concern in the entire chapter and the one most often omitted.

### Signing and replay protection

The signature answers "did this come from us," and it must also answer "is this recent," or a captured request can be replayed indefinitely.

```
POST /hooks/stripe-like HTTP/1.1
Content-Type: application/json
Webhook-Id: whd_01J9X2K7QF3E8N
Webhook-Timestamp: 1785312000
Webhook-Signature: v1,vJ3xk9L2m... v1,pQ8rT4s...
Webhook-Attempt: 3
Webhook-Sequence: 84213
```

The signed string is `"{id}.{timestamp}.{rawBody}"`, HMAC-SHA256 with the Subscription secret, base64-encoded. Three details matter and each closes a real hole.

Including the timestamp inside the signed material, and requiring receivers to reject anything older than five minutes, is what prevents replay. A signature over the body alone is valid forever, so an attacker who captures one request can resend it whenever they choose. Including the `Webhook-Id` binds the signature to a specific Delivery, so a body cannot be lifted from one Delivery into another.

Multiple space-separated signatures support secret rotation: during a rotation window both the old and new secret produce a signature, the receiver accepts either, and the old secret is retired after the window. Without this, rotation requires simultaneous deployment on both sides — so in practice nobody rotates.

Signing the *raw* bytes is non-negotiable. A receiver that parses JSON and re-serializes before verifying will fail on key ordering, whitespace, and Unicode escaping. The documentation must say "verify before parsing," and the comparison must be constant-time to avoid a timing oracle on the expected digest.

### Retry, backoff, and auto-disable

Response classification decides whether the retry budget is spent.

| Outcome | Class | Retry |
|---|---|---|
| 2xx | Acknowledgment | Done |
| 3xx | Permanent | No — redirects are refused by policy, so this is a misconfiguration |
| 400, 422 | Permanent | No — the receiver rejected the payload shape; retrying cannot help |
| 401, 403 | Permanent, alert owner | No — secret misconfigured; retrying floods a rejecting endpoint |
| 404, 410 | Permanent, count toward disable | No — the endpoint is gone |
| 408, 429 | Transient | Yes; honour `Retry-After` when present |
| 5xx | Transient | Yes, exponential backoff |
| Connect/read timeout | Transient | Yes |
| TLS or DNS failure | Transient, but disable quickly | Yes, with a shorter budget |

The backoff schedule spans hours, not seconds, because the failure being absorbed is a customer's deployment or outage. A representative schedule is 5 s, 30 s, 2 min, 10 min, 30 min, 1 h, 2 h, 6 h, 12 h, 24 h — ten attempts over roughly two days. Full jitter is applied to each interval, because a provider outage fails thousands of Deliveries simultaneously and an unjittered schedule retries them all in the same instant, hammering the endpoint the moment it recovers. This is the thundering-herd reasoning from [Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md).

A [circuit breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md) keyed by *endpoint host*, not by Subscription, sits in front of the send. When an endpoint has failed *N* consecutive times the circuit opens and further Deliveries are rescheduled without a network call. This protects the customer from a retry storm and protects the worker pool from spending all its capacity on connections that will time out — a dead endpoint with 50,000 queued Deliveries can otherwise consume every worker for ten seconds each and starve every healthy Subscription.

Auto-disable is the terminal escalation, and the streak must be measured in *time*, not attempt count: a Subscription with no successful Delivery for seven consecutive days moves to `SUSPENDED`, Deliveries stop being materialized, and the owner is emailed. Using an attempt count instead penalizes high-volume Subscriptions, which accumulate failures faster purely because they receive more Events.

```mermaid
sequenceDiagram
    participant W as Delivery worker
    participant DB as Postgres
    participant CB as Circuit registry
    participant EP as Customer endpoint
    W->>DB: claim batch FOR UPDATE SKIP LOCKED
    DB-->>W: delivery d (attempt 4)
    W->>CB: state(host)
    CB-->>W: CLOSED
    W->>DB: INSERT attempt(4, IN_FLIGHT)
    W->>EP: POST signed payload (timeout 10s)
    EP--xW: read timeout
    W->>DB: attempt 4 -> FAILED_TRANSIENT, error_class=TIMEOUT
    W->>CB: recordFailure(host)
    CB-->>W: 5 consecutive -> OPEN for 60s
    W->>DB: delivery.next_attempt_at = now() + jitter(30min)
    Note over W,DB: attempts 5..10 exhaust the budget over ~2 days
    W->>DB: delivery -> FAILED, INSERT dead_letters
    W->>DB: subscription.consecutive_failures++,<br/>last_success_at unchanged
    W->>DB: 7 days without success -> status=SUSPENDED
    W->>W: enqueue owner Notification (email)
```

### API surface

Management endpoints follow the conventions in [API Design](../../part-3-architecture/07-api-design/README.md): versioned paths, cursor pagination, `Idempotency-Key` on creation, RFC 7807 problem responses.

```
POST   /v1/webhook-subscriptions          {url, eventTypes[], description}     -> 201
GET    /v1/webhook-subscriptions?cursor=&limit=                                -> 200
GET    /v1/webhook-subscriptions/{id}                                          -> 200
PATCH  /v1/webhook-subscriptions/{id}     {eventTypes[], status}               -> 200
DELETE /v1/webhook-subscriptions/{id}                                          -> 204 (soft delete)
POST   /v1/webhook-subscriptions/{id}/verify                                   -> 202 (re-send challenge)
POST   /v1/webhook-subscriptions/{id}/rotate-secret {overlapSeconds}           -> 200 {newSecret}
POST   /v1/webhook-subscriptions/{id}/test  {eventType}                        -> 202
GET    /v1/webhook-deliveries?subscriptionId=&status=&eventType=&after=&cursor= -> 200
GET    /v1/webhook-deliveries/{id}                                             -> 200 (with attempts[])
POST   /v1/webhook-deliveries/{id}/replay                                      -> 202
POST   /v1/webhook-subscriptions/{id}/replay {after, before, eventTypes[]}     -> 202 {jobId}
```

The secret is returned exactly once, at creation and at rotation, and is stored only as a hash afterwards — the same rule as an API key. `POST /replay` is asynchronous and returns a job id because a bulk replay may cover millions of Deliveries; doing it synchronously guarantees a gateway timeout on the requests that matter most.

Bulk replay needs a rate cap of its own. Replaying two days of a large customer's backlog at full speed will take down the very endpoint that just recovered, so the replay job must be throttled to a configured multiple of the Subscription's normal rate.

## Model / Design

```mermaid
classDiagram
    class WebhookSubscription {
        +UUID id
        +UUID accountId
        +String endpointUrl
        +Set~String~ eventTypes
        +SubscriptionStatus status
        +String secretHash
        +String previousSecretHash
        +Instant secretRotatesUntil
        +String challengeToken
        +int consecutiveFailures
        +Instant lastSuccessAt
        +RetryPolicy retryPolicy
        +int version
        +matches(Event) boolean
    }
    class WebhookDelivery {
        +UUID id
        +UUID subscriptionId
        +UUID eventId
        +long sequenceNumber
        +DeliveryStatus status
        +int attemptCount
        +Instant nextAttemptAt
        +Instant leasedUntil
    }
    class WebhookDeliveryAttempt {
        +UUID id
        +UUID deliveryId
        +int attemptNumber
        +int responseStatus
        +String responseBodySnippet
        +DeliveryErrorClass errorClass
        +int latencyMs
    }
    class SignatureProvider {
        <<interface>>
        +sign(WebhookDelivery, String) List~String~
    }
    class WebhookSender {
        <<interface>>
        +send(SignedRequest) SendResult
    }
    class EndpointValidator {
        <<interface>>
        +validate(String) ResolvedEndpoint
    }
    class CircuitRegistry {
        +state(String) CircuitState
        +recordSuccess(String)
        +recordFailure(String)
    }
    WebhookSubscription "1" --> "*" WebhookDelivery
    WebhookDelivery "1" --> "*" WebhookDeliveryAttempt
    WebhookDelivery ..> SignatureProvider
    WebhookDelivery ..> WebhookSender
    WebhookSender ..> CircuitRegistry
    WebhookSender ..> EndpointValidator
```

### Subscription state machine

```mermaid
stateDiagram-v2
    [*] --> PENDING_VERIFICATION : created
    PENDING_VERIFICATION --> ACTIVE : challenge echoed correctly
    PENDING_VERIFICATION --> EXPIRED : not verified within 24h
    ACTIVE --> PAUSED : owner pauses (Deliveries buffered)
    PAUSED --> ACTIVE : owner resumes
    ACTIVE --> SUSPENDED : 7 days with no successful Delivery
    SUSPENDED --> PENDING_VERIFICATION : owner re-verifies
    ACTIVE --> DELETED : owner deletes (soft)
    PAUSED --> DELETED : owner deletes
    SUSPENDED --> DELETED : owner deletes
    EXPIRED --> [*]
    DELETED --> [*]
```

`PAUSED` and `SUSPENDED` differ in one important way. `PAUSED` is intentional — the owner is deploying — so Deliveries continue to be materialized and simply wait, and the buffer is capped with a retention window so a forgotten pause does not grow forever. `SUSPENDED` is a system judgment that the endpoint is dead, so Deliveries stop being materialized at all; continuing to accumulate rows for an endpoint that has not answered in a week is pure waste.

Requiring re-verification to exit `SUSPENDED` rather than a simple resume is deliberate: a week of silence usually means the endpoint moved or the integration was abandoned, and re-verification confirms someone is still listening before the backlog resumes.

### Concurrency model

| Concern | Mechanism |
|---|---|
| Claiming due Deliveries | `SELECT ... WHERE next_attempt_at <= now() FOR UPDATE SKIP LOCKED LIMIT 200` |
| Duplicate workers on one Delivery | `UNIQUE (delivery_id, attempt_number)` — the second insert fails before the POST |
| Crashed worker | `leased_until` timestamp; a sweeper returns expired leases to `PENDING` |
| Per-endpoint concurrency cap | Semaphore keyed by host, so one customer cannot occupy every worker |
| HTTP client | One shared `HttpClient` with a connection pool, virtual-thread executor, 3 s connect / 10 s response timeouts |
| Circuit state | Distributed counter in Redis keyed by host, so all workers share one view |
| Subscription updates | Optimistic locking on `version` |
| Sequence numbers | Per-Subscription counter assigned at materialization, not at send |

Assigning `sequence_number` at materialization rather than at send time is what makes gap detection meaningful for the receiver: sequence order then reflects Event order, and a receiver seeing 84211 then 84213 knows 84212 is delayed or dead rather than merely reordered in flight.

Ordering itself is explicitly **not** guaranteed, and that is the right call. Guaranteeing per-Subscription order requires serializing Deliveries per Subscription, which means one slow Event blocks every subsequent Event for that customer — head-of-line blocking with a two-day worst case, given the retry schedule. Exposing sequence numbers and documenting that receivers must tolerate reordering costs the receiver a small amount of work and costs us nothing in throughput. Customers who genuinely need ordered consumption should use a pull API with cursors, per [Push vs Pull Delivery](../../part-3-architecture/03-push-vs-pull-delivery/README.md).

## Code

```java
package com.handbook.events.webhook;

public record SignedRequest(
        UUID deliveryId,
        ResolvedEndpoint endpoint,
        byte[] rawBody,
        long timestampSeconds,
        List<String> signatures,
        int attemptNumber,
        long sequenceNumber
) { }

public interface SignatureProvider {
    List<String> sign(UUID deliveryId, long timestampSeconds, byte[] rawBody, WebhookSubscription sub);
    boolean verify(String header, UUID deliveryId, long ts, byte[] body, String secret);
}

@Component
class HmacSha256SignatureProvider implements SignatureProvider {

    private final SecretVault vault;

    @Override
    public List<String> sign(UUID deliveryId, long ts, byte[] body, WebhookSubscription sub) {
        // Signed material binds id + timestamp + raw bytes: replay-resistant and body-bound.
        byte[] material = (deliveryId + "." + ts + ".").getBytes(UTF_8);
        List<String> out = new ArrayList<>(2);
        out.add("v1," + hmac(vault.current(sub.id()), concat(material, body)));
        if (sub.inSecretRotationWindow(Instant.now())) {
            out.add("v1," + hmac(vault.previous(sub.id()), concat(material, body)));
        }
        return out;   // receiver accepts either during rotation
    }
}
```

```java
public interface EndpointValidator {
    /** Resolves DNS once and rejects private, loopback, link-local and metadata ranges. */
    ResolvedEndpoint validate(String url) throws EndpointNotAllowedException;
}

@Component
class SsrfSafeEndpointValidator implements EndpointValidator {

    private static final List<IpRange> BLOCKED = IpRange.of(
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8",
            "169.254.0.0/16", "::1/128", "fc00::/7", "100.64.0.0/10");

    @Override
    public ResolvedEndpoint validate(String url) {
        URI uri = URI.create(url);
        if (!"https".equals(uri.getScheme())) {
            throw new EndpointNotAllowedException(url, "https required");
        }
        List<InetAddress> resolved = Dns.resolveAll(uri.getHost());
        if (resolved.isEmpty() || resolved.stream().anyMatch(a -> BLOCKED.stream().anyMatch(r -> r.contains(a)))) {
            throw new EndpointNotAllowedException(url, "resolves to a disallowed address");
        }
        // Pin the validated address: reconnecting by hostname would reopen the rebinding window.
        return new ResolvedEndpoint(uri, resolved.getFirst());
    }
}
```

```java
@Service
public class WebhookDeliveryExecutor {

    private final WebhookSender sender;
    private final SignatureProvider signatures;
    private final EndpointValidator validator;
    private final CircuitRegistry circuits;
    private final RetryPolicyResolver retryPolicies;
    private final WebhookDeliveryRepository deliveries;
    private final WebhookDeliveryAttemptRepository attempts;
    private final DeadLetterService deadLetters;

    @Transactional
    public void execute(WebhookDelivery delivery, WebhookSubscription sub, Event event) {
        String host = URI.create(sub.endpointUrl()).getHost();
        if (circuits.state(host) == CircuitState.OPEN) {
            deliveries.reschedule(delivery.id(), circuits.retryAfter(host));
            return;                                        // no attempt row: nothing was tried
        }

        int attemptNo = delivery.attemptCount() + 1;
        long ts = Instant.now().getEpochSecond();
        byte[] body = EnvelopeSerializer.serialize(event, delivery);
        ResolvedEndpoint endpoint = validator.validate(sub.endpointUrl());   // re-checked every send

        UUID attemptId = attempts.insertInFlight(delivery.id(), attemptNo);
        SendResult result = sender.send(new SignedRequest(
                delivery.id(), endpoint, body, ts,
                signatures.sign(delivery.id(), ts, body, sub),
                attemptNo, delivery.sequenceNumber()));

        switch (result) {
            case SendResult.Success s -> {
                attempts.markSucceeded(attemptId, s.statusCode(), s.latencyMs());
                deliveries.markSucceeded(delivery.id());
                circuits.recordSuccess(host);
                subscriptions.recordSuccess(sub.id());     // resets consecutive_failures
            }
            case SendResult.TransientFailure f -> {
                attempts.markFailed(attemptId, f);
                circuits.recordFailure(host);
                RetryPolicy policy = retryPolicies.forSubscription(sub);
                if (attemptNo >= policy.maxAttempts()) {
                    deliveries.markFailed(delivery.id());
                    deadLetters.record(delivery, attemptId, "retry budget exhausted");
                    subscriptions.recordFailure(sub.id());
                } else {
                    deliveries.reschedule(delivery.id(),
                            policy.nextAttemptAt(attemptNo, f.retryAfter()));   // jittered
                }
            }
            case SendResult.PermanentFailure f -> {
                attempts.markFailed(attemptId, f);
                deliveries.markFailed(delivery.id());
                deadLetters.record(delivery, attemptId, f.errorClass().name());
                subscriptions.recordFailure(sub.id());
                if (f.errorClass() == DeliveryErrorClass.AUTH_FAILED) {
                    ownerAlerts.signatureRejected(sub);     // human action required
                }
            }
        }
    }
}
```

Fan-out materialization, executed once per Event by a relay worker:

```java
@Service
class WebhookFanoutService {

    @Transactional
    public int materialize(Event event) {
        List<WebhookSubscription> matching =
                subscriptions.findActiveMatching(event.accountId(), event.type());
        List<WebhookDelivery> rows = matching.stream()
                .map(sub -> WebhookDelivery.pending(
                        sub.id(), event.id(),
                        sequences.nextFor(sub.id()),        // per-Subscription monotonic
                        Instant.now()))
                .toList();
        return deliveries.insertIgnoringConflicts(rows);     // UNIQUE(subscription_id, event_id)
    }
}
```

`insertIgnoringConflicts` against a unique constraint on `(subscription_id, event_id)` is the Deduplication guard that makes the relay itself idempotent. The outbox relay is at-least-once, so the same Event will occasionally be handed to `materialize` twice; without the constraint, the customer receives every Event twice.

The receiver side, documented for customers and worth writing out because it is half the contract:

```java
@PostMapping("/hooks/provider")
ResponseEntity<Void> receive(@RequestHeader("Webhook-Id") String id,
                             @RequestHeader("Webhook-Timestamp") long ts,
                             @RequestHeader("Webhook-Signature") String sigs,
                             @RequestBody byte[] rawBody) {          // raw bytes, not a parsed DTO
    if (Math.abs(Instant.now().getEpochSecond() - ts) > 300) {
        return ResponseEntity.badRequest().build();                  // replay window
    }
    if (!verifier.anyMatches(sigs, id, ts, rawBody, secret)) {       // constant-time compare
        return ResponseEntity.status(401).build();
    }
    if (!processedIds.markSeen(id)) {
        return ResponseEntity.ok().build();                          // duplicate: ack, do nothing
    }
    queue.enqueue(rawBody);                                          // ack fast, process later
    return ResponseEntity.ok().build();
}
```

Acknowledging before processing is the correct receiver design and should be documented: holding the connection open while doing work guarantees timeouts, which guarantees retries, which guarantees duplicates. The receiver should ack within a couple of hundred milliseconds and process asynchronously.

## Database

```sql
CREATE TYPE webhook_subscription_status AS ENUM
    ('PENDING_VERIFICATION','ACTIVE','PAUSED','SUSPENDED','EXPIRED','DELETED');

CREATE TABLE webhook_subscriptions (
    id                    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id            UUID NOT NULL,
    endpoint_url          TEXT NOT NULL,
    endpoint_host         TEXT NOT NULL,              -- extracted for circuit keying
    event_types           TEXT[] NOT NULL CHECK (cardinality(event_types) > 0),
    status                webhook_subscription_status NOT NULL DEFAULT 'PENDING_VERIFICATION',
    secret_hash           TEXT NOT NULL,
    previous_secret_hash  TEXT,
    secret_rotates_until  TIMESTAMPTZ,
    challenge_token       TEXT,
    challenge_expires_at  TIMESTAMPTZ,
    max_attempts          INT NOT NULL DEFAULT 10 CHECK (max_attempts BETWEEN 1 AND 20),
    consecutive_failures  INT NOT NULL DEFAULT 0,
    last_success_at       TIMESTAMPTZ,
    last_failure_at       TIMESTAMPTZ,
    version               INT NOT NULL DEFAULT 1,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at            TIMESTAMPTZ
);

-- Fan-out matcher: active Subscriptions for an account whose filter contains the Event type.
CREATE INDEX idx_sub_fanout ON webhook_subscriptions USING GIN (event_types)
    WHERE status = 'ACTIVE' AND deleted_at IS NULL;
CREATE INDEX idx_sub_account ON webhook_subscriptions (account_id)
    WHERE deleted_at IS NULL;
-- Auto-disable sweeper.
CREATE INDEX idx_sub_stale ON webhook_subscriptions (last_success_at)
    WHERE status = 'ACTIVE';

CREATE TYPE webhook_delivery_status AS ENUM ('PENDING','IN_FLIGHT','SUCCEEDED','FAILED','CANCELLED');

CREATE TABLE webhook_deliveries (
    id               UUID NOT NULL DEFAULT gen_random_uuid(),
    subscription_id  UUID NOT NULL,
    event_id         UUID NOT NULL,
    event_type       TEXT NOT NULL,                   -- denormalised for the customer's log filter
    sequence_number  BIGINT NOT NULL,
    status           webhook_delivery_status NOT NULL DEFAULT 'PENDING',
    attempt_count    INT NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    leased_until     TIMESTAMPTZ,
    leased_by        TEXT,
    manual_replay    BOOLEAN NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ,
    PRIMARY KEY (id, created_at),
    UNIQUE (subscription_id, event_id, created_at)
) PARTITION BY RANGE (created_at);

CREATE TABLE webhook_deliveries_2026_08 PARTITION OF webhook_deliveries
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

-- The claim query's index. Partial: only PENDING rows are ever claimed, and they are
-- a tiny fraction of a table dominated by SUCCEEDED history.
CREATE INDEX idx_deliveries_due ON webhook_deliveries (next_attempt_at)
    WHERE status = 'PENDING';

-- The customer-facing delivery log.
CREATE INDEX idx_deliveries_customer ON webhook_deliveries
    (subscription_id, created_at DESC, status);

-- Lease recovery sweeper.
CREATE INDEX idx_deliveries_stuck ON webhook_deliveries (leased_until)
    WHERE status = 'IN_FLIGHT';

CREATE TABLE webhook_delivery_attempts (
    id                    UUID NOT NULL DEFAULT gen_random_uuid(),
    delivery_id           UUID NOT NULL,
    attempt_number        INT  NOT NULL CHECK (attempt_number >= 1),
    status                attempt_status NOT NULL,
    request_headers       JSONB NOT NULL DEFAULT '{}'::jsonb,
    response_status       INT,
    response_headers      JSONB,
    response_body_snippet TEXT,                        -- truncated to 2 KB
    error_class           delivery_error_class,
    error_message         TEXT,
    latency_ms            INT,
    resolved_ip           INET,
    started_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at          TIMESTAMPTZ,
    PRIMARY KEY (id, started_at),
    UNIQUE (delivery_id, attempt_number, started_at)
) PARTITION BY RANGE (started_at);

CREATE TABLE webhook_delivery_attempts_2026_08 PARTITION OF webhook_delivery_attempts
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

CREATE INDEX idx_attempts_delivery ON webhook_delivery_attempts (delivery_id, attempt_number);
```

Storing `resolved_ip` per attempt is an under-appreciated operational win: when a customer insists their endpoint was up, the resolved address in the attempt row settles whether the request went where they think it did — and it is the audit trail for an SSRF investigation.

Both high-volume tables are range-partitioned on their timestamp, with the partition key promoted into the primary key as Postgres requires. Retention is enforced by dropping partitions, typically 90 days for deliveries and 30 for attempt bodies.

```sql
-- Auto-disable sweeper: no successful Delivery in seven days.
UPDATE webhook_subscriptions
SET    status = 'SUSPENDED', version = version + 1
WHERE  status = 'ACTIVE'
  AND  consecutive_failures >= 20
  AND  COALESCE(last_success_at, created_at) < now() - interval '7 days'
RETURNING id, account_id, endpoint_url;

-- Endpoint health for the customer dashboard, last 24 hours.
SELECT s.id, s.endpoint_url,
       count(*) FILTER (WHERE d.status = 'SUCCEEDED') AS succeeded,
       count(*) FILTER (WHERE d.status = 'FAILED')    AS failed,
       count(*) FILTER (WHERE d.status = 'PENDING')   AS pending,
       round(avg(a.latency_ms)) AS avg_latency_ms
FROM   webhook_subscriptions s
JOIN   webhook_deliveries d ON d.subscription_id = s.id
LEFT   JOIN webhook_delivery_attempts a ON a.delivery_id = d.id
WHERE  s.account_id = $1 AND d.created_at > now() - interval '24 hours'
GROUP  BY s.id, s.endpoint_url;

-- Reclaim leases from crashed workers.
UPDATE webhook_deliveries
SET    status = 'PENDING', leased_until = NULL, leased_by = NULL
WHERE  status = 'IN_FLIGHT' AND leased_until < now();
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Fan-out timing | Iterate Subscriptions at send | Materialize a Delivery row per (Event, Subscription) | Materialize. Per-Subscription retry state and the customer delivery log both require it |
| Delivery guarantee | Attempt exactly-once | At-least-once, documented, stable `delivery_id` | At-least-once. Exactly-once over someone else's HTTP endpoint is not achievable |
| `delivery_id` on retry | New id per attempt | Same id, incrementing `attempt_number` | Same id. A new id makes receiver Deduplication impossible |
| Ordering | Serialize per Subscription | Best-effort + `sequence_number` | Best-effort. Serializing means one stuck Event blocks a customer for up to two days |
| Signature material | Body only | `id + timestamp + raw body` | Include both. Body-only signatures are replayable forever |
| Body handling | Sign parsed JSON | Sign raw bytes | Raw bytes. Re-serialization breaks verification in ways receivers cannot debug |
| Secret rotation | Single secret | Overlap window, multiple signatures | Overlap. Single-secret rotation requires synchronized deploys, so it never happens |
| Verification | Accept any 2xx | Require the challenge token echoed | Require the echo. Liveness alone lets an attacker register a victim's URL |
| Redirects | Follow | Refuse | Refuse. A 302 to localhost defeats every egress check |
| Circuit key | Per Subscription | Per endpoint host | Per host. Multiple Subscriptions often share one host, and the shared failure is the host's |
| Auto-disable trigger | Consecutive failure count | Time since last success | Time. Counts unfairly punish high-volume Subscriptions |
| Timeout | Generous (60 s) | Tight (10 s response, 3 s connect) | Tight. Long timeouts let one dead endpoint consume the worker pool |
| Bulk replay | Full speed | Throttled to a multiple of normal rate | Throttled. Full speed re-kills the endpoint that just recovered |

### Scaling

The claim query is the first bottleneck. A single partial index on `next_attempt_at WHERE status = 'PENDING'` with `SKIP LOCKED` sustains a few thousand claims per second, which covers most systems. Beyond that, the queue moves out of Postgres: the durable Delivery row stays as the source of truth and its due-time is pushed into Redis sorted sets or SQS with a delay, so the hot polling loop leaves the primary database. Keeping the row is essential — the customer-facing delivery log and manual replay both depend on it.

Endpoint isolation is the second bottleneck, and it is a fairness problem rather than a throughput problem. One customer with 40 % of Delivery volume and a 10-second timeout will monopolize a shared worker pool. Two mechanisms fix it: a per-host concurrency semaphore, and sharding workers by `hash(subscription_id)` so a hot Subscription can only saturate its own shard. Aggressive timeouts plus virtual threads make the worker count cheap — the work is almost entirely I/O wait, so tens of thousands of in-flight Deliveries per node are feasible on Java 21.

The third is table volume. Ten million Events a day with an average of three matching Subscriptions is thirty million Delivery rows and roughly forty million attempt rows daily. Partitioning is mandatory, response body snippets must be truncated and expire sooner than the Delivery rows, and successful Deliveries can be aggregated into hourly rollups for the dashboard so the detail partitions can be dropped early.

Geographic distribution helps latency and tail behaviour: running workers in several regions and routing by the endpoint's resolved region cuts round-trip time, and it means a single region's network problem does not stall global Delivery.

### Extensions

Payload-free "thin" webhooks — send only `{id, type, resourceUrl}` and let the receiver fetch the current state — eliminate the stale-payload problem inherent in retrying for two days, and are strictly better for resources that change frequently. Static egress IPs for allow-listing follow, since enterprise receivers frequently require them. Beyond that: a customer-selectable pull API over the same `events` table for receivers who cannot host an endpoint; `mTLS` or OAuth-authenticated Delivery for receivers who reject HMAC; and per-Subscription payload transformation (JSONPath projection) so receivers can reduce payloads they do not need — useful for bandwidth, though it complicates signature debugging and should be opt-in.

## Interview Angle

- The two-way trust problem is the heart of this question. Signature verification (them trusting us) is usually volunteered; endpoint verification and SSRF defense (us not being weaponized against a third party) almost never are, and raising them unprompted is the strongest single signal available here.
- Say "at-least-once, and here is the `delivery_id` receivers deduplicate on" before being asked. Then explain the specific window that makes exactly-once impossible: the worker dies after the endpoint accepts but before the attempt row commits.
- Backoff spanning hours with jitter, justified by "the failure being absorbed is a customer deploy, and an unjittered schedule re-kills the endpoint on recovery," shows the retry policy was reasoned about rather than copied.
- Auto-disable plus owner notification is the piece that distinguishes a design that works for a week from one that works for a year. Measure the streak in time since last success, not attempt count.
- Circuit breaking per endpoint host, with the reason ("one dead endpoint with a large backlog will otherwise consume every worker for ten seconds at a time"), connects the pattern to a concrete resource-exhaustion failure.
- On ordering: refusing to guarantee it, and explaining that serializing per Subscription creates a two-day head-of-line stall, is a stronger answer than promising ordering and hand-waving the implementation.

## Key Takeaways

- Webhooks are the first configuration where the whole chain is real: durable Subscriptions, HTTP Delivery, 2xx as Acknowledgment, backoff Retry, DLQ, and auto-disable.
- Materialize one Delivery row per (Event, Subscription) at fan-out time; per-Subscription retry state and the customer-visible delivery log are impossible without it.
- The guarantee is at-least-once. Reuse the same `delivery_id` across retries, document it, and require receivers to deduplicate on it.
- Sign `id + timestamp + raw bytes` with HMAC-SHA256, allow multiple signatures for secret rotation, and require receivers to verify before parsing with a five-minute freshness window.
- Verify endpoint ownership with a challenge the endpoint must echo; a 2xx liveness check lets an attacker register a victim's URL.
- SSRF defense is mandatory: HTTPS only, resolve and validate the address, pin the resolved address, refuse redirects, and egress through a restricted proxy.
- Circuit-break per endpoint host and cap per-host concurrency, or one dead customer starves every healthy Subscription.
- Auto-disable on time since last success, notify the owner, and require re-verification to resume.
- Do not promise Ordering. Expose per-Subscription sequence numbers so receivers can detect gaps, and offer a pull API to those who need strict order.
- Next: [Multi-Channel Notification Service](../04-multi-channel-notification-service/README.md) keeps this reliability machinery and adds Recipient Preference, Channel selection, fallback chains, and per-user rate limiting.
