# Template Method Pattern

> Part V closing chapter: the pattern for sharing a fixed booking-flow skeleton across domains that each need to customize a few specific steps — the direct segue into Part VI's case studies.

**Depends on:** [Strategy Pattern](../01-strategy-pattern/README.md), [Part I — Universal Booking Lifecycle](../../part-1-foundations/02-universal-booking-lifecycle/README.md)
**Used by:** Part VI (all case studies implicitly use this shape)

## Core Idea

Template Method defines the skeleton of an algorithm in a base class, deferring specific steps to subclasses (or injected strategies) that customize just those steps without altering the overall structure. The book's entire premise — that movie booking, hotel booking, and cloud VM reservation share one lifecycle (Part I, Chapter 2) but differ in specific steps (availability check, allocation timing, fulfillment mechanics) — is Template Method at the architectural scale, and this chapter makes that concrete in code before Part VI applies it across fourteen domains.

## Concept

### The shared skeleton

```mermaid
flowchart TD
    A[checkAvailability] --> B[createHold]
    B --> C[collectPayment]
    C --> D[performAllocation]
    D --> E[issueConfirmation]
    E --> F[scheduleFulfillmentReminders]
```

Every case study in Part VI follows this exact sequence — what differs per domain is *how* each step is implemented, not whether the step exists or what order it comes in. This is precisely the condition under which Template Method is the right pattern: a fixed structure, variable steps.

### The pattern in code

```java
public abstract class BookingFlowTemplate {

    // Template method: the fixed skeleton, marked final so subclasses cannot reorder it
    public final ReservationId book(BookingRequest request) {
        AvailabilityView availability = checkAvailability(request);
        if (!availability.canSatisfy(request.quantity())) {
            throw new AvailabilityException("Not available");
        }
        Reservation hold = createHold(request);
        PaymentResult payment = collectPayment(hold);
        Allocation allocation = performAllocation(hold, payment);
        issueConfirmation(hold, allocation);
        scheduleFulfillmentReminders(hold);
        return hold.id();
    }

    protected abstract AvailabilityView checkAvailability(BookingRequest request);
    protected abstract Reservation createHold(BookingRequest request);
    protected PaymentResult collectPayment(Reservation hold) {
        return defaultPaymentGateway.charge(hold.totalPrice(), hold.id().toString());  // default, overridable
    }
    protected abstract Allocation performAllocation(Reservation hold, PaymentResult payment);
    protected abstract void issueConfirmation(Reservation hold, Allocation allocation);
    protected void scheduleFulfillmentReminders(Reservation hold) { /* default no-op, override if needed */ }
}
```

Two kinds of customization points appear: pure `abstract` methods that every subclass *must* implement (availability check, allocation — these genuinely differ per domain), and methods with a default implementation that subclasses *may* override (`collectPayment`, `scheduleFulfillmentReminders` — most domains share the default, some need to override it).

### A concrete subclass, previewing Part VI's shape

```java
public class MovieBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return seatAvailabilityReader.read(request.showtimeId(), request.seatIds());
    }
    protected Reservation createHold(BookingRequest request) {
        return Reservation.createHold(request.customerId(), request.window(), Duration.ofMinutes(10));
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return Allocation.bind(hold.items().get(0).id(), request.seatIds().get(0), hold.window());
        // immediate allocation — customer already chose the seat (Part I Ch. 7)
    }
    protected void issueConfirmation(Reservation hold, Allocation allocation) {
        ticketService.issue(hold.id(), allocation.id());
    }
}
```

A `HotelBookingFlow` subclass would implement `performAllocation` very differently — returning no allocation yet, per [Part I, Chapter 7's deferred allocation](../../part-1-foundations/07-reservation-vs-allocation/README.md) — while sharing the exact same `book()` skeleton, `checkAvailability` structure, and payment default. This is exactly the "different configurations of the same architecture" claim from the book's opening chapter, now expressed as inheritance/override structure rather than just narrative description.

### Template Method vs. Strategy — when to use which

Template Method fixes the *sequence* of steps and lets subclasses override individual steps; Strategy replaces one *entire algorithm* with another, chosen independently of any surrounding sequence. In practice, many real designs use both together: `BookingFlowTemplate` fixes the sequence, but individual steps like `performAllocation` might delegate internally to a `Strategy` (Chapter 1's `AllocationStrategy`) rather than being overridden via subclassing — favoring composition over inheritance where both are viable, and reserving Template Method specifically for the outer, stable sequence.

## Where NOT to use Template Method

If the sequence of steps genuinely varies by domain (not just the implementation of each step, but the actual order or presence of steps), forcing everything through one fixed template produces awkward, hacky overrides (empty-method overrides, or steps reordered via workarounds) — a sign the shared skeleton assumption was wrong for that case. In practice, this hasn't occurred across this book's fourteen planned case studies precisely because Part I, Chapter 2 established the lifecycle as genuinely universal — but it's worth explicitly checking this assumption for any new domain, rather than assuming it always holds.

## Tradeoffs

| | Independent implementations per domain (no shared template) | Template Method |
|---|---|---|
| Code reuse | None — duplicated skeleton logic per domain | Skeleton written once, shared across all domains |
| Risk of divergence | High — each domain's flow can silently drift | Low — the sequence itself cannot be changed by subclasses (`final` method) |
| Flexibility for genuinely different sequences | High | Low — assumes the sequence itself is stable |

## Interview Angle

- Recognizing and naming Template Method when asked "how would you avoid rewriting the entire booking flow for each new domain" is a strong, structural answer that directly demonstrates this book's central abstraction claim in code form.
- A subtle, valuable point: marking the template method itself `final` is what actually enforces "the sequence cannot change," converting a convention into a compiler-enforced guarantee — small detail, strong signal.

## Key Takeaways

- Template Method fixes an algorithm's overall sequence in a base class while deferring specific steps to subclasses — this is the code-level realization of Part I's claim that all booking systems share one lifecycle with domain-specific step implementations.
- Abstract methods force every subclass to implement domain-specific steps (availability check, allocation); methods with sensible defaults allow selective overriding (payment collection, reminders).
- Template Method and Strategy complement each other: template fixes sequence, strategy swaps out an entire algorithm used within one step.
- Part V is complete. Next: [Part VI, Chapter 1 — Movie Ticket Booking](../../part-6-case-studies/01-movie-ticket-booking/README.md) begins applying every concept from Parts I-V to fourteen concrete systems.
