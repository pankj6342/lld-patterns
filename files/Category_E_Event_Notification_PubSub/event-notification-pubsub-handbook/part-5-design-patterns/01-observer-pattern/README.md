# Observer Pattern

> When a Publisher holds direct references to its Subscribers, what exactly is being traded away?

**Depends on:** [Part II — Event](../../part-2-domain-model/02-event/README.md), [Part II — Publisher](../../part-2-domain-model/05-publisher/README.md), [Part II — Subscriber and Consumer](../../part-2-domain-model/06-subscriber-and-consumer/README.md), [Part I — Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md)
**Used by:** [Publish-Subscribe Pattern](../02-publish-subscribe-pattern/README.md), [Mediator and Event Bus](../09-mediator-and-event-bus/README.md)

## Core Idea

Observer is the minimum viable Fan-out mechanism: a subject keeps a list of Subscriber references and calls each one directly when its state changes. It buys decoupling of *behaviour* (the subject does not know what Subscribers do) but not decoupling of *identity* (the subject holds a reference to every Subscriber, in its own memory, in its own process). Every heavier mechanism in this book — topic-mediated pub-sub, brokers, durable Subscriptions, retry and DLQ — exists because that single reference list is inadequate the moment durability, isolation, or process boundaries enter the picture.

## Concept

### The shape

The subject owns a mutable collection of listener references and iterates it on every state change. Registration is a method call; deregistration is a method call; both mutate in-process memory and leave no trace anywhere else.

```mermaid
classDiagram
    class AvailabilityMonitor {
        -List~AvailabilityListener~ listeners
        +register(AvailabilityListener)
        +deregister(AvailabilityListener)
        +markAvailable(ItemId)
    }
    class AvailabilityListener {
        <<interface>>
        +onItemAvailable(ItemAvailable)
    }
    class WaitlistNotifier
    class SearchIndexUpdater
    class AuditRecorder
    AvailabilityMonitor --> AvailabilityListener : notifies
    AvailabilityListener <|.. WaitlistNotifier
    AvailabilityListener <|.. SearchIndexUpdater
    AvailabilityListener <|.. AuditRecorder
```

`AvailabilityMonitor` compiles without knowing that `WaitlistNotifier` exists. Adding a fourth reaction requires no change to the monitor. That is the entire benefit, and it is a real one — it is why Observer survived from 1994 GUI toolkits into every modern framework.

### What Observer does *not* give

Compare Observer against the causal chain from [ARCHITECTURE.md](../../ARCHITECTURE.md) — Event → Topic → Subscription → Delivery → Acknowledgment → Retry/DLQ:

| Chain link | Observer's version |
|---|---|
| Event | A plain object passed as a method argument |
| Topic | Absent — the subject *is* the topic, and there is exactly one |
| Subscription | An in-memory reference in a `List`, lost on restart |
| Delivery | A synchronous method call on the publishing thread |
| Acknowledgment | Implicit: "the method returned without throwing" |
| Retry / DLQ | Absent |

The Delivery Guarantee is therefore at-most-once, and weaker than the phrase suggests: if the process dies mid-iteration, some Subscribers ran and others never will, with no record of which. There is no Subscription entity to resume from, because the Subscription was never durable.

### Synchronous invocation is the sharp edge

Because Delivery is a direct call, the publishing thread pays the cost of every Subscriber. Three consequences follow, and all three are what actually breaks Observer in production systems:

1. **Latency accumulates.** A subject with five listeners, one of which makes an HTTP call to an SMS gateway, has just made the publishing operation depend on a third-party network round-trip.
2. **Failures propagate.** An unhandled exception in listener #2 prevents listeners #3, #4, #5 from ever seeing the Event. The naive `listeners.forEach(l -> l.onEvent(e))` is a correctness bug in a Fan-out context, not a style issue.
3. **Transaction scope leaks.** If the subject is inside a database transaction, so is every listener. A listener that sends an Email inside that transaction will send it even when the transaction later rolls back — the classic "notification for an order that does not exist" bug.

### Failure isolation is mandatory, not optional

The correct Observer loop isolates each listener. This mirrors the seed pub-sub pseudocode's `try/catch` around each subscriber call, and it is the single most commonly omitted line in interview answers.

```mermaid
sequenceDiagram
    participant P as Publisher thread
    participant S as AvailabilityMonitor
    participant L1 as WaitlistNotifier
    participant L2 as SearchIndexUpdater
    P->>S: markAvailable(itemId)
    S->>L1: onItemAvailable(event)
    L1--xS: throws RuntimeException
    Note over S: caught and recorded,<br/>iteration continues
    S->>L2: onItemAvailable(event)
    L2-->>S: returns (implicit ack)
    S-->>P: markAvailable returns
```

Isolation converts a total Fan-out failure into a partial one — which is progress, but note what is still missing: the failed listener's Event is simply gone. There is nowhere to put it. That absence is precisely what [Retries, Backoff, and Dead Letter Queues](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) exists to fix, and it cannot be fixed inside Observer without inventing a durable Subscription — at which point the pattern has become [Publish-Subscribe](../02-publish-subscribe-pattern/README.md).

## Model / Design

Keep the subject's contract narrow: register, deregister, and one publish method. Resist adding filtering, priorities, or ordering guarantees to a plain Observer — each of those is a signal that a real Subscription entity is required.

```mermaid
flowchart TD
    A[State change in subject] --> B{listeners empty?}
    B -- yes --> C[Return, no work]
    B -- no --> D[Snapshot listener list]
    D --> E[For each listener: invoke in try/catch]
    E --> F[Record per-listener failure]
    F --> G[Return to caller]
```

