# Glossary and Decision Framework

> The complete Part I vocabulary in one place, plus the ten-question procedure that turns any vague requirement into a concrete design.

**Depends on:** all of Part I — [1](../01-understanding-event-driven-and-notification-systems/README.md), [2](../02-universal-event-lifecycle/README.md), [3](../03-classification-framework/README.md), [4](../04-event-models/README.md), [5](../05-channel-models/README.md), [6](../06-delivery-guarantees/README.md), [7](../07-message-vs-event-vs-notification/README.md), [8](../08-domain-boundaries/README.md)
**Used by:** every subsequent Part; especially [Decision Tree](../../part-7-interview-guide/01-decision-tree/README.md) and the [Appendix glossary](../../appendix/glossary.md)

## Core Idea

Part I built a vocabulary and a set of axes. This chapter compresses both into two reusable artifacts: a canonical glossary, and a ten-question decision framework that recurs throughout the rest of the book. The framework is not a checklist to be recited — it is ordered so that each answer constrains the next, which is why working through it in sequence produces a coherent design and jumping to question five produces a technology choice in search of a problem.

## Concept

### Canonical glossary

These definitions are binding for the remainder of the handbook. The "not to be confused with" column is where the real content is: each pairing is a distinction that, when collapsed, produces a specific class of defect.

| Term | Definition | Not to be confused with |
|---|---|---|
| **Event** | A fact that something happened. Produced once, immutable after creation, addressed to no one. Named in the past tense. | **Notification** — an Event is a fact, a Notification is rendered content derived from it |
| **Message** | The envelope (headers + payload) carrying an Event or a command across a Channel. One Event yields many Messages. | **Event** — the Message is transport, the Event is the fact inside it |
| **Notification** | A user-facing artifact derived from one or more Events, rendered through a Template for a specific Channel and Recipient. | **Event** — cardinality is N:M, and a Notification may be suppressed or aggregated |
| **Topic** | A named logical stream that Events are published to, decoupled from any specific subscriber. System-designed. | **Channel** — a Topic is logical, a Channel is physical transport |
| **Channel** | The delivery medium a Message or Notification travels over: Email, SMS, Push, Webhook, In-App, broker partition, in-process call. | **Topic** — Channel semantics are usually dictated by an external provider |
| **Publisher** | The party that produces an Event and writes it to a Topic, with no knowledge of who consumes it. | **Sender** — a Sender pushes over a specific Channel to a known target |
| **Subscriber** / **Consumer** | The party that registers a Subscription against a Topic and receives Deliveries. | **Recipient** — a Subscriber is a system, a Recipient is the end user |
| **Recipient** | The end user or system a Notification is ultimately delivered to on a Channel. | **Subscriber** |
| **Subscription** | The durable registration of a Subscriber's interest in a Topic, optionally filtered. Owns the retry policy and Delivery configuration. | **Delivery** — the Subscription is the standing registration, a Delivery is one attempt against it |
| **Delivery** / **Delivery Attempt** | One concrete attempt to hand a Message or Notification to a Subscriber or Recipient over a Channel. | **Acknowledgment** — the attempt is the send, the ack is the confirmation |
| **Acknowledgment** (ack) | The Subscriber's signal that a Delivery was received *and processed successfully*. | **Delivery** — the gap between them is where duplicates originate |
| **Dead Letter Queue** (DLQ) | A holding area for Messages that exhausted their retry budget, or failed permanently, without a successful Acknowledgment. | **Retry Queue** — a Retry Queue expects eventual success; a DLQ has given up and awaits human or tooling intervention |
| **Idempotency** | The property that processing the same Event or Message more than once produces the same effect as processing it once. A property of the *effect*, not of the Event. | **Deduplication** — idempotency is the property, deduplication is the mechanism |
| **Deduplication** | The mechanism (typically an idempotency key plus a durable store) used to detect and discard redundant Deliveries before they are processed. | **Idempotency** |
| **Ordering** | A guarantee about the sequence in which Events within some scope (a partition key) are delivered. Global ordering is essentially never provided. | **Delivery Guarantee** — ordering is about sequence, guarantees are about multiplicity |
| **Delivery Guarantee** | The contract about how many times a Message may be delivered: at-most-once, at-least-once, exactly-once. | **Ordering** |
| **Fan-out** | Delivering a single Event to many Subscribers or Recipients. Amplifies one publish into N Deliveries. | **Broadcast** — fan-out is per-Subscription and individually tracked, retried, and acknowledged |
| **Backpressure** | A signal or mechanism that slows a Publisher when Subscribers cannot keep up with the Delivery rate. | **Rate Limiting** — backpressure is reactive and driven by consumer lag; rate limiting is a policy cap applied regardless of consumer state |

