# Delivery Guarantees

> What can honestly be promised about how many times a Message reaches its Subscriber — and why one of the three options is not what its name suggests?

**Depends on:** [Universal Event Lifecycle](../02-universal-event-lifecycle/README.md), [Classification Framework](../03-classification-framework/README.md), [Channel Models](../05-channel-models/README.md)
**Used by:** [Message vs Event vs Notification](../07-message-vs-event-vs-notification/README.md), [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Delivery Guarantees Deep Dive](../../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md)

## Core Idea

A Delivery Guarantee is a contract about **multiplicity**: how many times a Message may be handed to a Subscriber. There are exactly three positions — at-most-once (0 or 1), at-least-once (1 or more), and exactly-once (precisely 1) — and the choice among them is forced by a single unavoidable fact: the sender cannot distinguish a lost Message from a lost Acknowledgment.

That ambiguity is not an implementation weakness to be engineered away. It is a consequence of asynchronous networks with unbounded delay, and it means every design must choose which error it prefers: losing Messages or duplicating them. Exactly-once is achievable only by pairing at-least-once Delivery with Deduplication or idempotent processing at the Subscriber — it is a property of the *end-to-end system*, never of the transport alone.

This chapter establishes the vocabulary and the reasoning. The mechanics — offset management, transactional writes, two-phase commit, Kafka's transactional producer, idempotency-key storage — are the subject of [Part IV](../../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md).

## Concept

### The ambiguity that forces the choice

A sender transmits a Message and waits for an Acknowledgment. The Acknowledgment does not arrive within the timeout. Exactly one of four things happened:

```mermaid
sequenceDiagram
    participant S as Sender
    participant R as Subscriber
    S->>R: Message
    Note over S,R: Timeout fires. Which of these occurred?
    Note right of R: (a) Message never arrived
    Note right of R: (b) Arrived, not yet processed
    Note right of R: (c) Processed, ack lost in transit
    Note right of R: (d) Processed, subscriber crashed before acking
```

From the sender's side, all four are indistinguishable — the observable state is identical. Only two actions are available:

- **Do not resend.** In case (a) the Message is lost. This is at-most-once.
- **Resend.** In cases (c) and (d) the Message is processed twice. This is at-least-once.

No third action exists. Waiting longer does not help, because in an asynchronous network there is no bound on how long a delayed Acknowledgment might take, and a sender that waits forever has made no progress. This is the practical face of the impossibility results in distributed systems theory: reliable exactly-once transmission over an unreliable link is not achievable by the transport alone.

### The three guarantees

**At-most-once.** Send, do not track, do not retry. Equivalently: acknowledge *before* processing, so a crash mid-processing loses the Message. Zero duplicates, non-zero loss. Lowest latency and cost, no persistence needed.

Correct where the data is *self-superseding* — the next value makes the lost one irrelevant. Metric samples, presence heartbeats, DEBUG-level logs, IoT temperature readings at 10 Hz, cursor positions in a collaborative editor. Losing one 10 Hz sensor reading is invisible; the next arrives in 100 ms.

**At-least-once.** Persist, deliver, wait for Acknowledgment, retry on timeout, and only mark terminal on ack. Zero loss (within the retry budget and TTL), non-zero duplicates. The default for anything whose loss is a defect. Every durable broker — SQS, RabbitMQ, Kafka in normal consumer configuration — provides this.

The cost is not the retry machinery, which is straightforward. The cost is that **every Subscriber must be idempotent**, and idempotency is a property of business logic, not infrastructure. A Subscriber that increments a counter, charges a card, or sends an SMS on each Delivery is a bug waiting for the first retry.

**Exactly-once.** Each Message affects Subscriber state precisely once. Achieved as at-least-once transport plus one of:

