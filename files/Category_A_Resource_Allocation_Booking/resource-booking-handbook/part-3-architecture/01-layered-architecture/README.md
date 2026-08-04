# Layered Architecture

> The most conventional way to structure a booking system's codebase — and precisely where it starts to strain under this domain's specific pressures.

**Depends on:** [Part I — Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md), [Part II — Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md)
**Used by:** [Hexagonal Architecture and DDD](../02-hexagonal-architecture-and-ddd/README.md)

## Core Idea

Layered architecture organizes code into horizontal layers — presentation, application/service, domain, persistence — where each layer only calls the layer directly beneath it. It's the default starting structure for a booking system's codebase and works well until the domain logic (pricing rules, allocation strategies, state transitions) starts leaking into layers that shouldn't know about it, which happens sooner in this domain than in typical CRUD apps because of how many cross-cutting rules booking systems have.

## Concept

### The four layers

```mermaid
flowchart TD
    Presentation[Presentation: REST controllers, DTOs]
    Application[Application: use-case orchestration]
    Domain[Domain: entities, aggregates, business rules]
    Persistence[Persistence: repositories, DB access]

    Presentation --> Application
    Application --> Domain
    Application --> Persistence
    Domain -.->|no dependency| Persistence
```

The critical rule, frequently violated in practice: **Domain must not depend on Persistence.** `Reservation`, `Allocation`, and the other Part II entities should be plain Java objects with no JPA annotations coupling them to a specific ORM's lifecycle — the Application layer is what loads them via a repository, hands them to domain methods, then persists the result. This separation is what Hexagonal Architecture ([Chapter 2](../02-hexagonal-architecture-and-ddd/README.md)) makes explicit and enforceable; layered architecture only makes it a convention.

### Package structure

```
com.handbook.booking
├── presentation/
│   ├── ReservationController.java
│   └── dto/ReservationRequest.java, ReservationResponse.java
├── application/
│   └── CreateReservationUseCase.java
├── domain/
│   ├── Reservation.java, ReservationItem.java, Allocation.java
│   └── ReservationRepository.java   // interface only
└── infrastructure/
    └── persistence/JpaReservationRepository.java  // implements domain interface
```

Note `ReservationRepository` as an *interface* living in `domain/`, with its JPA implementation in `infrastructure/`. This one detail — repository interfaces owned by the domain layer, implemented by infrastructure — is what keeps the dependency arrow pointing the right way and previews the Repository pattern ([Part V, Chapter 7](../../part-5-design-patterns/07-repository-pattern/README.md)) and Hexagonal Architecture's port/adapter vocabulary.

### Where layered architecture strains in booking systems specifically

Booking systems have unusually many rules that cut across layers: availability checks must run consistently whether triggered from the REST API, a batch reallocation job, or an internal scheduler call. If that logic lives in a controller (Presentation), it can't be reused by the batch job. The fix isn't a new layer — it's discipline: **all business rules live in Application/Domain, and every entry point (REST, batch, scheduler) is a thin adapter calling the same use case.** This becomes the explicit hexagonal port/adapter split in the next chapter.

## Model / Design

```java
// domain layer — no framework dependencies
public interface ReservationRepository {
    Optional<Reservation> findById(ReservationId id);
    void save(Reservation reservation);
}

// application layer — orchestrates, holds no business rules itself
public class CreateReservationUseCase {
    private final AvailabilityReader availability;
    private final ReservationRepository reservations;

    public ReservationId execute(CreateReservationCommand cmd) {
        AvailabilityView view = availability.read(cmd.categoryId(), cmd.window());
        if (!view.canSatisfy(cmd.quantity())) {
            throw new AvailabilityException("Insufficient capacity");
        }
        Reservation reservation = Reservation.createHold(cmd.customerId(), cmd.window(), HOLD_TTL);
        reservations.save(reservation);
        return reservation.id();
    }
}

// presentation layer — thin adapter, no business logic
@RestController
public class ReservationController {
    private final CreateReservationUseCase useCase;

    @PostMapping("/reservations")
    public ResponseEntity<ReservationResponse> create(@RequestBody ReservationRequest req) {
        ReservationId id = useCase.execute(req.toCommand());
        return ResponseEntity.status(201).body(new ReservationResponse(id));
    }
}
```

## Tradeoffs

| Approach | Strict layering (this chapter) | Hexagonal/ports-and-adapters (next chapter) |
|---|---|---|
| Learning curve | Lower, familiar to most engineers | Higher, requires understanding ports/adapters explicitly |
| Testability | Good if discipline holds | Excellent — domain is trivially testable with no framework |
| Risk | Discipline erodes over time without enforcement (linting, module boundaries) | Enforced more structurally |

## Interview Angle

- "Where would you put the availability check?" is a layering-discipline question. Weak answers put it in the controller; strong answers put it in the application/use-case layer, reusable by any adapter.
- Naming the repository-interface-in-domain, implementation-in-infrastructure pattern unprompted signals real hands-on experience with layered systems, not just textbook familiarity.

## Key Takeaways

- Layered architecture: presentation → application → domain, with persistence accessed only through domain-owned repository interfaces.
- The critical dependency rule is domain must never depend on persistence or framework code — violating this is the most common real-world layering failure.
- Booking systems strain layered architecture because business rules (availability, pricing) must be reusable across multiple entry points (API, batch, scheduler) — solved by keeping all such logic in Application/Domain, never in Presentation.
- Next: [Hexagonal Architecture and DDD](../02-hexagonal-architecture-and-ddd/README.md) makes this dependency discipline explicit and structurally enforced.