Supporting terms introduced in Part I that recur throughout:

| Term | Definition |
|---|---|
| **Envelope** | The infrastructure metadata layer of a Message: `id`, `type`, `source`, `occurredAt`, `publishedAt`, `partitionKey`, `correlationId`, `causationId`, `schemaVersion` |
| **Payload** | The domain-specific body of a Message, opaque to infrastructure |
| **Domain Event** | An Event owned and consumed within one bounded context; schema may be rich |
| **Integration Event** | A versioned, narrowed Event published as a public contract across context boundaries |
| **Command** | An addressed instruction that may be rejected or fail. Belongs on a point-to-point queue, never a fan-out Topic |
| **Audience resolution** | Expanding an Event into the set of Recipients who should be told, using Preferences |
| **Suppression** | Deliberate non-delivery due to Preference, quiet hours, or a rate cap. A terminal success state, distinct from failure |
| **Two-phase Acknowledgment** | Gateway Channels acknowledge acceptance synchronously and true delivery asynchronously via a provider receipt |
| **Transient vs permanent failure** | A transient failure warrants retry (429, 5xx, timeout); a permanent one must short-circuit to the DLQ (400, invalid address, template error) |
| **Partition key** | The value that defines the Ordering scope, typically an entity id |
| **Outbox** | A table written in the same transaction as a domain state change, drained asynchronously, closing the dual-write gap between Occurrence and Publication |

### The ten-question decision framework

Each question's answer constrains the questions below it. Answering out of order is the most common cause of designs that need to be restarted.

```mermaid
flowchart TD
    Q1["1. What is the Event?"] --> Q2["2. What is the Topic/Channel,<br/>and how is it scoped?"]
    Q2 --> Q3["3. Who are the Subscribers,<br/>and how do they register interest?"]
    Q3 --> Q4["4. Push or pull delivery?"]
    Q4 --> Q5["5. Which Delivery Guarantee?"]
    Q5 --> Q6["6. Must Ordering be preserved,<br/>and at what granularity?"]
    Q6 --> Q7["7. How is a failed Delivery retried,<br/>and when does it go to the DLQ?"]
    Q7 --> Q8["8. How is a duplicate Delivery<br/>made safe?"]
    Q8 --> Q9["9. How is Backpressure handled?"]
    Q9 --> Q10["10. How is the system observed<br/>and debugged after loss or delay?"]
```

**1. What is the Event?** Name it in the past tense at business-fact granularity. Decide payload thickness (thin / delta / thick — default delta). Fix the envelope fields. Decide whether it is a Domain Event, an Integration Event, or actually a Command. *Constrains everything: an Event named imperatively will force a point-to-point topology at question two.*

**2. What is the Topic/Channel, and how is it scoped?** Topic granularity is the scoping decision: one Topic per Event type, per aggregate type, or per bounded context. Too coarse and every Subscriber filters most of the traffic; too fine and adding an Event type means provisioning infrastructure. Separately, identify which Channel families the last hop uses, because that fixes the achievable latency and ack semantics.

**3. Who are the Subscribers, and how do they register interest?** Static configuration, a Subscription table, a consumer group, or a self-service API. Determine whether Subscriptions carry filters (attribute-based, like SNS filter policies) and whether the workload is fan-out, point-to-point, or both composed. For notification systems, this question splits into Subscriptions (systems) and audience resolution via Preferences (users).

**4. Push or pull delivery?** Driven by latency requirements, Subscriber addressability, and Subscriber heterogeneity. Note the answer can differ per hop: pull internally, push on the last hop to a device.

**5. Which Delivery Guarantee?** Answered by the two questions from [Delivery Guarantees](../06-delivery-guarantees/README.md): is loss a defect, and is a duplicate effect a defect. At-least-once unless the data is self-superseding. Determine the guarantee *per hop*, then take the weakest as the end-to-end guarantee.

**6. Must Ordering be preserved, and at what granularity?** Almost never global; usually per entity (partition key = `orderId`, `userId`, `deviceId`); sometimes not at all. Ordering constrains throughput, because a single ordering scope must be processed serially. If Events carry a version or sequence number, Subscribers can detect and discard out-of-order arrivals instead of requiring the transport to guarantee order — often the cheaper answer.

**7. How is a failed Delivery retried, and when does it go to the DLQ?** Specify: which failures are retryable, the backoff curve (exponential with jitter), the maximum attempts or maximum elapsed time, whether there is a TTL producing `EXPIRED`, and what happens in the DLQ (alert, manual replay, automated replay after a fix). Permanent failures skip the retry budget.