- **Deduplication at the boundary** — the Subscriber records processed Message ids and discards repeats. Requires a durable dedup store with a retention window at least as long as the maximum possible redelivery delay.
- **Idempotent processing** — the operation is naturally repeat-safe: `SET status = 'PAID'` rather than `status = status + 1`; an `UPSERT` keyed on the Event id; a conditional write guarded by an expected version.
- **Transactional consumption** — the Acknowledgment and the state change commit atomically in one transaction, so a crash rolls back both. Possible when the offset store and the state store are the same system (Kafka transactions within Kafka; an outbox table in the same Postgres database as the business rows).

```mermaid
flowchart TD
    A[Message delivered<br/>at-least-once transport] --> B{Seen this<br/>message id before?}
    B -->|Yes| C[Discard: Deduplication<br/>ack again, no side effect]
    B -->|No| D[Process inside a transaction]
    D --> E[Record message id + state change<br/>atomically committed]
    E --> F[Acknowledge]
    F --> G[Effect applied exactly once]
    D -.->|crash before commit| A
```

The critical structural point: the dedup record and the state change must commit **atomically**. If the id is recorded first and the process crashes, the Message is treated as processed but never was — that is at-most-once wearing an exactly-once label. If the state changes first and the crash precedes the dedup write, the retry duplicates. Only one transaction spanning both is correct.

### Exactly-once has a hard boundary

Exactly-once stops at the edge of a system that can participate in a transaction. Once an external, non-transactional side effect is involved — an SMS sent, an HTTP POST made to a third party, an email handed to SMTP — exactly-once *effect* is unattainable, because the side effect and the local commit cannot be made atomic.

The concrete failure: the worker calls Twilio, Twilio delivers the SMS, the response is lost in transit, the worker retries, and the Recipient receives two messages. No amount of local transactional care prevents this, because the effect already escaped the transaction boundary.

The available mitigations are all approximations:

- **Provider-side idempotency keys.** Send a client-supplied idempotency key (Stripe, SendGrid, and most mature providers support this) so the provider itself deduplicates. This shifts exactly-once to the provider, which is the best available answer when offered.
- **Record intent before acting.** Persist "about to send SMS with key K" before the call, so a retry can query the provider's status by K rather than blindly resending.
- **Accept the duplicate and make it harmless.** For informational Notifications, a duplicate is mildly annoying. For "you have been charged," it is a support ticket. The design lever is content, not transport: informational Notifications tolerate duplicates, so prefer at-least-once with dedup best-effort; transactional Notifications need provider idempotency keys.

This is why the honest formulation is **at-least-once delivery with idempotent effects**, and why claiming exactly-once for a system whose last hop is an email gateway is simply false.

### Guarantees are per-hop and compose downward

A Message crossing multiple hops has an end-to-end guarantee equal to the *weakest* hop, and duplicates *multiply* rather than add:

```mermaid
flowchart LR
    A[Domain service] -->|at-least-once<br/>outbox| B[Broker]
    B -->|at-least-once<br/>offset commit| C[Notification worker]
    C -->|at-most-once<br/>fire and forget| D[Push gateway]
    D --> E[Recipient]
```

End-to-end this pipeline is at-most-once: the last hop can lose. Making hops one and two rigorously reliable buys nothing for the user if the final hop drops on failure — a very common and very expensive design error, because the reliability investment is entirely wasted from the Recipient's point of view.

Conversely, if all three hops are at-least-once with retry budgets of 3, a single Event can produce up to 27 Delivery Attempts at the gateway. This multiplication is why Deduplication keys must be **derived from the original Event id**, not generated per hop. A key created at each hop cannot detect a duplicate introduced upstream.

### Choosing a guarantee: the two questions

```mermaid
flowchart TD
    Q1{Is losing this Message<br/>a user-visible defect?} 
    Q1 -->|No| AMO[At-most-once<br/>metrics, heartbeats, debug logs]
    Q1 -->|Yes| Q2{Is processing it twice<br/>a user-visible defect?}
    Q2 -->|No| ALO[At-least-once<br/>idempotent by nature: status updates, cache invalidation]
    Q2 -->|Yes| EO[At-least-once + Deduplication<br/>or provider idempotency key]
```

