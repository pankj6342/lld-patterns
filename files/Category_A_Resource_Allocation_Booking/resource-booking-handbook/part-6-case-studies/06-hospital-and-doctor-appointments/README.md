# Hospital and Doctor Appointments

> A system requiring multi-resource coordination — doctor, room, and sometimes equipment must all be simultaneously available — with unusually strict cancellation/reschedule handling.

**Depends on:** [Restaurant Reservations](../05-restaurant-reservations/README.md), [Part II — Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Identity-specific (a specific doctor), fungible for rooms/equipment |
| Time model | Instant-per-slot, scheduled in advance |
| Contention | Medium, high for popular specialists |
| Allocation timing | Immediate (the doctor is chosen at booking) |
| Cancellation cost | Often free with notice, but a no-show has real operational cost (idle doctor time) |

## What's different: multi-resource coordination

Booking a surgery, specifically, requires **simultaneous availability of multiple independent resources**: the surgeon (identity-specific), an operating room (fungible within a category, but scarce), and sometimes specific equipment (an MRI-compatible room, a robotic surgery unit). This is the first case study requiring a Reservation with multiple `ReservationItem`s that must **all** succeed atomically, or none should — a partial booking (surgeon confirmed, no room available) is not a valid outcome, unlike, e.g., a multi-city flight where each leg is independently meaningful.

```mermaid
flowchart TD
    Request[Book surgery] --> CheckAll{All of: surgeon free,
room free, equipment free?}
    CheckAll -->|yes, all| Commit[Commit all three holds atomically]
    CheckAll -->|no, any missing| Reject[Reject - no partial booking]
```

This is a direct application of the aggregate-consistency-boundary discipline from [Part II, Chapter 1](../../part-2-domain-model/01-entities-aggregates-relationships/README.md): if these three resources must be checked and committed together as one atomic unit, the Reservation aggregate's `addItem`/commit logic must treat "all items succeed or none do" as an invariant, not just a convenience — implemented either as one multi-row database transaction (if all three resource pools share a database) or, if the equipment/room pools are owned by separate services, a saga (Part IV, Chapter 5) with compensating releases for whichever subset succeeded before a later step failed.

## Template Method subclass

```java
public class SurgeryBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        AvailabilityView surgeon = surgeonAvailability.read(request.surgeonId(), request.window());
        AvailabilityView room = orAvailability.read(request.equipmentCategoryId(), request.window());
        return AvailabilityView.combine(surgeon, room);  // both must be satisfiable
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        // binds surgeon-slot AND room in one saga; compensates surgeon-hold if room allocation fails
        return multiResourceAllocationSaga.run(hold);
    }
}
```

## Data model

```sql
CREATE TABLE appointments (
    id UUID PRIMARY KEY, patient_id UUID NOT NULL, doctor_id UUID NOT NULL,
    room_id UUID, starts_at TIMESTAMPTZ NOT NULL, ends_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(16) NOT NULL,
    CONSTRAINT no_doctor_overlap EXCLUDE USING gist (
        doctor_id WITH =, tstzrange(starts_at, ends_at) WITH &&
    ) WHERE (status = 'CONFIRMED')
);
```

The same `EXCLUDE USING gist` mechanism from [Part II, Chapter 4](../../part-2-domain-model/04-allocation/README.md) applies directly here, now protecting the doctor's calendar instead of a hotel room — a clean, concrete demonstration of the book's reuse thesis: the mechanism didn't change, only the column it's applied to.

## Sequence — multi-resource booking with compensation

```mermaid
sequenceDiagram
    participant P as Patient
    participant Sched as Scheduler
    participant Doc as Doctor Calendar
    participant Room as OR Booking

    P->>Sched: request surgery slot
    Sched->>Doc: hold surgeon slot
    Sched->>Room: hold OR + equipment
    alt room hold fails
        Sched->>Doc: compensate: release surgeon hold
        Sched-->>P: no availability, try another time
    else both succeed
        Sched-->>P: confirmed
    end
```

## API

```
GET  /v1/doctors/{id}/availability?window=
POST /v1/appointments   { doctorId, patientId, window, equipmentCategoryId? }
POST /v1/appointments/{id}/reschedule
```

## Concurrency and failure notes

The multi-resource atomic-or-nothing requirement is this domain's central distributed-systems challenge — solved either by co-locating doctor/room/equipment inventory in one database (simplest, works for a single-hospital system) or a full saga with compensation (needed if these pools are managed by genuinely separate services, e.g., a hospital network sharing equipment across sites). No-show handling is an operational, not architectural, concern, but the underlying state machine (Part II, Chapter 12) needs a `NO_SHOW` terminal state distinct from `CANCELLED`, since it typically carries different billing/reporting consequences.

## Key Takeaways

- This is the book's first case study requiring atomic multi-resource booking (surgeon + room + equipment) — modeled as either one transaction or a saga with compensation, depending on whether the resource pools share a database.
- The doctor-calendar overlap constraint reuses Part II's `EXCLUDE USING gist` mechanism verbatim, applied to a person's schedule instead of a room.
- Next: [Rental Cars](../07-rental-cars/README.md) covers a duration-based, identity-specific-at-pickup system with its own location-transfer wrinkle.