**8. How is a duplicate Delivery made safe?** Choose per Subscriber: naturally idempotent operation, Deduplication key with a durable store, or transactional consumption. Fix the key scope — `(event_id, consumer_id)` for Subscribers, `(event_id, recipient_id, channel)` for Notifications — and the dedup retention window, which must exceed the maximum possible redelivery delay.

**9. How is Backpressure handled?** Pull topologies get it intrinsically. Push topologies need explicit mechanisms: bounded queues with an overflow policy, concurrency caps, per-Channel rate limiters, circuit breakers, and load shedding for low-value traffic. Name what is dropped first when the system is saturated — if the answer is "nothing," the system will drop something arbitrary under load.

**10. How is the system observed and debugged after loss or delay?** The concrete artifacts: a `correlationId` propagated end-to-end, per-Subscription lag and DLQ-depth metrics, per-attempt Delivery records retained long enough to investigate, a silent-stall detector for non-terminal Messages that stopped progressing, and a replay tool. This question is answered last and skipped most often, and it is the one that determines whether the system is operable at 3 a.m.

### The framework applied: four systems, four sets of answers

| Question | Logging framework | In-process pub-sub | Multi-channel notifier | Distributed event bus |
|---|---|---|---|---|
| 1. Event | `LogMessage`(level, text, ts, MDC) | Arbitrary typed object | Business Event, delta payload | Opaque record + envelope |
| 2. Topic scope | Logger name hierarchy | Topic string key | Topic per Event category | Topic + partition count |
| 3. Subscribers | Appenders bound to loggers | Registry entries, runtime add/remove | Subscription rows + per-user Preferences | Consumer groups |
| 4. Push/pull | Push | Push | Pull internally, push to provider | Pull |
| 5. Guarantee | At-most-once (local), at-least-once (shipped) | At-most-once | At-least-once + dedup | At-least-once; exactly-once Kafka→Kafka |
| 6. Ordering | Per-thread, best effort | Per-publisher call order | Irrelevant per Recipient | Strict per partition |
| 7. Retry/DLQ | None; overflow drops | None; failure isolated and logged | Exponential backoff + jitter, DLQ after 5 | Redelivery, then DLQ topic |
| 8. Dedup | Not applicable | Not applicable | `(event, recipient, channel)` unique index + provider idempotency key | `(event_id, consumer_id)` at the Subscriber |
| 9. Backpressure | Bounded ring buffer, drop DEBUG first | Bounded queue, caller-runs or drop | Per-Channel rate limiter + breaker | Consumer lag, quota, partition pause |
| 10. Observability | Dropped-event counter, buffer depth | Handler error counter, dispatch latency | Per-Channel delivery rate, bounce rate, DLQ depth, `correlationId` | Consumer lag per group/partition, ISR health |

Reading across a row is the point of the book. Row 5 shows the same question ("what guarantee?") having four different correct answers determined entirely by whether loss is a defect. Row 9 shows that every system must name what it drops first, and each names something different.

### Warning signs that the framework was skipped

| Symptom in a design | Question that was skipped |
|---|---|
| Event named `SendEmail` or `ProcessOrder` | 1 — it is a Command, not an Event |
| One Topic for the whole system, every Subscriber filtering | 2 — Topic scoping |
| Subscribers hard-coded in the Publisher | 3 — Subscription as a first-class entity |
| Uniform 5-second timeout across in-process and webhook Channels | 4, 2 — Channel families were not distinguished |
| "We'll just retry until it works" | 7 — no retry budget, no DLQ, poison-message livelock |
| No dedup because "the Event is idempotent" | 8 — idempotency is a property of the effect |
| No answer to "what if the Subscriber is 10× slower than the Publisher?" | 9 — no Backpressure mechanism |
| No answer to "a user says they never got the SMS — what do you check?" | 10 — no per-attempt records, no correlation id |

## Model / Design

Part I in one diagram: the invariant chain, with the question that determines each link and the axis that configures it.

```mermaid
flowchart TD
    E["Event<br/>Q1: what fact, what shape"] --> T["Topic / Channel<br/>Q2: scope, transport family"]
    T --> S["Subscription<br/>Q3: who, filtered how"]
    S --> D["Delivery<br/>Q4: push or pull<br/>Q5: guarantee"]
    D --> A["Acknowledgment<br/>Q5: ack timing decides the guarantee"]
    A -->|nack / timeout| R["Retry / DLQ<br/>Q7: budget, backoff, terminal"]
    R --> D
    A --> O["Ordering / Idempotency<br/>Q6: partition scope<br/>Q8: dedup key + store"]
    O --> B["Backpressure<br/>Q9: what gets dropped first"]
    B --> V["Observability<br/>Q10: correlation, lag, stall detection"]
```

