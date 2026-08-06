# Dead Letter

> Where Messages go when the retry budget runs out: a durable, queryable, replayable record — not a log line and not a discard.

**Depends on:** [Delivery Attempt](../07-delivery-attempt/README.md), [Subscription](../04-subscription/README.md), [Notification](../08-notification/README.md), [Part I — Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md)
**Used by:** [State Machines](../12-state-machines/README.md), [Part IV — Retries, Backoff, and Dead Letter Queues](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)

## Core Idea

A Dead Letter is the persisted record of a [Delivery](../07-delivery-attempt/README.md) that exhausted its retry budget or failed permanently, containing everything needed to understand why and to replay it later. Its existence converts an unbounded retry loop into a bounded one with a terminus, which is what keeps a single poison Message from consuming a Subscription's entire throughput indefinitely. A system without a DLQ does not avoid dead letters — it just loses them.

## Concept

### Why a bounded retry budget requires a terminus

Retries must be bounded, because an unretryable Message retried forever occupies a worker slot, a rate-limit token, and (in ordered delivery) blocks every Message behind it. But bounding retries means some Messages will never be delivered, and the system must do *something* with them. Three options exist, and only one is defensible.

| Disposition | Cost | Recoverable? | Verdict |
|---|---|---|---|
| Discard silently | None | No | Never acceptable — silent data loss |
| Log the error | Log volume | Theoretically, by a human parsing logs | Insufficient — logs are not queryable by Recipient, not replayable, and expire |
| Persist as a Dead Letter | One row | Yes, programmatically | Correct |

The middle option is the common one and is worth calling out as a trap: `log.error("delivery failed", e)` feels like handling the failure. It is not, because the operational requirement is not "record that it happened" but "re-deliver 40,000 Messages after the provider outage is fixed," and that requires structured, queryable, replayable records.

### What must be captured

A Dead Letter that cannot be replayed is only marginally better than a log line. Replay requires the *original* Message content, not a summary of it.

```mermaid
flowchart LR
    subgraph DL["Dead Letter row"]
        A["Original payload<br/>(full, unmodified)"]
        B["Original headers +<br/>topic, partition key"]
        C["Failure context:<br/>error class, code, message"]
        D["Attempt history reference<br/>+ attempt count"]
        E["Provenance: event id,<br/>subscription/notification id"]
        F["Lifecycle: status,<br/>replay count, resolved_by"]
    end
    DL --> R["Replay: reconstruct the<br/>exact original Message"]
    DL --> Q["Query: group by error class,<br/>Channel, Subscriber, time"]
```

The original payload must be stored verbatim, including headers and partition key, because replay reconstructs the Message exactly — a replay that changes the partition key breaks Ordering, and one that drops a tenant header breaks routing.

The failure context must be *structured*, not prose. The single most valuable DLQ query is "group by error class and Channel over the last hour," which turns 40,000 failures into three distinct root causes. That query is impossible over a free-text `error_message` column.

### Dead letters are not a queue

The name is historical and misleading. A conventional DLQ (SQS, RabbitMQ) is genuinely another queue, but that shape is a poor fit for the operational reality:

| | Queue-shaped DLQ | Table-shaped DLQ |
|---|---|---|
| Query "all failures for Recipient X" | Impossible without draining | Trivial |
| Group by error class | Impossible | Trivial |
| Replay a filtered subset | Impossible — FIFO drain only | Trivial |
| Replay idempotently | Redelivery duplicates | Guarded by `status` and `replay_count` |
| Inspect without consuming | No (or awkward peek) | Yes |
| Retention control | Broker-level | Per-row, per-reason |

A relational table is the better implementation for anything a human will operate on, and dead letters are always operated on by humans. Broker-native DLQs remain useful as a *transport* into that table — SQS's redrive delivers a failed Message to a DLQ queue, and a consumer of that queue writes the row.

### Replay semantics

Replay is the reason the entity exists, and it has four hard requirements.

**Replay must be idempotent at the DLQ level.** An operator who clicks "replay" twice must not enqueue two Messages. This is enforced by a status transition: only a `PENDING` dead letter can be replayed, and claiming it moves it to `REPLAYING`. The transition is the lock.

