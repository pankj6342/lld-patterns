# Universal Booking Lifecycle

> Every reservation, regardless of domain, moves through the same sequence of states. What is that sequence, and why is it always this shape?

**Depends on:** [Understanding Reservation Systems](../01-understanding-reservation-systems/README.md)
**Used by:** [Classification Framework](../03-classification-framework/README.md), Part II (state machines), all case studies

## Core Idea

A reservation is not a single event; it's a journey through a fixed set of states from "customer is looking" to "resource was consumed or the intent was abandoned." The specific transitions get renamed per domain (a movie ticket is "booked," a flight seat is "confirmed," a hospital slot is "scheduled") but the underlying state graph is identical. Learning this one lifecycle means you never have to re-derive a booking state machine from scratch again.

## Concept

### The lifecycle

```mermaid
stateDiagram-v2
    [*] --> Searching
    Searching --> Held: create hold on candidate unit
    Held --> Reserved: confirm intent (may skip Held)
    Held --> Expired: hold timeout
    Reserved --> Allocated: bind to specific unit
    Allocated --> Paid: payment captured
    Paid --> Confirmed: ticket issued
    Confirmed --> Fulfilled: resource consumed
    Confirmed --> Cancelled: customer/system cancels
    Allocated --> Cancelled: cancel before payment
    Fulfilled --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Six stages carry the real meaning:

1. **Searching** — the customer is querying Availability, no commitment exists yet.
2. **Held** — a short-lived, provisional claim that reduces Availability without being a confirmed Reservation. Not every system needs this stage (see Chapter 7).
3. **Reserved** — the customer has declared firm intent. This may or may not yet be bound to one specific unit.
4. **Allocated** — a specific resource unit (seat 4B, room 214, VM instance i-0xyz) is bound to this Reservation. This is the point past which "no units left" becomes physically true for this customer's claim.
5. **Paid / Confirmed** — financial settlement, followed by issuance of a Ticket — the artifact the customer holds as proof.
6. **Fulfilled** — the customer actually consumes the resource (boards, checks in, occupies the room). This is the terminal success state.

Cancellation can enter from multiple points, and what "cancellation" costs (refund percentage, whether inventory is released immediately) depends on which state it happens from — this is elaborated in [Part II, Chapter 12 (State Machines)](../../part-2-domain-model/12-state-machines/README.md).

### Why the Hold stage exists

Without a Hold stage, there's a gap between "user is checking out" and "payment succeeds" during which someone else could allocate the same unit. E-commerce checkout for seats/rooms/slots universally solves this with a **time-boxed Hold**: reduce Availability the moment the customer starts checkout, and automatically expire the hold (releasing Availability) if payment doesn't complete within a window (typically 5-15 minutes). This is why movie ticket sites show a countdown timer at checkout — that timer *is* the Hold's TTL, made visible.

Systems with low contention (a library book, a meeting room nobody else wants that day) often skip Hold entirely and go straight from Searching to Reserved, because the cost of an occasional conflict is lower than the engineering cost of managing holds. This is the first real design decision the lifecycle forces you to make, and it recurs in [Reservation vs Allocation](../07-reservation-vs-allocation/README.md).

### Reservation vs Allocation timing

The lifecycle allows Reservation and Allocation to happen at the same instant (movie seat: you pick seat 4B, and 4B is allocated to you immediately) or at different times (hotel: you reserve "a king room, Jun 1-3" and the specific room number is allocated at check-in). This timing gap is a first-class design axis, covered fully in Chapter 7.

## Model / Design

The lifecycle above is modeled as a single `status` enum on the Reservation aggregate, with the constraint that transitions only move forward (or to `CANCELLED`/`EXPIRED`), never backward:

```java
public enum ReservationStatus {
    SEARCHING,   // transient, not persisted
    HELD,
    RESERVED,
    ALLOCATED,
    PAID,
    CONFIRMED,
    FULFILLED,
    CANCELLED,
    EXPIRED
}
```

`SEARCHING` is typically not a persisted state at all — it's the absence of a row. Persisted lifecycles usually begin at `HELD` or `RESERVED`.

## Tradeoffs

| Decision | Choose Hold stage | Skip Hold stage |
|---|---|---|
| When | High contention, popular/scarce resources (concerts, flash sales) | Low contention (most meeting rooms, most library books) |
| Cost | Extra state, TTL/expiry infrastructure (Chapter 6, Part IV Ch. 2) | Occasional late conflict, resolved by cancellation/waitlist |
| Customer experience | Countdown pressure, but guaranteed unit during checkout | Simpler UX, small risk booking fails at final confirmation |

## Interview Angle

- Draw this state machine early in any booking-system interview — it immediately signals you understand the domain has a lifecycle, not just a table of "bookings."
- A common interviewer follow-up: "what happens if payment fails after Allocated?" The correct answer references this diagram: release the Allocation, return the unit to Availability, transition to `CANCELLED` (or a retry-eligible state) — not "delete the reservation," which loses audit history.
- Another probe: "does Hold always exist?" Weak candidates say yes unconditionally. Strong candidates connect it to contention level, as above.

## Key Takeaways

- Every reservation moves through the same lifecycle: Searching → (Held) → Reserved → Allocated → Paid → Confirmed → Fulfilled, with Cancellation/Expiry as escape hatches.
- Hold is a time-boxed provisional claim that exists specifically to close the race-condition gap during checkout; it's optional and driven by contention level.
- Reservation and Allocation can happen at the same instant or be deliberately separated in time — this is a design axis, not an implementation detail.
- Transitions are forward-only; cancellation logic depends on which state it originates from.
- Next: [Classification Framework](../03-classification-framework/README.md) categorizes booking systems along the axes this lifecycle exposes.
