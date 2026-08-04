# Coworking Space

> A deliberate composite case study: membership tiers gate access (Sports Facilities), desks are fungible drop-in inventory (Parking Lot), and meeting rooms are identity-specific bookings (Meeting Rooms) — all within one system.

**Depends on:** [Sports Facilities](../10-sports-facilities/README.md), [Meeting Rooms](../09-meeting-rooms/README.md), [Parking Lot](../04-parking-lot/README.md)

## Classification

This system doesn't have one classification — it has three, one per resource type it manages, which is itself the point of including it:

| Resource | Granularity | Time model | Allocation timing |
|---|---|---|---|
| Hot desk | Fungible | Duration (daily/hourly drop-in) | Deferred (any free desk) |
| Dedicated desk | Identity-specific | Duration (monthly) | Immediate (assigned at signup) |
| Meeting room | Identity-specific | Duration (hourly, can recur) | Immediate |

## Why this case study exists

Every prior case study modeled a system with one dominant resource type. Real coworking platforms — and, more generally, many real businesses — manage several resource types simultaneously, each with different classifications, inside one product. This chapter's purpose is showing that the framework composes: there is no need for a unified model that forces hot desks and meeting rooms into the same shape. Each resource type gets its own Resource/Inventory/Allocation configuration, and the platform is simply the union of three instances of this book's model, sharing a Customer/Membership context and a single billing/Invoice context.

```mermaid
flowchart TD
    subgraph Shared[Shared context]
        Membership[Membership tier]
        Billing[Invoice / Payment]
    end
    subgraph HotDesk[Hot Desk booking - fungible, counter-based]
        HD[BookingFlowTemplate subclass A]
    end
    subgraph Room[Meeting Room booking - identity-specific, exclusion constraint]
        MR[BookingFlowTemplate subclass B]
    end
    Membership --> HD
    Membership --> MR
    HD --> Billing
    MR --> Billing
```

## Template Method subclasses

```java
public class HotDeskBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        if (!membershipAllowsDropIn.isSatisfiedBy(request)) throw new BookingNotAllowedException();
        return hotDeskCounter.read(request.locationId(), request.date());  // counter-based, like Parking Lot
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return null;   // no specific desk assigned — any free desk, like drive-up parking
    }
}

public class MeetingRoomAtCoworkingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return roomAvailability.read(request.roomId(), request.window());   // exclusion-constraint model
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        return Allocation.bind(hold.items().get(0).id(), hold.roomId(), hold.window());
    }
}
```

Both subclasses share the same `BookingFlowTemplate` skeleton and the same underlying `Membership`/`Invoice` context, but their `checkAvailability`/`performAllocation` overrides are structurally identical to two entirely different earlier case studies (Parking Lot and Meeting Rooms respectively) — copied conceptually, not literally, because each resource type's actual classification is genuinely different, and the template correctly allows this.

## Data model

```sql
-- Hot desks: counter-based, per location per day
CREATE TABLE hot_desk_capacity (location_id UUID NOT NULL, date DATE NOT NULL,
    total INT NOT NULL, committed INT NOT NULL DEFAULT 0, PRIMARY KEY (location_id, date));

-- Meeting rooms: identity-specific, exclusion constraint
CREATE TABLE room_bookings (id UUID PRIMARY KEY, room_id UUID NOT NULL, member_id UUID NOT NULL,
    window_start TIMESTAMPTZ NOT NULL, window_end TIMESTAMPTZ NOT NULL, status VARCHAR(16) NOT NULL,
    CONSTRAINT no_room_overlap EXCLUDE USING gist (
        room_id WITH =, tstzrange(window_start, window_end) WITH &&) WHERE (status = 'CONFIRMED'));

-- Shared membership context
CREATE TABLE memberships (member_id UUID PRIMARY KEY, tier VARCHAR(16), monthly_room_credit_minutes INT);
```

## API

```
GET  /v1/locations/{id}/hot-desks/availability?date=
POST /v1/hot-desk-bookings   { locationId, date }
GET  /v1/rooms/{id}/availability?window=
POST /v1/room-bookings   { roomId, window }
```

## Concurrency and scaling notes

Each resource type's concurrency mechanism is exactly what its own classification recommends — a guarded counter for hot desks, an exclusion constraint for meeting rooms — with no cross-cutting concurrency concern between them, because they don't share inventory. The only shared concern is the membership/credit-balance check (e.g., "3 free meeting room hours per month"), which is itself a guarded, atomic decrement, structurally identical to every other capacity-guard pattern in this book, just scoped to a monthly credit balance instead of a room or desk.

## Key Takeaways

- Coworking space demonstrates that this book's framework composes cleanly across multiple resource types within one product — there's no need to force a unified model onto genuinely different resource classifications.
- Each resource type reuses a previously-covered case study's mechanism nearly verbatim, differing only in which concrete concurrency primitive fits its own classification.
- A shared membership/credit context is itself just another guarded-capacity concern, using the same atomic-decrement pattern as inventory throughout this book.
- Next: [Generic Booking Engine](../14-generic-booking-engine/README.md) closes Part VI by synthesizing everything into one configurable reference implementation.
