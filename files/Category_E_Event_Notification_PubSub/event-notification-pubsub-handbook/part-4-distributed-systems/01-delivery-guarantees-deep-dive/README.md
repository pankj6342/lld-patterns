# Delivery Guarantees Deep Dive

> Where exactly does a Message get lost or duplicated, and which of those windows can actually be closed?

**Depends on:** [Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md), [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md), [Push vs Pull Delivery](../../part-3-architecture/03-push-vs-pull-delivery/README.md)
**Used by:** [At-Least-Once, Exactly-Once, At-Most-Once](../02-at-least-once-exactly-once-at-most-once/README.md), [Saga and Outbox](../05-saga-and-outbox-for-reliable-publishing/README.md), [Failure Recovery and Idempotency](../07-failure-recovery-and-idempotency/README.md)

## Core Idea

A Delivery Guarantee is not a property of a broker. It is the weakest link in a chain of four independent handoffs — producer state change → broker persistence → Subscriber processing → Acknowledgment. Each handoff has a crash window in which the sender knows something the receiver does not, or vice versa. Naming those windows precisely is the entire skill; everything in the rest of Part IV is a technique for closing one of them.

## Concept

### The four handoffs

Part I introduced the guarantee vocabulary. This chapter locates it physically. A Message crossing from an application's own state to a Subscriber's own state passes through four boundaries, each of which is a separate network or disk operation that can fail independently:

```mermaid
flowchart LR
    S[(Publisher state<br/>e.g. orders table)] -->|H1 write| P[Publisher process]
    P -->|H2 publish| B[(Broker log)]
    B -->|H3 deliver| C[Subscriber process]
    C -->|H4 ack| B
```

- **H1 — state change to publish.** The Event describes a fact that already happened in the Publisher's own database. If the DB commits and the process dies before publishing, the Event is lost forever with no trace: nobody is retrying, because nobody knows it existed. This is the *dual-write problem*, and it is the only window in the chain that cannot be fixed by any broker feature. It is fixed in [Saga and Outbox](../05-saga-and-outbox-for-reliable-publishing/README.md).
- **H2 — publish to broker durability.** The Publisher sends, the broker appends to its log, the broker replies. Three failure points: send lost (no ack → Publisher retries → possible duplicate), broker crashes after appending to page cache but before `fsync` and before replication (acked-but-lost), broker ack lost on the return path (Publisher retries a Message the broker already has).
- **H3 — broker to Subscriber.** The broker hands the Message over. The Subscriber may crash after receiving but before processing, after processing but before acking, or may simply be slow enough that the broker's visibility timeout expires and hands the same Message to another Subscriber instance.
- **H4 — Acknowledgment.** The ack itself is a network message and can be lost. A lost ack is indistinguishable, from the broker's side, from a Subscriber that never processed the Message.

### The one asymmetry that generates everything else

In every one of these windows, the failure is *ambiguous to the sender*: a timeout means "the receiver may or may not have it." There are exactly two ways to resolve ambiguity, and they define the two useful guarantees:

| Resolution | Resulting guarantee | Cost |
|---|---|---|
| Retry on ambiguity | At-least-once | Duplicates |
| Do not retry on ambiguity | At-most-once | Loss |

There is no third option at the transport layer. "Exactly-once" is not a transport resolution — it is at-least-once transport plus [Idempotency](../07-failure-recovery-and-idempotency/README.md) at the receiver. That claim is proven mechanically in the [next chapter](../02-at-least-once-exactly-once-at-most-once/README.md).

### Failure scenario 1 — Publisher crash before broker ack

```mermaid
sequenceDiagram
    participant App as Publisher
    participant DB as Publisher DB
    participant Broker
    App->>DB: COMMIT order_placed
    App->>Broker: publish(OrderPlaced)
    Note over App: process killed (OOM / deploy)
    Broker-->>Broker: append succeeded, ack undeliverable
    Note over App,Broker: Event exists in broker, but the Publisher never learned it.<br/>On restart, naive retry produces a duplicate.
```

The Message is *not* lost here — it is duplicated on restart if the Publisher re-derives and republishes. The lost-Event variant of this scenario is the crash landing one line earlier, between `COMMIT` and `publish`.

### Failure scenario 2 — Broker acked, then lost the Message

