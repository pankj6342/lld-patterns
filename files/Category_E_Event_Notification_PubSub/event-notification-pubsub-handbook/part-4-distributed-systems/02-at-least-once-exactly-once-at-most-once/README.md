# At-Least-Once, Exactly-Once, At-Most-Once

> How each Delivery Guarantee is actually implemented, and why "exactly-once" in practice means "at-least-once delivery plus idempotent processing."

**Depends on:** [Delivery Guarantees Deep Dive](../01-delivery-guarantees-deep-dive/README.md), [Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md), [Acknowledgment semantics in Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md)
**Used by:** [Kafka, SQS, and Redis Pub-Sub Mechanics](../03-kafka-sqs-and-redis-pubsub-mechanics/README.md), [Saga and Outbox](../05-saga-and-outbox-for-reliable-publishing/README.md), [Failure Recovery and Idempotency](../07-failure-recovery-and-idempotency/README.md)

## Core Idea

The three Delivery Guarantees are not three products to pick from; they are three *implementations* distinguished by exactly two knobs: when the Acknowledgment is sent relative to the side effect, and whether the receiver keeps a Deduplication record. Once those two knobs are set, the guarantee follows mechanically. "Exactly-once" is the label given to at-least-once transport combined with a dedup record — correctly called **effectively-once**, because the wire still carries duplicates and only the *observable effect* occurs once.

## Concept

### At-most-once: ack first

The Subscriber acknowledges as soon as the Message is in memory, then processes. The broker forgets the Message immediately, so any crash between ack and completion destroys the Event with no record.

```mermaid
sequenceDiagram
    participant B as Broker
    participant C as Subscriber
    B->>C: deliver(Event)
    C-->>B: ack
    B->>B: delete / advance offset
    C->>C: process
    Note over C: crash here = permanent silent loss
```

This is not a degenerate choice. It is correct for high-volume, low-individual-value Events: DEBUG log lines from the [logging framework](../../part-6-case-studies/01-logging-framework/README.md), per-request latency samples, IoT telemetry where the next reading arrives in 200 ms. The design question is always "what is the marginal value of one Event?" — when it approaches zero and volume is enormous, paying for durability is waste.

Cost profile: one network round trip, zero persistent state at the receiver, no dedup table, no retry machinery. It is by a wide margin the cheapest guarantee, and the only one that never sends a duplicate.

### At-least-once: ack last

The Subscriber processes first and acknowledges only on success. Any failure — crash, exception, lost ack, exceeded visibility timeout — results in redelivery.

```mermaid
sequenceDiagram
    participant B as Broker
    participant C as Subscriber
    B->>C: deliver(Event) [invisible for T]
    C->>C: process (side effect)
    C-->>B: ack
    Note over B,C: If ack is lost or T expires first,<br/>the Event is delivered again.
```

Three implementation requirements are non-negotiable and frequently missed:

1. **A redelivery trigger.** Either a visibility timeout (SQS, RabbitMQ unacked prefetch) or an uncommitted offset (Kafka). Without one, "at-least-once" is just at-most-once with extra steps.
2. **A retry budget and a terminal state.** Infinite retries on a permanently broken Message stall the pipeline; see [Retries, Backoff, and DLQ](../08-retries-backoff-and-dead-letter-queues/README.md).
3. **Tolerance of duplicates in the handler.** If the handler is not idempotent, at-least-once has merely moved the failure from "lost Notification" to "three identical SMS", which users notice more.

Duplicate rate in practice is small but never zero: it is driven by deploy frequency (rolling restarts mid-batch), consumer rebalances, GC pauses exceeding the visibility timeout, and provider timeouts. A realistic figure for a well-run pipeline is 10⁻⁴ to 10⁻³ of Messages. That is high enough that "duplicates are so rare we ignore them" fails at scale: at 10 million Notifications a day it is thousands of duplicate messages to real users.

### Effectively-once: at-least-once + Deduplication

```mermaid
flowchart TD
    D[Delivery arrives] --> K[Compute idempotency key<br/>from Event identity, not arrival time]
    K --> C{Key present in<br/>dedup store?}
    C -->|yes| S[Discard, ack]
    C -->|no| T[Begin transaction]
    T --> I[INSERT key<br/>+ apply side effect]
    I --> M{Commit ok?}
    M -->|yes| A[Ack]
    M -->|unique violation| S
    M -->|failure| R[No ack -> redelivery]
```