**Replayed Messages must be marked as replays.** The `manual_replay` flag on [Delivery Attempt](../07-delivery-attempt/README.md) exists for this. Without it, replaying 40,000 dead letters makes delivery-success dashboards unreadable and can trigger false alerts.

**Replay must be rate-limited.** Replaying 40,000 Notifications at full speed immediately re-saturates the provider that was already struggling, and often re-creates the outage that caused the dead letters. Replay runs through the same rate limiter as organic delivery, at a configurable and lower rate.

**Replay must be safe against the passage of time.** Some Messages must not be replayed at all after a delay — an expired OTP, a flash-sale reminder, a stale price alert. The `expiresAt` from [Notification](../08-notification/README.md) is checked at replay time, and expired dead letters are resolved as `DISCARDED_EXPIRED` rather than sent.

```mermaid
stateDiagram-v2
    [*] --> PENDING : retry budget exhausted<br/>or permanent failure
    PENDING --> REPLAYING : operator or job claims<br/>(idempotency lock)
    REPLAYING --> RESOLVED : replay delivered successfully
    REPLAYING --> PENDING : replay failed again<br/>(replay_count incremented)
    PENDING --> DISCARDED : operator judges unrecoverable
    PENDING --> DISCARDED_EXPIRED : past expires_at
    PENDING --> ARCHIVED : retention window elapsed
    RESOLVED --> [*]
    DISCARDED --> [*]
    DISCARDED_EXPIRED --> [*]
    ARCHIVED --> [*]
```

A replay that fails returns to `PENDING` with an incremented `replay_count` rather than looping inside `REPLAYING`. A dead letter that has failed replay several times is a different operational category from a fresh one — usually a genuine poison Message — and a bounded `replay_count` prevents a scheduled auto-replay job from becoming the unbounded retry loop the DLQ was introduced to eliminate.

### Poison Messages versus infrastructure failures

The DLQ accumulates two populations with opposite handling, and separating them is the first step in any DLQ triage.

**Infrastructure failures** — provider outage, expired credentials, network partition — produce a large burst of dead letters in a narrow time window, spread across many Recipients, all with the same error class. These are replayed in bulk once the cause is fixed, and the fix is external to the Message.

**Poison Messages** — malformed payload, unrenderable [Template](../09-template/README.md), schema mismatch, invalid address — produce a slow trickle, each specific to its own Message. These will fail identically on replay. They need a code or data fix first, and replaying them before that fix is pure waste.

The diagnostic that separates them is `count(*) grouped by (error_class, minute)`. A spike is infrastructure; a flat trickle is poison. This is why structured error classification, established in [Delivery Attempt](../07-delivery-attempt/README.md), pays off here specifically.

### Alerting on the DLQ

The DLQ is one of the most valuable alert sources in the system, because entries are unambiguous evidence of undelivered work. Two alerts, with different meanings:

- **Rate alert** — dead letters per minute exceeding a baseline. Detects infrastructure failure within minutes. This is the page-worthy one.
- **Depth alert** — total `PENDING` dead letters exceeding a threshold. Detects an unattended backlog, which is a process failure rather than a system failure. This is a ticket, not a page.

A DLQ that nobody alerts on is a write-only table, and its growth becomes the first thing discovered during an unrelated incident.

### Common mistakes

| Mistake | Consequence |
|---|---|
| Logging instead of persisting | Failures are not queryable, groupable, or replayable |
| Not storing the original payload | Replay is impossible; the row is a tombstone |
| Free-text error only, no class | Cannot distinguish outage from poison; triage becomes manual reading |
| Unbounded replay | Recreates the infinite retry loop the DLQ was meant to bound |
| Replay at full speed | Re-saturates the provider and often recreates the outage |
| No `REPLAYING` state | Double-clicking replay sends twice |
| No expiry check on replay | Expired OTPs and stale alerts delivered hours late |
| Replays indistinguishable from organic traffic | Success-rate dashboards become useless during a bulk replay |
| One DLQ for all Topics and Channels | Triage requires filtering unrelated failures; noisy Subscribers hide quiet ones |
| No retention policy | Table grows unbounded and carries PII indefinitely |

The shared-DLQ point deserves elaboration. Per-[Subscription](../04-subscription/README.md) DLQ scoping — inherited from the Topic by default, overridable — means one broken Subscriber's failures do not bury another's. A single global DLQ table with a `subscription_id` column achieves the same isolation logically as long as every query and every alert is scoped by it; the failure mode is a global alert that fires constantly because of one persistently broken webhook.

