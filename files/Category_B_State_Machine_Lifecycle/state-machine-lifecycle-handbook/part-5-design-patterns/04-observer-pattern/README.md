# Observer Pattern

> How do interested parties learn that a Transition completed, without the state machine knowing who they are?

**Depends on:** [Template Method Pattern](../03-template-method-pattern/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Event-Driven State Transitions](../../part-3-architecture/04-event-driven-state-transitions/README.md)
**Used by:** [Memento Pattern](../05-memento-pattern/README.md), [Command Pattern](../06-command-pattern/README.md)

## Core Idea

The state machine's job ends when the Status is committed and the [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md) entry is written. Everything that must *happen because of* that Transition — billing, receipts, driver payouts, analytics, fraud review — belongs to parties the state machine should not know exist. Observer is the seam: the Transition publishes a fact about itself, and subscribers react. This is also the exact boundary at which this book's [Action](../../part-2-domain-model/07-action/README.md) concept hands off to the notification and pub/sub discipline of a different problem domain.

## Concept

### Why the state machine must not call billing

Consider the honest version of the entry Action for `Completed` in the trip lifecycle, written without Observer:

```java
protected void onEntry(Trip trip, CompleteTripTrigger t) {
    trip.recordFare(pricing.calculate(trip));
    billingService.chargeRider(trip);          // network call
    payoutService.creditDriver(trip);          // network call
    receiptService.emailReceipt(trip);          // network call
    analytics.recordCompletion(trip);           // network call
    loyaltyService.awardPoints(trip);           // network call
}
```

Four problems, each fatal at a different scale.

**Transaction scope.** These calls sit inside the Transition's transaction. Five network calls hold a database row lock for the duration of the slowest one, and the trip's `version` row is contended.

**Availability coupling.** If the loyalty service is down, a trip cannot complete. The state machine's correctness now depends on the uptime of a system with no bearing on whether the trip happened.

**Partial failure.** If `emailReceipt` throws after `chargeRider` succeeded, the transaction rolls back the Status but not the charge. The rider is billed for a trip that is still `IN_PROGRESS`.

**Unbounded growth.** Every new downstream consumer edits this method. The trip lifecycle becomes a dependency hub for the whole company.

Observer inverts it. The Transition publishes `TripCompleted` and knows nothing about its consumers. Adding loyalty points is a new listener class and zero changes to the state machine.

### The distinction that matters: Action versus published fact

This book has been careful that an [Action](../../part-2-domain-model/07-action/README.md) is a side effect of a successful Transition. Observer forces a split inside that definition.

| | Intrinsic Action | Published fact (Observer) |
|---|---|---|
| Example | Compute the fare, stop the meter, release the driver assignment | Charge the card, email a receipt, award points |
| Is it part of the Transition's meaning? | Yes — the Transition is wrong without it | No — the Transition is complete without it |
| Runs where | Inside the entry/exit hook, inside the transaction | In a listener, after commit, possibly on another node |
| Failure implies | The Transition must fail | The Transition stands; the listener retries |
| Owned by | The state machine | The subscriber |

The test is: *if this step fails, is the Transition wrong, or merely incomplete downstream?* A trip that reached `COMPLETED` with no fare computed is wrong — the fare is intrinsic. A trip that reached `COMPLETED` with the receipt email not yet sent is correct and merely pending. Intrinsic Actions stay in the hook. Everything else becomes a published fact.

### Where this book ends and the pub/sub book begins

```mermaid
flowchart LR
    subgraph SM["This handbook: State-Machine & Lifecycle"]
        A[Trigger] --> B[Guard] --> C[Status mutated] --> D[Transition Log row committed]
    end
    D --> E["TransitionCompleted fact<br/>(the seam)"]
    subgraph PS["Event / Notification & Pub-Sub handbook"]
        E --> F[Topic / Channel] --> G[Subscription] --> H[Delivery] --> I[Acknowledgment] --> J[Retry / DLQ]
    end
```

The seam is deliberate and should be respected in code as well as in prose. A `TripCompleted` fact leaving the state machine is, from that moment, an Event in the other handbook's sense: immutable, past-tense, fanned out to subscribers who do not know each other, subject to at-least-once delivery, deduplication, ordering guarantees, retry policy, and dead-letter handling. None of those are state-machine concerns, and a state machine that starts growing a `retry_count` column for its notifications has absorbed a problem that belongs elsewhere.