## Code

The framework rendered as a configuration type. Making each answer an explicit, required field means a Subscription cannot be created with the questions unanswered — the design decisions become compile-time and validation-time obligations rather than tribal knowledge:

```java
package com.handbook.events.config;

import java.time.Duration;

/** One answer set from the ten-question framework, per Subscription. */
public record SubscriptionSpec(
    String topic,                       // Q2
    String subscriberId,                // Q3
    FilterExpression filter,            // Q3 — null means "all Events on the Topic"
    DeliveryMode deliveryMode,          // Q4: PUSH | PULL
    DeliveryGuarantee guarantee,        // Q5: AT_MOST_ONCE | AT_LEAST_ONCE | AT_LEAST_ONCE_DEDUP
    OrderingScope orderingScope,        // Q6: NONE | PER_PARTITION_KEY | PER_TOPIC
    RetryPolicy retryPolicy,            // Q7
    DedupPolicy dedupPolicy,            // Q8
    BackpressurePolicy backpressure,    // Q9
    Duration messageTtl                 // Q7 — null means no expiry
) {
    public SubscriptionSpec {
        if (guarantee == DeliveryGuarantee.AT_LEAST_ONCE_DEDUP && dedupPolicy == null) {
            throw new IllegalArgumentException("dedup guarantee requires a DedupPolicy (Q8)");
        }
        if (orderingScope == OrderingScope.PER_PARTITION_KEY
                && backpressure.concurrency() > 1) {
            throw new IllegalArgumentException(
                "per-key ordering requires serial processing per key (Q6 vs Q9)");
        }
    }
}
```

The second validation encodes a real tension the framework surfaces: Ordering (Q6) and throughput under Backpressure (Q9) are in direct conflict, and the conflict must be resolved explicitly rather than discovered in production when a concurrency bump silently breaks per-entity ordering.

```java
public record RetryPolicy(
    int maxAttempts,
    Duration initialBackoff,
    double multiplier,
    Duration maxBackoff,
    boolean jitter,
    DeadLetterTarget deadLetterTarget
) {
    public static RetryPolicy standard() {
        return new RetryPolicy(5, Duration.ofSeconds(1), 2.0,
            Duration.ofMinutes(15), true, DeadLetterTarget.DLQ_TOPIC);
    }
}

public record DedupPolicy(DedupScope scope, Duration retention) {
    public enum DedupScope { EVENT_AND_CONSUMER, EVENT_RECIPIENT_CHANNEL }
}
```

## Database

The framework's answers persisted, so Subscriptions are configuration rather than code:

```sql
CREATE TYPE delivery_mode      AS ENUM ('PUSH', 'PULL');
CREATE TYPE delivery_guarantee AS ENUM ('AT_MOST_ONCE', 'AT_LEAST_ONCE', 'AT_LEAST_ONCE_DEDUP');
CREATE TYPE ordering_scope     AS ENUM ('NONE', 'PER_PARTITION_KEY', 'PER_TOPIC');

CREATE TABLE subscriptions (
    id                    UUID PRIMARY KEY,
    topic                 TEXT NOT NULL,
    subscriber_id         TEXT NOT NULL,
    filter_expression     JSONB,
    delivery_mode         delivery_mode      NOT NULL,
    delivery_guarantee    delivery_guarantee NOT NULL,
    ordering_scope        ordering_scope     NOT NULL DEFAULT 'NONE',
    max_attempts          INT  NOT NULL DEFAULT 5,
    initial_backoff_ms    INT  NOT NULL DEFAULT 1000,
    backoff_multiplier    NUMERIC(4,2) NOT NULL DEFAULT 2.0,
    max_backoff_ms        INT  NOT NULL DEFAULT 900000,
    dedup_scope           TEXT,
    dedup_retention_days  INT,
    message_ttl_seconds   INT,
    max_concurrency       INT  NOT NULL DEFAULT 8,
    enabled               BOOLEAN NOT NULL DEFAULT TRUE,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (topic, subscriber_id),

    -- Q5 vs Q8: a dedup guarantee without a dedup policy is not a valid answer set.
    CONSTRAINT dedup_policy_required CHECK (
        delivery_guarantee <> 'AT_LEAST_ONCE_DEDUP'
        OR (dedup_scope IS NOT NULL AND dedup_retention_days IS NOT NULL)
    ),
    -- Q6 vs Q9: per-key ordering cannot coexist with parallel processing per key.
    CONSTRAINT ordering_requires_serial CHECK (
        ordering_scope = 'NONE' OR max_concurrency = 1
    )
);

CREATE INDEX idx_subscriptions_topic ON subscriptions (topic) WHERE enabled;
```

