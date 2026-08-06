# In-Process Pub-Sub Library

> What is the minimum machinery that makes Subscription a first-class, runtime-managed concept — and what breaks when the process boundary is crossed?

**Depends on:** [Logging Framework](../01-logging-framework/README.md), [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Part II — Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Part II — Subscription](../../part-2-domain-model/04-subscription/README.md), [Part II — Subscriber and Consumer](../../part-2-domain-model/06-subscriber-and-consumer/README.md), [Part III — Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md), [Part V — Observer Pattern](../../part-5-design-patterns/01-observer-pattern/README.md), [Part V — Publish-Subscribe Pattern](../../part-5-design-patterns/02-publish-subscribe-pattern/README.md), [Part V — Mediator and Event Bus](../../part-5-design-patterns/09-mediator-and-event-bus/README.md)
**Used by:** [Webhook Delivery System](../03-webhook-delivery-system/README.md), [Distributed Event Bus](../07-distributed-event-bus/README.md)

## Core Idea

An in-process event bus adds the Subscription link that [the logging framework](../01-logging-framework/README.md) omitted: Subscribers register and deregister at runtime, against named Topics the Publisher never enumerates. Everything else in the chain stays degenerate — one JVM, one heap, no durability. The chapter's real payoff is the failure catalogue: subscriber exception leakage, slow-subscriber head-of-line blocking, unsubscribe races, reentrant publishing, and memory leaks from forgotten Subscriptions. Each one has a distributed counterpart, which is why the last section walks the exact path from this library to Kafka.

## Concept

### Requirements

| Functional | Detail |
|---|---|
| Named Topics | `publish("order.created", payload)`; Topics created on first use, with optional hierarchical wildcard matching |
| Multiple Subscribers per Topic | Fan-out to all matching Subscriptions |
| Runtime subscribe/unsubscribe | Returns a handle; deregistration is immediate and safe during Delivery |
| Typed payloads | A Subscriber for `OrderCreated` must not receive `PaymentFailed` |
| Failure isolation | One Subscriber throwing must not prevent Delivery to the others |
| Sync and async dispatch | Synchronous within the publisher's transaction, or handed to a pool |
| Optional filtering | Predicate on the Message so a Subscriber sees only what it cares about |
| Observability | Per-Topic publish counts, per-Subscription latency and error counts, queue depth |

Non-functional: publishing to a Topic with no Subscribers must be effectively free; `publish` must never block indefinitely; and the library must not leak memory when a Subscriber is garbage but its Subscription is not.

### Chain instantiation

| Chain link | Instantiation | Strength |
|---|---|---|
| **Event** | A typed immutable payload wrapped in a `Message` envelope with id, Topic, timestamp, and headers | Full |
| **Topic** | String name in a hierarchical namespace (`order.created`, `order.*`) | Full |
| **Subscription** | A live registration object: Topic pattern, handler, filter predicate, executor, error policy, `close()` | Full — this is what the chapter adds |
| **Delivery** | One handler invocation | Full, but in-memory and unrecorded |
| **Acknowledgment** | Normal return from the handler; exception means failure | Present but implicit — there is no separate ack call |
| **Retry / DLQ** | Optional bounded in-memory retry; a `DeadLetterSink` Topic | Weak by default, opt-in per Subscription |
| **Ordering** | Per-Topic FIFO in sync mode; per-partition-key FIFO in async mode | Configuration-dependent |
| **Idempotency** | Not required in sync mode; required once async retry is enabled | Conditional |

The delivery guarantee is **at-most-once** in the default configuration and cannot be improved beyond that without leaving the heap. A process crash between publish and handler invocation loses the Event with no trace. That single sentence is the honest boundary of an in-process bus, and pretending otherwise is the most common design error in this problem.

### Publish flow