Two rules keep the seam clean. The state machine emits **one fact per applied Transition**, derived mechanically from the Transition Log row — not a hand-curated event per business use case. And the state machine never learns delivery outcomes: whether billing acknowledged `TripCompleted` is invisible to the `Trip`. If a business rule genuinely requires the trip to know that billing succeeded, that is not a notification — it is a Trigger coming back in (`markPaid`), causing another Transition, which the state machine handles the same as any other.

### In-process Observer versus durable Outbox

Observer has two implementations with radically different guarantees, and the choice is not stylistic.

**In-process listeners.** Spring's `ApplicationEventPublisher` with `@TransactionalEventListener(phase = AFTER_COMMIT)`. Zero infrastructure, synchronous or `@Async`, and *lossy*: if the JVM dies between commit and listener execution, the notification is gone with no record that it was owed.

**Durable Outbox.** The Transition writes a row to an `outbox` table in the same transaction as the Status change; a relay polls and publishes. Survives crashes, gives at-least-once delivery, and costs a table plus a poller.

```mermaid
sequenceDiagram
    participant C as Caller
    participant E as TransitionExecutor
    participant DB as PostgreSQL
    participant R as Outbox Relay
    participant B as Broker
    participant L as Billing Subscriber

    C->>E: completeTrip(tripId)
    E->>DB: BEGIN
    E->>DB: UPDATE trips SET status='COMPLETED', version=version+1
    E->>DB: INSERT transition_log (...)
    E->>DB: INSERT outbox (TripCompleted payload)
    E->>DB: COMMIT
    E-->>C: 200 OK (trip is COMPLETED regardless of what follows)
    R->>DB: SELECT unpublished FROM outbox FOR UPDATE SKIP LOCKED
    R->>B: publish TripCompleted
    R->>DB: UPDATE outbox SET published_at = now()
    B->>L: deliver TripCompleted
    L->>L: charge rider (idempotent by tripId)
```

The rule: in-process listeners are acceptable only when losing the notification is acceptable — cache invalidation, metrics, a nice-to-have push. Anything with money, legal, or customer-visible consequence uses the Outbox. The two can coexist: the same listener mechanism writes the Outbox row.

### The Observer's view of the lifecycle

```mermaid
stateDiagram-v2
    [*] --> Requested
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    DriverAssigned --> InProgress : startTrip [driverAtPickup]
    InProgress --> Completed : completeTrip [atDropoff]
    Requested --> Cancelled : cancel
    DriverAssigned --> Cancelled : cancel [withinFreeWindow or feeAccepted]
    Completed --> [*]
    Cancelled --> [*]

    note right of DriverAssigned
        Publishes DriverAssigned:
        push notification, ETA service
    end note
    note right of Completed
        Publishes TripCompleted:
        billing, driver payout, receipt,
        loyalty, analytics, tax ledger
    end note
    note right of Cancelled
        Publishes TripCancelled:
        cancellation fee billing,
        driver pool re-entry metrics
    end note
```

Every edge publishes; most facts have one or zero subscribers, and `Completed` has six. The state machine's code is identical for all of them, which is the property Observer buys.

## Model / Design

The published fact is derived from the Transition Log entry, so the two can never disagree.

```mermaid
classDiagram
    class TransitionLogEntry {
        +UUID id
        +UUID contextId
        +String contextType
        +Status fromStatus
        +Status toStatus
        +String triggerName
        +long contextVersion
        +Map metadata
        +Instant occurredAt
    }
    class TransitionCompletedFact {
        <<immutable record>>
        +UUID factId
        +UUID contextId
        +String contextType
        +Status fromStatus
        +Status toStatus
        +String triggerName
        +long contextVersion
        +Instant occurredAt
        +Map payload
    }
    class OutboxRow {
        +UUID id
        +String factType
        +JSONB payload
        +String partitionKey
        +Instant publishedAt
    }
    TransitionLogEntry --> TransitionCompletedFact : mechanical projection
    TransitionCompletedFact --> OutboxRow : serialized
```

`contextVersion` on the fact is the detail most designs omit and later need. It lets a subscriber that receives facts out of order discard a stale one: a listener holding a projection at version 7 can safely ignore a fact carrying version 6. Without it, out-of-order delivery is undetectable at the subscriber.

## Code

The publisher, called by the template's post-commit step:

