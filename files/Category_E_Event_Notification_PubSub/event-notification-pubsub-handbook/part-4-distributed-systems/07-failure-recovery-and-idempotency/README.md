# Failure Recovery and Idempotency

> Redelivery is certain, so the only question is whether the second Delivery is harmless — and that is decided by the idempotency key, its scope, and its retention window.

**Depends on:** [At-Least-Once, Exactly-Once, At-Most-Once](../02-at-least-once-exactly-once-at-most-once/README.md), [CAP Theorem and Consistency](../06-cap-theorem-and-consistency/README.md), [Saga and Outbox](../05-saga-and-outbox-for-reliable-publishing/README.md), [Event](../../part-2-domain-model/02-event/README.md), [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md)
**Used by:** [Retries, Backoff, and DLQ](../08-retries-backoff-and-dead-letter-queues/README.md), [Clock Drift and Event Ordering](../10-clock-drift-and-event-ordering/README.md), [Multi-Channel Notification Service](../../part-6-case-studies/04-multi-channel-notification-service/README.md)

## Core Idea

Idempotency is the property that processing the same Event twice produces the same effect as processing it once. Deduplication is the mechanism that provides it. Getting this right requires three separate decisions that are frequently conflated: what the key *is*, what scope it is unique within, and how long the record is kept. A wrong answer to any one of them yields either duplicate Notifications or permanently swallowed Events.

## Concept

### Three kinds of idempotency, only one of which needs a dedup store

Not every handler needs a table. Classify the side effect first:

| Side effect shape | Example | Idempotency mechanism |
|---|---|---|
| Naturally idempotent | `UPDATE preferences SET sms_enabled = false WHERE id = ?` | None needed — reapplying is a no-op |
| Conditionally idempotent | `UPDATE ... WHERE version < :v` | Version guard in the write itself |
| Not idempotent | `INSERT INTO notifications`, `POST /webhook`, send SMS | Explicit dedup key required |

Substantial effort is wasted adding dedup tables in front of handlers that are already idempotent. The version-guarded `UPDATE` from [Chapter 4](../04-ordering-guarantees/README.md) is the highest-leverage form: it makes redelivery *and* reordering both safe with one clause and no extra storage.

### Choosing the idempotency key

The key must identify the *fact*, not the transmission.

```mermaid
flowchart TD
    A[Candidate key] --> B{Same for every redelivery<br/>of the same fact?}
    B -->|no| BAD1[Broker message id, receipt handle,<br/>arrival timestamp — all wrong]
    B -->|yes| C{Different for two genuinely<br/>distinct facts?}
    C -->|no| BAD2["Too coarse: e.g. recipientId only.<br/>Suppresses legitimate Notifications"]
    C -->|yes| GOOD[Valid idempotency key]
```

Concrete rankings:

- **Best: a publisher-assigned `eventId` (UUIDv7) generated once, at the moment the fact is recorded.** It survives republish, DLQ replay, and outbox retry because it is written into the outbox row inside the business transaction.
- **Acceptable: a deterministic hash of business identity** — `sha256(aggregateId + eventType + aggregateVersion)`. Useful when the Publisher cannot be modified. Fragile if any field in the hash is non-deterministic (never include a timestamp).
- **Wrong: broker-assigned message id.** SQS assigns a new `MessageId` on republish; Kafka offsets change on replay to a different partition. Both make the "same" fact look new.
- **Wrong: the arrival timestamp.** Different on every attempt by construction.

### Scoping the key

The uniqueness scope must be `(eventId, consumer)` — never `eventId` alone. Two independent Subscriptions must each process the Event once; a single global `eventId` key means whichever Subscriber arrives first suppresses the other.

For Notifications the scope is finer still. One Event fans out to multiple Channels for the same Recipient, and each Channel is a separate side effect that must happen exactly once:

```mermaid
flowchart LR
    E["Event: order_shipped<br/>eventId=E1"] --> R[Router]
    R --> K1["key = E1 : sms : user9"]
    R --> K2["key = E1 : email : user9"]
    R --> K3["key = E1 : push : user9"]
    K1 --> S1[SMS sent once]
    K2 --> S2[Email sent once]
    K3 --> S3[Push sent once]
```

The canonical composite is `(eventId, channel, recipientId)`. Dropping `channel` means sending the SMS suppresses the email. Dropping `recipientId` means notifying the first Recipient suppresses everyone else on a fan-out.