```mermaid
flowchart TD
    P["publisher.publish(&quot;order.created&quot;, event)"] --> ENV["Wrap in Message:<br/>id, topic, timestamp, headers"]
    ENV --> RES["Resolve matching Subscriptions<br/>(exact + wildcard, cached)"]
    RES --> EMPTY{"any matches?"}
    EMPTY -- no --> DROP["Increment orphan-publish counter, return"]
    EMPTY -- yes --> LOOP["For each Subscription"]
    LOOP --> FLT{"filter predicate passes?"}
    FLT -- no --> SKIP["Skip, count as filtered"]
    FLT -- yes --> MODE{"Subscription mode"}
    MODE -- SYNC --> INV["Invoke handler on publisher thread<br/>inside try/catch"]
    MODE -- ASYNC --> SUB["Offer to the Subscription's<br/>bounded queue"]
    SUB --> FULL{"queue full?"}
    FULL -- yes --> BP["Backpressure policy:<br/>BLOCK / DROP / CALLER_RUNS"]
    FULL -- no --> WRK["Subscription worker invokes handler"]
    INV --> ERR{"threw?"}
    WRK --> ERR
    ERR -- no --> OK["Record success"]
    ERR -- yes --> POL["ErrorPolicy:<br/>LOG / RETRY(n) / DEAD_LETTER / UNSUBSCRIBE"]
```

The orphan-publish counter matters more than it looks. The characteristic failure of an event bus is not a crash — it is a Publisher emitting to `order.Created` while the Subscriber listens on `order.created`, producing total silence with no error anywhere. A counter for "published to a Topic with zero matching Subscriptions" makes that class of typo visible immediately, and it costs one increment.

### Failure isolation is the whole design

The naïve loop is a `for` over handlers. It has three defects, and each has a name in this book.

```java
// Wrong, in three separate ways.
for (Subscriber s : subscribers.get(topic)) {
    s.onMessage(message);           // 1. an exception aborts the remaining Subscribers
}                                   // 2. a slow Subscriber blocks the publisher and its peers
                                    // 3. concurrent unsubscribe throws ConcurrentModificationException
```

Defect 1 makes Fan-out order-dependent: whichever Subscription happens to be registered first can starve the rest. Defect 2 is head-of-line blocking, the in-process form of [backpressure](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) failure — one handler doing a 3-second HTTP call adds 3 seconds to the publisher's latency and to every downstream Subscriber. Defect 3 is the unsubscribe race.

```mermaid
sequenceDiagram
    participant Pub as Publisher thread
    participant Bus as EventBus
    participant S1 as AuditSubscriber
    participant S2 as SearchIndexSubscriber
    participant S3 as EmailSubscriber
    participant DL as DeadLetterSink
    Pub->>Bus: publish("order.created", msg)
    Bus->>S1: onMessage(msg)
    S1-->>Bus: ok (2 ms)
    Bus->>S2: onMessage(msg)
    S2--xBus: RuntimeException (index unavailable)
    Note over Bus: caught per Subscription;<br/>errorPolicy = DEAD_LETTER
    Bus->>DL: record(subscription=S2, msg, cause)
    Bus->>S3: onMessage(msg)
    S3-->>Bus: ok (1 ms)
    Bus-->>Pub: PublishResult{delivered=2, failed=1, filtered=0}
```

Returning a `PublishResult` rather than `void` is a deliberate departure from the textbook Observer signature. The Publisher usually ignores it, but tests assert on it, and an orchestrating caller that genuinely needs to know whether a critical Subscription succeeded has a way to find out without breaking decoupling.

### Unsubscribe safety and reentrancy

Two correctness problems share one solution.

Unsubscribing during Delivery — a Subscriber that calls `subscription.close()` from inside its own handler, which is common for one-shot listeners — mutates the collection being iterated. Publishing from inside a handler (`OrderCreated` handler publishes `InventoryReserved`) reenters `publish` on the same thread, which with a naïve lock deadlocks and without one corrupts iteration.

The fix is a `CopyOnWriteArrayList` per Topic. Iteration snapshots at loop entry, so mutation during Delivery is invisible to the in-flight Fan-out and takes effect on the next publish. Publishing is read-mostly and subscription churn is rare, so the copy cost on write is irrelevant while the lock-free read path is exactly what the hot path needs. A `synchronized` map plus defensive copying works too but re-allocates on every publish; `ConcurrentHashMap<String, CopyOnWriteArrayList<Subscription>>` is the right structure and the reasoning should be stated, not assumed.

