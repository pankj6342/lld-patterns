# Delivery Attempt

> The immutable record of one try: without it, a system cannot answer "why didn't it arrive?" — the single question every event system is eventually asked.

**Depends on:** [Subscription](../04-subscription/README.md), [Subscriber and Consumer](../06-subscriber-and-consumer/README.md), [Topic and Channel](../03-topic-and-channel/README.md), [Part I — Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md)
**Used by:** [Notification](../08-notification/README.md), [Dead Letter](../11-dead-letter/README.md), [State Machines](../12-state-machines/README.md), [Part IV — Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)

## Core Idea

A Delivery Attempt is one concrete try to hand a Message or [Notification](../08-notification/README.md) to a target, plus its outcome. Attempts are append-only children of the thing being delivered, so *N* retries produce *N* rows rather than one row with an incremented counter. That choice — history instead of a counter — is what makes the system debuggable, and it is the difference between "delivery failed 4 times" and "attempts 1–3 timed out against the provider, attempt 4 returned HTTP 422 invalid_phone_number."

## Concept

### Why a counter is not enough

A `retry_count` column on the parent answers one question: how many tries. Every other question requires the history.

| Question asked during an incident | Counter | Attempt history |
|---|---|---|
| How many tries? | Yes | Yes |
| Did the error change between tries? | No | Yes |
| When was the last try, and when is the next? | Partially | Yes |
| Was the provider slow or rejecting? | No | Yes (latency + error code per attempt) |
| Which provider handled which try? | No | Yes |
| Was this a first attempt or a manual replay? | No | Yes |

The error changing between attempts is the highest-value signal in that list. Three timeouts followed by a 422 means the provider recovered and then rejected the content — a permanent problem masquerading as a transient one. A counter shows `4` and hides the story completely.

### One entity, two parents

