# Generic Notification Engine

> The capstone: one engine, eleven configurations. Every case study in this book is the same pipeline with different values in the same set of slots.

**Depends on:** every preceding chapter, and in particular [Universal Event Lifecycle](../../part-1-foundations/02-universal-event-lifecycle/README.md), [Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Layered Architecture](../../part-3-architecture/01-layered-architecture/README.md), [Template Method Pattern](../../part-5-design-patterns/06-template-method-pattern/README.md), [Strategy Pattern](../../part-5-design-patterns/04-strategy-pattern/README.md), [Mediator and Event Bus](../../part-5-design-patterns/09-mediator-and-event-bus/README.md)

## Core Idea

The book's central claim was stated in [ARCHITECTURE.md](../../ARCHITECTURE.md): the chain *Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency* is invariant, and only the configuration of each link changes. This chapter cashes that claim. It defines a single engine with a fixed pipeline and an explicit configuration surface, then expresses all eleven preceding case studies as values in that surface — including the ones that look least alike, a `Logger.debug()` call and a million-tick-per-second alert matcher.

## Concept

### The invariant pipeline

Nine stages. Every system in Part VI executes all nine; some collapse a stage to the identity function, none skips one.

```mermaid
flowchart TD
    A[1. Ingest<br/>accept + validate Event] --> B[2. Admit<br/>rate limit, shed, prioritise]
    B --> C[3. Persist<br/>outbox or log append]
    C --> D[4. Match<br/>resolve Subscriptions]
    D --> E[5. Plan<br/>Fan-out into Delivery units]
    E --> F[6. Compose<br/>Template render per Channel]
    F --> G[7. Deliver<br/>ChannelSender invocation]
    G --> H[8. Acknowledge<br/>record outcome]
    H -->|failure| I[9. Recover<br/>retry, backoff, DLQ]
    I --> G
    H -->|success| Z[Complete]
```

The stages that get collapsed are informative. A logging framework's Match stage is a level comparison and its Persist stage is nothing at all. An in-process pub-sub library's Recover stage is a caught exception and a log line. A distributed event bus has a rich Persist stage and an *empty* Compose stage, because it delivers Messages rather than Notifications. Recognising a collapsed stage as a deliberate configuration rather than an absent feature is what makes the engine one engine.

### The configuration surface

Fifteen slots. Each is a decision the reader has now seen argued in a dedicated chapter, which is why this table doubles as the book's index.

