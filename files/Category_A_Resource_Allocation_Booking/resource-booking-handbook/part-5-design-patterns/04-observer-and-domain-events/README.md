# Observer and Domain Events

> The pattern-level name for the mechanism underlying Part II's state-machine coupling table and Part III's event-driven architecture.

**Depends on:** [Part II — State Machines](../../part-2-domain-model/12-state-machines/README.md), [Part III — Event-Driven Architecture and CQRS](../../part-3-architecture/04-event-driven-architecture-and-cqrs/README.md)
**Used by:** [Command Pattern](../05-command-pattern/README.md), all case studies

## Core Idea

The Observer pattern lets an object (the subject) notify a set of dependents (observers) of state changes without knowing who or how many observers exist. Domain Events, as used throughout Parts II-IV of this book, are Observer applied at the architectural level: a `PaymentSucceeded` event is published, and Invoice, Reservation, and Notification each independently observe and react — this chapter names the in-process pattern and shows exactly how it scales up to the distributed, event-bus version already covered.

## Concept

### In-process Observer

```java
public interface ReservationObserver {
    void onConfirmed(Reservation reservation);
    void onCancelled(Reservation reservation, CancellationResult result);
}

public class Reservation {
    private final List<ReservationObserver> observers = new ArrayList<>();

    public void confirm() {
        this.status = ReservationStatus.CONFIRMED;
        observers.forEach(o -> o.onConfirmed(this));
    }
}
```

This works fine within a single process/module, but couples `Reservation` to a specific `ReservationObserver` interface, and every new kind of reaction requires implementing that interface — brittle compared to the more general domain-event approach already used since Part II.

### Domain events: the more general, decoupled version

```java
public abstract class DomainEvent {
    public final Instant occurredAt = Instant.now();
}
public record ReservationConfirmed(ReservationId reservationId) extends DomainEvent {}

public class Reservation {
    private final List<DomainEvent> pendingEvents = new ArrayList<>();

    public void confirm() {
        this.status = ReservationStatus.CONFIRMED;
        pendingEvents.add(new ReservationConfirmed(this.id));
        // application layer collects pendingEvents after save() and publishes them
        // (via the outbox pattern, Part IV Ch. 5, for durability)
    }
}
```

The difference from raw Observer is meaningful: `Reservation` doesn't hold references to observers at all — it just records that something happened. The application layer (or, in a distributed system, the outbox relay) is responsible for publishing, and any number of unrelated consumers (Invoice, Notification, Search indexer) can subscribe without `Reservation` ever knowing they exist. This is the same shift Part III, Chapter 4 made from direct service calls to an event bus, now visible as the same design-pattern-level idea applied in-process first.

### Why domain events, not raw Observer, is the right default here

Raw Observer requires the subject to hold direct references to observer objects — fine for UI widget toolkits (its original context), but wrong for a domain aggregate that shouldn't know or care about notification services, search indexers, or audit loggers. Domain events invert this: the aggregate only records *what happened*; a separate dispatching mechanism (in-process event bus, or a real message broker for cross-service cases) handles delivery to whoever is listening. This is what makes it possible to add a new consumer (say, a loyalty-points service reacting to `ReservationConfirmed`) with zero changes to `Reservation` itself.

## Model / Design

```java
public interface DomainEventPublisher {
    void publish(DomainEvent event);
    void subscribe(Class<? extends DomainEvent> type, Consumer<DomainEvent> handler);
}

// In-process implementation, useful before/instead of a full message broker
public class InProcessEventBus implements DomainEventPublisher {
    private final Map<Class<?>, List<Consumer<DomainEvent>>> handlers = new HashMap<>();

    public void publish(DomainEvent event) {
        handlers.getOrDefault(event.getClass(), List.of()).forEach(h -> h.accept(event));
    }
    public void subscribe(Class<? extends DomainEvent> type, Consumer<DomainEvent> handler) {
        handlers.computeIfAbsent(type, k -> new ArrayList<>()).add(handler);
    }
}
```

For a modular monolith (Part III, Chapter 3), this in-process bus can be the entire mechanism; if/when a module is extracted to its own service, the same `publish` call is redirected to a real broker (Kafka, Part IV Chapter 3) without `Reservation`'s code changing at all — another concrete payoff of the hexagonal port/adapter discipline from Part III, Chapter 2.

## Where NOT to use this pattern

For a purely internal, single-consumer reaction with no plausible future second consumer (e.g., updating a denormalized counter that only ever has one reader), a direct method call is simpler and clearer than routing through an event bus — introducing pub/sub machinery for a 1:1 relationship is unnecessary indirection.

## Tradeoffs

| | Direct method call | Domain event (Observer, decoupled) |
|---|---|---|
| Coupling | Caller knows the callee | Publisher doesn't know consumers |
| Best fit | Single, stable 1:1 relationship | Multiple current or future consumers reacting to the same trigger |
| Debuggability | Easy to trace | Requires following event flow across handlers/services |

## Interview Angle

- Explaining domain events as "Observer, but the subject doesn't hold references to observers — it just records facts, and a separate dispatcher handles delivery" is a precise, differentiated answer that shows understanding beyond the textbook GoF definition.
- Connecting this directly back to Part II's coupling table and Part III's event bus, rather than treating it as an unrelated new topic, is exactly the kind of cross-referencing this book has been building toward.

## Key Takeaways

- Domain events are Observer applied at the architectural level: the subject (aggregate) records what happened, without holding direct references to consumers.
- This decoupling is what let Part II's coupling table (PaymentSucceeded → Invoice/Reservation reactions) and Part III's event-driven architecture work without aggregates knowing about each other.
- An in-process event bus can later be swapped for a real message broker without changing aggregate code, if hexagonal port/adapter discipline is followed.
- Don't use event-based decoupling for a stable, single-consumer relationship — a direct call is simpler and equally correct.
- Next: [Command Pattern](../05-command-pattern/README.md) covers encapsulating a request itself as an object, useful for the saga steps and API operations already introduced.