### The dedup window

The dedup record cannot be kept forever — the table would grow with total Event volume — so a retention window is required, and choosing it badly is the subtlest failure in this chapter.

**The window must exceed the maximum possible delay between two Deliveries of the same Event.** That maximum is not the broker's redelivery timeout. It is the longest of:

| Source of delay | Typical magnitude |
|---|---|
| Broker visibility timeout × max receives | seconds to minutes |
| Retry schedule with exponential backoff | minutes to hours |
| Broker retention (replay from an old offset) | hours to days |
| **DLQ replay after a fix is deployed** | **days** |
| Outbox republish for an operator-driven backfill | days |

The DLQ replay path dominates, and it is the one people forget. A 24-hour dedup window with a DLQ that operators replay a week later means the replay reprocesses everything and re-sends every Notification. Set the window from the DLQ retention policy: if the DLQ holds 14 days, dedup records live at least 14 days.

The reverse error also exists. A too-long window combined with a *reused* key suppresses legitimate Events — for instance keying on `(recipientId, eventType, date)` for a "daily digest" suppresses a legitimate resend after a correction. Keys must be unique per fact; windows must be long. Both, not one.

### Recovering from the ambiguous middle state

The hard case is a crash between claiming the key and completing the side effect. The dedup row exists but the work did not happen. A naive "key exists → skip" check loses the Event permanently.

```mermaid
stateDiagram-v2
    [*] --> CLAIMED : INSERT key (unique)
    CLAIMED --> COMPLETED : side effect confirmed
    CLAIMED --> CLAIMED : redelivery while owner alive -> skip
    CLAIMED --> RECLAIMABLE : owner lease expired
    RECLAIMABLE --> CLAIMED : new worker takes over
    COMPLETED --> [*] : purged after retention window
```

This is why the dedup record needs a **status and a lease**, not just existence. The rule on redelivery:

- Status `COMPLETED` → discard and ack. Genuine duplicate.
- Status `CLAIMED`, lease still valid → another worker owns it; do not ack, let it be redelivered later.
- Status `CLAIMED`, lease expired → the previous owner died; take ownership and reprocess.

The reprocess path may duplicate an external side effect if the dead worker had already called the provider. That residual window is closed only by a provider-honored idempotency key — recording `provider_ref` on completion is what makes it auditable, and passing the key on the call is what makes it safe.

### Recovery beyond dedup: the three recovery modes

Idempotency makes recovery *possible*; recovery still needs a mechanism to re-drive Events. Three exist, and a mature system has all three:

1. **Automatic redelivery** — broker-driven, covers transient failures, seconds to minutes. Covered in [Chapter 8](../08-retries-backoff-and-dead-letter-queues/README.md).
2. **DLQ replay** — operator-driven after a code fix, hours to days.
3. **Source replay** — republish from the outbox or reset a consumer-group offset, for cases where the Event never reached the DLQ (a bug that acked without processing, or a Subscription created after the Event was published).

Mode 3 is the safety net for the worst class of bug: a handler that silently acked. Neither the broker nor the DLQ has any record of the failure, so only the Publisher's outbox can reconstruct the stream. This is the second reason (after audit) to keep published outbox rows for a retention window.

## Model / Design

```mermaid
classDiagram
    class IdempotencyKey {
        +UUID eventId
        +String consumerGroup
        +String channel
        +String recipientId
        +String canonical()
    }
    class ProcessedEvent {
        +String key
        +ProcessingStatus status
        +String ownerId
        +Instant leaseExpiresAt
        +String providerRef
        +Instant firstSeenAt
        +Instant completedAt
    }
    class IdempotentConsumer {
        +claim(key) ClaimOutcome
        +complete(key, providerRef)
        +release(key)
    }
    IdempotentConsumer --> ProcessedEvent : reads/writes
    IdempotencyKey --> ProcessedEvent : identifies
```

`ClaimOutcome` is a closed set of exactly four cases, and enumerating them is the design:

| Outcome | Meaning | Consumer action |
|---|---|---|
| `CLAIMED` | First time, or lease reclaimed | Process |
| `ALREADY_COMPLETED` | True duplicate | Ack without processing |
| `IN_PROGRESS_ELSEWHERE` | Another worker holds a valid lease | Do not ack; allow redelivery |
| `STORE_UNAVAILABLE` | Dedup store down | Do not ack; fail closed (per [Chapter 6](../06-cap-theorem-and-consistency/README.md)) |

