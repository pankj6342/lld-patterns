# Saga and Outbox for Reliable Publishing

> The database committed but the Event was never published — the only hazard window no broker can close, and the two patterns that close it.

**Depends on:** [Delivery Guarantees Deep Dive](../01-delivery-guarantees-deep-dive/README.md), [At-Least-Once, Exactly-Once, At-Most-Once](../02-at-least-once-exactly-once-at-most-once/README.md), [Ordering Guarantees](../04-ordering-guarantees/README.md), [Publisher](../../part-2-domain-model/05-publisher/README.md), [Event-Driven Architecture and CQRS](../../part-3-architecture/05-event-driven-architecture-and-cqrs/README.md)
**Used by:** [Failure Recovery and Idempotency](../07-failure-recovery-and-idempotency/README.md), [Webhook Delivery System](../../part-6-case-studies/03-webhook-delivery-system/README.md), [Generic Notification Engine](../../part-6-case-studies/12-generic-notification-engine/README.md)

## Core Idea

Writing state to a database and publishing an Event about it are two operations against two systems, and no amount of ordering or retrying makes them atomic. The transactional outbox removes the second system from the critical path: the Event is written *into the same transaction* as the state change, and a separate process moves it to the broker afterward. The saga then handles the reverse problem — a multi-step workflow where each step is individually atomic but the whole is not.

## Concept

### The dual-write problem

```mermaid
sequenceDiagram
    participant S as Service
    participant DB as Postgres
    participant B as Broker
    S->>DB: BEGIN, UPDATE orders SET status='PAID', COMMIT
    Note over S: crash / network partition / OOM
    S--xB: publish(OrderPaid) never happens
    Note over DB,B: DB says paid. No Notification will ever be sent.<br/>Nothing is retrying — nobody knows the Event existed.
```

Both orderings fail, differently:

| Ordering | Failure | Symptom |
|---|---|---|
| Commit DB, then publish | Crash between them | Event lost silently, forever — no retry source exists |
| Publish, then commit DB | Commit fails after publish | Event describes a fact that never happened; Subscribers act on a phantom |
| Publish inside the transaction | Broker call succeeds, transaction rolls back | Same phantom Event, plus the transaction held open across a network call |

The third row is the most common naive fix and the worst of the three: it both produces phantom Events and pins a database connection for the broker's latency, so a slow broker becomes a connection-pool outage.

Distributed transactions (XA / two-phase commit) technically solve this and are the correct thing to *reject in an interview*: they require a transaction coordinator, most brokers do not support them (Kafka does not), the blocking window during coordinator failure is unbounded, and throughput collapses. The industry answer is the outbox.

### The transactional outbox

One insight: the broker is not the only durable store available. The service already has a transactional database, so write the Event there, atomically with the state change, and treat the broker as a *downstream projection* of that table.

```mermaid
flowchart LR
    subgraph "One ACID transaction"
        A[UPDATE orders<br/>SET status = 'PAID']
        B[INSERT INTO outbox<br/>OrderPaid envelope]
    end
    A --- B
    B --> R[Relay process]
    R -->|publish| K[(Broker)]
    R -->|mark published| B
    K --> S[Subscribers]
```

Correctness argument, stated precisely: after the transaction commits, the Event is durably recorded. The relay is at-least-once — it may publish and crash before marking the row published, republishing on restart. Therefore the outbox delivers **at-least-once with no loss**, and duplicate suppression is pushed to the Subscriber via [Idempotency](../07-failure-recovery-and-idempotency/README.md). This is the same trade made everywhere in Part IV: eliminate loss structurally, handle duplicates with a dedup key.

Two relay implementations:

- **Polling publisher.** A scheduled job selects unpublished rows ordered by sequence, publishes, marks them published. Simple, database-agnostic, adds latency equal to the poll interval (typically 100 ms–1 s), and adds query load. Must use `FOR UPDATE SKIP LOCKED` so multiple relay instances do not publish the same row.
- **Change data capture (CDC).** Debezium tails the Postgres write-ahead log and publishes outbox inserts to Kafka. Near-zero added latency, no polling load, preserves commit order exactly, but introduces a connector to operate and requires logical replication configuration.

