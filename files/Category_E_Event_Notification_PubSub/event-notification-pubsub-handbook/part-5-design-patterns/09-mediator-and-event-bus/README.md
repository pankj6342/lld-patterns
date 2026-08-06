# Mediator and Event Bus

> Twelve modules that each need to react to what the other eleven do — how is that wired without 132 references?

**Depends on:** [Observer Pattern](../01-observer-pattern/README.md), [Publish-Subscribe Pattern](../02-publish-subscribe-pattern/README.md), [Command Pattern](../08-command-pattern/README.md), [Part III — Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md), [Part IV — Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
**Used by:** [Circuit Breaker Pattern](../10-circuit-breaker-pattern/README.md)

## Core Idea

Mediator replaces many-to-many references between collaborators with a single hub each collaborator talks to. An in-process Event Bus is the generalised form: collaborators do not reference the hub's other participants, and the hub does not reference a fixed set of collaborators either — it routes by Event type. The bus buys the topology benefit of [Pub-Sub](../02-publish-subscribe-pattern/README.md) without a broker to operate, and it charges for it in traceability, which is the tradeoff this chapter is really about.

## Concept

### The topology argument

Direct wiring between *n* modules that each react to the others grows as *n²*. A hub reduces it to *n*.

```mermaid
flowchart LR
    subgraph Direct["Direct references: n(n-1) edges"]
        A1[Order] <--> B1[Inventory]
        A1 <--> C1[Notification]
        A1 <--> D1[Audit]
        B1 <--> C1
        B1 <--> D1
        C1 <--> D1
    end
    subgraph Hub["Mediator: n edges"]
        A2[Order] --> H[(Event Bus)]
        B2[Inventory] --> H
        C2[Notification] --> H
        D2[Audit] --> H
        H --> A2
        H --> B2
        H --> C2
        H --> D2
    end
```

The count is not the whole story. The more important property is that adding a fifth module changes no existing module — the same property Pub-Sub provides across processes, obtained here inside one deployable unit.

### Mediator and Event Bus are not the same thing

Both centralise interaction; they differ in whether the hub knows the workflow.

| | Mediator (GoF) | Event Bus |
|---|---|---|
| Knows participants | Yes, explicitly, by type | No — only Event types and handler registrations |
| Encodes workflow | Yes; the coordination logic lives in the mediator | No; each handler decides independently |
| Adding a participant | Edit the mediator | Register a handler; hub untouched |
| Readability of the flow | The whole sequence is in one readable class | Distributed across handlers; requires tooling to see |
| Best fit | A multi-step process with ordering and conditional logic | Independent reactions to the same fact |

This distinction resolves the most common architectural mistake in event-driven codebases: using a bus to implement a *workflow*. When step B must happen after step A, and step C only if B succeeded, an Event Bus expresses that as three handlers publishing to each other, and the sequence exists nowhere in readable form. That belongs in an explicit mediator or orchestrator, with the bus reserved for genuinely independent reactions ([Saga and Outbox](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) covers the durable version of that orchestration).

A useful test: if someone asks "what happens when an order is placed?" and the answer requires grepping for handler registrations, the bus is carrying a workflow it should not.

### What the bus must do that Observer does not

An in-process bus sits between Observer and a real broker, and it is worth being exact about what it adds:

| Capability | Observer | In-process Event Bus | External broker |
|---|---|---|---|
| Publisher knows Subscribers | Yes | No | No |
| Type-based routing | No, one subject per listener interface | Yes | Yes, via Topic |
| Async dispatch with bounded queue | No | Yes | Yes |
| Failure isolation per handler | If hand-coded | Built into the bus | Built in |
| Survives restart | No | No | Yes |
| Cross-process | No | No | Yes |
| Backpressure signal | None | Queue depth, rejection policy | Consumer lag |

The bus does not make Delivery durable. Events in a bounded in-memory queue are lost on shutdown. That is acceptable for reactions that can be recomputed or that do not matter after a restart (cache invalidation, metrics), and unacceptable for anything a Recipient will notice — which is why a Notification triggered by a bus Event should be enqueued as a durable [Command](../08-command-pattern/README.md) by its handler, not sent from the handler itself.

### Dispatch policy is the design surface

```mermaid
sequenceDiagram
    participant P as Publisher (request thread)
    participant B as EventBus
    participant Q as Bounded queue
    participant H1 as AuditHandler
    participant H2 as NotificationHandler
    P->>B: publish(OrderPlaced)
    B->>B: resolve handlers by Event type
    B->>Q: offer per-handler tasks
    Q--xB: queue full -> RejectedExecutionException
    Note over B: rejection policy decides:<br/>run on caller (backpressure)<br/>or record and drop
    B-->>P: publish returns immediately
    Q->>H1: execute (isolated)
    Q->>H2: execute (isolated)
    H2->>H2: enqueue durable DeliverNotificationCommand
```

Three decisions define the bus's behaviour:

1. **Sync or async.** Synchronous dispatch keeps the publisher's stack trace intact and its transaction in scope — good for debuggability, bad for latency. Async is the right default for anything doing I/O, with the caveat that transaction context does not propagate.
2. **Queue bounds and rejection policy.** An unbounded queue converts a slow handler into an out-of-memory failure. Bounded plus `CallerRunsPolicy` is crude but effective Backpressure: the publisher slows down, which is the correct outcome.
3. **Handler isolation.** One handler's exception must not prevent others from running, and must be recorded — not swallowed. A bus that logs at DEBUG and continues loses the only evidence that a reaction never happened.

## Model / Design

```mermaid
classDiagram
    class EventBus {
        <<interface>>
        +publish(Object event)
        +register(EventHandler~?~ handler)
    }
    class EventHandler~E~ {
        <<interface>>
        +Class~E~ eventType()
        +handle(E event)
    }
    class LocalEventBus {
        -Map~Class, List~ handlers
        -Executor dispatcher
        -LocalBusDeadLetterStore deadLetters
    }
    class OrderPlacedHandler
    class NotificationHandler
    class AuditHandler
    EventBus <|.. LocalEventBus
    EventHandler <|.. OrderPlacedHandler
    EventHandler <|.. NotificationHandler
    EventHandler <|.. AuditHandler
    LocalEventBus --> EventHandler : routes by eventType()
```

The bus depends on `EventHandler`, and handlers depend on the bus only if they publish. Neither depends on the other's concrete type — the property that makes a modular monolith's modules genuinely separable, and the precondition for later extracting one behind a real Topic.

## Code

```java
package com.handbook.events.bus;

public interface EventHandler<E> {
    Class<E> eventType();
    void handle(E event);
    default String handlerName() { return getClass().getSimpleName(); }
}

public interface EventBus {
    void publish(Object event);
}
```

```java
package com.handbook.events.bus;

@Component
public class LocalEventBus implements EventBus {

    private static final Logger log = LoggerFactory.getLogger(LocalEventBus.class);

    private final Map<Class<?>, List<EventHandler<Object>>> handlers;
    private final Executor dispatcher;
    private final LocalBusDeadLetterStore deadLetters;

    @SuppressWarnings("unchecked")
    public LocalEventBus(List<EventHandler<?>> registered,
                         @Qualifier("busDispatcher") Executor dispatcher,
                         LocalBusDeadLetterStore deadLetters) {
        this.handlers = registered.stream()
                .map(h -> (EventHandler<Object>) h)
                .collect(groupingBy(EventHandler::eventType));
        this.dispatcher = dispatcher;
        this.deadLetters = deadLetters;
    }

    @Override
    public void publish(Object event) {
        var matched = handlers.getOrDefault(event.getClass(), List.of());
        if (matched.isEmpty()) {
            // An Event with no handler is usually a wiring mistake, not a normal condition.
            log.warn("no handler registered for {}", event.getClass().getSimpleName());
            return;
        }
        for (EventHandler<Object> handler : matched) {
            dispatcher.execute(() -> invokeIsolated(handler, event));
        }
    }

    private void invokeIsolated(EventHandler<Object> handler, Object event) {
        try {
            handler.handle(event);
        } catch (RuntimeException ex) {
            // Recorded, not swallowed: an in-process bus still needs somewhere to put failures.
            deadLetters.record(handler.handlerName(), event, ex);
            log.error("handler {} failed for {}", handler.handlerName(),
                    event.getClass().getSimpleName(), ex);
        }
    }
}
```

The dispatcher's configuration is where Backpressure policy is stated, and it deserves to be explicit rather than defaulted:

```java
package com.handbook.events.config;

@Configuration
public class BusConfig {

    @Bean("busDispatcher")
    Executor busDispatcher(MeterRegistry meters) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(2_000);          // bounded: never let a slow handler exhaust heap
        executor.setThreadNamePrefix("bus-");
        // Backpressure: when the queue is full, the publishing thread runs the task itself
        // and therefore slows down. Crude, but it is the correct direction of feedback.
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return ExecutorServiceMetrics.monitor(meters, executor.getThreadPoolExecutor(), "bus");
    }
}
```

A handler that must produce a Notification hands the work to the durable command queue rather than performing Delivery itself:

```java
package com.handbook.events.bus;

@Component
public class OrderPlacedNotificationHandler implements EventHandler<OrderPlaced> {

    private final CommandBus commandBus;

    public OrderPlacedNotificationHandler(CommandBus commandBus) {
        this.commandBus = commandBus;
    }

    @Override
    public Class<OrderPlaced> eventType() {
        return OrderPlaced.class;
    }

    @Override
    public void handle(OrderPlaced event) {
        // The bus is not durable; the Command store is. Cross that boundary immediately.
        commandBus.dispatch(new DeliverNotificationCommand(
                UUID.randomUUID().toString(),
                "order-confirmation:" + event.orderId(),   // idempotency key
                event.orderId(), ChannelType.EMAIL, event.customerEmail(),
                "order-confirmation", Map.of("orderId", event.orderId()), 0));
    }
}
```

Spring's own `ApplicationEventPublisher` plus `@EventListener` is a perfectly good Event Bus and should be preferred over a hand-rolled one unless a specific need — a bounded queue with a named rejection policy, per-handler dead-lettering, per-Event-type dispatch pools — justifies the custom implementation. The custom bus above exists because those three needs are common in notification systems, not because Spring's is inadequate in general.

## Database

An in-process bus is not durable, but its *failures* should be, or a handler that never ran leaves no trace:

```sql
CREATE TABLE local_bus_dead_letters (
    id            UUID PRIMARY KEY,
    handler_name  TEXT NOT NULL,
    event_type    TEXT NOT NULL,
    event_payload JSONB NOT NULL,
    error_class   TEXT NOT NULL,
    error_message TEXT,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    replayed_at   TIMESTAMPTZ
);

CREATE INDEX idx_local_bus_dlq_pending
    ON local_bus_dead_letters(occurred_at DESC)
    WHERE replayed_at IS NULL;
```

This table is what turns "the audit record is mysteriously missing" into a query. It also gives replay a target: the payload plus handler name is enough to reissue exactly the reaction that failed.

## Where not to use an Event Bus

- **For a multi-step workflow with ordering or conditional logic.** Use an explicit mediator or saga orchestrator. A bus scatters the sequence across handlers where no reader can reconstruct it.
- **When the publisher needs the result.** A bus is fire-and-forget. Needing a return value means a direct call or a Command with a result, not an Event.
- **When only one handler will ever exist.** A direct method call is clearer and traceable by the IDE.
- **Across process boundaries.** A `LocalEventBus` cannot reach another JVM. That is a Topic and a broker.
- **When Delivery must be durable.** Bus Events die with the process; handlers must cross into a durable Command store or an outbox before doing anything a Recipient would notice.
- **When the hub starts accumulating conditionals.** A mediator that grows `if (source == X && target == Y)` branches has become a god object; the coordination logic wants decomposition, not a bigger hub.

## Tradeoffs

| Concern | Explicit Mediator | Event Bus | Direct calls |
|---|---|---|---|
| Coupling | Mediator knows all participants | Nothing knows anything but Event types | Every caller knows its callees |
| Workflow readability | Excellent — one class | Poor without tracing tooling | Good, but tangled at scale |
| Adding a reaction | Edit the mediator | Add a handler | Edit the producer |
| Traceability | Straightforward | Needs correlation IDs and a handler registry | Trivial |
| Latency | Synchronous by default | Async, publisher unblocked | Synchronous |
| Durability | None inherent | None inherent | None inherent |
| Failure isolation | Must be hand-coded | Built into the bus | Exceptions propagate to the caller |

The position worth taking: use an Event Bus for independent reactions and an explicit mediator for coordinated sequences, and never let the bus become the place where a business process implicitly lives.

## Interview Angle

- Stating the Mediator/Event Bus distinction precisely — the mediator knows participants and owns the workflow; the bus knows only Event types and owns no workflow — is the differentiating answer.
- The "what happens when an order is placed?" test is a memorable way to argue that workflows do not belong on a bus. Interviewers recognise it as operational experience.
- Bounded queue plus a named rejection policy is the expected answer to "what if a handler is slow?". `CallerRunsPolicy` is defensible because it pushes Backpressure onto the publisher; an unbounded queue is not defensible at all.
- Handlers must cross into a durable store immediately. Volunteering that an in-process bus loses Events on shutdown, and that a Notification handler therefore enqueues a Command rather than sending, shows the durability boundary is understood.
- Recording in-process handler failures to a dead-letter table is a small detail that distinguishes a design intended to be operated from one intended to be demoed.

## Key Takeaways

- An Event Bus is Mediator generalised: it routes by Event type instead of knowing a fixed set of collaborators, collapsing n² wiring to n.
- Use an explicit mediator for coordinated multi-step workflows and the bus only for independent reactions; a bus carrying a workflow makes the sequence unreadable.
- The bus adds type-based routing, async dispatch, and failure isolation over Observer, but adds no durability and cannot cross processes.
- Bound the dispatch queue and choose the rejection policy deliberately; `CallerRunsPolicy` turns queue saturation into Backpressure on the publisher.
- Handlers should immediately hand durable work to a Command store or outbox, because in-flight bus Events do not survive shutdown.
- Persist handler failures — an in-process bus still needs a place to put what it could not process.