`STORE_UNAVAILABLE` must not be collapsed into `CLAIMED`. Processing without a dedup check during a store outage is precisely when duplicates are most likely, because the same outage is causing retries across the fleet.

## Code

The claim/complete protocol. A single atomic statement handles both first-claim and lease-reclaim, avoiding a read-then-write race:

```java
package com.handbook.events.idempotency;

public interface IdempotencyStore {
    ClaimOutcome claim(String key, String ownerId, Duration lease);
    void complete(String key, String providerRef);
    void release(String key);
}

public enum ClaimOutcome { CLAIMED, ALREADY_COMPLETED, IN_PROGRESS_ELSEWHERE, STORE_UNAVAILABLE }
```

```java
@Repository
public class JdbcIdempotencyStore implements IdempotencyStore {

    private static final String CLAIM_SQL = """
        INSERT INTO processed_events (key, status, owner_id, lease_expires_at, first_seen_at)
        VALUES (:key, 'CLAIMED', :owner, now() + :lease, now())
        ON CONFLICT (key) DO UPDATE
           SET owner_id = :owner,
               lease_expires_at = now() + :lease
         WHERE processed_events.status = 'CLAIMED'
           AND processed_events.lease_expires_at < now()
        RETURNING status
        """;

    private final NamedParameterJdbcTemplate jdbc;

    @Override
    public ClaimOutcome claim(String key, String ownerId, Duration lease) {
        try {
            var params = new MapSqlParameterSource()
                    .addValue("key", key).addValue("owner", ownerId)
                    .addValue("lease", lease);
            List<String> rows = jdbc.queryForList(CLAIM_SQL, params, String.class);
            if (!rows.isEmpty()) return ClaimOutcome.CLAIMED;      // inserted or reclaimed
            return statusOf(key) == ProcessingStatus.COMPLETED
                    ? ClaimOutcome.ALREADY_COMPLETED
                    : ClaimOutcome.IN_PROGRESS_ELSEWHERE;          // valid lease held
        } catch (DataAccessResourceFailureException e) {
            return ClaimOutcome.STORE_UNAVAILABLE;
        }
    }
}
```

The `WHERE` clause on the `DO UPDATE` is the whole trick: the upsert only steals the row if the existing claim is `CLAIMED` *and* expired. A live claim or a `COMPLETED` row updates zero rows, returns nothing, and falls through to the disambiguating read.

The consumer wrapping it — this is the idempotent consumer pattern in full:

```java
@Component
public class IdempotentConsumer {

    private final IdempotencyStore store;
    private final String workerId = InetAddress.getLocalHost().getHostName() + ":" + ProcessHandle.current().pid();

    public HandlerOutcome consume(EventEnvelope envelope, Channel channel, EventHandler delegate) {
        String key = IdempotencyKey.of(envelope.eventId(), channel, envelope.recipientId()).canonical();

        return switch (store.claim(key, workerId, Duration.ofMinutes(5))) {
            case ALREADY_COMPLETED -> HandlerOutcome.DONE;              // ack, do nothing
            case IN_PROGRESS_ELSEWHERE, STORE_UNAVAILABLE -> HandlerOutcome.RETRY;
            case CLAIMED -> process(key, envelope, channel, delegate);
        };
    }

    private HandlerOutcome process(String key, EventEnvelope envelope,
                                   Channel channel, EventHandler delegate) {
        try {
            var result = delegate.handle(envelope, channel, IdempotencyToken.of(key));
            store.complete(key, result.providerRef());
            return HandlerOutcome.DONE;
        } catch (PermanentDeliveryException e) {
            store.complete(key, "permanent-failure");   // never retry a permanent failure
            return HandlerOutcome.DEAD_LETTER;
        } catch (TransientDeliveryException e) {
            store.release(key);                          // free the claim for the next attempt
            return HandlerOutcome.RETRY;
        }
    }
}
```

Three details are load-bearing. `IdempotencyToken.of(key)` is passed *into* the handler so the same key can be forwarded to the external provider — closing the H4b window from [Chapter 1](../01-delivery-guarantees-deep-dive/README.md). A permanent failure is marked `COMPLETED`, not released, so DLQ replay does not re-attempt a Notification that can never succeed. And `release` on a transient failure returns the claim immediately rather than waiting out the lease, which keeps retry latency equal to the backoff schedule rather than the lease duration.