| Slot | Values | Owning chapter |
|---|---|---|
| `eventModel` | thin (id + reference) \| fat (full payload) | [Event Models](../../part-1-foundations/04-event-models/README.md) |
| `topicScope` | global \| per-entity \| per-tenant \| per-key | [Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md) |
| `brokerKind` | in-process \| queue \| log \| router (no storage) | [Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md) |
| `subscriptionMatch` | static \| level threshold \| attribute filter \| index range query | [Subscription](../../part-2-domain-model/04-subscription/README.md) |
| `fanoutTiming` | on write \| on read \| hybrid with hot-key threshold | [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md) |
| `deliveryMode` | push \| pull \| long-poll \| streaming connection | [Push vs Pull Delivery](../../part-3-architecture/03-push-vs-pull-delivery/README.md) |
| `guarantee` | at-most-once \| at-least-once \| effectively-once | [Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md) |
| `orderingScope` | none \| per-key \| per-partition \| per-aggregate | [Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md) |
| `idempotencyKey` | none \| `eventId` \| business tuple \| deterministic derived id | [Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| `retryPolicy` | none \| fixed \| exponential + jitter \| scheduled/deferred | [Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |
| `deadLetter` | drop \| log \| durable DLQ with replay | [Dead Letter](../../part-2-domain-model/11-dead-letter/README.md) |
| `backpressure` | none \| bounded buffer \| reject upstream \| priority shed | [Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) |
| `aggregation` | none \| collapse by key + window \| windowed numeric aggregate | [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md) |
| `throttling` | none \| per-Recipient \| per-Channel \| per-target token bucket | [Rate Limiting and Throttling](../../part-3-architecture/08-rate-limiting-and-throttling/README.md) |
| `channels` | in-memory sink \| file \| HTTP \| Email \| SMS \| Push \| WebSocket \| in-app | [Channel Models](../../part-1-foundations/05-channel-models/README.md) |

A system's identity is a point in this fifteen-dimensional space. That is a stronger statement than "these systems are similar": it means a new requirement is a change of coordinates, not a new architecture.

### Patterns are how the slots are wired

The engine is the [Template Method](../../part-5-design-patterns/06-template-method-pattern/README.md) — the nine stages are fixed and final; each stage is a [Strategy](../../part-5-design-patterns/04-strategy-pattern/README.md) injected from configuration. A [Factory](../../part-5-design-patterns/05-factory-pattern/README.md) resolves `ChannelSender` per Channel. [Decorators](../../part-5-design-patterns/07-decorator-pattern/README.md) wrap senders with formatting, metrics, and a [Circuit Breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md). Retry and replay are [Commands](../../part-5-design-patterns/08-command-pattern/README.md), which is what makes a DLQ replayable at all. The engine itself is a [Mediator](../../part-5-design-patterns/09-mediator-and-event-bus/README.md): Publishers and Subscribers know only it.

The pattern-to-stage mapping is not decoration; it is the reason the slots are independently substitutable.

### Expressing the eleven case studies as configuration

| Case study | Topic scope | Match | Guarantee | Ordering | Fan-out | Backpressure | Distinctive slot |
|---|---|---|---|---|---|---|---|
| [1. Logging Framework](../01-logging-framework/README.md) | global, per-logger name | level threshold | at-most-once | per-thread, best effort | on write to appenders | bounded ring buffer, drop | `channels = {console, file, network}` |
| [2. In-Process Pub-Sub](../02-in-process-pubsub-library/README.md) | per-topic name | static registration | at-most-once | per-publisher thread | on write, synchronous or pooled | bounded executor queue | `brokerKind = in-process` |
| [3. Webhook Delivery](../03-webhook-delivery-system/README.md) | per-endpoint | static per Subscription | at-least-once | per-endpoint optional | on write | per-endpoint concurrency cap | `retryPolicy = exponential + jitter`, HMAC signing |
| [4. Multi-Channel Notification](../04-multi-channel-notification-service/README.md) | per-event-type | Preference-filtered | at-least-once | none | on write per Channel | per-Recipient throttle | `idempotencyKey = (eventId, channel, recipientId)` |
| [5. Waitlist Notifier](../05-waitlist-and-back-in-stock-notifier/README.md) | per-item | FIFO queue position | at-least-once | strict per item | one at a time, with timeout | queue depth is the product | `deliveryMode = push with response timer` |
| [6. Real-Time Chat Fan-out](../06-real-time-chat-fan-out/README.md) | per-conversation | room membership | at-most-once live + durable history | per-conversation | on write to connections | drop slow sockets | `channels = {WebSocket}`, presence routing |
| [7. Distributed Event Bus](../07-distributed-event-bus/README.md) | per-partitioned-topic | consumer group assignment | at-least-once | per-partition | consumer groups, ~free | lag grows, quotas | Compose stage is empty — Messages, not Notifications |
| [8. Social Feed + Activity](../08-social-feed-and-activity-notifications/README.md) | per-author + per-owner | follow edge / ownership | at-least-once | per-actor | hybrid, hot-author threshold | queue depth + activity gating | `aggregation = collapse by (recipient, type, object, day)` |
| [9. CI/CD Notifications](../09-cicd-pipeline-event-notifications/README.md) | per-repository | attribute filter | at-least-once | per pipeline run | on write per Channel | per-target rate limit | projection guard `last_applied_seq` |
| [10. IoT Pipeline](../10-iot-sensor-event-pipeline/README.md) | per-device | consumer group | at-least-once | per-device | narrow — 3 consumers | priority shed + downsample | `aggregation = tumbling window with watermark` |
| [11. Stock Price Alerts](../11-stock-price-alert-system/README.md) | per-symbol | sorted threshold index range | effectively-once | per-symbol | tiny — `k` is usually 0 | matcher absorbs; dispatcher throttles | `idempotencyKey = (subscriptionId, armGeneration)` |

Five of these deserve a sentence on what the mapping reveals.

**The logging framework and the alert system are the same system.** Both are: a high-volume Event stream, a cheap predicate evaluated per Event that almost always says no, and a Delivery path invoked rarely. `level >= WARN` and `threshold ∈ (prev, now]` are the same slot with different implementations. The early-exit level check exists for exactly the reason the threshold index exists — the common case must cost almost nothing.

**The in-process pub-sub library and the distributed event bus differ in one slot.** `brokerKind` moves from in-process to log, and everything else — partitioning, offsets, rebalancing, replication — is the consequence of making that one value durable and distributed. This is why [Chapter 2](../02-in-process-pubsub-library/README.md) is the right precursor to [Chapter 7](../07-distributed-event-bus/README.md) and not a toy version of it.

**The waitlist notifier is a Fan-out of one with a timeout.** Its distinctive property is that `fanoutTiming` is "one at a time, advancing on non-response" — a serialized Fan-out. That is not a different pipeline; it is a planning strategy that emits one Delivery unit and schedules the next on a timer.

**CI/CD and the social feed are both projection problems**, but with different `aggregation` values: CI/CD collapses by *converging on the latest state* (`last_applied_seq` guard, in-place Slack update), while the social feed collapses by *counting distinct actors*. Both are "one durable artifact updated by many Events," which is why both need a guarded update rather than an insert.

**The IoT pipeline and the stock alert system share a Compose stage that is nearly empty and a Match stage that is expensive.** Both invert the usual ratio. The difference is that IoT's expensive stage is windowed state and the alert system's is an ordered index — two implementations of "the Subscriptions are the data."

### What configuration alone cannot express

Honesty about the limits is what keeps a generic engine useful rather than a fantasy. Four things in Part VI are *pluggable components*, not flag values:

1. **The partitioned replicated log** ([Chapter 7](../07-distributed-event-bus/README.md)). `brokerKind = log` selects it; it is not derived from configuration. Someone has to build it.
2. **The sorted threshold index** ([Chapter 11](../11-stock-price-alert-system/README.md)). A `SubscriptionMatcher` implementation with its own memory model and shard ownership protocol.
3. **Windowed aggregation state with watermarks** ([Chapter 10](../10-iot-sensor-event-pipeline/README.md)). An `Aggregator` implementation whose correctness depends on event-time semantics the engine does not model.
4. **The hot-key read-time merge** ([Chapter 8](../08-social-feed-and-activity-notifications/README.md)). It changes the *read* path, and the engine only owns the write path.

The right conclusion is that the engine owns the pipeline and the plumbing — admission, persistence, planning, composition, Delivery, acknowledgment, retry, DLQ, observability — and delegates the domain-specific hard part to one or two injected strategies per system. That division is the actual reusability claim, and it is a modest one on purpose. An engine that claimed to configure away a Kafka implementation would be lying.

### Happy path through the generic engine

```mermaid
sequenceDiagram
    participant P as Publisher
    participant IN as Ingest + Admit
    participant ST as Event store / outbox
    participant MA as Matcher (Strategy)
    participant PL as Planner (Strategy)
    participant CO as Composer + Template
    participant SE as ChannelSender (Factory + Decorators)
    participant AK as Acknowledgment recorder
    participant R as Recipient

    P->>IN: publish(Event)
    IN->>IN: validate schema, evaluate admission policy
    IN->>ST: append (same transaction as the business write)
    ST->>MA: Event released by the outbox publisher
    MA->>MA: resolve Subscriptions for this Event
    MA->>PL: matched Subscriptions
    PL->>PL: expand into Delivery units (per Recipient x Channel)
    PL->>CO: Delivery unit
    CO->>CO: render Template for the Channel, attach idempotency key
    CO->>SE: Notification
    SE->>SE: circuit breaker closed, throttle token acquired
    SE->>R: send over Channel
    R-->>SE: provider accepted (providerRef)
    SE->>AK: record DELIVERED + providerRef
```

Every system in Part VI is this sequence with some participants degenerate. In the logging framework, `ST` is absent, `MA` is an integer comparison, `PL` emits one unit per appender, and `AK` is a dropped-message counter. In the alert system, `MA` is the threshold index and `CO` attaches `triggerId` as the idempotency key. Same sequence.

### Failure path through the generic engine

```mermaid
stateDiagram-v2
    [*] --> PENDING : Delivery unit planned
    PENDING --> IN_FLIGHT : sender invoked
    IN_FLIGHT --> DELIVERED : provider accepted
    IN_FLIGHT --> RETRY_SCHEDULED : transient failure
    RETRY_SCHEDULED --> IN_FLIGHT : backoff elapsed
    RETRY_SCHEDULED --> DEAD_LETTERED : retry budget exhausted
    IN_FLIGHT --> DEAD_LETTERED : permanent failure, budget skipped
    IN_FLIGHT --> SUPPRESSED : duplicate detected by idempotency key
    IN_FLIGHT --> THROTTLED : rate limit hit
    THROTTLED --> PENDING : window reset or bundled into digest
    IN_FLIGHT --> EXPIRED : time-sensitive Notification aged out
    DEAD_LETTERED --> PENDING : operator replay (Command)
    DELIVERED --> [*]
    SUPPRESSED --> [*]
    EXPIRED --> [*]
```

This state machine is the engine's real contract, and each configured system uses a subset. The logging framework uses `PENDING → IN_FLIGHT → DELIVERED` plus a drop. The webhook system uses the full retry and DLQ path. The alert system uses `SUPPRESSED` (duplicate arming), `THROTTLED` (digest bundling), and `EXPIRED` (stale price alert). The distinction between `DEAD_LETTERED` from an exhausted budget and from a permanent failure — never collapsed into one transition — is the taxonomy from [Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md).

## Model / Design

```mermaid
classDiagram
    class EngineConfig {
        +TopicScope topicScope
        +Guarantee guarantee
        +OrderingScope orderingScope
        +RetryPolicy retryPolicy
        +DeadLetterPolicy deadLetterPolicy
        +BackpressurePolicy backpressurePolicy
        +ThrottlePolicy throttlePolicy
        +Set~String~ channels
    }
    class NotificationEngine {
        <<final pipeline>>
        +publish(Event) PublishReceipt
        -run(Event)
    }
    class AdmissionPolicy {
        <<interface>>
        +AdmissionDecision admit(Event)
    }
    class SubscriptionMatcher {
        <<interface>>
        +List~Subscription~ match(Event)
    }
    class DeliveryPlanner {
        <<interface>>
        +List~DeliveryUnit~ plan(Event, List~Subscription~)
    }
    class Aggregator {
        <<interface>>
        +Optional~DeliveryUnit~ absorb(DeliveryUnit)
    }
    class NotificationComposer {
        <<interface>>
        +Notification compose(DeliveryUnit)
    }
    class ChannelSender {
        <<interface>>
        +SendResult send(Notification)
    }
    class IdempotencyStore {
        <<interface>>
        +ClaimOutcome claim(String key, String owner, Duration lease)
    }
    class RetryScheduler {
        <<interface>>
        +schedule(DeliveryUnit, int attemptNo)
    }
    class DeadLetterStore {
        <<interface>>
        +record(DeliveryUnit, FailureClass, String error)
        +replay(UUID id)
    }
    NotificationEngine --> EngineConfig
    NotificationEngine --> AdmissionPolicy
    NotificationEngine --> SubscriptionMatcher
    NotificationEngine --> DeliveryPlanner
    NotificationEngine --> Aggregator
    NotificationEngine --> NotificationComposer
    NotificationEngine --> ChannelSender
    NotificationEngine --> IdempotencyStore
    NotificationEngine --> RetryScheduler
    NotificationEngine --> DeadLetterStore
```

Nine injected strategies, one final pipeline. The count matters: it is the same as the number of stages, minus Persist and Acknowledge, which the engine owns outright because their correctness must not be configurable.

## Code

The configuration surface as a record, which is also the engine's documentation:

```java
package com.handbook.events.engine;

public record EngineConfig(
        String name,
        EventModel eventModel,
        TopicScope topicScope,
        BrokerKind brokerKind,
        Guarantee guarantee,
        OrderingScope orderingScope,
        IdempotencyKeySpec idempotencyKey,
        RetryPolicy retryPolicy,
        DeadLetterPolicy deadLetterPolicy,
        BackpressurePolicy backpressurePolicy,
        ThrottlePolicy throttlePolicy,
        AggregationPolicy aggregation,
        Set<String> channels) {

    public static EngineConfig inProcessBus(String name) {
        return new EngineConfig(name, EventModel.FAT, TopicScope.PER_TOPIC_NAME,
                BrokerKind.IN_PROCESS, Guarantee.AT_MOST_ONCE, OrderingScope.PER_PUBLISHER,
                IdempotencyKeySpec.NONE, RetryPolicy.none(), DeadLetterPolicy.LOG_ONLY,
                BackpressurePolicy.boundedBuffer(10_000), ThrottlePolicy.none(),
                AggregationPolicy.none(), Set.of("IN_MEMORY"));
    }

    public static EngineConfig multiChannelNotifications(String name) {
        return new EngineConfig(name, EventModel.THIN, TopicScope.PER_EVENT_TYPE,
                BrokerKind.QUEUE, Guarantee.AT_LEAST_ONCE, OrderingScope.NONE,
                IdempotencyKeySpec.of("eventId", "channel", "recipientId"),
                RetryPolicy.exponentialWithJitter(Duration.ofSeconds(2), 6),
                DeadLetterPolicy.DURABLE_WITH_REPLAY,
                BackpressurePolicy.rejectUpstream(), ThrottlePolicy.perRecipient(10, Duration.ofHours(1)),
                AggregationPolicy.none(), Set.of("EMAIL", "SMS", "PUSH", "IN_APP"));
    }

    public static EngineConfig priceAlerts(String name) {
        return new EngineConfig(name, EventModel.FAT, TopicScope.PER_KEY,
                BrokerKind.LOG, Guarantee.EFFECTIVELY_ONCE, OrderingScope.PER_KEY,
                IdempotencyKeySpec.of("subscriptionId", "armGeneration"),
                RetryPolicy.exponentialWithJitter(Duration.ofSeconds(1), 4),
                DeadLetterPolicy.DURABLE_WITH_EXPIRY(Duration.ofMinutes(30)),
                BackpressurePolicy.priorityShed(), ThrottlePolicy.perRecipient(20, Duration.ofMinutes(5)),
                AggregationPolicy.none(), Set.of("PUSH", "SMS", "IN_APP"));
    }
}
```

The engine — the nine stages, fixed and `final`, with the variation entirely in the injected strategies:

```java
@Service
public final class NotificationEngine {

    private final EngineConfig config;
    private final AdmissionPolicy admission;
    private final EventStore events;
    private final SubscriptionMatcher matcher;
    private final DeliveryPlanner planner;
    private final Aggregator aggregator;
    private final NotificationComposer composer;
    private final ChannelSenderFactory senders;
    private final IdempotencyStore idempotency;
    private final RetryScheduler retries;
    private final DeadLetterStore deadLetters;

    /** Stage 1-3: synchronous, in the Publisher's transaction. */
    @Transactional
    public PublishReceipt publish(Event event) {
        AdmissionDecision decision = admission.admit(event);         // stage 2
        if (!decision.accepted()) {
            return PublishReceipt.rejected(decision.retryAfter());
        }
        events.append(event);                                       // stage 3: outbox or log
        return PublishReceipt.accepted(event.eventId());
    }

    /** Stage 4-9: asynchronous, driven by the broker. */
    public void process(Event event) {
        for (Subscription subscription : matcher.match(event)) {     // stage 4
            for (DeliveryUnit unit : planner.plan(event, subscription)) {   // stage 5
                aggregator.absorb(unit).ifPresent(this::deliver);    // stage 5b: collapse
            }
        }
    }

    private void deliver(DeliveryUnit unit) {
        String key = config.idempotencyKey().render(unit);
        if (idempotency.claim(key, workerId, LEASE) != ClaimOutcome.CLAIMED) {
            return;                                                 // duplicate or in progress
        }
        Notification notification = composer.compose(unit);         // stage 6
        try {
            SendResult result = senders.forChannel(unit.channel()).send(notification);  // stage 7
            idempotency.complete(key, result.providerRef());         // stage 8
        } catch (TransientDeliveryException e) {                    // stage 9
            idempotency.release(key);
            if (config.retryPolicy().hasBudget(unit.attemptNo())) {
                retries.schedule(unit, unit.attemptNo() + 1);
            } else {
                deadLetters.record(unit, FailureClass.TRANSIENT_EXHAUSTED, e.getMessage());
            }
        } catch (PermanentDeliveryException e) {
            idempotency.complete(key, "permanent-failure");
            deadLetters.record(unit, FailureClass.PERMANENT, e.getMessage());
        }
    }
}
```

Two configuration instantiations, showing that a logging framework and a social feed really are the same object with different strategies:

```java
@Bean
NotificationEngine loggingEngine() {
    return new NotificationEngine(
            EngineConfig.of("logging", Guarantee.AT_MOST_ONCE, BackpressurePolicy.boundedBuffer(65_536)),
            AdmissionPolicy.alwaysAccept(),
            EventStore.none(),                                  // stage 3 collapsed
            new LevelThresholdMatcher(Level.INFO),              // the whole Match stage
            DeliveryPlanner.oneUnitPerAppender(),
            Aggregator.none(),
            new PatternLayoutComposer("%d %-5level %logger - %msg"),
            appenderFactory, IdempotencyStore.noop(),
            RetryScheduler.none(), DeadLetterStore.counterOnly());
}

@Bean
NotificationEngine socialActivityEngine() {
    return new NotificationEngine(
            EngineConfig.of("social-activity", Guarantee.AT_LEAST_ONCE, BackpressurePolicy.rejectUpstream()),
            AdmissionPolicy.perRecipientQuota(),
            outboxEventStore,
            new OwnershipMatcher(),                             // Fan-out of one: the content owner
            DeliveryPlanner.perRecipientChannel(),
            new CollapsingAggregator(Duration.ofDays(1)),       // "Alice and 12 others"
            new TemplateComposer(templateEngine),
            channelSenderFactory, jdbcIdempotencyStore,
            new BackoffRetryScheduler(), jdbcDeadLetterStore);
}
```

## Database

One schema underlies every configuration. Systems that do not use a table simply never write to it — the logging engine touches none of them, and that absence is what makes it fast.

```sql
CREATE TABLE topics (
    id         UUID PRIMARY KEY,
    name       VARCHAR(255) NOT NULL UNIQUE,
    scope      VARCHAR(24)  NOT NULL,          -- GLOBAL | PER_ENTITY | PER_TENANT | PER_KEY
    config     JSONB        NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    deleted_at TIMESTAMPTZ
);

CREATE TABLE events (
    id           UUID        NOT NULL,
    topic_id     UUID        NOT NULL REFERENCES topics(id),
    event_type   VARCHAR(96) NOT NULL,
    partition_key VARCHAR(255),
    payload      JSONB       NOT NULL,
    schema_version SMALLINT  NOT NULL DEFAULT 1,
    occurred_at  TIMESTAMPTZ NOT NULL,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (id, received_at)
) PARTITION BY RANGE (received_at);

CREATE TABLE subscriptions (
    id          UUID PRIMARY KEY,
    topic_id    UUID         NOT NULL REFERENCES topics(id),
    subscriber_id VARCHAR(255) NOT NULL,
    filter      JSONB        NOT NULL DEFAULT '{}',
    channels    VARCHAR(24)[] NOT NULL,
    status      VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    version     INT          NOT NULL DEFAULT 1,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    deleted_at  TIMESTAMPTZ
);
CREATE INDEX idx_subs_topic ON subscriptions(topic_id) WHERE deleted_at IS NULL AND status = 'ACTIVE';

CREATE TABLE notifications (
    id              UUID PRIMARY KEY,
    event_id        UUID         NOT NULL,
    subscription_id UUID         NOT NULL REFERENCES subscriptions(id),
    recipient_id    VARCHAR(255) NOT NULL,
    channel         VARCHAR(24)  NOT NULL,
    template_id     UUID,
    rendered        JSONB        NOT NULL,
    status          VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    aggregation_key VARCHAR(512),                 -- null when aggregation is off
    actor_count     INT          NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_notification_agg ON notifications(aggregation_key)
    WHERE aggregation_key IS NOT NULL AND status <> 'DELIVERED';

CREATE TABLE delivery_attempts (
    id              UUID PRIMARY KEY,
    notification_id UUID        NOT NULL REFERENCES notifications(id),
    attempt_no      INT         NOT NULL,
    status          VARCHAR(20) NOT NULL,          -- DELIVERED|RETRY_SCHEDULED|DEAD_LETTERED|SUPPRESSED|THROTTLED|EXPIRED
    provider_ref    VARCHAR(128),
    error           TEXT,
    next_attempt_at TIMESTAMPTZ,
    attempted_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_attempt UNIQUE (notification_id, attempt_no)
) PARTITION BY RANGE (attempted_at);
CREATE INDEX idx_attempts_due ON delivery_attempts(next_attempt_at)
    WHERE status = 'RETRY_SCHEDULED';

CREATE TABLE dead_letters (
    id              UUID PRIMARY KEY,
    notification_id UUID        NOT NULL,
    failure_class   VARCHAR(24) NOT NULL,          -- TRANSIENT_EXHAUSTED | PERMANENT
    last_error      TEXT        NOT NULL,
    payload         JSONB       NOT NULL,
    expires_at      TIMESTAMPTZ,                   -- time-sensitive Notifications
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    replayed_at     TIMESTAMPTZ
);

CREATE TABLE processed_events (
    key              TEXT        PRIMARY KEY,
    status           VARCHAR(16) NOT NULL,
    owner_id         VARCHAR(128),
    lease_expires_at TIMESTAMPTZ,
    provider_ref     VARCHAR(128),
    first_seen_at    TIMESTAMPTZ NOT NULL DEFAULT now()
) PARTITION BY RANGE (first_seen_at);
```

Three schema decisions carry the generality. `aggregation_key` is nullable with a partial unique index, so switching `aggregation` from `none` to `collapse` is a configuration change rather than a migration. `delivery_attempts` is append-only and separate from `notifications` so the Notification stays a single mutable row while its full attempt history remains auditable — the split argued in [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md). `filter` is `JSONB` because the filter language varies per configuration, but every configuration validates it against its matcher's closed attribute set at Subscription-creation time.

```sql
-- Due retries: the background worker's only query, backed by a partial index.
SELECT d.notification_id, d.attempt_no, n.channel, n.rendered
  FROM delivery_attempts d JOIN notifications n ON n.id = d.notification_id
 WHERE d.status = 'RETRY_SCHEDULED' AND d.next_attempt_at <= now()
 ORDER BY d.next_attempt_at LIMIT 500
   FOR UPDATE SKIP LOCKED;

-- Delivery health per Channel: the dashboard every configuration needs.
SELECT n.channel, d.status, count(*)
  FROM delivery_attempts d JOIN notifications n ON n.id = d.notification_id
 WHERE d.attempted_at > now() - INTERVAL '1 hour'
 GROUP BY n.channel, d.status ORDER BY n.channel;
```

`FOR UPDATE SKIP LOCKED` is what allows the retry worker to scale horizontally without a distributed lock, and it is identical across all eleven configurations.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| One engine vs per-domain services | Generic engine | Bespoke per system | Generic for stages 1-3 and 6-9 (plumbing); bespoke strategies for stages 4-5 (the domain) |
| Configuration depth | Flags for everything | Flags for policy, code for matching | Policy in config, matching in code — a threshold index cannot be a flag |
| Schema | One shared schema | Per-system schema | Shared, with unused tables simply unwritten; it makes the observability tooling shared too |
| Guarantee | One strong default | Per-configuration | Per-configuration; forcing at-least-once on a logging framework destroys it |
| Ordering | Global default | Per-configuration scope | Per-configuration; the finest scope satisfying the requirement, always |
| Aggregation | Always on | Per-configuration | Per-configuration; collapsing a transactional Notification hides information the Recipient needs |
| Engine boundary | Own the read path too | Own the write path only | Write path only; read-side models (feed merge, inbox pagination) differ too much to generalise |
| When to fork | Never | When two slots need mutually exclusive implementations | Fork when the *pipeline shape* changes, not when a slot value differs |

Scaling the engine itself follows the stage boundaries: stages 1–3 scale with the Publisher's request path, stage 4 scales with the matcher's own strategy (partition count, index shards, follower-graph fan-out), stages 5–9 scale as stateless workers behind per-Channel queues. Because every stage boundary is a queue or a Topic, the slowest stage is always identifiable from lag alone — which is the operational payoff of a fixed pipeline and the reason to resist collapsing stages for convenience.

## Interview Angle

- Being able to say "this is the same system as X with three slots changed" is the strongest possible framing, and it is only credible if the slots are named. Memorise the fifteen.
- The generic-engine answer must include its limits. Claiming configuration can produce a Kafka implementation or a threshold index is the tell of an unexamined abstraction.
- Expect "would you actually build one engine for all of this?" The defensible answer is yes for the plumbing (persistence, retry, DLQ, idempotency, observability, templating) and no for matching and planning — with the reason being that plumbing bugs are expensive and repetitive while matching is where the domain lives.
- The delivery state machine — including `SUPPRESSED`, `THROTTLED`, and `EXPIRED` as distinct from `DEAD_LETTERED` — is a compact way to demonstrate you have thought about every terminal outcome rather than just success and failure.
- Common wrong answer: designing the generic engine first. Every one of these configurations was derived from a concrete problem; the abstraction is the last step, not the first.

## Key Takeaways

- Nine stages — Ingest, Admit, Persist, Match, Plan, Compose, Deliver, Acknowledge, Recover — are executed by every system in this book; some stages collapse to the identity function, none is skipped.
- A system's identity is a point in a fifteen-slot configuration space, so a new requirement is usually a change of coordinates rather than a new architecture.
- The engine is a Template Method with Strategy-injected stages, a Factory for Channels, Decorators for cross-cutting concerns, and Commands for retry and replay.
- Configuration owns policy: guarantee, ordering scope, idempotency key, retry, DLQ, backpressure, throttling, aggregation, Channel set.
- Code owns matching and planning: a level check, an attribute filter, a follow graph, a consumer-group assignment, a sorted threshold index, or a windowed aggregator.
- One shared schema serves all configurations; unused tables are simply never written, which is why a logging engine on this model is still fast.
- Fork the engine when the pipeline *shape* changes, never merely because a slot value differs — and build the abstraction after the concrete systems, not before.