The critical structural property: **the dedup record and the side effect must commit atomically.** If the key is inserted first and committed separately, a crash between the two loses the Event permanently (the key now suppresses the redelivery). If the side effect is applied first and the key second, a crash between them yields a duplicate. Only a single transaction covering both makes the pair safe — which in turn means the side effect must live somewhere transactional.

When the side effect is *not* transactional — sending an SMS, calling a webhook — atomicity is impossible locally, and the honest options are:

| Approach | Guarantee obtained |
|---|---|
| Insert key with status `IN_PROGRESS`, call provider, update to `DONE` | Effectively-once *if* the provider honors an idempotency key; otherwise duplicate-on-crash |
| Provider-side idempotency key derived from the Event id | Effectively-once end-to-end (Stripe, Twilio, SendGrid all support this) |
| Nothing | At-least-once, visible duplicates |

This is the honest boundary of exactly-once: it ends where your transaction ends.

### Why brokers advertise "exactly-once" and what they actually mean

Kafka's exactly-once semantics (EOS) is real but narrow. It combines an idempotent producer (a producer id plus monotonic sequence number per partition, so the broker discards a retried duplicate append) with transactions that atomically commit both produced Messages and consumer offsets. The result: a **consume → transform → produce** pipeline entirely inside Kafka can be exactly-once, because the offset commit and the output Message land in the same transaction.

```mermaid
flowchart LR
    A[input topic] --> B[stream processor]
    B --> C[output topic]
    B -.->|offset commit in same txn| A
    style B fill:#eef
```

The moment the processor's output is an HTTP call, a row in Postgres, or an SMS, the transaction cannot span it, and the guarantee degrades to at-least-once at that edge. The correct summary: *exactly-once is achievable within one transactional resource; across resources, only effectively-once is achievable, via idempotency.*

Similarly, SQS FIFO queues offer a 5-minute deduplication window based on a `MessageDeduplicationId`. That is a genuine dedup mechanism, but it is a *time-bounded* one — a redelivery six minutes later is a duplicate again. Broker dedup windows shift work off the Subscriber; they do not eliminate it.

## Model / Design

The decision procedure is short enough to memorize:

```mermaid
flowchart TD
    Q1{Is losing one Event<br/>acceptable?} -->|yes| AMO[At-most-once:<br/>auto-ack, no dedup]
    Q1 -->|no| Q2{Is the side effect<br/>externally visible?}
    Q2 -->|no, DB write only| EO[Effectively-once:<br/>manual ack + dedup row<br/>in same transaction]
    Q2 -->|yes: SMS/email/webhook| Q3{Does the provider accept<br/>an idempotency key?}
    Q3 -->|yes| EO2[Effectively-once end-to-end:<br/>key = event_id + channel]
    Q3 -->|no| ALO[At-least-once + local dedup:<br/>narrow duplicate window remains]
```

Guarantee selection is per-Subscription, not per-system. A single Topic routinely feeds an analytics Subscriber running at-most-once and a billing Subscriber running effectively-once. Forcing one guarantee across all Subscriptions is a design smell: it either overpays for telemetry or underprotects money.

| Guarantee | Ack timing | Receiver state | Duplicate rate | Loss rate |
|---|---|---|---|---|
| At-most-once | Before processing | None | 0 | ≈ crash rate |
| At-least-once | After processing | Retry counter only | 10⁻⁴–10⁻³ | ≈ 0 |
| Effectively-once | After processing | Dedup key store | 0 observable | ≈ 0 |
| True exactly-once | Committed with output | Transactional offsets | 0 | 0 |

The last row is only reachable when input, output, and offset all live in the same transactional system.

## Code

An effectively-once handler where the side effect is a database write. The dedup insert and the business write share one transaction, and the unique constraint — not a prior `SELECT` — is what makes it race-safe under concurrent redelivery to two Subscriber instances:

```java
package com.handbook.events.consumer;

@Service
public class NotificationProjectionHandler {

    private final ProcessedEventRepository processed;
    private final NotificationRepository notifications;

    public NotificationProjectionHandler(ProcessedEventRepository processed,
                                        NotificationRepository notifications) {
        this.processed = processed;
        this.notifications = notifications;
    }

    @Transactional
    public HandleResult handle(EventEnvelope envelope) {
        try {
            processed.insert(new ProcessedEvent(
                    envelope.eventId(), envelope.consumerGroup(), Instant.now()));
        } catch (DuplicateKeyException duplicate) {
            return HandleResult.DUPLICATE_IGNORED;   // caller acks without reprocessing
        }
        notifications.save(Notification.from(envelope));
        return HandleResult.PROCESSED;
    }
}
```