The lease duration must exceed p99 handler latency including provider timeouts. A 5-second lease with a 10-second provider timeout guarantees two workers process every slow Notification — the same arithmetic error as an under-sized SQS visibility timeout.

## Database

```sql
CREATE TABLE processed_events (
    key              TEXT        PRIMARY KEY,     -- eventId:consumerGroup:channel:recipientId
    status           VARCHAR(16) NOT NULL,        -- CLAIMED | COMPLETED
    owner_id         VARCHAR(128),
    lease_expires_at TIMESTAMPTZ,
    provider_ref     VARCHAR(128),
    attempt_count    INT         NOT NULL DEFAULT 1,
    first_seen_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ
) PARTITION BY RANGE (first_seen_at);

CREATE TABLE processed_events_2026_08 PARTITION OF processed_events
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

-- finds abandoned claims: a monitoring query and a recovery query at once
CREATE INDEX idx_processed_stuck ON processed_events(lease_expires_at)
    WHERE status = 'CLAIMED';
```

Range partitioning by `first_seen_at` makes retention a `DROP TABLE` on an old partition rather than a mass `DELETE`. This matters more than it appears: at millions of Events per day, a bulk `DELETE` generates enormous WAL volume and bloat, and autovacuum falls behind exactly when the system is busiest. Partition-per-month with `DROP` is the operationally boring choice.

```sql
-- retention must cover the DLQ replay horizon, not the broker retention
DROP TABLE processed_events_2026_06;   -- run monthly, after DLQ retention has elapsed

-- operational query: claims abandoned by dead workers
SELECT key, owner_id, first_seen_at
  FROM processed_events
 WHERE status = 'CLAIMED' AND lease_expires_at < now() - INTERVAL '10 minutes';
```

A non-empty result from the last query is a direct measurement of crash-window incidents — a metric worth alerting on, because a sustained nonzero value means workers are dying mid-Delivery.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Dedup store | Postgres table | Redis `SET NX` with TTL | Postgres when the side effect is a DB write (shared transaction); Redis for external side effects where its ~µs latency matters and loss of a key means one duplicate |
| Key source | Broker message id | Publisher-assigned `eventId` | Publisher-assigned. Broker ids change on republish and replay. |
| Key scope | `eventId` | `(eventId, consumerGroup, channel, recipientId)` | Composite. Global `eventId` scope makes one Subscription suppress another. |
| Claim record | Existence only | Status + lease | Status + lease. Existence-only loses Events on crash-after-claim. |
| Window | Fixed 24h | Derived from DLQ retention | Derived. A 24h window plus a 14-day DLQ re-sends everything on replay. |
| Retention mechanism | `DELETE` by age | Range partitions + `DROP` | Partitions. Bulk deletes create WAL and bloat at exactly the wrong time. |
| Store unavailable | Process anyway | Fail closed, retry | Fail closed. An outage correlates with elevated retries, so duplicates spike precisely then. |

## Interview Angle

- The distinguishing answer names all three decisions — key, scope, window — rather than only "we store processed event IDs."
- Volunteering the crash-between-claim-and-complete window, and solving it with a lease, is a staff-level signal. Most candidates propose existence-only dedup and do not notice it loses Events.
- Expect "how long do you keep the keys?" Anchoring the answer to DLQ replay horizon rather than a round number is the correct move.
- Passing the idempotency key through to the external provider is the answer to "what if Twilio got it but your ack failed?" — there is no internal-only solution.
- Common wrong answer: checking `SELECT` then `INSERT`. Two workers both read "absent" and both process. The unique constraint or the conditional upsert must do the work.

## Key Takeaways

- Classify the side effect first: naturally idempotent and version-guarded handlers need no dedup store at all.
- The idempotency key must identify the fact (publisher-assigned `eventId`), never the transmission (broker message id, timestamp).
- Scope the key as `(eventId, consumerGroup, channel, recipientId)` so independent Subscriptions and Channels do not suppress each other.
- Dedup records need a status and a lease; existence-only records permanently lose Events when a worker crashes after claiming.
- Size the dedup window from the DLQ replay horizon, and implement retention with range partitions and `DROP`, not bulk `DELETE`.
- Forward the idempotency key to the external Channel provider — the last hazard window lives outside the system entirely.
- Maintain all three recovery modes: broker redelivery, DLQ replay, and source republish from the outbox.