## Model / Design

```mermaid
classDiagram
    class DeadLetter {
        +UUID id
        +DeliveryTargetType sourceType
        +UUID sourceId
        +UUID eventId
        +String topicName
        +UUID subscriptionId
        +String recipientId
        +Channel channel
        +String partitionKey
        +JsonNode payload
        +JsonNode headers
        +DeliveryErrorClass errorClass
        +String errorCode
        +String errorMessage
        +UUID lastAttemptId
        +int attemptCount
        +DeadLetterStatus status
        +int replayCount
        +Instant expiresAt
        +Instant firstFailedAt
        +Instant deadLetteredAt
        +Instant resolvedAt
        +String resolvedBy
    }
    class DeadLetterStatus {
        <<enumeration>>
        PENDING
        REPLAYING
        RESOLVED
        DISCARDED
        DISCARDED_EXPIRED
        ARCHIVED
    }
    DeadLetter --> DeadLetterStatus
    DELIVERY_ATTEMPT ..> DeadLetter : escalates
```

### Fields

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Dead letter identity |
| `sourceType` / `sourceId` | enum / UUID | `SUBSCRIPTION` or `NOTIFICATION` plus its id — mirrors [Delivery Attempt](../07-delivery-attempt/README.md) |
| `eventId` | UUID | Provenance back to the originating Event |
| `topicName` | String | Denormalised for scoped triage queries |
| `subscriptionId` | UUID, nullable | Which Subscription failed; null for Notification-side dead letters |
| `recipientId` | String, nullable | Enables "what did this customer not receive?" |
| `channel` | enum, nullable | Denormalised for grouping |
| `partitionKey` | String, nullable | Must be preserved for ordered replay |
| `payload` / `headers` | JSONB | Verbatim original — the replay source of truth |
| `errorClass` / `errorCode` / `errorMessage` | enum / String / Text | Structured plus raw |
| `lastAttemptId` | UUID | Entry point into the full attempt history |
| `attemptCount` | int | How much budget was spent |
| `status` | enum | Lifecycle above |
| `replayCount` | int | Bounded; prevents auto-replay loops |
| `expiresAt` | Instant, nullable | Checked at replay time |
| `firstFailedAt` / `deadLetteredAt` | Instant | The window matters for outage correlation |
| `resolvedAt` / `resolvedBy` | Instant / String | Audit of who resolved it and how |

`firstFailedAt` distinct from `deadLetteredAt` is what allows a dead letter to be correlated with an outage window. With exponential backoff and a six-attempt budget, the gap between them can be hours — a dead letter recorded at 14:00 may have first failed at 09:15, and only `firstFailedAt` lines up with the incident timeline.

## Code

```java
package com.handbook.events.deadletter;

@Service
public class DeadLetterService {

    private final DeadLetterRepository repository;
    private final DeliveryScheduler scheduler;
    private final RateLimiter replayLimiter;

    @Transactional
    public DeadLetter record(DeliveryTarget target, UUID lastAttemptId, DeliveryErrorClass errorClass,
                             String errorCode, String errorMessage) {
        return repository.save(DeadLetter.from(target, lastAttemptId, errorClass, errorCode, errorMessage));
    }

    /**
     * Idempotent by construction: only PENDING can be claimed, and claiming
     * transitions to REPLAYING in the same transaction. A second concurrent
     * or repeated call finds no PENDING row and does nothing.
     */
    @Transactional
    public ReplayOutcome replay(UUID deadLetterId, String actor) {
        Optional<DeadLetter> claimed = repository.claimForReplay(deadLetterId);
        if (claimed.isEmpty()) {
            return ReplayOutcome.notReplayable(deadLetterId);
        }
        DeadLetter dl = claimed.get();

        if (dl.expiresAt() != null && dl.expiresAt().isBefore(Instant.now())) {
            repository.resolve(dl.id(), DeadLetterStatus.DISCARDED_EXPIRED, actor);
            return ReplayOutcome.expired(dl.id());
        }
        if (dl.replayCount() >= MAX_REPLAYS) {
            repository.resolve(dl.id(), DeadLetterStatus.DISCARDED, actor);
            return ReplayOutcome.replayBudgetExhausted(dl.id());
        }
        // Reconstructs the original Message: payload, headers, and partition key verbatim.
        scheduler.scheduleReplay(dl.toMessage(), /* manualReplay= */ true);
        return ReplayOutcome.scheduled(dl.id());
    }
}
```