Delivery happens in two places in this domain: pushing a Message to a [Subscription's](../04-subscription/README.md) Subscriber, and sending a [Notification](../08-notification/README.md) to a Recipient on a [Channel](../03-topic-and-channel/README.md). Both are "one try with an outcome, retried under a policy, dead-lettered on exhaustion." Modelling them as two tables duplicates the retry engine, the backoff calculation, the DLQ escalation, and the observability — and therefore duplicates every bug in them.

```mermaid
erDiagram
    SUBSCRIPTION ||--o{ DELIVERY_ATTEMPT : "target_type = SUBSCRIPTION"
    NOTIFICATION ||--o{ DELIVERY_ATTEMPT : "target_type = NOTIFICATION"
    DELIVERY_ATTEMPT ||--o| DEAD_LETTER : "final failure escalates"
```

The polymorphic parent is expressed as `(target_type, target_id)`. This costs a database-enforceable foreign key, which is an acceptable price given that [Chapter 1](../01-entities-aggregates-relationships/README.md) already omits cross-aggregate FKs for retention reasons. What it buys is one retry engine, one backoff implementation, one DLQ path, and one dashboard.

### The attempt lifecycle

```mermaid
stateDiagram-v2
    [*] --> SCHEDULED : attempt created, due at T
    SCHEDULED --> IN_FLIGHT : worker claims it
    IN_FLIGHT --> SUCCEEDED : ack / 2xx
    IN_FLIGHT --> FAILED_TRANSIENT : timeout, 5xx, 429
    IN_FLIGHT --> FAILED_PERMANENT : 4xx, hard bounce, invalid address
    IN_FLIGHT --> ABANDONED : worker died, lease expired
    FAILED_TRANSIENT --> [*] : parent schedules attempt n+1
    FAILED_PERMANENT --> [*] : parent -> FAILED, escalate to DLQ
    ABANDONED --> [*] : parent reschedules
    SUCCEEDED --> [*]
```

`IN_FLIGHT` is not decoration. Without it, a worker that dies mid-send leaves an attempt row that looks scheduled, and a second worker sends the same Notification again. With it, plus a lease timestamp, the recovery sweeper can distinguish "not started" from "started by a worker that is now gone" and reason about whether a duplicate send is possible. Note that an `ABANDONED` attempt may have *actually succeeded* at the provider — the process died after the SMS was sent but before the row was updated. This is the irreducible at-least-once reality, and it is why the Recipient-facing side needs Deduplication too.

`FAILED_TRANSIENT` versus `FAILED_PERMANENT` is the other load-bearing distinction. It maps to the `RETRY`/`REJECT` split from [Subscriber and Consumer](../06-subscriber-and-consumer/README.md) and determines whether the retry budget is spent or skipped.

### Error classification

Classification must happen at attempt-record time, because by the time an operator looks, the provider's raw response is all that remains. A stored raw error string alone is not enough — retry logic cannot branch on prose.

| Class | Examples | Retryable | Backoff |
|---|---|---|---|
| `TIMEOUT` | Connection or read timeout | Yes | Exponential |
| `TRANSIENT` | HTTP 500/502/503, provider outage | Yes | Exponential with jitter |
| `RATE_LIMITED` | HTTP 429, provider quota | Yes | Honour `Retry-After` if present |
| `INVALID_ADDRESS` | Malformed email, non-existent phone number | No | — |
| `HARD_BOUNCE` | Mailbox does not exist | No | — |
| `TOKEN_UNREGISTERED` | APNs/FCM token revoked, app uninstalled | No | — |
| `UNSUBSCRIBED` | Recipient opted out at the provider | No | — |
| `PAYLOAD_REJECTED` | Content too large, template render failure | No | — |
| `AUTH_FAILED` | Expired provider credentials | No, but alert loudly | — |

`AUTH_FAILED` is the interesting row: technically transient (a human can fix it) but pointless to retry on a per-Message basis, since every Message will fail identically until the credential is rotated. The correct behaviour is to fail the attempt, open a circuit breaker on the Channel, and page someone — retrying ten thousand Notifications against a dead credential just burns the retry budget of all of them simultaneously.

Two classes carry a side effect beyond retry. `HARD_BOUNCE` and `TOKEN_UNREGISTERED` should write back into [Preference](../10-preference/README.md), marking that address or token unusable. Without that feedback loop, the system re-attempts every future Notification to a dead address forever, degrading sender reputation on email and wasting quota on push.

### Scheduling: the `nextAttemptAt` pattern

Retry is implemented as a due-time on the parent plus a claim query, not as a sleeping thread. A worker polls for work whose `next_attempt_at <= now()`, claims a batch with a lease, and processes it. This design survives worker restarts (nothing is lost from memory), scales horizontally (many workers, one claim query), and makes the backlog observable as a simple count.

```mermaid
sequenceDiagram
    participant W as Delivery Worker
    participant DB as Postgres
    participant P as Channel Provider
    W->>DB: SELECT ... WHERE next_attempt_at <= now()<br/>FOR UPDATE SKIP LOCKED LIMIT 100
    DB-->>W: 100 due targets (leased)
    W->>DB: INSERT delivery_attempt (IN_FLIGHT, attempt_number = n)
    W->>P: send
    P-->>W: 503
    W->>DB: UPDATE attempt SET status=FAILED_TRANSIENT, error_class=TRANSIENT
    W->>DB: UPDATE parent SET next_attempt_at = now() + backoff(n), attempt_count = n
    Note over W,DB: On budget exhaustion: parent -> FAILED, row written to dead_letters
```

`FOR UPDATE SKIP LOCKED` is what makes this safe with many workers on one Postgres table: each worker claims a disjoint set without blocking. It is the standard, and correct, way to build a job queue in a relational database.

### Idempotency at the attempt level

Each attempt carries an `idempotencyKey` sent to the provider, derived deterministically as `hash(targetId, attemptNumber)` — or, for providers that deduplicate across retries, `hash(targetId)` alone. The distinction matters: a key that includes the attempt number lets the provider treat each retry as a distinct request (correct when the previous attempt definitively failed), while a key excluding it lets the provider suppress duplicates (correct when the previous attempt's outcome is unknown, as with `ABANDONED`).

The safe default for `ABANDONED` recovery is to reuse the *same* key as the abandoned attempt, so a provider that already accepted the message returns its original result rather than sending twice.

## Model / Design

```mermaid
classDiagram
    class DeliveryAttempt {
        <<append-only>>
        +UUID id
        +DeliveryTargetType targetType
        +UUID targetId
        +int attemptNumber
        +AttemptStatus status
        +Channel channel
        +String providerName
        +String providerMessageId
        +DeliveryErrorClass errorClass
        +String errorCode
        +String errorMessage
        +int latencyMs
        +String idempotencyKey
        +boolean manualReplay
        +Instant scheduledFor
        +Instant startedAt
        +Instant completedAt
    }
    class AttemptStatus {
        <<enumeration>>
        SCHEDULED
        IN_FLIGHT
        SUCCEEDED
        FAILED_TRANSIENT
        FAILED_PERMANENT
        ABANDONED
    }
    DeliveryAttempt --> AttemptStatus
```

### Fields

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Attempt identity |
| `targetType` | enum | `SUBSCRIPTION` or `NOTIFICATION` |
| `targetId` | UUID | The parent being delivered |
| `attemptNumber` | int | 1-based; unique per target |
| `status` | enum | Lifecycle above |
| `channel` | enum | Denormalised from the parent so attempt queries need no join |
| `providerName` | String | `sendgrid`, `twilio`, `fcm` — essential when a Channel has failover providers |
| `providerMessageId` | String, nullable | The provider's own id, for support escalation |
| `errorClass` | enum | Drives retryability; see table above |
| `errorCode` | String | Provider-native code, e.g. `21610` |
| `errorMessage` | String | Raw text, truncated |
| `latencyMs` | int | Per-attempt provider latency — the earliest signal of degradation |
| `idempotencyKey` | String | Sent to the provider |
| `manualReplay` | boolean | True when an operator triggered this attempt from the DLQ |
| `scheduledFor` | Instant | When it was due |
| `startedAt` / `completedAt` | Instant | Actual execution window |

`channel` is denormalised deliberately. The most common operational query is "all failed attempts on SMS in the last hour, grouped by error class," and forcing a join to `notifications` for every such query on the highest-volume table in the schema is not worth the normalisation purity.

`manualReplay` separates organic delivery health from operator intervention. Without it, a bulk replay of 50,000 dead-lettered Notifications makes the success-rate dashboard unreadable for a day.

## Code

```java
package com.handbook.events.delivery;

public record DeliveryAttempt(
        UUID id,
        DeliveryTargetType targetType,
        UUID targetId,
        int attemptNumber,
        AttemptStatus status,
        Channel channel,
        String providerName,
        String providerMessageId,
        DeliveryErrorClass errorClass,
        String errorCode,
        String errorMessage,
        int latencyMs,
        String idempotencyKey,
        boolean manualReplay,
        Instant scheduledFor,
        Instant startedAt,
        Instant completedAt
) {
    public boolean isRetryable() {
        return status == AttemptStatus.FAILED_TRANSIENT || status == AttemptStatus.ABANDONED;
    }
}
```

```java
public sealed interface SendResult {
    record Success(String providerMessageId, int latencyMs) implements SendResult { }
    record TransientFailure(DeliveryErrorClass errorClass, String code,
                            String message, Duration retryAfter) implements SendResult { }
    record PermanentFailure(DeliveryErrorClass errorClass, String code,
                            String message) implements SendResult { }
}

public interface ChannelSender {
    Channel channel();
    SendResult send(RenderedMessage message, String idempotencyKey);
}
```

A sealed `SendResult` forces every `ChannelSender` implementation to classify its own failures. A provider adapter is the only code that knows Twilio error `21610` means "recipient unsubscribed" and is therefore permanent; pushing that knowledge into a generic retry engine via string matching is how retry loops on hard bounces happen.

```java
@Service
public class DeliveryExecutor {

    private final ChannelSenderFactory senders;
    private final DeliveryAttemptRepository attempts;
    private final RetryPolicyResolver retryPolicies;

    @Transactional
    public void execute(DeliveryTarget target) {
        int attemptNumber = target.attemptCount() + 1;
        String key = target.idempotencyKeyFor(attemptNumber);
        UUID attemptId = attempts.insertInFlight(target, attemptNumber, key);

        SendResult result = senders.forChannel(target.channel())
                                   .send(target.render(), key);

        switch (result) {
            case SendResult.Success s -> {
                attempts.markSucceeded(attemptId, s.providerMessageId(), s.latencyMs());
                target.markDelivered();
            }
            case SendResult.TransientFailure f -> {
                attempts.markFailed(attemptId, AttemptStatus.FAILED_TRANSIENT, f);
                RetryPolicy policy = retryPolicies.forTarget(target);
                if (attemptNumber >= policy.maxAttempts()) {
                    target.markFailed();
                    deadLetters.record(target, attemptId, "retry budget exhausted");
                } else {
                    target.scheduleRetryAt(policy.nextAttemptAt(attemptNumber, f.retryAfter()));
                }
            }
            case SendResult.PermanentFailure f -> {
                attempts.markFailed(attemptId, AttemptStatus.FAILED_PERMANENT, f);
                target.markFailed();
                preferences.recordDeliveryFailure(target.recipientId(), target.channel(), f.errorClass());
                deadLetters.record(target, attemptId, f.errorClass().name());
            }
        }
    }
}
```

Pattern matching over the sealed result makes the three paths exhaustive and visibly different: transient failures consume budget and reschedule, permanent failures skip retry entirely and additionally feed back into Preference. Adding a fourth result type becomes a compile error rather than a silently unhandled case.

## Database

```sql
CREATE TYPE attempt_status AS ENUM (
    'SCHEDULED','IN_FLIGHT','SUCCEEDED','FAILED_TRANSIENT','FAILED_PERMANENT','ABANDONED');

CREATE TYPE delivery_error_class AS ENUM (
    'TIMEOUT','TRANSIENT','RATE_LIMITED','INVALID_ADDRESS','HARD_BOUNCE',
    'TOKEN_UNREGISTERED','UNSUBSCRIBED','PAYLOAD_REJECTED','AUTH_FAILED');

CREATE TABLE delivery_attempts (
    id                  UUID PRIMARY KEY,
    target_type         VARCHAR(16) NOT NULL CHECK (target_type IN ('SUBSCRIPTION','NOTIFICATION')),
    target_id           UUID NOT NULL,
    attempt_number      INT  NOT NULL CHECK (attempt_number >= 1),
    status              attempt_status NOT NULL,
    channel             VARCHAR(32) NOT NULL REFERENCES channels(channel),
    provider_name       VARCHAR(64),
    provider_message_id VARCHAR(255),
    error_class         delivery_error_class,
    error_code          VARCHAR(64),
    error_message        TEXT,
    latency_ms          INT,
    idempotency_key     VARCHAR(128) NOT NULL,
    manual_replay       BOOLEAN NOT NULL DEFAULT FALSE,
    scheduled_for       TIMESTAMPTZ NOT NULL,
    started_at          TIMESTAMPTZ,
    completed_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (target_type, target_id, attempt_number)
) PARTITION BY RANGE (created_at);

CREATE TABLE delivery_attempts_2026_08 PARTITION OF delivery_attempts
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

-- "Show me the delivery history of this Notification" — the support query.
CREATE INDEX idx_attempts_target ON delivery_attempts (target_id, attempt_number);

-- "What is failing right now, and how?" — the operational query.
CREATE INDEX idx_attempts_failures ON delivery_attempts (channel, error_class, created_at DESC)
    WHERE status IN ('FAILED_TRANSIENT','FAILED_PERMANENT');

-- Recovery sweeper: attempts stuck IN_FLIGHT past their lease.
CREATE INDEX idx_attempts_stuck ON delivery_attempts (started_at)
    WHERE status = 'IN_FLIGHT';
```

The `UNIQUE (target_type, target_id, attempt_number)` constraint is the guard against a duplicate-worker race: two workers claiming the same target and both trying to record attempt #3 means the second insert fails, and it fails *before* the provider call. This is cheap protection against double-sending.

Partitioning by `created_at` matters because this is the highest-volume table in the schema — a system sending ten million Notifications a day with a mean of 1.2 attempts each writes twelve million rows a day. Retention is enforced by dropping old partitions.

The claim query on the parent side:

```sql
-- Run by each delivery worker; SKIP LOCKED gives each worker a disjoint batch.
SELECT id, channel, recipient_id, attempt_count
FROM notifications
WHERE status = 'PENDING' AND next_attempt_at <= now()
ORDER BY next_attempt_at
FOR UPDATE SKIP LOCKED
LIMIT 100;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Attempt history | `retry_count` column | Row per attempt | Row per attempt — the error *changing* between tries is the key diagnostic |
| Parent modelling | Two tables per target type | One table, polymorphic parent | One table — the retry engine must not be duplicated |
| `channel` on attempts | Join to parent | Denormalised | Denormalised; the operational query runs constantly on the largest table |
| Error representation | Raw provider string | Classified enum + raw string | Both — retry logic branches on the enum, humans read the string |
| Retention | Keep forever | Time-partitioned, drop old | Partition and drop; this is the highest-volume table in the system |
| `IN_FLIGHT` state | Skip it | Record it with a lease | Record it — otherwise crashed workers cause silent double sends |
| Idempotency key | Per attempt | Per target | Per attempt normally; reuse the abandoned attempt's key during recovery |
| Manual replay | Indistinguishable | `manual_replay` flag | Flag it — bulk replays otherwise corrupt delivery-health metrics |

## Interview Angle

- Proposing a `retry_count` integer instead of attempt rows is the expected answer; proposing attempt history and justifying it with a debugging scenario is the differentiating one.
- The `IN_FLIGHT`-plus-lease question ("what if the worker crashes mid-send?") is where at-least-once semantics become concrete. The honest answer is that a duplicate send is possible and Deduplication must absorb it.
- Distinguishing transient from permanent failure per Channel, with examples (503 versus hard bounce), demonstrates real operational experience.
- The write-back from `HARD_BOUNCE`/`TOKEN_UNREGISTERED` into Preference is rarely volunteered and is a strong signal — it shows the candidate is thinking about the system over months, not one request.
- `FOR UPDATE SKIP LOCKED` is the right answer to "how do multiple workers pull from the same queue table without stepping on each other."

## Key Takeaways

- One row per attempt, append-only. The change in error between attempts is the diagnostic a counter destroys.
- One Delivery Attempt entity serves both Subscription pushes and Notification sends via a polymorphic parent, so the retry engine exists once.
- `IN_FLIGHT` plus a lease is what distinguishes "never started" from "started by a dead worker"; without it, crashes cause silent duplicates.
- Classify errors into a fixed enum at record time; retryability branches on the class, and permanent address failures feed back into [Preference](../10-preference/README.md).
- Retry is a due-time plus a `FOR UPDATE SKIP LOCKED` claim query, never a sleeping thread.
- This is the highest-volume table in the schema — partition it by time and drop old partitions.
- Next: [Notification](../08-notification/README.md) is the Recipient-facing artifact these attempts deliver.