```java
package com.handbook.statemachine.engine;

public record TransitionCompletedFact(
        UUID factId,
        UUID contextId,
        String contextType,
        Status fromStatus,
        Status toStatus,
        String triggerName,
        long contextVersion,
        Instant occurredAt,
        Map<String, Object> payload
) {
    public static TransitionCompletedFact from(TransitionLogEntry e) {
        return new TransitionCompletedFact(UUID.randomUUID(), e.contextId(), e.contextType(),
                e.fromStatus(), e.toStatus(), e.triggerName(), e.contextVersion(),
                e.occurredAt(), e.metadata());
    }

    /** Stable key: subscribers dedupe on this, and it is derivable, not random. */
    public String idempotencyKey() {
        return contextType + ":" + contextId + ":" + contextVersion;
    }
}
```

Note `idempotencyKey` derives from `contextVersion`, not `factId`. Two publications of the same Transition (relay retry, duplicate poll) produce identical keys, which is exactly what a subscriber needs. A random `factId` would defeat deduplication.

```java
@Component
public class OutboxTransitionEventPublisher implements TransitionEventPublisher {

    private final OutboxRepository outbox;
    private final ApplicationEventPublisher inProcess;
    private final ObjectMapper mapper;

    // constructor elided

    /**
     * Called inside the Transition's transaction. The Outbox INSERT is part of the
     * same commit as the Status change; the in-process publish is deferred to
     * after-commit by Spring.
     */
    @Override
    public void publishAfterCommit(TransitionLogEntry entry) {
        TransitionCompletedFact fact = TransitionCompletedFact.from(entry);
        outbox.save(new OutboxRow(
                fact.factId(),
                factTypeFor(entry),                       // e.g. "trip.completed"
                mapper.valueToTree(fact),
                entry.contextId().toString(),             // partition key: per-Context ordering
                fact.idempotencyKey(),
                null));
        inProcess.publishEvent(fact);                     // best-effort, for local listeners
    }

    private static String factTypeFor(TransitionLogEntry e) {
        return e.contextType().toLowerCase() + "." + e.toStatus().name().toLowerCase();
    }
}
```

Local listeners, for effects where loss is tolerable:

```java
@Component
class TripStatusCacheInvalidator {

    private final CacheManager cache;

    TripStatusCacheInvalidator(CacheManager cache) { this.cache = cache; }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void on(TransitionCompletedFact fact) {
        if (!"TRIP".equals(fact.contextType())) return;
        cache.getCache("tripStatus").evict(fact.contextId());
    }
}
```

`AFTER_COMMIT` is mandatory here. With the default `AFTER_COMMIT`-less listener the cache would be evicted before the row is visible to other connections, and a concurrent read would repopulate the cache with the *old* Status — a self-inflicted stale-cache bug that is genuinely hard to diagnose.

The relay, with the two details that matter: `SKIP LOCKED` for multi-instance safety and ordering preserved per partition key.

```java
@Component
class OutboxRelay {

    private final OutboxRepository outbox;
    private final FactBroker broker;

    @Scheduled(fixedDelay = 200)
    @Transactional
    void drain() {
        List<OutboxRow> batch = outbox.claimUnpublished(100);   // FOR UPDATE SKIP LOCKED
        for (OutboxRow row : batch) {
            broker.publish(row.factType(), row.partitionKey(), row.payload(), row.idempotencyKey());
            outbox.markPublished(row.id(), Instant.now());
        }
    }
}
```

If the process dies between `broker.publish` and `markPublished`, the row is republished on the next poll. That is at-least-once, which is why the fact carries a derivable idempotency key and why every subscriber must be idempotent. The subscriber side of this — acknowledgment, retry backoff, dead-lettering, ordering guarantees — is a different discipline with its own book; the state machine's obligation ends at emitting a deduplicable, ordered-by-partition-key fact.

A subscriber, shown only to make the contract concrete:

```java
@Component
class BillingSubscriber {

    private final BillingService billing;
    private final ProcessedFactStore processed;

    @FactListener(types = "trip.completed")
    void onTripCompleted(TransitionCompletedFact fact) {
        if (!processed.claim(fact.idempotencyKey())) return;      // duplicate delivery
        billing.chargeRider(
                UUID.fromString(fact.contextId().toString()),
                new BigDecimal(fact.payload().get("fareTotal").toString()));
    }
}
```

The state machine has no reference to `BillingSubscriber`, no compile-time dependency on the billing module, and no knowledge of whether the charge succeeded.

## Database

```sql
CREATE TABLE outbox (
    id              UUID        PRIMARY KEY,
    fact_type       VARCHAR(64) NOT NULL,
    payload         JSONB       NOT NULL,
    partition_key   VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    attempts        SMALLINT    NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at    TIMESTAMPTZ
);

-- One row per (Context, version): the relay can never emit two facts for one Transition.
CREATE UNIQUE INDEX idx_outbox_idem ON outbox (idempotency_key);

-- The relay's only query; partial index keeps it small as the table grows.
CREATE INDEX idx_outbox_unpublished ON outbox (created_at)
    WHERE published_at IS NULL;
```