There is no branch that leads to "at-most-once because duplicates are bad." Choosing at-most-once to avoid duplicates trades a silent-loss failure — undetectable, unrecoverable, discovered by a customer — for a visible one. Duplicates are visible, bounded, and fixable at the Subscriber. Loss is none of those. The asymmetry is why at-least-once is the correct default for everything that matters.

## Model / Design

Where the guarantee is *implemented* is the ack-timing decision, and it is a two-line difference in the consumer loop:

| Ack timing | Guarantee | Crash consequence |
|---|---|---|
| Ack before processing | At-most-once | Message lost |
| Ack after processing | At-least-once | Message redelivered |
| Ack and state change in one transaction | Exactly-once (within one transactional system) | Both rolled back, redelivery is clean |

```mermaid
stateDiagram-v2
    [*] --> Received
    Received --> Acked: at-most-once acks here
    Acked --> Processing
    Processing --> Done: crash here loses the Message
    Received --> Processing2: at-least-once processes first
    Processing2 --> Acked2: crash before this redelivers
    Acked2 --> [*]
    Done --> [*]
```

## Code

At-most-once — ack first. Legitimate for self-superseding data, and the shape should be explicit rather than accidental:

```java
// At-most-once: acknowledge before processing. Loss on crash is accepted.
@KafkaListener(topics = "sensor.reading", groupId = "metrics-ingest")
public void onReading(ConsumerRecord<String, SensorReading> record, Acknowledgment ack) {
    ack.acknowledge();                 // committed regardless of what follows
    metricsSink.record(record.value()); // a lost sample is superseded in 100 ms
}
```

At-least-once — ack after successful processing. Redelivery on crash is accepted, so the handler must be idempotent:

```java
// At-least-once: acknowledge only after processing succeeds.
@KafkaListener(topics = "order.paid", groupId = "loyalty")
public void onOrderPaid(ConsumerRecord<String, EventEnvelope<OrderPaid>> record,
                        Acknowledgment ack) {
    loyaltyService.creditPoints(record.value());   // must tolerate redelivery
    ack.acknowledge();
}
```

Exactly-once effect via Deduplication inside the same transaction as the state change. The single `@Transactional` boundary is the whole mechanism:

```java
package com.handbook.events.consume;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IdempotentOrderPaidHandler {

    private final ProcessedEventRepository processed;
    private final LoyaltyRepository loyalty;

    public IdempotentOrderPaidHandler(ProcessedEventRepository processed,
                                      LoyaltyRepository loyalty) {
        this.processed = processed;
        this.loyalty = loyalty;
    }

    /** Dedup insert and state change commit together, or neither commits. */
    @Transactional
    public void handle(EventEnvelope<OrderPaid> envelope) {
        boolean firstTime = processed.insertIfAbsent(
            envelope.id(), "loyalty-consumer");       // ON CONFLICT DO NOTHING
        if (!firstTime) {
            return;                                    // duplicate: ack, no side effect
        }
        loyalty.credit(envelope.payload().customerId(), envelope.payload().amount());
    }
}
```

Provider idempotency keys for the non-transactional last hop — the only real defence when the effect leaves the system:

```java
// Derive the key from the originating Event, never per attempt, so retries at
// any upstream hop collapse to one provider-side send.
String idempotencyKey = "%s:%s:%s".formatted(
    envelope.id(), recipient.id(), ChannelType.SMS);

var result = smsSender.send(new OutboundMessage(
    recipient.phoneNumber(), body, idempotencyKey));
```

## Database

The Deduplication store. Its only jobs are a fast uniqueness check and bounded growth:

```sql
CREATE TABLE processed_events (
    event_id     UUID        NOT NULL,
    consumer_id  TEXT        NOT NULL,     -- dedup is per consumer, not global
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (event_id, consumer_id)
);

-- Retention: must exceed the longest possible redelivery window
-- (max retry budget x max backoff + broker retention).
CREATE INDEX idx_processed_events_age ON processed_events (processed_at);

DELETE FROM processed_events WHERE processed_at < now() - INTERVAL '30 days';
```