The snapshot step matters: a listener that deregisters itself during notification would otherwise throw `ConcurrentModificationException`. `CopyOnWriteArrayList` makes the snapshot implicit and is the right default for a listener list — writes (registration) are rare, reads (notification) are hot.

## Code

```java
package com.handbook.events.observer;

public interface AvailabilityListener {
    void onItemAvailable(ItemAvailable event);
}

public record ItemAvailable(String eventId, String itemId, Instant occurredAt) {}
```

```java
package com.handbook.events.observer;

public class AvailabilityMonitor {

    private final List<AvailabilityListener> listeners = new CopyOnWriteArrayList<>();
    private static final Logger log = LoggerFactory.getLogger(AvailabilityMonitor.class);

    public void register(AvailabilityListener listener) {
        listeners.add(listener);
    }

    public void deregister(AvailabilityListener listener) {
        listeners.remove(listener);
    }

    public void markAvailable(String itemId) {
        var event = new ItemAvailable(UUID.randomUUID().toString(), itemId, Instant.now());
        for (AvailabilityListener listener : listeners) {
            try {
                listener.onItemAvailable(event);
            } catch (RuntimeException ex) {
                // Isolate: one failing listener must not starve the rest of the fan-out.
                log.warn("listener {} failed for event {}", listener.getClass().getSimpleName(),
                        event.eventId(), ex);
            }
        }
    }
}
```

Spring provides Observer as infrastructure, and using it is preferable to hand-rolling a listener list inside domain objects, because it also solves the transaction-scope problem:

```java
package com.handbook.events.observer;

@Service
public class InventoryService {

    private final ApplicationEventPublisher publisher;

    public InventoryService(ApplicationEventPublisher publisher) {
        this.publisher = publisher;
    }

    @Transactional
    public void restock(String itemId, int quantity) {
        // ... mutate inventory state ...
        publisher.publishEvent(new ItemAvailable(UUID.randomUUID().toString(), itemId, Instant.now()));
    }
}

@Component
class WaitlistNotifier {

    // AFTER_COMMIT: the Event is only observed if the producing transaction actually committed.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void on(ItemAvailable event) {
        // enqueue Notification work; do not perform channel I/O on this thread
    }
}
```

Two deliberate choices here. `@TransactionalEventListener(AFTER_COMMIT)` prevents the rolled-back-but-notified bug. And the listener *enqueues* rather than sending: channel I/O belongs on a worker ([Background Workers and Scaling](../../part-3-architecture/10-background-workers-and-scaling/README.md)), not on the thread that published the Event.

## Where not to use Observer

- **Across process boundaries.** A reference list cannot span JVMs. Any cross-service Fan-out needs a Topic and a broker ([Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md)).
- **When Delivery must survive a restart.** Observer has no durable Subscription and no Acknowledgment, so a crash loses in-flight Fan-out irrecoverably.
- **When one Subscriber is slow.** Synchronous Fan-out makes the slowest listener the publishing latency. Async dispatch is possible but immediately raises Backpressure and ordering questions that Observer has no vocabulary for.
- **Large Fan-out.** Iterating tens of thousands of listeners on the publishing thread is a stall, not a Fan-out strategy; see [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md).
- **When Subscribers must be configured at runtime by users.** User-configurable interest is a Subscription record in a database, not a `register()` call in application startup code.

## Tradeoffs

| Concern | Observer | Durable pub-sub ([Ch. 2](../02-publish-subscribe-pattern/README.md)) |
|---|---|---|
| Coupling | Subject holds Subscriber references | Neither side knows the other; only the Topic name is shared |
| Subscription lifetime | Process lifetime | Durable, survives restart |
| Delivery Guarantee | At-most-once, partial on crash | At-least-once with Acknowledgment and Retry |
| Latency cost | Paid by the publishing thread | Paid by consumers, absorbed by the broker |
| Operational complexity | Zero infrastructure | Broker to run, monitor, and scale |
| Debuggability | A stack trace shows the whole flow | Requires correlation IDs across processes |

The honest position: Observer is correct for in-process, best-effort reactions within a single deployable unit, and wrong for everything else. Its value in this book is as the baseline that makes the cost of every subsequent mechanism legible.

## Interview Angle

- The `try/catch` inside the notification loop is the discriminating detail. Candidates who write `listeners.forEach(l -> l.onEvent(e))` and move on have not thought about Fan-out failure isolation.
- Asked "how would you make this reliable?", the correct move is to name what Observer lacks — durable Subscription, Acknowledgment, Retry — rather than bolting a thread pool onto the loop. A thread pool fixes latency, not reliability.
- Mentioning `CopyOnWriteArrayList` (or an explicit snapshot) shows awareness of listener self-deregistration during notification.
- Naming the transaction-boundary problem unprompted (`AFTER_COMMIT`) is a strong senior signal; it is a bug that reaches production in most systems at least once.

## Key Takeaways

- Observer decouples behaviour but not identity: the subject still holds a direct reference to every Subscriber, in-process and non-durable.
- Its Delivery Guarantee is at-most-once, and a crash mid-Fan-out leaves an unrecoverable partial state because no Subscription or Acknowledgment record exists.
- Isolate every listener invocation in a try/catch; unisolated Fan-out turns one bad Subscriber into a total delivery failure.
- Publish after commit, and never perform Channel I/O on the publishing thread.
- Reach for a Topic and a broker when Delivery must cross processes, survive restarts, or be configured by users at runtime.
