# State Machines

> Part II closing chapter: every entity introduced has its own lifecycle. How do they compose into one coherent, consistent picture?

**Depends on:** all prior Part II chapters
**Used by:** [Part III — Event-Driven Architecture and CQRS](../../part-3-architecture/04-event-driven-architecture-and-cqrs/README.md), [Part V — State Pattern](../../part-5-design-patterns/02-state-pattern/README.md), all case studies

## Core Idea

Reservation, Allocation, Ticket, Invoice, and Payment each have their own state machine, and they are **not one combined state machine** — they're five independent ones, loosely coupled via domain events. This chapter shows all five side by side and states the coupling rule precisely: which transitions in one entity trigger transitions in another, and which don't.

## Concept

### Five independent state machines

```mermaid
stateDiagram-v2
    state Reservation {
        [*] --> HELD
        HELD --> RESERVED
        RESERVED --> PAID
        PAID --> CONFIRMED
        CONFIRMED --> FULFILLED
        HELD --> EXPIRED
        RESERVED --> CANCELLED
        CONFIRMED --> CANCELLED
    }
```

```mermaid
stateDiagram-v2
    state Allocation {
        [*] --> PENDING
        PENDING --> CONFIRMED
        CONFIRMED --> RELEASED
    }
```

```mermaid
stateDiagram-v2
    state Payment {
        [*] --> PENDING
        PENDING --> SUCCEEDED
        PENDING --> FAILED
        SUCCEEDED --> REFUNDED
    }
```

```mermaid
stateDiagram-v2
    state Ticket {
        [*] --> ISSUED
        ISSUED --> USED
        ISSUED --> VOID
    }
```

```mermaid
stateDiagram-v2
    state Invoice {
        [*] --> DRAFT
        DRAFT --> ISSUED
        ISSUED --> PARTIALLY_PAID
        PARTIALLY_PAID --> PAID
        ISSUED --> VOID
    }
```

### The coupling table

This is the chapter's real content — precisely which transition in one machine triggers which reaction in another, via domain events (mechanism covered in [Part V, Chapter 4](../../part-5-design-patterns/04-observer-and-domain-events/README.md)):

| Event | Source entity transition | Reaction |
|---|---|---|
| `HoldCreated` | Reservation → `HELD` | Inventory: commit tentative capacity |
| `HoldExpired` | Reservation → `EXPIRED` | Inventory: release capacity |
| `PaymentSucceeded` | Payment → `SUCCEEDED` | Invoice: `recordPayment`; Reservation → `CONFIRMED` |
| `PaymentFailed` | Payment → `FAILED` | Reservation: release Hold, back to searchable |
| `AllocationConfirmed` | Allocation → `CONFIRMED` | Ticket: may be issued if not already |
| `TicketUsed` | Ticket → `USED` | Reservation → `FULFILLED` |
| `ReservationCancelled` | Reservation → `CANCELLED` | Allocation → `RELEASED`; Inventory: release; Ticket → `VOID` |

Reading this table top to bottom is, in effect, reading the entire domain model's runtime behavior — every earlier chapter's entity design exists to make one row of this table implementable cleanly.

### Why not one combined state machine

A single combined state machine across all five entities would need a state for every valid combination of (ReservationStatus × AllocationStatus × PaymentStatus × TicketStatus × InvoiceStatus) — a combinatorial explosion, most of which are invalid or meaningless combinations anyway. Keeping them separate and coupling via events keeps each machine small, testable in isolation, and — critically — allows each entity's owning service to evolve its internal states without the other services needing to know about it, as long as the *events* they emit stay stable. This is the state-machine-level expression of the bounded-context discipline from [Part I, Chapter 8](../../part-1-foundations/08-domain-boundaries/README.md).

### Idempotent reactions

Because these events may be delivered more than once (network retries, at-least-once message delivery — see [Part IV](../../part-4-distributed-systems/08-failure-recovery-and-idempotency/README.md)), every reaction in the coupling table must be idempotent: applying `PaymentSucceeded` twice must not double-record the payment amount on Invoice. This is why Chapter 11's `Payment` entity uses a unique `idempotency_key`, and why Chapter 5's `Inventory.release()` clamps at zero rather than allowing negative committed counts from a duplicate release.

## Model / Design

```java
public interface DomainEventHandler<T extends DomainEvent> {
    void handle(T event);
}

public class PaymentSucceededHandler implements DomainEventHandler<PaymentSucceeded> {
    private final InvoiceRepository invoices;
    private final ReservationRepository reservations;

    public void handle(PaymentSucceeded event) {
        Invoice invoice = invoices.findByPaymentId(event.paymentId());
        invoice.recordPayment(event.amount());   // idempotent: recomputes status from amountPaid
        invoices.save(invoice);

        Reservation reservation = reservations.findById(invoice.reservationId());
        if (reservation.status() == ReservationStatus.RESERVED) {  // guard makes handler idempotent
            reservation.confirm();
            reservations.save(reservation);
        }
    }
}
```

The `if (reservation.status() == RESERVED)` guard is what makes re-delivery of the same event safe — a second delivery finds the reservation already `CONFIRMED` and does nothing further.

## Tradeoffs

| Approach | One shared status enum across entities | Independent per-entity state machines + events |
|---|---|---|
| Simplicity for small systems | Superficially simpler at first | Slightly more upfront design |
| Scalability / service boundaries | Breaks down immediately once split into services | Matches bounded contexts; each entity's service owns its own transitions |
| Recommendation | Only for genuinely trivial, single-service toy systems | Default for anything real |

## Interview Angle

- Being able to draw the coupling table (which event triggers which reaction) live, for the specific system being designed, is one of the highest-value things a senior candidate can produce on a whiteboard — it demonstrates the whole domain model is actually wired together, not just five disconnected diagrams.
- "What happens if the PaymentSucceeded event is delivered twice?" is a very common follow-up probing idempotency — the correct answer references guard conditions on each handler, not "it shouldn't happen twice."

## Key Takeaways

- Reservation, Allocation, Payment, Ticket, and Invoice each have independent state machines, coupled only via domain events — not one combined machine.
- The event-to-reaction coupling table is the real design artifact; it should be produced explicitly for any real system, not left implicit.
- Every event reaction must be idempotent, because at-least-once delivery is the norm in distributed systems (Part IV).
- Keeping state machines independent preserves the bounded-context boundaries established in Part I and lets each owning service evolve independently.
- Part II is complete. Next: [Part III, Chapter 1 — Layered Architecture](../../part-3-architecture/01-layered-architecture/README.md) begins structuring the system that hosts these entities.