```sql
-- Relay claim: safe with N relay instances running concurrently.
SELECT id, fact_type, payload, partition_key, idempotency_key
FROM outbox
WHERE published_at IS NULL
ORDER BY created_at
FOR UPDATE SKIP LOCKED
LIMIT 100;

-- Operational alarm: facts owed but not emitted.
SELECT count(*) AS stuck, min(created_at) AS oldest
FROM outbox
WHERE published_at IS NULL AND created_at < now() - INTERVAL '2 minutes';
```

Published rows are purged by range-partitioning on `created_at` and dropping old partitions, not by `DELETE` — a high-churn table with row-by-row deletes becomes a vacuum problem.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Downstream effects | Called inline in entry Actions | Published as facts to Observers | Publish, unless the effect is intrinsic to the Transition's meaning |
| Delivery durability | In-process `ApplicationEventPublisher` | Transactional Outbox + relay | Outbox for money/legal/customer-visible; in-process only for lossy concerns |
| Publish timing | Inside the transaction | After commit | After commit; a phantom fact for a rolled-back Transition is unrecoverable |
| Fact granularity | One curated event per business use case | One fact per applied Transition | One per Transition, derived from the log row — curation belongs to subscribers |
| Fact identity | Random UUID | Derivable `contextType:contextId:version` | Derivable, so retries deduplicate |
| Ordering | Global ordering | Per-Context ordering via partition key | Per-Context; global ordering is unnecessary and expensive |
| Listener failure | Fail the Transition | Retry in the subscriber | Retry in the subscriber; the Transition already committed and is correct |
| Delivery state | Tracked on the Context | Tracked in the messaging layer | Messaging layer — a `notification_status` column on `trips` is the classic scope leak |

### Where not to use it

- **Intrinsic Actions.** Computing the fare must not be an Observer. If a listener failure would leave the Context in an invalid State, the work belongs in the entry hook inside the transaction.
- **Synchronous request/response needs.** If the caller must know the outcome of the downstream work before responding, Observer is the wrong shape; make the downstream call explicitly, or model its result as a subsequent Trigger.
- **Two components in the same module with a fixed relationship.** A direct method call is clearer than an event when there is exactly one listener, it will always be exactly one, and both sides deploy together. Observer's indirection costs traceability; pay it for decoupling you actually need.
- **Ordered multi-step workflows.** A chain of listeners each triggering the next is a distributed workflow with no coordinator and no visibility. That is a Saga, covered in [Saga as a Distributed State Machine](../../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md).

## Interview Angle

- The decisive question is "what happens if the notification fails?" A candidate who answers "the transition rolls back" has coupled the state machine's correctness to a downstream service's uptime. The right answer separates intrinsic Actions from published facts.
- Naming the Outbox pattern unprompted, and explaining *why* — publishing inside the transaction risks phantom events, publishing after commit risks lost events, the Outbox converts the second into a recoverable retry — is a strong senior signal.
- Expect "how do you prevent double-charging when the event is delivered twice?" The answer is a derivable idempotency key (`contextType:contextId:version`) plus an idempotent subscriber, not exactly-once delivery, which does not exist.
- Say out loud where the boundary is: the state machine's responsibility ends at emitting a deduplicable fact; subscription, delivery, acknowledgment, retry and dead-lettering are a separate concern with its own architecture.
- A frequent wrong answer is adding `notification_sent BOOLEAN` to the `trips` table. That puts per-subscriber delivery state on a single-row Context and becomes unrepresentable the moment there are two subscribers.

## Key Takeaways

- Split Actions into intrinsic (inside the Transition, inside the transaction) and downstream (published as facts, handled by Observers) using one test: would failure make the Transition wrong, or merely incomplete?
- Observer removes the state machine's compile-time dependency on billing, payouts, receipts, and analytics; adding a consumer becomes a new class with zero edits to the lifecycle.
- Publish after commit, never inside the transaction — and back the publish with a Transactional Outbox row so a crash means "retry" rather than "lost".
- Emit one fact per applied Transition, projected mechanically from the Transition Log entry, so the fact stream and the history can never disagree.
- Carry `contextVersion` on the fact: it gives subscribers a way to detect and discard out-of-order deliveries, and yields a derivable deduplication key.
- Delivery state belongs to the messaging layer, never as columns on the Context — this is the seam where lifecycle design hands off to pub/sub design.