Reentrancy has a second hazard beyond iteration: unbounded recursion. A handler for `a` that publishes `b`, whose handler publishes `a`, produces a stack overflow. A depth counter in a `ThreadLocal`, capped at a configurable limit (8 is generous) and throwing `PublishDepthExceededException`, converts an infinite loop into a diagnosable error naming the Topic cycle.

### Subscription lifecycle

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : subscribe(topic, handler)
    ACTIVE --> PAUSED : pause() — stop delivering, keep registration
    PAUSED --> ACTIVE : resume()
    ACTIVE --> DRAINING : close() with pending async messages
    DRAINING --> CLOSED : queue drained or deadline reached
    ACTIVE --> CLOSED : close() with empty queue
    ACTIVE --> QUARANTINED : consecutive failures exceed threshold
    QUARANTINED --> ACTIVE : circuit half-open probe succeeds
    QUARANTINED --> CLOSED : operator removes it
    CLOSED --> [*]
```

`QUARANTINED` is a [circuit breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md) applied per Subscription. A handler failing on every Message is not merely useless — it burns the dispatch pool and floods the dead-letter sink. Suspending it after *N* consecutive failures, with periodic probes, contains the damage. `DRAINING` matters for async Subscriptions at shutdown: closing while a queue holds 4,000 Messages either drops them silently or blocks forever, and neither is acceptable, so a bounded drain deadline is the answer.

Memory leaks deserve explicit mention because they are the most common production bug in hand-rolled buses. A Subscription holds a strong reference to its handler, and the handler usually captures its enclosing object. A short-lived component that subscribes and never unsubscribes keeps itself and its whole object graph alive forever. Two mitigations: `Subscription implements AutoCloseable` so try-with-resources and Spring's `@PreDestroy` handle the common cases, and an optional weak-reference mode where the Subscription auto-closes once its handler is collected. Weak references are opt-in, never the default — a Subscription silently vanishing because a lambda was not stored anywhere is far more confusing than a leak.

## Model / Design

```mermaid
classDiagram
    class EventBus {
        <<interface>>
        +publish(String, Object) PublishResult
        +publish(Message) PublishResult
        +subscribe(SubscriptionSpec) Subscription
    }
    class InMemoryEventBus {
        -ConcurrentHashMap~String, CopyOnWriteArrayList~Subscription~~ byTopic
        -TopicMatcher matcher
        -DeadLetterSink deadLetters
        -ThreadLocal~Integer~ depth
        +publish(Message) PublishResult
    }
    class Message {
        <<record>>
        +UUID id
        +String topic
        +Instant publishedAt
        +String partitionKey
        +Map~String,String~ headers
        +Object payload
    }
    class SubscriptionSpec {
        <<record>>
        +String topicPattern
        +Class~?~ payloadType
        +Consumer~Message~ handler
        +Predicate~Message~ filter
        +DispatchMode mode
        +ErrorPolicy errorPolicy
        +int queueCapacity
        +BackpressurePolicy backpressure
    }
    class Subscription {
        <<interface>>
        +String id()
        +String topicPattern()
        +SubscriptionStatus status()
        +deliver(Message)
        +pause()
        +resume()
        +close()
    }
    class AsyncSubscription {
        -BlockingQueue~Message~ queue
        -ExecutorService worker
        -AtomicInteger consecutiveFailures
    }
    class DeadLetterSink {
        <<interface>>
        +record(Subscription, Message, Throwable)
    }
    EventBus <|.. InMemoryEventBus
    Subscription <|.. SyncSubscription
    Subscription <|.. AsyncSubscription
    InMemoryEventBus --> Subscription
    InMemoryEventBus --> DeadLetterSink
    InMemoryEventBus --> Message
    Subscription --> SubscriptionSpec
```

### Topic matching

Exact-match Topics are a `ConcurrentHashMap` lookup and need no more thought. Wildcards (`order.*` matching `order.created` and `order.cancelled`; `order.#` matching any depth) require walking segments, which is too expensive per publish. The resolution is a two-tier structure: a direct map for exact Subscriptions, plus a small list of wildcard Subscriptions, with the *union* memoized per concrete Topic name in a bounded cache invalidated on any subscription change. Concrete Topic names are a small, stable set in practice, so the cache hits essentially always and the wildcard walk happens once per new Topic name.

