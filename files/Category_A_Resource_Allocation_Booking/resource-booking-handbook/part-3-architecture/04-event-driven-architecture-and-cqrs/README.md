# Event-Driven Architecture and CQRS

> The coupling table from Part II, Chapter 12 needs a transport mechanism. This chapter provides it, plus the read/write split that Availability's asymmetry demands.

**Depends on:** [Part II — State Machines](../../part-2-domain-model/12-state-machines/README.md), [Monolith vs Microservices](../03-monolith-vs-microservices/README.md)
**Used by:** [Scheduling](../05-scheduling/README.md), [Caching](../09-caching/README.md), Part IV entirely

## Core Idea

Event-driven architecture is how bounded contexts react to each other's state changes without direct calls or shared transactions — it's the concrete transport for the event-coupling table from Part II. CQRS (Command Query Responsibility Segregation) separates the write model (Reservation aggregate, enforcing invariants) from the read model (AvailabilityView and similar), which is less "a separate pattern" and more the formal name for the cached/authoritative split Part I, Chapter 6 already introduced.

## Concept

### Events as the coupling mechanism

```mermaid
sequenceDiagram
    participant Payment as Payment Service
    participant Bus as Event Bus (Kafka)
    participant Reservation as Reservation Service
    participant Notify as Notification Service

    Payment->>Bus: publish PaymentSucceeded
    Bus->>Reservation: deliver PaymentSucceeded
    Reservation->>Reservation: confirm() [idempotent handler]
    Bus->>Notify: deliver PaymentSucceeded
    Notify->>Notify: send confirmation email
```

Both `Reservation` and `Notify` react to the same event independently — Payment's service has no knowledge of, or dependency on, how many consumers exist. This is the practical reason event-driven coupling scales better organizationally than direct service-to-service calls: adding a new reaction (e.g., a loyalty-points service) requires zero changes to Payment.

### CQRS applied to this domain

```mermaid
flowchart LR
    Write[Write Model: Reservation aggregate] -->|domain events| Sync[Event Handler]
    Sync --> Read[Read Model: AvailabilityView, search index]
    Query[Search / Browse queries] --> Read
    Command[Create/Cancel Reservation] --> Write
```

The write model enforces invariants (capacity checks, state transitions) and is optimized for correctness under concurrency. The read model is denormalized, optimized purely for fast queries, and is allowed to be eventually consistent — directly matching Part I, Chapter 6's "optimistic display, pessimistic commit" rule. `AvailabilityView` (Part II, Chapter 7) is this book's concrete instance of a CQRS read model.

### Why booking systems benefit from CQRS specifically

The write side (Reservation creation) has strict consistency requirements and moderate volume; the read side (search/browse availability) has loose consistency requirements and enormous volume. Using a single model for both forces a choice: either the write path suffers from read-optimized denormalization overhead, or the read path suffers from write-model query patterns (e.g., overlap queries against a normalized `allocations` table on every search request). CQRS resolves this by letting each side use the storage/indexing strategy suited to its actual load shape — often a normalized relational store for writes and a search index or cache (Chapter 7, Chapter 9) for reads.

### Outbox pattern preview

Publishing an event and updating the aggregate's own state must be atomic, or a crash between the two leaves the system in an inconsistent state (reservation confirmed, but no event ever published — notifications never sent). The standard fix, the **transactional outbox pattern**, is previewed here and covered fully in [Part IV, Chapter 5](../../part-4-distributed-systems/05-saga-and-outbox/README.md): write the event to an `outbox` table in the same transaction as the aggregate update, and have a separate relay process publish from the outbox to the event bus.

## Model / Design

```java
public interface DomainEventPublisher {
    void publish(DomainEvent event);
}

public class ReservationService {
    private final ReservationRepository reservations;
    private final DomainEventPublisher publisher;

    @Transactional
    public void confirm(ReservationId id) {
        Reservation r = reservations.findById(id).orElseThrow();
        r.confirm();
        reservations.save(r);
        publisher.publish(new ReservationConfirmed(r.id(), Instant.now()));
        // In production this write goes to an outbox table in the SAME
        // transaction as reservations.save() — see Part IV Ch. 5.
    }
}

// A read-model projector, subscribed to the event bus
public class AvailabilityProjector {
    public void onReservationConfirmed(ReservationConfirmed event) {
        // update the denormalized AvailabilityView / search index
    }
}
```

## Tradeoffs

| | Direct synchronous calls between contexts | Event-driven (async) |
|---|---|---|
| Consistency | Immediate | Eventual — consumers catch up asynchronously |
| Coupling | Caller must know all consumers | Publisher doesn't know or care who consumes |
| Failure isolation | A failing consumer can block the caller (if calls are synchronous) | Failing consumer doesn't block the publisher; retried independently |
| Debuggability | Easier to trace a single request | Harder — requires distributed tracing / correlation IDs |

| | Single model (no CQRS) | CQRS |
|---|---|---|
| Simplicity | Simpler for low-volume systems | More moving parts (projектors, read stores) |
| Read scalability | Limited by write model's schema/indexing | Independently scalable and optimizable |

## Interview Angle

- "How does the notification service know a payment succeeded?" is testing whether you reach for direct coupling (Payment service calling Notification service's API) or event-driven coupling (Payment publishes, Notification subscribes) — the latter is almost always the better answer for this domain.
- Mentioning the outbox pattern unprompted when discussing "publish an event after saving" demonstrates awareness of the atomicity gap most candidates miss entirely.
- CQRS should be justified by the actual read/write asymmetry of the system being designed, not applied reflexively — a low-traffic internal tool doesn't need it.

## Key Takeaways

- Events are the transport for the Part II state-machine coupling table; publishers don't need to know their consumers, which is what makes the architecture extensible.
- CQRS formalizes the cached-read/authoritative-write split from Part I, Chapter 6; `AvailabilityView` is this book's concrete CQRS read model.
- Publishing an event and updating aggregate state must be atomic — the transactional outbox pattern (Part IV, Chapter 5) is the standard fix.
- Apply CQRS where the read/write load asymmetry justifies it (Availability is the clear case), not universally.
- Next: [Scheduling](../05-scheduling/README.md) covers how deferred allocation decisions actually get made, including Kubernetes-style scheduler patterns.
