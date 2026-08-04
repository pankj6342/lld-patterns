# Domain Boundaries

> Given Resource, Inventory, Availability, Reservation, and Allocation as concepts, where do the actual service/module lines go?

**Depends on:** [Reservation vs Allocation](../07-reservation-vs-allocation/README.md), [Availability](../06-availability/README.md)
**Used by:** [Part III](../../part-3-architecture/01-layered-architecture/README.md) (all architecture chapters), [Part II Chapter 1](../../part-2-domain-model/01-entities-aggregates-relationships/README.md)

## Core Idea

Every concept introduced in Part I so far maps to a natural bounded context: Resource/Inventory management, Availability computation, Reservation lifecycle, Allocation, Pricing, Payment, and Fulfillment. Drawing these boundaries correctly — before choosing monolith vs. microservices in Part III — determines which parts of the system can evolve, scale, and fail independently.

## Concept

### Why boundaries matter before architecture

Part III will ask "monolith or microservices?" That question is meaningless until domain boundaries are drawn, because a microservices architecture with wrong boundaries is worse than a monolith with correct ones — it adds network calls across what should have been a single transaction. Boundaries come from the domain model, not from an infrastructure preference.

### The natural boundaries

```mermaid
flowchart TB
    subgraph Resource_Mgmt[Resource & Inventory Management]
        R1[Resource catalog]
        R2[Inventory counts/calendar]
    end
    subgraph Availability_Ctx[Availability]
        A1[Search / query]
        A2[Cache layer]
    end
    subgraph Reservation_Ctx[Reservation Lifecycle]
        RS1[Hold]
        RS2[Reservation]
        RS3[Cancellation]
    end
    subgraph Allocation_Ctx[Allocation]
        AL1[Unit binding]
    end
    subgraph Pricing_Ctx[Pricing]
        P1[Rate calculation]
        P2[Promotions]
    end
    subgraph Payment_Ctx[Payment]
        PM1[Payment capture]
        PM2[Invoice]
    end
    subgraph Fulfillment_Ctx[Fulfillment]
        FL1[Ticket]
        FL2[Check-in/consumption]
    end

    Resource_Mgmt --> Availability_Ctx
    Availability_Ctx --> Reservation_Ctx
    Reservation_Ctx --> Allocation_Ctx
    Reservation_Ctx --> Pricing_Ctx
    Pricing_Ctx --> Payment_Ctx
    Payment_Ctx --> Fulfillment_Ctx
```

Each box is a **bounded context** in DDD terms ([elaborated in Part III, Chapter 2](../../part-3-architecture/02-hexagonal-architecture-and-ddd/README.md)): it owns its own data, exposes a narrow interface to the others, and can be a separate service, module, or package depending on scale — the boundary is a modeling decision, independent of the deployment decision.

### Why Reservation and Allocation are separate contexts but Pricing sits beside both

Pricing depends on Reservation (what's being booked, for how long) but must be independently versionable — promotions, rate changes, and dynamic pricing evolve on a different cadence and by a different team than the reservation lifecycle itself. Coupling pricing logic directly into the Reservation aggregate (rather than calling out to a Pricing context) is a common mistake that makes promotions and rate experiments require reservation-service deployments.

### Ownership rule: one context owns each concept's writes

A boundary is only real if exactly one context can write the data it owns. Availability is read everywhere but written only by the Resource/Inventory context (reacting to Reservation/Allocation/Cancellation events — see [Part III, Chapter 4 on event-driven architecture](../../part-3-architecture/04-event-driven-architecture-and-cqrs/README.md)). If two services both directly write inventory rows, the boundary has already failed regardless of how the code is organized.

### Boundary leakage — the failure mode to recognize

The most common real-world failure is **boundary leakage**: Reservation logic reaching directly into Inventory's tables instead of calling an Inventory interface, or Payment logic embedding pricing rules instead of calling Pricing. This is invisible in a monolith (it still compiles and runs) and becomes catastrophic when the system is later split into services, because the "interfaces" were never real — they were just method calls that happened to be in the same process. Designing bounded contexts with explicit interfaces from day one, even inside a monolith, is what makes Part III's monolith-vs-microservices decision a deployment choice rather than a rewrite.

## Model / Design

A minimal interface contract per context, illustrating what "narrow interface" means in practice:

```java
// Availability context exposes only this to Reservation context
public interface AvailabilityPort {
    AvailabilityResult check(ResourceCategoryId categoryId, TimeWindow window, int quantity);
}

// Reservation context exposes only this to Allocation/Pricing/Payment contexts
public interface ReservationPort {
    ReservationId create(ReservationRequest request);
    void cancel(ReservationId id, CancellationReason reason);
}
```

Nothing outside the Availability context should query its underlying inventory tables directly; nothing outside Reservation should mutate a reservation's status directly. This is the practical, code-level test for whether a "boundary" is real.

## Tradeoffs

| Boundary granularity | Pros | Cons |
|---|---|---|
| Coarse (few large contexts) | Fewer network hops, simpler transactions | Risk of boundary leakage inside the large context |
| Fine (context per concept) | Clear ownership, independent scaling | More inter-context calls, more consistency coordination (Part IV) |

There's no universally correct granularity — Part III's architecture chapters revisit this per deployment model, and Part VI's case studies show it applied concretely per domain.

## Interview Angle

- "Would you build this as microservices?" should never be answered before domain boundaries are drawn. A strong response: "let me first identify the bounded contexts, then decide which need independent deployment."
- Interviewers probing scalability often want to hear which boundary is the bottleneck (usually Availability, due to read volume) and that scaling that one context doesn't require scaling all of them — this is only possible if the boundary was real to begin with.
- A subtle, high-value point to raise: Pricing as a boundary distinct from Reservation, specifically because pricing changes (promotions, dynamic pricing experiments) happen on a different release cadence.

## Key Takeaways

- Domain boundaries come from the concepts already introduced (Resource/Inventory, Availability, Reservation, Allocation, Pricing, Payment, Fulfillment) — draw them before choosing an architecture style.
- A boundary is only real if exactly one context owns the writes for its data; shared direct table access across contexts is boundary leakage, invisible in a monolith and expensive to fix later.
- Pricing is a distinct context from Reservation because it evolves on a different cadence (promotions, experiments).
- Boundary granularity (coarse vs fine) is a real design tradeoff revisited concretely in Part III.
- Next: [Glossary and Decision Framework](../09-glossary-and-decision-framework/README.md) closes Part I by consolidating the vocabulary and the recurring question set.