The cache must be bounded. A Publisher generating Topic names from user input (`user.7f3a91.updated`) with an unbounded cache creates a memory leak that looks exactly like the Subscription leak but is caused by the Publisher. A `LinkedHashMap` in LRU mode with a few thousand entries is sufficient.

### Concurrency model

| Concern | Mechanism | Rationale |
|---|---|---|
| Topic registry | `ConcurrentHashMap<String, CopyOnWriteArrayList<Subscription>>` | Lock-free reads on the publish path |
| Iteration during unsubscribe | COW snapshot semantics | No `ConcurrentModificationException`, no lock held across handler calls |
| Sync dispatch | Publisher's own thread | Preserves the publisher's transaction and thread context |
| Async dispatch | One bounded queue + single worker per Subscription | Per-Subscription FIFO Ordering and per-Subscription isolation |
| Shared pool alternative | One `ThreadPoolExecutor` for all Subscriptions | Cheaper, but loses Ordering and lets one Subscription starve others |
| Reentrancy | `ThreadLocal<Integer>` depth counter with a cap | Turns publish cycles into a named exception |
| Quarantine | `AtomicInteger` consecutive-failure count per Subscription | Contains a permanently broken handler |
| Metrics | Per-Subscription `LongAdder` counters | Contended increments must not become the bottleneck |

The per-Subscription-queue choice is the important one, and it costs a thread per async Subscription. That is affordable at tens of Subscriptions and wasteful at thousands — where virtual threads (`Executors.newVirtualThreadPerTaskExecutor()` on Java 21) make the per-Subscription worker essentially free, since the worker is I/O-blocked most of its life. That is a genuine reason to prefer the per-Subscription model on a modern JVM rather than falling back to a shared pool.

Never hold a lock while invoking a handler. A handler that publishes, subscribes, or blocks on another lock while the bus holds its own lock is a textbook deadlock, and it is why the design is built on COW snapshots rather than a guarded critical section.

### The synchronous-versus-asynchronous decision

This is not a performance preference — it changes transactional semantics.

Synchronous dispatch runs the handler in the Publisher's thread and therefore inside the Publisher's transaction. A handler that writes to the database commits or rolls back atomically with the Event's cause, which is exactly right for maintaining a read model. It is exactly wrong for sending an email, because the send cannot be rolled back and a later rollback produces a Notification about something that never happened.

Asynchronous dispatch decouples latency but places the handler outside the transaction, so it may run before the Publisher's transaction commits and observe stale data. Spring's `@TransactionalEventListener(phase = AFTER_COMMIT)` exists precisely for this and is the correct default for any handler with external side effects. When the Event must survive a crash between commit and Delivery, the in-process bus is insufficient and the [Outbox pattern](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) is required — the bus publishes from the outbox poller rather than from the transaction.

## Code

```java
package com.handbook.events.bus;

public record Message(
        UUID id,
        String topic,
        Instant publishedAt,
        String partitionKey,
        Map<String, String> headers,
        Object payload
) {
    public static Message of(String topic, Object payload) {
        return new Message(UUID.randomUUID(), topic, Instant.now(), null, Map.of(), payload);
    }

    @SuppressWarnings("unchecked")
    public <T> T payloadAs(Class<T> type) {
        if (!type.isInstance(payload)) {
            throw new PayloadTypeMismatchException(topic, type, payload.getClass());
        }
        return (T) payload;
    }
}

public enum DispatchMode { SYNC, ASYNC }
public enum BackpressurePolicy { BLOCK, DROP_NEWEST, CALLER_RUNS }

public sealed interface ErrorPolicy {
    record LogOnly() implements ErrorPolicy { }
    record RetryThenDeadLetter(int maxAttempts, Duration initialBackoff) implements ErrorPolicy { }
    record DeadLetterImmediately() implements ErrorPolicy { }
    record QuarantineAfter(int consecutiveFailures) implements ErrorPolicy { }
}
```

