# Warehouse Dock Scheduling

> A system where the scarce resource is a sequence of narrow time windows, and the scheduling objective is minimizing total wait/turnaround time across many trucks, not just filling slots.

**Depends on:** [Cloud VM Capacity Reservation](../11-cloud-vm-capacity-reservation/README.md), [Part III — Scheduling](../../part-3-architecture/05-scheduling/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Identity-specific (dock 3) |
| Time model | Instant/fixed-slot, tightly packed (15-30 minute windows) |
| Contention | High during peak shipping periods |
| Allocation timing | Deferred to a batch optimization pass, run ahead of the shipping day |
| Cancellation cost | Operationally costly (a missed dock slot cascades delays) even if not financially penalized |

## What's new: sequencing, not just occupancy

Unlike a meeting room (where each booking is independent), dock scheduling has a genuine sequencing/ordering optimization problem: minimizing total truck wait time, or maximizing dock utilization, depends on the *order* in which trucks are assigned slots relative to their arrival estimates, load/unload durations, and downstream cascading effects (a late truck delays everything scheduled after it at that dock). This pushes past the first-fit/best-fit scoring used elsewhere in Part VI into genuine batch/global optimization — [Part III, Chapter 5's third policy tier](../../part-3-architecture/05-scheduling/README.md), rather than the simpler tiers most other case studies needed.

```mermaid
flowchart LR
    Trucks[Incoming trucks with ETAs] --> Optimizer[Batch optimizer: minimize total wait/turnaround]
    Optimizer --> Assignment[Dock + time-slot assignment for all trucks]
    Assignment --> Reoptimize{Truck running late?}
    Reoptimize -->|yes| Optimizer
```

## Template Method subclass

```java
public class DockSchedulingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return dockAvailability.read(request.dockCategoryId(), request.window());
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        // does NOT bind immediately — queues for the next batch optimization run
        pendingAssignments.enqueue(hold);
        return null;
    }
}

public class DockBatchOptimizer {
    @Scheduled(cron = "0 0 * * * *")   // hourly re-optimization
    public void run() {
        List<PendingAssignment> pending = pendingAssignments.drain();
        Assignment[] result = globalOptimizer.solve(pending, currentDockState());
        Arrays.stream(result).forEach(a -> Allocation.bind(a.reservationItemId(), a.dockId(), a.window()));
    }
}
```

This is the first case study whose `performAllocation` doesn't bind anything at all — it enqueues, deferring entirely to a genuinely separate batch process, because the assignment decision for one truck cannot be made correctly in isolation from the others', unlike every prior case study's essentially-independent allocation decisions.

## Data model

```sql
CREATE TABLE docks (id UUID PRIMARY KEY, warehouse_id UUID NOT NULL);
CREATE TABLE dock_assignments (
    id UUID PRIMARY KEY, dock_id UUID NOT NULL REFERENCES docks(id),
    truck_id UUID NOT NULL, window_start TIMESTAMPTZ NOT NULL, window_end TIMESTAMPTZ NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'CONFIRMED',
    CONSTRAINT no_dock_overlap EXCLUDE USING gist (
        dock_id WITH =, tstzrange(window_start, window_end) WITH &&
    ) WHERE (status = 'CONFIRMED')
);
```

Even though assignment is decided by a global optimizer rather than a simple filter-score-bind, the resulting rows still go through the same exclusion constraint as every other identity-specific case study — the optimizer's output is just a smarter way of deciding *which* assignment to attempt; the database still enforces that the attempt is actually valid.

## Sequence

```mermaid
sequenceDiagram
    participant Truck
    participant Queue as Pending Assignments
    participant Optimizer as Batch Optimizer
    participant Dock as Dock Assignments

    Truck->>Queue: request dock slot (ETA, load duration)
    Note over Optimizer: hourly batch run
    Optimizer->>Queue: drain pending requests
    Optimizer->>Optimizer: solve for minimum total wait time
    Optimizer->>Dock: commit assignments (EXCLUDE constraint enforced per assignment)
    Dock-->>Truck: notified of assigned slot
```

## API

```
POST /v1/dock-requests   { truckId, eta, loadDurationMinutes }
GET  /v1/dock-requests/{id}/assignment
```

## Concurrency and scaling notes

Because assignment is batch-computed, the concurrency concern shifts from "many simultaneous requests for one slot" (the movie-ticket shape) to "the optimizer's proposed assignments must still be validated against real-time changes" (a dock going offline for maintenance between optimization runs) — the exclusion constraint is what catches this: if the optimizer's proposed assignment has gone stale by commit time, the `INSERT` simply fails and that truck is requeued for the next run, exactly the same failure-handling shape as [Part III, Chapter 5's scheduling-failure escalation](../../part-3-architecture/05-scheduling/README.md).

## Key Takeaways

- Dock scheduling requires genuine batch/global optimization, not just per-request filter-score-bind, because assignments are interdependent (one truck's slot affects others' optimal slots).
- Even with optimizer-driven assignment, the database-level exclusion constraint remains the actual correctness guarantee — the optimizer proposes, the constraint disposes.
- This is the first case study where `performAllocation` legitimately returns nothing and defers entirely to an asynchronous batch process.
- Next: [Coworking Space](../13-coworking-space/README.md) combines several previously-seen wrinkles (membership tiers, fungible desks, identity-specific meeting rooms) into one system.