Polling is the right default; CDC is worth it above roughly a few thousand Events per second or when sub-100 ms publish latency is required.

### Ordering in the outbox

The outbox row carries the `partition_key` from [Chapter 4](../04-ordering-guarantees/README.md), and the relay must publish rows for the same key in insertion order. Two mechanics make this hold: a monotonic `sequence_no` (a `BIGSERIAL`), and a relay that does not publish a key's row N+1 before row N succeeded. With `SKIP LOCKED` across parallel relays, ordering is preserved per key only if the relay claims batches *by key* — claiming arbitrary rows breaks it. The simple, correct default is a single-threaded relay per partition-key range.

A subtlety with `BIGSERIAL`: sequence values are allocated before commit, so a transaction that starts earlier may commit later, leaving a temporary gap. A relay that reads "everything above my last seen sequence" can skip a row that commits a moment later. The fix is to relay by *status* (`published_at IS NULL`) rather than by sequence watermark, and use sequence only for ordering within a batch.

### Outbox as the audit log

The outbox table doubles as a durable record of every Event the service ever emitted, which answers the operational question "did we publish it?" independently of the broker. Keeping published rows for a retention window (7–30 days) makes republishing a specific Event a single `UPDATE ... SET published_at = NULL` — the cheapest replay tool in existence, and one that works even when the broker has aged the Message out.

### Sagas: when one transaction is not enough

The outbox makes *one* state change plus its Event atomic. A workflow spanning several services — verify Recipient consent, reserve a per-Recipient send budget, render a Template, dispatch through a Channel provider, record the Delivery — has no single transaction. A saga sequences local transactions, each publishing an Event that triggers the next, with a compensating action for each completed step.

```mermaid
sequenceDiagram
    participant O as Orchestrator
    participant C as Consent service
    participant Q as Quota service
    participant D as Dispatch service
    O->>C: CheckConsent
    C-->>O: ConsentGranted
    O->>Q: ReserveQuota
    Q-->>O: QuotaReserved
    O->>D: Dispatch
    D-->>O: DispatchFailed (provider 5xx, budget exhausted)
    O->>Q: ReleaseQuota (compensation)
    Note over O: Saga ends in FAILED, no partial state remains
```

Two coordination styles:

| Style | Mechanism | Use when |
|---|---|---|
| Orchestration | A central saga orchestrator holds the state machine and issues commands | Steps ≥ 3, compensation logic is non-trivial, the workflow needs to be queryable ("where is this Notification?") |
| Choreography | Each service reacts to the previous service's Event; no central coordinator | 2–3 steps, no compensation, low coupling is the priority |

Choreography looks elegant and degrades badly: with five services the workflow exists only as an emergent property of five independent subscriptions, and answering "why did this Notification never send?" requires reading five codebases. For notification workflows with quota holds, consent, and provider fallback, orchestration is the correct default.

Sagas provide **eventual** consistency with **semantic** rollback, not atomicity. A compensation is a new forward action ("release the reserved quota"), not an undo — a sent SMS cannot be unsent. Therefore the irreversible step must be **last** in the saga. A saga that sends the SMS before checking consent is unfixable by any amount of compensation logic.

## Model / Design

```mermaid
stateDiagram-v2
    [*] --> PENDING : outbox row inserted (in business txn)
    PENDING --> CLAIMED : relay locks row (SKIP LOCKED)
    CLAIMED --> PUBLISHED : broker acked
    CLAIMED --> PENDING : publish failed, lock released
    CLAIMED --> FAILED : attempts exhausted
    FAILED --> PENDING : operator republish
    PUBLISHED --> [*] : purged after retention
```

Note `CLAIMED → PENDING` on failure: the relay must never delete or mark-published on error, or the Event is lost — the exact hazard the pattern exists to prevent. And `FAILED` is a terminal-but-recoverable state, not a delete, so a persistent broker outage leaves a queryable backlog rather than a silent gap.

Saga state gets its own aggregate, and it is worth persisting explicitly rather than inferring from Events:

```mermaid
classDiagram
    class SagaInstance {
        +UUID id
        +String sagaType
        +String currentStep
        +SagaStatus status
        +Map payload
        +Instant startedAt
    }
    class SagaStep {
        +UUID id
        +UUID sagaInstanceId
        +String name
        +StepStatus status
        +String compensationRef
        +int attemptNo
    }
    SagaInstance "1" --> "*" SagaStep : records
```

## Code

The write side — the Event is inserted by the same service method that changes state, in the same transaction:

```java
package com.handbook.events.outbox;

public interface OutboxRepository extends Repository<OutboxRecord, UUID> {
    @Modifying
    @Query("""
        INSERT INTO outbox (id, aggregate_type, aggregate_id, partition_key,
                            topic, event_type, payload, headers)
        VALUES (:#{#r.id}, :#{#r.aggregateType}, :#{#r.aggregateId}, :#{#r.partitionKey},
                :#{#r.topic}, :#{#r.eventType}, CAST(:#{#r.payload} AS jsonb),
                CAST(:#{#r.headers} AS jsonb))
        """)
    void append(OutboxRecord r);
}

@Service
public class DispatchService {

    private final NotificationRepository notifications;
    private final OutboxRepository outbox;

    // constructor injection elided

    @Transactional
    public void markDispatched(UUID notificationId, String providerRef) {
        Notification n = notifications.requireById(notificationId);
        n.markDispatched(providerRef);
        notifications.save(n);

        outbox.append(OutboxRecord.of(
                "Notification", n.id().toString(),
                n.recipientId().toString(),          // partition key: per-Recipient ordering
                "notifications.dispatched",
                "NotificationDispatched",
                new NotificationDispatched(n.id(), n.channel(), providerRef, Instant.now())));
    }
}
```

There is no broker client anywhere in this method — the point of the pattern. The domain service cannot fail because the broker is down, and cannot publish a phantom Event because a rollback discards the outbox row along with the state change.

The relay claims and publishes:

```java
@Component
public class OutboxRelay {

    private static final int BATCH = 200;

    @Scheduled(fixedDelay = 200)
    @Transactional
    public void relay() {
        List<OutboxRecord> batch = outbox.claimBatch(BATCH);   // FOR UPDATE SKIP LOCKED
        for (OutboxRecord record : batch) {
            try {
                broker.publish(record.topic(), record.partitionKey(), record.toEnvelope());
                outbox.markPublished(record.id(), Instant.now());
            } catch (BrokerUnavailableException e) {
                // leave the row PENDING; the transaction commits prior successes only
                metrics.counter("outbox.publish.failed").increment();
                break;                                          // preserve per-key ordering
            }
        }
    }
}
```

`break` rather than `continue` on failure is deliberate: continuing would publish later Events for the same key ahead of the failed one, violating [per-key Ordering](../04-ordering-guarantees/README.md). Stopping the batch trades throughput during an incident for a guarantee that holds always.

The saga orchestrator, with compensation driven off recorded steps:

```java
@Service
public class NotificationSaga {

    private final SagaInstanceRepository sagas;
    private final List<SagaStep> steps;   // ordered; irreversible step last

    @Transactional
    public void advance(UUID sagaId, StepResult result) {
        SagaInstance saga = sagas.requireById(sagaId);
        if (result.failed()) {
            compensateCompletedSteps(saga);
            saga.fail(result.reason());
        } else {
            saga.recordSuccess(result.stepName());
            nextStep(saga).ifPresentOrElse(this::dispatch, saga::complete);
        }
        sagas.save(saga);
    }

    private void compensateCompletedSteps(SagaInstance saga) {
        saga.completedSteps().reversed()          // Java 21 SequencedCollection
            .forEach(step -> step.compensate(saga.payload()));
    }
}
```

`reversed()` matters: compensations run in reverse completion order, because later steps may depend on earlier ones' effects.

## Database