```sql
-- The claim: the WHERE clause on status is the idempotency lock.
UPDATE dead_letters
   SET status = 'REPLAYING', replay_count = replay_count + 1, updated_at = now()
 WHERE id = :id AND status = 'PENDING'
RETURNING *;
```

Making the state transition the lock — rather than an application-level check followed by an update — is what makes replay safe under concurrent operator clicks and retried API calls. Zero rows returned means someone else claimed it.

```java
/** Bulk replay: filtered, rate-limited, and resumable. */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public BulkReplayReport replayBatch(DeadLetterFilter filter, int maxPerSecond, String actor) {
    var report = new BulkReplayReport();
    for (UUID id : repository.findPendingIds(filter, BATCH_SIZE)) {
        replayLimiter.acquire(maxPerSecond);   // never replay faster than the provider tolerates
        report.record(replay(id, actor));
    }
    return report;
}
```

`NOT_SUPPORTED` propagation is deliberate: a bulk replay of tens of thousands of rows must not run in one transaction. Each `replay` call gets its own, so the operation is resumable after a failure and does not hold locks for minutes.

## Database

```sql
CREATE TYPE dead_letter_status AS ENUM (
    'PENDING','REPLAYING','RESOLVED','DISCARDED','DISCARDED_EXPIRED','ARCHIVED');

CREATE TABLE dead_letters (
    id               UUID PRIMARY KEY,
    source_type      VARCHAR(16) NOT NULL CHECK (source_type IN ('SUBSCRIPTION','NOTIFICATION')),
    source_id        UUID NOT NULL,
    event_id         UUID,
    topic_name       VARCHAR(255),
    subscription_id  UUID,
    recipient_id     VARCHAR(128),
    channel          VARCHAR(32) REFERENCES channels(channel),
    partition_key    VARCHAR(255),
    payload          JSONB NOT NULL,
    headers          JSONB NOT NULL DEFAULT '{}'::jsonb,
    error_class      delivery_error_class NOT NULL,
    error_code       VARCHAR(64),
    error_message    TEXT,
    last_attempt_id  UUID,
    attempt_count    INT NOT NULL,
    status           dead_letter_status NOT NULL DEFAULT 'PENDING',
    replay_count     INT NOT NULL DEFAULT 0 CHECK (replay_count <= 5),
    expires_at       TIMESTAMPTZ,
    first_failed_at  TIMESTAMPTZ NOT NULL,
    dead_lettered_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at      TIMESTAMPTZ,
    resolved_by      VARCHAR(128),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- One dead letter per failed delivery target; makes recording idempotent.
    UNIQUE (source_type, source_id),
    CONSTRAINT resolved_needs_actor
        CHECK (status NOT IN ('RESOLVED','DISCARDED','DISCARDED_EXPIRED')
               OR resolved_by IS NOT NULL)
);

-- Triage queries, scoped so one broken Subscriber does not bury the rest.
CREATE INDEX idx_dl_triage ON dead_letters (error_class, channel, dead_lettered_at DESC)
    WHERE status = 'PENDING';

CREATE INDEX idx_dl_subscription ON dead_letters (subscription_id, dead_lettered_at DESC)
    WHERE status = 'PENDING';

-- Support query: "what did this customer not receive?"
CREATE INDEX idx_dl_recipient ON dead_letters (recipient_id, dead_lettered_at DESC);

-- Stuck-replay sweeper: claimed but never completed.
CREATE INDEX idx_dl_replaying ON dead_letters (updated_at) WHERE status = 'REPLAYING';

-- Provenance lookup from an Event.
CREATE INDEX idx_dl_event ON dead_letters (event_id) WHERE event_id IS NOT NULL;
```

The `UNIQUE (source_type, source_id)` constraint makes `record()` idempotent: a Notification can only produce one dead letter, so a duplicated escalation call conflicts rather than creating a second row. Without it, a retried escalation produces two dead letters and a bulk replay sends the Message twice.