Two subtleties. The dedup key is `(event_id, consumer_group)`, not `event_id` alone — two independent Subscriptions must each be allowed to process the same Event exactly once. And the insert comes *first*, so the unique-violation path costs one failed insert rather than a full side effect.

Where the side effect is external, the same handler becomes two-phase with an explicit in-flight marker:

```java
@Transactional
public ClaimResult claim(EventEnvelope envelope) {
    return processed.tryClaim(envelope.eventId(), envelope.consumerGroup())
            ? ClaimResult.CLAIMED : ClaimResult.ALREADY_SEEN;
}

// outside the transaction — never hold a DB transaction open across a network call
public void deliver(EventEnvelope envelope) {
    if (claim(envelope) == ClaimResult.ALREADY_SEEN) return;
    var response = smsGateway.send(envelope.toSms(),
            IdempotencyKey.of(envelope.eventId() + ":SMS"));  // provider-side dedup
    processed.markComplete(envelope.eventId(), envelope.consumerGroup(), response.providerRef());
}
```

Holding a transaction open across the gateway call would pin a Postgres connection for the provider's full latency — a reliable way to exhaust the pool during a provider slowdown.

## Database

```sql
CREATE TABLE processed_events (
    event_id       UUID        NOT NULL,
    consumer_group VARCHAR(64) NOT NULL,
    status         VARCHAR(16) NOT NULL DEFAULT 'IN_PROGRESS',  -- IN_PROGRESS | DONE
    provider_ref   VARCHAR(128),
    processed_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, consumer_group)
);

-- dedup windows are finite by necessity: this table grows with total event volume
CREATE INDEX idx_processed_events_gc ON processed_events(processed_at);
DELETE FROM processed_events WHERE processed_at < now() - INTERVAL '7 days';
```

The retention interval must exceed the maximum possible redelivery delay — which is the DLQ replay horizon, not the broker's retention. Replaying a week-old DLQ batch against a 24-hour dedup window reprocesses everything. Sizing this window is covered in [Failure Recovery and Idempotency](../07-failure-recovery-and-idempotency/README.md).

## Tradeoffs

| Decision | Option | Consequence |
|---|---|---|
| Dedup location | Broker (SQS FIFO dedup id, Kafka idempotent producer) | Zero consumer code; window is short and fixed |
| Dedup location | Consumer table | Full control over window and key; adds a write per Message |
| Dedup key source | Broker-assigned message id | Breaks on republish — the same fact gets a new id |
| Dedup key source | Deterministic from Event content/id | Survives republish and DLQ replay; requires publisher discipline |
| Guarantee scope | One guarantee per system | Simple to reason about; overpays or underprotects |
| Guarantee scope | Per-Subscription | Correct; requires per-Subscription configuration and docs |

## Interview Angle

- Say "effectively-once" and explain the decomposition. Candidates who claim exactly-once without qualification are almost always probed until they concede the external side effect problem.
- Be ready to state precisely why the dedup insert and the side effect must share a transaction, and what breaks in each of the two wrong orderings.
- A high-signal detail: keying dedup on `(event_id, consumer_group)` rather than `event_id`. It shows the candidate has thought about [Fan-out](../../part-3-architecture/04-fan-out-strategies/README.md) with multiple Subscriptions.
- Expect "how long do you keep dedup keys?" The answer must reference the replay horizon, not a round number.
- At-most-once is a legitimate answer for telemetry. Candidates who insist everything needs at-least-once show they have not costed the machinery.

## Key Takeaways

- The guarantee is determined by two knobs: ack position relative to the side effect, and presence of a dedup record.
- At-most-once is the correct, cheap choice when the marginal value of one Event approaches zero.
- At-least-once without an idempotent handler converts loss into user-visible duplicates — usually a worse failure.
- Effectively-once requires the dedup key and the side effect to commit atomically; either ordering without a shared transaction reintroduces loss or duplication.
- True exactly-once exists only within one transactional resource (Kafka-to-Kafka); it ends at the first external call.
- Dedup keys must be deterministic from Event identity, keyed per consumer group, and retained longer than the maximum replay delay.
