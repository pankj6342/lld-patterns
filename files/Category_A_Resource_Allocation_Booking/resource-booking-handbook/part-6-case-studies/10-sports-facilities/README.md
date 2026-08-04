# Sports Facilities

> Fixed time-slot booking combined with eligibility rules (membership tier, equipment requirements) — a direct application of the Specification pattern from Part V.

**Depends on:** [Meeting Rooms](../09-meeting-rooms/README.md), [Part V — Specification Pattern](../../part-5-design-patterns/06-specification-pattern/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Identity-specific (court 3) or fungible (any badminton court) |
| Time model | Instant/fixed-slot (hourly time blocks) |
| Contention | Medium-high for peak hours (evenings, weekends) |
| Allocation timing | Immediate |
| Cancellation cost | Often free with notice; some clubs charge no-show fees |

## What's new: eligibility gating before availability even matters

Sports facilities frequently gate booking eligibility on factors independent of time-slot availability: membership tier (only premium members can book more than 3 days ahead), equipment/court-type matching (a squash court booking needs a squash court, not just "any court"), and per-member booking limits (max 2 active bookings at a time, to prevent hoarding). This is a clean, direct application of [Part V, Chapter 6's Specification pattern](../../part-5-design-patterns/06-specification-pattern/README.md) — composing eligibility checks that run *before* the availability check even executes, since there's no point computing availability for a booking the member isn't allowed to make.

```java
Specification<BookingRequest> eligibility =
    new MembershipTierAllowsAdvanceBookingSpecification()
        .and(new UnderActiveBookingLimitSpecification(maxActiveBookings: 2))
        .and(new CourtTypeMatchesSpecification());

if (!eligibility.isSatisfiedBy(request)) {
    throw new BookingNotAllowedException();
}
// only now does the flow proceed to availability check
```

## Template Method subclass

```java
public class SportsFacilityBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        if (!eligibility.isSatisfiedBy(request)) throw new BookingNotAllowedException();
        return courtAvailability.read(request.courtTypeId(), request.window());
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return Allocation.bind(hold.items().get(0).id(), hold.selectedCourtId(), hold.window());
    }
}
```

Note that the eligibility check is folded into `checkAvailability` here rather than added as a new template step — this is a judgment call consistent with [Part V, Chapter 10](../../part-5-design-patterns/10-template-method-pattern/README.md)'s guidance: introduce a new template step only if multiple subclasses need it independently; a single subclass's extra precondition can live inside its own override of an existing step.

## Data model

```sql
CREATE TABLE courts (id UUID PRIMARY KEY, facility_id UUID NOT NULL, court_type VARCHAR(32));
CREATE TABLE memberships (member_id UUID PRIMARY KEY, tier VARCHAR(16) NOT NULL);
CREATE TABLE bookings (
    id UUID PRIMARY KEY, court_id UUID NOT NULL REFERENCES courts(id), member_id UUID NOT NULL,
    window_start TIMESTAMPTZ NOT NULL, window_end TIMESTAMPTZ NOT NULL, status VARCHAR(16) NOT NULL,
    CONSTRAINT no_court_overlap EXCLUDE USING gist (
        court_id WITH =, tstzrange(window_start, window_end) WITH &&
    ) WHERE (status = 'CONFIRMED')
);
```

Enforcing the active-booking-limit (max 2 per member) is itself a guarded check, structurally identical to inventory-commit guards elsewhere in the book:

```sql
SELECT COUNT(*) FROM bookings WHERE member_id = :memberId AND status = 'CONFIRMED' AND window_start > now();
-- application checks this < limit before proceeding; a unique partial index or trigger
-- can additionally enforce it at the database level for full defense-in-depth
```

## Sequence

```mermaid
sequenceDiagram
    participant M as Member
    participant Elig as Eligibility Check
    participant Avail as Availability
    participant Book as Booking

    M->>Elig: request booking
    Elig->>Elig: tier allows? under limit? court type matches?
    alt ineligible
        Elig-->>M: 422 - not eligible
    else eligible
        Elig->>Avail: check court availability
        Avail->>Book: INSERT booking (EXCLUDE constraint enforced)
        Book-->>M: confirmed
    end
```

## API

```
GET  /v1/courts/{type}/availability?window=
POST /v1/bookings   { courtId, memberId, window }
```

## Concurrency and scaling notes

The eligibility checks (membership tier, booking limit) are typically cheap, single-row lookups run before the more expensive availability/allocation path — ordering the flow this way (fail fast on eligibility) avoids wasting the availability-check and locking machinery on requests that were never going to succeed. The court-overlap exclusion constraint is identical in shape to every other identity-specific-resource case study in this part.

## Key Takeaways

- Sports facility booking is a clean, direct demonstration of the Specification pattern gating eligibility before availability is even checked.
- Ordering checks cheapest-and-most-likely-to-fail-first (eligibility before availability) is a practical, general optimization applicable well beyond this specific domain.
- The underlying booking mechanics (exclusion constraint, immediate allocation) are identical to meeting rooms and movie seats — reinforcing, once again, that domain variety here is mostly about which extra rules gate the same core mechanism.
- Next: [Cloud VM Capacity Reservation](../11-cloud-vm-capacity-reservation/README.md) moves into infrastructure-domain booking, where the "customer" is a workload and the scheduler is fully automated.