```java
public interface EventBus {
    PublishResult publish(Message message);
    Subscription subscribe(SubscriptionSpec spec);

    default PublishResult publish(String topic, Object payload) {
        return publish(Message.of(topic, payload));
    }
}

public record PublishResult(int delivered, int failed, int filtered, List<String> failedSubscriptionIds) {
    public boolean fullyDelivered() { return failed == 0; }
}

public interface Subscription extends AutoCloseable {
    String id();
    String topicPattern();
    SubscriptionStatus status();
    void deliver(Message message);
    void pause();
    void resume();
    @Override void close();
}
```

```java
@Component
public final class InMemoryEventBus implements EventBus {

    private static final int MAX_PUBLISH_DEPTH = 8;

    private final ConcurrentMap<String, CopyOnWriteArrayList<Subscription>> exact = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Subscription> wildcards = new CopyOnWriteArrayList<>();
    private final TopicMatchCache matchCache;
    private final DeadLetterSink deadLetters;
    private final BusMetrics metrics;
    private final ThreadLocal<Integer> depth = ThreadLocal.withInitial(() -> 0);

    @Override
    public PublishResult publish(Message message) {
        int current = depth.get();
        if (current >= MAX_PUBLISH_DEPTH) {
            throw new PublishDepthExceededException(message.topic(), MAX_PUBLISH_DEPTH);
        }
        List<Subscription> targets = matchCache.resolve(message.topic(), exact, wildcards);
        if (targets.isEmpty()) {
            metrics.orphanPublish(message.topic());   // makes topic-name typos visible
            return new PublishResult(0, 0, 0, List.of());
        }

        depth.set(current + 1);
        try {
            int delivered = 0, failed = 0, filtered = 0;
            List<String> failedIds = new ArrayList<>();
            for (Subscription sub : targets) {          // COW snapshot: unsubscribe-safe
                if (sub.status() != SubscriptionStatus.ACTIVE) { continue; }
                try {
                    sub.deliver(message);               // may enqueue (ASYNC) or invoke (SYNC)
                    delivered++;
                } catch (FilteredOutException e) {
                    filtered++;
                } catch (RuntimeException e) {
                    failed++;
                    failedIds.add(sub.id());            // isolation: peers still get the Message
                }
            }
            return new PublishResult(delivered, failed, filtered, List.copyOf(failedIds));
        } finally {
            depth.set(current);
        }
    }

    @Override
    public Subscription subscribe(SubscriptionSpec spec) {
        Subscription sub = spec.mode() == DispatchMode.SYNC
                ? new SyncSubscription(spec, deadLetters, metrics, this::unregister)
                : new AsyncSubscription(spec, deadLetters, metrics, this::unregister);
        if (TopicPatterns.isWildcard(spec.topicPattern())) {
            wildcards.add(sub);
        } else {
            exact.computeIfAbsent(spec.topicPattern(), k -> new CopyOnWriteArrayList<>()).add(sub);
        }
        matchCache.invalidate();
        return sub;
    }
}
```

The async Subscription is where Ordering, backpressure, and quarantine live:

```java
final class AsyncSubscription implements Subscription {

    private final SubscriptionSpec spec;
    private final BlockingQueue<Message> queue;
    private final ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile SubscriptionStatus status = SubscriptionStatus.ACTIVE;

    @Override
    public void deliver(Message message) {
        if (!spec.filter().test(message)) {
            throw FilteredOutException.INSTANCE;
        }
        switch (spec.backpressure()) {
            case DROP_NEWEST -> { if (!queue.offer(message)) metrics.dropped(id()); }
            case CALLER_RUNS -> { if (!queue.offer(message)) invoke(message); }
            case BLOCK -> {
                try { queue.put(message); }            // publisher slows down: real backpressure
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private void invoke(Message message) {
        try {
            spec.handler().accept(message);
            consecutiveFailures.set(0);
        } catch (RuntimeException e) {
            handleFailure(message, e);
        }
    }

    private void handleFailure(Message message, RuntimeException e) {
        int failures = consecutiveFailures.incrementAndGet();
        switch (spec.errorPolicy()) {
            case ErrorPolicy.LogOnly ignored -> metrics.handlerError(id(), e);
            case ErrorPolicy.DeadLetterImmediately ignored -> deadLetters.record(this, message, e);
            case ErrorPolicy.RetryThenDeadLetter r -> {
                if (!RetryRunner.retry(r, () -> spec.handler().accept(message))) {
                    deadLetters.record(this, message, e);
                }
            }
            case ErrorPolicy.QuarantineAfter q -> {
                deadLetters.record(this, message, e);
                if (failures >= q.consecutiveFailures()) {
                    status = SubscriptionStatus.QUARANTINED;
                    metrics.quarantined(id());
                }
            }
        }
    }
}
```