```mermaid
sequenceDiagram
    participant App as Publisher
    participant L as Broker leader
    participant F as Broker follower
    App->>L: publish(Event)
    L->>L: append to page cache
    L-->>App: ack (acks=1)
    Note over L: node dies before fsync + before replicating
    F->>F: elected leader, log missing the Event
    Note over App,F: Publisher believes success. Event does not exist.
```

This is the window that `acks=all` / `min.insync.replicas` in Kafka, and quorum writes generally, exist to close. It is also why a broker configured for throughput (`acks=1`, large flush intervals) silently degrades an at-least-once system into a best-effort one — the guarantee is a *configuration*, not a product feature.

### Failure scenario 3 — Subscriber crash after dequeue, before processing

```mermaid
sequenceDiagram
    participant Broker
    participant C1 as Subscriber A
    participant C2 as Subscriber B
    Broker->>C1: deliver(Event, visibility=30s)
    Note over C1: crash before side effect
    Note over Broker: 30s visibility timeout expires
    Broker->>C2: redeliver(Event)
    C2->>C2: process (side effect happens once)
    C2-->>Broker: ack
```

This is the *benign* version, and it is the reason pull-based brokers use a visibility timeout or uncommitted offset rather than deleting on read. The malign version is the same diagram with the crash moved one step later: Subscriber A completes the side effect (an SMS is sent), then crashes before acking. Subscriber B then sends the SMS again. No transport configuration prevents this — only Deduplication at the Subscriber does.

### Ack timing is the whole design

Every Subscriber makes one binary choice, and it determines the guarantee for the entire pipeline regardless of broker configuration:

```mermaid
flowchart TD
    R[Receive Message] --> Q{Ack before or<br/>after processing?}
    Q -->|before| A[At-most-once:<br/>crash loses the Event]
    Q -->|after| B[At-least-once:<br/>crash redelivers the Event]
    B --> C[Requires Deduplication /<br/>idempotent side effects]
```

Auto-ack (Redis Pub/Sub, RabbitMQ `autoAck=true`, Kafka `enable.auto.commit=true` with a background commit thread) is *ack-before-processing* in disguise: the commit is scheduled on a timer independent of whether the handler completed.

## Model / Design

A useful design artifact is an explicit hazard table for the system being designed. For a multi-channel notification service (the seed domain of [Part VI, Chapter 4](../../part-6-case-studies/04-multi-channel-notification-service/README.md)) it looks like this:

| # | Window | Observable symptom | Mitigation | Owner |
|---|---|---|---|---|
| H1 | DB committed, Event not published | Silent gap: user never notified | Transactional outbox | Publisher service |
| H2a | Publish ack lost | Duplicate Notification | Deterministic event ID + broker dedup or consumer dedup | Publisher + Subscriber |
| H2b | Broker acked, lost on failover | Silent gap | `acks=all`, replication ≥ 3, `min.insync.replicas=2` | Platform |
| H3 | Delivered, Subscriber crashed pre-process | Delayed Notification | Visibility timeout / offset not committed | Broker config |
| H4a | Side effect done, ack lost | Duplicate SMS | Idempotency key on `(event_id, channel, recipient)` | Subscriber |
| H4b | Provider accepted, our record lost | Duplicate SMS | Provider-side idempotency key (Twilio/SendGrid support this) | Subscriber |

The last row matters and is usually forgotten: the chain does not end at the Subscriber. When the Subscriber is a delivery worker calling an external Channel provider, that call is a fifth handoff with the same ambiguity, and the only fix is passing an idempotency key the provider honors.

Note also that H1, H2b are **loss** windows and H2a, H3, H4a, H4b are **duplication** windows. A system that closes only the duplication windows has built an unreliable system with clean logs; a system that closes only the loss windows notifies users three times. Both classes must be addressed explicitly.

## Code

The single most consequential line in a Subscriber is where the ack sits. Manual acknowledgment makes the guarantee visible in code rather than hidden in configuration:

```java
package com.handbook.events.delivery;

@Component
public class NotificationConsumer {

    private final DeliveryService deliveryService;

    public NotificationConsumer(DeliveryService deliveryService) {
        this.deliveryService = deliveryService;
    }

    @KafkaListener(topics = "notifications.outbound", containerFactory = "manualAckFactory")
    public void onMessage(ConsumerRecord<String, EventEnvelope> record, Acknowledgment ack) {
        EventEnvelope envelope = record.value();
        try {
            deliveryService.deliver(envelope);   // side effect happens here
            ack.acknowledge();                   // AFTER: at-least-once
        } catch (TransientDeliveryException e) {
            // no ack -> broker redelivers after the poll timeout; see Ch. 8 for backoff
            throw e;
        } catch (PermanentDeliveryException e) {
            deliveryService.routeToDeadLetter(envelope, e);
            ack.acknowledge();                   // ack: the Event is accounted for in the DLQ
        }
    }
}
```

