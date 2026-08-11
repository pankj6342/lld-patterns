# Meeting Rooms

> The canonical recurring-booking system — introducing recurrence rules and the conflict-detection problem they create against one-off bookings.

**Depends on:** [Library Book Lending](../08-library-book-lending/README.md), [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Identity-specific (a specific room) |
| Time model | Duration, with recurring bookings (weekly standup) layered on top |
| Contention | Low to medium; popular rooms at popular hours can spike |
| Allocation timing | Immediate |
| Cancellation cost | Free |

## What's new: recurrence rules and conflict expansion

A recurring booking ("Room 5, every Monday 10-11am, for 12 weeks") is not a single Reservation with a repeating flag checked at read time — it's most cleanly modeled as an intent that **expands** into individual concrete Allocations at creation time (or lazily, just-in-time, for far-future occurrences), because each occurrence needs to be independently cancellable (one week's meeting moves, the rest don't) and independently checkable for conflicts against the room's existing bookings. Storing only the recurrence rule and computing occurrences purely at read time makes "does this new one-off booking conflict with the recurring series" an expensive, error-prone computation repeated on every check; materializing occurrences as real Allocation rows makes it a simple, indexed overlap query, exactly Part II, Chapter 4's mechanism.

```mermaid
flowchart LR
    Rule["RecurrenceRule: Mon 10-11am x12"] -->|expand at creation| A1[Allocation: Jun 1]
    Rule --> A2[Allocation: Jun 8]
    Rule --> A3[Allocation: Jun 15]
    A1 & A2 & A3 -.all check against.-> Existing[Existing room bookings via EXCLUDE constraint]
```

## Template Method subclass

```java
public class MeetingRoomBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return request.recurrenceRule() == null
            ? roomAvailability.read(request.roomId(), request.window())
            : recurrenceExpander.checkAllOccurrences(request.roomId(), request.recurrenceRule());
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return hold.recurrenceRule() == null
            ? Allocation.bind(hold.items().get(0).id(), hold.roomId(), hold.window())
            : recurrenceExpander.materializeAllOccurrences(hold);  // one Allocation row per occurrence
    }
    protected PaymentResult collectPayment(Reservation hold) {
        return PaymentResult.notRequired();  // internal tool, no payment step at all
    }
}
```

## Data model

```sql
CREATE TABLE recurrence_rules (
    id UUID PRIMARY KEY, reservation_id UUID NOT NULL,
    frequency VARCHAR(16), day_of_week INT, start_time TIME, end_time TIME, occurrences INT
);

CREATE TABLE allocations (
    id UUID PRIMARY KEY, room_id UUID NOT NULL, reservation_id UUID NOT NULL,
    recurrence_rule_id UUID,   -- null for one-off bookings
    window_start TIMESTAMPTZ NOT NULL, window_end TIMESTAMPTZ NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'CONFIRMED',
    CONSTRAINT no_room_overlap EXCLUDE USING gist (
        room_id WITH =, tstzrange(window_start, window_end) WITH &&
    ) WHERE (status = 'CONFIRMED')
);
```

Each recurring occurrence gets its own `allocations` row referencing the `recurrence_rule_id` — the same exclusion constraint that protects one-off bookings automatically protects every occurrence of a recurring series too, with zero special-case logic, because materialization turned the recurrence into ordinary rows the constraint already understands.

## Sequence — cancelling a single occurrence of a series

```mermaid
sequenceDiagram
    participant User
    participant Res as Reservation Service
    participant Alloc as Allocations

    User->>Res: Cancel Jun 15 occurrence
    Res->>Alloc: Cancel only Jun 15 allocation
    Note right of Alloc: UPDATE status = 'CANCELLED'<br/>WHERE allocation_id = Jun 15
    Note over Alloc: Jun 1, Jun 8, etc. remain unaffected
    Res-->>User: Jun 15 freed, series continues
```

## API

```
POST /v1/reservations   { roomId, window, recurrenceRule? }
POST /v1/reservations/{id}/occurrences/{occurrenceDate}/cancel
```

## Concurrency and scaling notes

Materializing far-future occurrences (a rule with occurrences 2 years out) eagerly can be wasteful; a common compromise is materializing a rolling window (e.g., the next 3 months) and extending it via a background job (Part III, Chapter 10), rather than materializing the entire series upfront or computing purely at read time. The exclusion constraint's correctness guarantee is unaffected by which materialization strategy is chosen, since it only ever sees actual rows, whenever they're created.

## Key Takeaways

- Recurring bookings are best modeled by expanding the recurrence rule into concrete, individually-cancellable Allocation rows, not by computing occurrences purely at read time.
- This materialization means the existing exclusion-constraint mechanism from Part II protects recurring bookings automatically, with no special-case conflict logic.
- A rolling materialization window (extended by a background job) balances the cost of eager full-series materialization against the complexity of pure lazy computation.
- Next: [Sports Facilities](../10-sports-facilities/README.md) covers a system combining fixed time-slots with equipment/membership-tier eligibility rules.