```sql
CREATE TABLE outbox (
    id             UUID PRIMARY KEY,
    sequence_no    BIGSERIAL    NOT NULL,
    aggregate_type VARCHAR(64)  NOT NULL,
    aggregate_id   VARCHAR(64)  NOT NULL,
    partition_key  VARCHAR(128) NOT NULL,
    topic          VARCHAR(128) NOT NULL,
    event_type     VARCHAR(128) NOT NULL,
    payload        JSONB        NOT NULL,
    headers        JSONB        NOT NULL DEFAULT '{}',
    status         VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    attempt_no     INT          NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ
);

-- the only hot query: unpublished rows in insertion order
CREATE INDEX idx_outbox_pending ON outbox(sequence_no)
    WHERE status = 'PENDING';

CREATE INDEX idx_outbox_purge ON outbox(published_at)
    WHERE status = 'PUBLISHED';
```

```sql
-- claimBatch: SKIP LOCKED lets N relay instances run without contending
SELECT * FROM outbox
 WHERE status = 'PENDING'
 ORDER BY sequence_no
 LIMIT :batch
 FOR UPDATE SKIP LOCKED;

-- purge job, run hourly; keeps a replay window without unbounded growth
DELETE FROM outbox
 WHERE status = 'PUBLISHED' AND published_at < now() - INTERVAL '14 days';
```

The partial index is not optional. Without `WHERE status = 'PENDING'`, the relay's query scans an index covering every Event ever published, and outbox performance degrades linearly with table size — the single most common outbox operational failure. The `DELETE` job is the second: an unpurged outbox reaches hundreds of millions of rows and turns vacuum into an incident.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Dual-write fix | Distributed transaction (XA) | Transactional outbox | Outbox. XA is unsupported by Kafka, blocks on coordinator failure, and kills throughput. |
| Relay mechanism | Polling with `SKIP LOCKED` | CDC (Debezium) | Polling by default; CDC above ~thousands of Events/sec or when latency must be <100 ms. |
| Outbox retention | Delete on publish | Keep 14–30 days | Keep. The replay-by-`UPDATE` capability is worth the storage. |
| Batch failure handling | Skip failed row, continue | Stop the batch | Stop, if per-key ordering is required; skip only for unordered Topics. |
| Saga coordination | Choreography | Orchestration | Orchestration for ≥3 steps or any compensation; choreography's debuggability collapses fast. |
| Saga step ordering | Any | Irreversible step last | Non-negotiable — compensation cannot unsend an SMS. |
| Outbox location | Shared table per service | Table per aggregate type | Shared table; per-type tables multiply relay complexity for no gain. |

## Interview Angle

- Naming the dual-write problem before being asked is a strong senior signal. Most candidates draw "service → DB, service → Kafka" without noticing they have drawn two uncoordinated writes.
- When asked about 2PC, reject it with specific reasons (Kafka has no XA, coordinator failure blocks, throughput cost) rather than vaguely calling it "slow."
- Expect "how do you avoid duplicates from the outbox relay?" The answer is that you don't — the outbox is at-least-once by design, and Subscribers dedupe.
- Volunteer the partial index on `status = 'PENDING'`. It is a concrete operational detail that separates people who have run an outbox from people who have read about one.
- For sagas, the sharpest point is that compensation is semantic, not transactional, and therefore irreversible steps must be sequenced last.

## Key Takeaways

- Committing state and publishing an Event are two writes to two systems; every ordering of the two has a failure mode, and the outbox eliminates the second write from the critical path.
- The outbox guarantees no loss and produces duplicates; pair it with consumer-side Deduplication.
- Relay by `status`, not by a sequence watermark — `BIGSERIAL` values commit out of order and a watermark relay skips rows.
- Stop the relay batch on a publish failure when per-key Ordering matters; skipping ahead silently reorders that key.
- A partial index on pending rows plus a purge job are mandatory, not optimizations.
- Sagas give eventual consistency with semantic compensation; the irreversible step goes last, and orchestration beats choreography once compensation exists.

## Further Reading

- Chris Richardson, *Microservices Patterns*, Ch. 3–4 — the canonical treatment of outbox and saga.
- Debezium documentation, "Outbox Event Router" — the reference CDC-based relay.
- Gregor Hohpe & Bobby Woolf, *Enterprise Integration Patterns* — "Process Manager", the orchestrator's original name.