Two details carry the design. First, `ack.acknowledge()` after `deliver` is what makes this at-least-once — moving it above the `deliver` call converts the entire pipeline to at-most-once with no other code change. Second, a permanent failure is *acked* after being written to the [DLQ](../../part-2-domain-model/11-dead-letter/README.md): a poison Message that is never acked and never dead-lettered blocks its partition forever, which is the most common self-inflicted outage in this space.

## Database

Making the hazard windows observable requires recording each Delivery Attempt, not just the final outcome:

```sql
CREATE TABLE delivery_attempts (
    id              UUID PRIMARY KEY,
    event_id        UUID NOT NULL,
    subscription_id UUID NOT NULL,
    attempt_no      INT  NOT NULL,
    status          VARCHAR(24) NOT NULL,   -- IN_FLIGHT | ACKED | FAILED | DEAD_LETTERED
    provider_ref    VARCHAR(128),           -- external Channel provider id, closes H4b forensics
    started_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at    TIMESTAMPTZ,
    error_code      VARCHAR(64),
    UNIQUE (event_id, subscription_id, attempt_no)
);

-- rows stuck IN_FLIGHT past a threshold are exactly the H3/H4 window, made queryable
CREATE INDEX idx_attempts_in_flight ON delivery_attempts(started_at)
    WHERE status = 'IN_FLIGHT';
```

A row written *before* the side effect and updated after it means an abandoned `IN_FLIGHT` row is direct evidence of a crash in window H3/H4a — and the `provider_ref` tells an operator whether the external provider already accepted the Notification before the crash.

## Tradeoffs

| Decision | Choose when | Consequence |
|---|---|---|
| Ack before processing | Telemetry, metrics, debug logs where volume ≫ value of any single Event | Silent loss on every crash; cheapest and fastest |
| Ack after processing | Anything a human notices, anything financial | Duplicates guaranteed at some rate; forces dedup work |
| `acks=1` on publish | High-volume internal streams with a replayable source of truth | Broker failover silently drops recent Events |
| `acks=all` + `min.insync.replicas=2` | Any Event that cannot be re-derived | ~2x publish latency, unavailable if replicas fall behind |
| Record every attempt in Postgres | Deliveries are countable (notifications, webhooks) | Write amplification; needs partitioning by time |
| Broker-only observability | Deliveries are extremely high-volume (telemetry) | Cannot answer "why did this user not get the SMS?" |

## Interview Angle

- When asked "how do you guarantee delivery?", the wrong answer is naming a broker. The right answer enumerates the handoffs and states which one each mechanism closes. Interviewers are checking whether the candidate knows that no broker closes H1.
- A strong unprompted move: point out that the ack position in the consumer, not the broker choice, sets the guarantee.
- Common wrong answer: "we use Kafka, so it's exactly-once." Kafka's exactly-once applies to consume-transform-produce *inside* Kafka; the moment a side effect leaves the system (an HTTP call, an SMS), it degrades to at-least-once.
- Expect the follow-up "what if the SMS provider succeeded but your ack failed?" — the only correct answer is a provider-honored idempotency key, not internal retries.

## Key Takeaways

- A Delivery Guarantee is the weakest of four independent handoffs: publisher state → broker durability → subscriber processing → acknowledgment.
- Every failure in the chain is *ambiguous* to the sender; retrying ambiguity yields at-least-once, not retrying yields at-most-once. There is no transport-level third option.
- H1 (DB committed, Event never published) is invisible and unfixable by broker configuration — it needs a transactional outbox.
- Ack-after-processing plus Deduplication is the only combination that both avoids loss and avoids visible duplicates.
- Poison Messages must be acked *into* a DLQ; refusing to ack them stalls the partition.
- Build a hazard table for the system being designed and assign an owner to each window — loss windows and duplication windows both need explicit answers.

## Further Reading

- Kafka documentation, "Message Delivery Semantics" — the canonical statement of why producer retries force consumer-side idempotency.
- Kleppmann, *Designing Data-Intensive Applications*, Ch. 8 ("The Trouble with Distributed Systems") on why timeouts cannot distinguish slow from dead.