Retry here is bounded and in-memory, and that limitation must be stated rather than hidden: a `RetryThenDeadLetter` policy that survives a JVM restart does not exist in this design, because there is nowhere durable to keep the pending Message. Durable retry is what [Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) requires and what an in-process bus structurally cannot give.

Registration through Spring, so handlers are declared rather than wired by hand:

```java
@Component
class OrderProjectionSubscriber {

    private final Subscription subscription;

    OrderProjectionSubscriber(EventBus bus, OrderReadModel readModel) {
        this.subscription = bus.subscribe(new SubscriptionSpec(
                "order.*",
                OrderEvent.class,
                msg -> readModel.apply(msg.payloadAs(OrderEvent.class)),
                msg -> true,
                DispatchMode.SYNC,                       // same transaction as the writer
                new ErrorPolicy.LogOnly(),
                0, BackpressurePolicy.BLOCK));
    }

    @PreDestroy
    void stop() { subscription.close(); }                // the leak guard
}
```

## Database

An in-process bus has no persistent state on the happy path — Messages live in the heap and die with the process. Two things are worth persisting: dead letters, because losing the record of a failed Delivery defeats the purpose of catching the exception; and Subscription configuration, when Subscriptions are operator-managed rather than code-declared.

```sql
CREATE TABLE bus_dead_letters (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    subscription_id     TEXT NOT NULL,
    topic               TEXT NOT NULL,
    message_id          UUID NOT NULL,
    partition_key       TEXT,
    payload             JSONB NOT NULL,
    headers             JSONB NOT NULL DEFAULT '{}'::jsonb,
    attempts            INT  NOT NULL DEFAULT 1,
    error_class         TEXT NOT NULL,
    error_message       TEXT,
    stack_trace         TEXT,
    status              VARCHAR(16) NOT NULL DEFAULT 'OPEN'
                            CHECK (status IN ('OPEN','REPLAYED','DISCARDED')),
    published_at        TIMESTAMPTZ NOT NULL,
    dead_lettered_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    replayed_at         TIMESTAMPTZ,
    UNIQUE (subscription_id, message_id)
) PARTITION BY RANGE (dead_lettered_at);

CREATE TABLE bus_dead_letters_2026_08 PARTITION OF bus_dead_letters
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

-- "What is broken right now, and for which Subscription?"
CREATE INDEX idx_dlq_open ON bus_dead_letters (subscription_id, dead_lettered_at DESC)
    WHERE status = 'OPEN';

-- Grouping by failure signature during triage.
CREATE INDEX idx_dlq_error_class ON bus_dead_letters (topic, error_class, dead_lettered_at DESC);

CREATE TABLE bus_subscriptions (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    subscription_key TEXT NOT NULL,
    topic_pattern    TEXT NOT NULL,
    handler_bean     TEXT NOT NULL,
    dispatch_mode    VARCHAR(8) NOT NULL CHECK (dispatch_mode IN ('SYNC','ASYNC')),
    queue_capacity   INT  NOT NULL DEFAULT 1000 CHECK (queue_capacity >= 0),
    backpressure     VARCHAR(16) NOT NULL
                         CHECK (backpressure IN ('BLOCK','DROP_NEWEST','CALLER_RUNS')),
    error_policy     JSONB NOT NULL,
    filter_expr      TEXT,
    status           VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'
                         CHECK (status IN ('ACTIVE','PAUSED','QUARANTINED','CLOSED')),
    version          INT NOT NULL DEFAULT 1,
    deleted_at       TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (subscription_key)
);
```