Encoding the two cross-question constraints as `CHECK` constraints means an inconsistent answer set cannot be persisted at all — the framework enforced by the database rather than by review.

## Tradeoffs

| Framework decision | The tension | Resolution |
|---|---|---|
| Topic granularity (Q2) | Fine-grained Topics reduce Subscriber filtering but multiply infrastructure | One Topic per bounded context or aggregate type, with Subscription-level filtering for the rest |
| Guarantee vs latency (Q4/Q5) | Durability requires a write before ack, adding latency | Accept the write. Sub-millisecond publish latency is rarely a real requirement; silent loss always is |
| Ordering vs throughput (Q6/Q9) | An ordering scope must be processed serially | Choose the narrowest meaningful scope (per entity, not per Topic) so parallelism scales with entity count |
| Retry aggressiveness (Q7) | Aggressive retries recover faster but amplify load on a struggling downstream | Exponential backoff with jitter and a circuit breaker. Retrying a 429 without backoff is a self-inflicted outage |
| Dedup retention (Q8) | Longer windows are safer but cost storage and index maintenance | Retention ≥ max redelivery delay, including DLQ replay latency. Derive it; never pick a round number |
| Load shedding priority (Q9) | Dropping anything risks dropping something important | Classify traffic by category up front (CRITICAL never shed, TRANSACTIONAL degraded, MARKETING shed first) |
| Observability cost (Q10) | Per-attempt records are expensive at volume | Retain them anyway, partitioned by time with short retention on success rows and long retention on failures |

## Interview Angle

- Working the ten questions in order is the single most effective structure for an event-driven design interview. It fills the whiteboard with decisions rather than boxes, and it makes omissions visible to the candidate before the interviewer points them out.
- Questions 8, 9, and 10 are where most candidates stop and where staff-level signal lives. Anyone can draw a Publisher, a Topic, and a Subscriber; far fewer state a dedup key scope with a derived retention window, name what gets shed first under load, and describe how a lost SMS is investigated.
- The Q6/Q9 conflict (ordering forces serial processing) is a favourite probe: "you said ordered per user and 32 concurrent workers — how?" The answer is partitioning by user with one worker per partition, not 32 workers on one ordered stream.
- Being explicit that the guarantee is decided *per hop* and that the end-to-end guarantee is the weakest hop preempts the standard trap where a rigorous internal pipeline ends in a fire-and-forget provider call.
- If the interviewer changes the domain (logging → notifications → event bus), the framework answers change but the questions do not. Saying that out loud demonstrates the abstraction, which is what the domain swap was testing.

## Key Takeaways

- The glossary distinctions are load-bearing: Event/Message/Notification, Topic/Channel, Subscriber/Recipient, Idempotency/Deduplication, Ordering/Delivery Guarantee, Backpressure/Rate Limiting. Each collapsed distinction produces a specific defect.
- The ten questions are ordered by constraint: the Event's shape constrains Topic scoping, which constrains Subscription design, which constrains delivery mode, and so on.
- Delivery Guarantees are decided per hop; the end-to-end guarantee is the weakest hop, and duplicate counts multiply across hops.
- Ordering and throughput are in direct conflict. Resolve it by choosing the narrowest meaningful ordering scope, not by hoping concurrency and ordering coexist.
- Questions 8–10 (Deduplication, Backpressure, observability) separate operable systems from diagrams. A system that cannot answer "what gets dropped first?" and "how do we investigate a lost Notification?" is not finished.
- Encode the answer set as configuration with validation — inconsistent combinations (dedup guarantee without a dedup policy, per-key ordering with parallel workers) should be rejected by the schema, not by code review.
- Next: [Part II — Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) turns this vocabulary into a concrete domain model.

## Further Reading

- *Enterprise Integration Patterns*, Hohpe & Woolf — the canonical catalogue of Channel, Message, and routing patterns this vocabulary descends from.
- *Designing Data-Intensive Applications*, Kleppmann, Chapter 11 (Stream Processing) — the rigorous treatment of delivery guarantees and ordering that Part IV builds on.
- The [CloudEvents specification](https://cloudevents.io/) — the standard Event envelope, worth adopting rather than reinventing.