`CHECK (replay_count <= 5)` is a database-level guard against an auto-replay job becoming an unbounded loop — the exact failure the DLQ exists to prevent, reintroduced one layer up.

The two triage queries worth having as saved views:

```sql
-- Outage or poison? A spike in one class within one minute means infrastructure.
SELECT date_trunc('minute', dead_lettered_at) AS minute,
       error_class, channel, count(*)
  FROM dead_letters
 WHERE status = 'PENDING' AND dead_lettered_at > now() - interval '2 hours'
 GROUP BY 1, 2, 3
 ORDER BY 1 DESC, 4 DESC;

-- Backlog by owner, for the depth alert.
SELECT subscription_id, error_class, count(*) AS pending,
       min(first_failed_at) AS oldest
  FROM dead_letters
 WHERE status = 'PENDING'
 GROUP BY 1, 2
HAVING count(*) > 100;
```

Retention is a two-stage policy. Dead letters are replayable only while replay is still meaningful — bounded by the Topic's retention and by business relevance, typically 30 days. After that, `payload` and `headers` are nulled (they contain personal data) and the row moves to `ARCHIVED`, retaining the failure metadata for trend analysis indefinitely. Deleting the row outright destroys the evidence that work was lost.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Implementation | Broker-native DLQ queue | Relational table | Table — dead letters are always operated on by humans, who need queries |
| Payload storage | Reference to the original Event | Verbatim copy | Verbatim; Events are retention-limited and replay needs exact bytes |
| Error representation | Free text | Classified enum + raw text | Both — the enum enables the outage-versus-poison diagnostic |
| Replay concurrency safety | Application check | `WHERE status = 'PENDING'` transition | The status transition; application checks race |
| Replay speed | Full speed | Rate-limited through the normal limiter | Rate-limited; full-speed replay recreates the outage |
| Replay bounding | Unlimited | `replay_count` capped in the schema | Capped; otherwise the DLQ becomes the infinite retry loop |
| Replay marking | Indistinguishable | `manual_replay` on the attempt | Marked; bulk replays otherwise destroy delivery metrics |
| Scoping | One global DLQ | Per Subscription/Topic scoping | Scoped (logically via indexed columns); noisy failures must not bury quiet ones |
| Expired Messages | Replay anyway | `DISCARDED_EXPIRED` | Discard; a late OTP is worse than none |
| Retention | Delete after N days | Null payload, keep metadata | Keep metadata — deleting destroys evidence of lost work |

## Interview Angle

- Most candidates mention a DLQ; few say what is *in* it. Listing the payload, headers, partition key, structured error class, and attempt reference — and explaining that replay needs exact bytes — is the differentiator.
- "How do you replay safely?" is the real question behind any DLQ discussion. Four points cover it: idempotent claim via status transition, rate limiting, expiry checks, and marking replays distinctly.
- The outage-versus-poison distinction, and the `group by (error_class, minute)` query that separates them, demonstrates having actually operated one of these systems.
- Bounding replay is a subtle but strong point: without a cap, an auto-replay job recreates the unbounded retry loop the DLQ was introduced to eliminate.
- If asked whether the DLQ should be a queue, argue for a table and justify it with the operational queries a FIFO queue cannot answer.
- Mentioning both alert types — rate (page) and depth (ticket) — shows the DLQ is understood as a monitoring signal, not just a storage location.

## Key Takeaways

- A Dead Letter is a durable, queryable, replayable record created when the retry budget is exhausted or a failure is permanent; logging is not a substitute.
- Store the original payload, headers, and partition key verbatim — replay must reconstruct the exact Message, and the source Event may already be purged.
- Implement it as a table, not a queue: every real operation on dead letters is a filtered query or a filtered bulk replay.
- Replay must be idempotent (status-transition claim), rate-limited, expiry-aware, bounded by `replay_count`, and marked distinctly from organic delivery.
- Structured error classes turn a pile of failures into the outage-versus-poison diagnostic: a spike is infrastructure, a trickle is a poison Message.
- Alert on dead-letter rate (page) and depth (ticket); an unmonitored DLQ is a write-only table.
- Next: [State Machines](../12-state-machines/README.md) consolidates every lifecycle in Part II into one reference.