The `UNIQUE (subscription_id, message_id)` constraint on dead letters is the Deduplication guard for a replay loop: replaying a dead letter that fails again must update the existing row's `attempts` rather than accumulate a new row per replay, or a persistently broken handler fills the table.

```sql
-- Replay candidates: open dead letters for a Subscription, oldest first,
-- claimed by a single replay worker.
SELECT id, topic, payload, headers
FROM   bus_dead_letters
WHERE  subscription_id = $1 AND status = 'OPEN'
ORDER BY published_at
FOR UPDATE SKIP LOCKED
LIMIT 100;
```

Replay must preserve `published_at` ordering, not `dead_lettered_at` ordering. Two Messages that failed out of order still have to reach the handler in their original sequence, or the read model the handler maintains ends up reflecting the older Event.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Registry structure | `synchronized` map + defensive copy | `ConcurrentHashMap` + `CopyOnWriteArrayList` | COW. Lock-free publish, unsubscribe-safe iteration, no lock held across handler calls |
| Dispatch default | Async everywhere | Sync, async opt-in per Subscription | Sync default. Async silently breaks transactional handlers |
| Async threading | One shared pool | One bounded queue + worker per Subscription | Per-Subscription. Preserves Ordering and prevents cross-Subscription starvation; virtual threads make it cheap |
| Queue bound | Unbounded | Bounded + explicit policy | Bounded. Unbounded converts a burst into an OOM |
| Failure handling | Propagate to Publisher | Catch per Subscription, aggregate into `PublishResult` | Catch. Fan-out must not be order-dependent |
| `publish` return | `void` | `PublishResult` | `PublishResult`. Costs nothing, makes tests and critical paths possible |
| Payload typing | `Object` everywhere | Declared type + checked cast | Declared type. A wrong-type Delivery should fail at the boundary, not deep in a handler |
| Topic matching | Walk segments per publish | Two-tier + bounded memoized union | Memoize, and bound the cache — dynamic Topic names otherwise leak |
| Subscriber references | Strong | Weak | Strong, with `AutoCloseable` and `@PreDestroy`. Weak refs make Subscriptions vanish mysteriously |
| Reentrant publish | Allow freely | Depth-capped | Cap it. An unbounded cycle is a stack overflow with an unreadable trace |
| Durable retry | Emulate in memory | Do not offer it | Do not offer it. In-memory retry that claims durability is a lie the first crash exposes |

### Scaling — and the exact path to Kafka

An in-process bus scales until one of three walls is hit, and each wall corresponds to a specific Kafka mechanism. This mapping is the most useful thing to carry out of this chapter.

| Wall | Symptom | In-process patch | Distributed answer |
|---|---|---|---|
| Durability | Process crash loses in-flight Messages | None possible | Replicated append-only log on disk; producer `acks=all` |
| Cross-process fan-out | Two JVMs cannot see each other's Topics | None possible | Broker as a network service ([Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md)) |
| Replay | A new Subscriber cannot see past Events | None possible | Retained log + consumer offsets; the log *is* the store |
| Throughput on one Topic | One worker per Subscription saturates | Shard the handler manually | Partitions, one consumer per partition per group |
| Ordering under parallelism | Parallel handlers reorder | Route by `partitionKey` to N single-threaded workers | Partition by key; Ordering guaranteed per partition only |
| Slow Subscriber | Queue fills, publisher blocks or drops | Backpressure policy | Consumer lag; the Subscriber falls behind without affecting the Publisher at all |
| Competing consumers | Not expressible | Not expressible | Consumer groups: one Message to one member per group |