```sql
-- The atomic dedup claim. Returning zero rows means "already processed".
INSERT INTO processed_events (event_id, consumer_id)
VALUES ($1, $2)
ON CONFLICT (event_id, consumer_id) DO NOTHING
RETURNING event_id;
```

The composite key `(event_id, consumer_id)` is essential: with fan-out, six Subscriptions legitimately process the same Event id once each. A dedup table keyed on `event_id` alone would let the first consumer's insert suppress the other five — a total outage for five Subscribers, caused by a missing column.

## Tradeoffs

| Guarantee | Cost | Failure mode | Use when |
|---|---|---|---|
| At-most-once | Minimal — no persistence, no retry, no dedup | Silent loss, undetectable after the fact | Data is self-superseding: metrics, heartbeats, high-frequency telemetry, debug logs |
| At-least-once | Durable store + retry workers + idempotent Subscribers | Duplicate side effects if a Subscriber is not idempotent | Default for anything whose loss is a defect |
| Exactly-once (transport) | Transactional coordination, throughput cost, single-system constraint | False confidence when an external side effect is involved | Only within one transactional system (Kafka→Kafka, DB→DB) |
| At-least-once + dedup | Dedup store, retention management, key discipline | Dedup window too short → duplicate slips through | The honest answer for business-critical processing |
| At-least-once + provider idempotency key | Requires provider support | Provider ignores or expires the key | The last hop to an external gateway |

Three positions worth stating without hedging. At-least-once is the default; choosing at-most-once requires justifying why loss is acceptable, not the reverse. Exactly-once as a transport property does not survive contact with an external side effect, so systems should claim "at-least-once with idempotent effects." And the Deduplication window must be derived from the maximum redelivery delay, not chosen as a round number — a 24-hour window with a 7-day broker retention and DLQ replay tooling is a duplicate waiting to happen.

## Interview Angle

- "Can you do exactly-once?" is a trap with a precise correct answer: not in the transport, yes end-to-end via at-least-once plus Deduplication or idempotent processing, and not at all for effects that escape the transaction boundary. Answering flatly "yes, Kafka does exactly-once" without the Kafka-to-Kafka caveat is a common miss.
- Expect the four-way ambiguity question in some form ("the ack timed out — what do you do?"). Enumerating all four cases and showing that only two actions exist demonstrates the reasoning rather than the memorized conclusion.
- The composite `(event_id, consumer_id)` dedup key is a strong detail. Candidates who key on `event_id` alone have not thought through fan-out.
- Interviewers probe hop composition: "your broker is at-least-once but your push sender is fire-and-forget — what is the end-to-end guarantee?" At-most-once. Recognizing that the weakest hop dominates, and that duplicate counts multiply across hops, separates system thinkers from component thinkers.
- Ack-before versus ack-after as the *implementation* of the guarantee choice is a concise, high-signal way to answer "how would you configure it."

## Key Takeaways

- Delivery Guarantees exist because a sender cannot distinguish a lost Message from a lost Acknowledgment; only two actions exist — resend or do not — giving at-least-once or at-most-once.
- At-least-once is the correct default. At-most-once is defensible only for self-superseding data, because silent loss is worse than a visible duplicate.
- Exactly-once is an end-to-end property built from at-least-once transport plus Deduplication or idempotent processing, never a transport feature.
- Dedup records and state changes must commit in one transaction; splitting them yields either loss or duplicates.
- Exactly-once effects are unattainable past the transaction boundary — for external gateways, use provider-supplied idempotency keys derived from the original Event id.
- End-to-end guarantee equals the weakest hop, and duplicate counts multiply across hops; Deduplication keys must therefore come from the originating Event, not be minted per hop.
- Next: [Message vs Event vs Notification](../07-message-vs-event-vs-notification/README.md) — the vocabulary distinction that determines where these guarantees actually apply.