The step-by-step evolution is worth stating as a sequence, because each step is small and each one is a real product decision. First, `partitionKey` on `Message` — already present in the model above — and route to one of *N* single-threaded workers by `hash(key) % N`. That is a partition, and it is where Ordering-versus-parallelism becomes the tradeoff described in [Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md). Second, replace the in-memory queue with an append-only file per partition and give each Subscription a stored offset instead of a queue; the Subscription becomes a cursor, and replay becomes "reset the offset." Third, move that file behind a network process; `publish` becomes an RPC and Delivery becomes a fetch, which is the [pull model](../../part-3-architecture/03-push-vs-pull-delivery/README.md). Fourth, replicate the file across nodes and the producer must now choose an ack level, which is where [delivery guarantees](../../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md) stop being free. Fifth, group Subscriptions so a partition is assigned to exactly one member, which yields competing consumers and rebalancing.

At the end of those five steps the system is Kafka, and its mechanics are covered in [Kafka, SQS, and Redis Pub-Sub Mechanics](../../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) and built out fully in [Distributed Event Bus](../07-distributed-event-bus/README.md). The important insight is that the *domain model does not change* — Topic, Subscription, Delivery, Acknowledgment, DLQ, Ordering are the same nouns. What changes is that the Subscription becomes a durable cursor rather than a live object reference, and Acknowledgment becomes an explicit offset commit rather than a normal method return.

### Extensions

A `@Subscribe`-annotated method scanner (`BeanPostProcessor` collecting annotated methods into `SubscriptionSpec`s) removes the constructor boilerplate and is the first thing to add. A transactional-outbox bridge — a Subscription whose handler writes to an outbox table so Events escape the process reliably — is the second, and is the honest answer to "make this durable" without pretending the in-heap queue can be. Beyond that: a request/reply overlay (publish with a correlation id, await a response on a reply Topic) turns the bus into a mediator; and a recording bus that captures every published Message during tests makes event-driven code assertable without mocking every Subscriber.

## Interview Angle

- Write the failure-isolating loop, not the naïve one, and name the three defects of the naïve version explicitly: exception leakage, head-of-line blocking, and the unsubscribe race. Naming them earns more than fixing them silently.
- `CopyOnWriteArrayList` with the reason ("iteration snapshot makes unsubscribe-during-delivery safe without holding a lock across a handler call") is a short, high-signal answer to a question interviewers ask deliberately.
- The sync-versus-async question is transactional, not performance-related. A candidate who says "async so it's fast" has missed that the handler now runs outside the Publisher's transaction and may see uncommitted or rolled-back state.
- State the guarantee unprompted: at-most-once, lost on crash, and unfixable without leaving the heap. Then name the [Outbox pattern](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) as the bridge.
- For "how does this become Kafka," walk the five-step evolution — partition key, append-only log with offsets, network boundary, replication with ack levels, consumer groups — rather than reciting Kafka's feature list. The point is that Subscription becomes a durable cursor.
- The Subscription memory leak (strong reference to a handler capturing its enclosing bean) is rarely volunteered and immediately signals production experience.

## Key Takeaways

- An in-process bus adds the Subscription link as a live, runtime-managed object; Delivery is a method call, Acknowledgment is a normal return, and the guarantee is at-most-once with no recovery from a crash.
- `ConcurrentHashMap<String, CopyOnWriteArrayList<Subscription>>` gives lock-free publishing and unsubscribe-safe iteration. Never hold a lock while invoking a handler.
- Every Subscriber invocation is individually wrapped; Fan-out that aborts on the first exception is order-dependent and therefore wrong.
- Synchronous dispatch keeps handlers inside the Publisher's transaction — correct for read models, wrong for external side effects. Async dispatch inverts both.
- One bounded queue and worker per async Subscription preserves per-Subscription Ordering and isolation; virtual threads make the thread cost negligible on Java 21.
- Cap reentrant publish depth, bound the Topic-match cache, and close Subscriptions in `@PreDestroy` — three leaks that only appear in production.
- Count publishes to Topics with zero matching Subscriptions; it is the cheapest possible detector for the most common bug in the system.
- The path to Kafka is five concrete steps — partition key, durable log with offsets, network boundary, replication with ack levels, consumer groups — and the domain vocabulary survives all five unchanged.
- Next: [Webhook Delivery System](../03-webhook-delivery-system/README.md) crosses the process boundary and restores the entire chain — durable Subscriptions, real Acknowledgments, Retry with backoff, and a DLQ.
