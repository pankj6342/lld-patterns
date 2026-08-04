# Scheduling

> When allocation is deferred, something has to actually decide which unit gets bound, and when. This chapter is about that decision-making component.

**Depends on:** [Part I — Reservation vs Allocation](../../part-1-foundations/07-reservation-vs-allocation/README.md), [Part II — Allocation](../../part-2-domain-model/04-allocation/README.md)
**Used by:** Part VI case studies (cloud VM, warehouse dock, hospital)

## Core Idea

A scheduler is the component that performs deferred allocation: given a set of pending reservations and a pool of candidate resource units, it decides which unit satisfies which reservation, according to some policy. This ranges from "pick any free unit" (trivial) to genuinely hard bin-packing/optimization problems (assign hospital operating rooms to minimize idle time; assign VMs to physical hosts to maximize bin-packing density) — and the Kubernetes Pod scheduler is the most widely known real-world instance of this exact problem, generalized.

## Concept

### Scheduling as constrained assignment

```mermaid
flowchart TD
    Pending[Pending Reservations
needing allocation] --> Filter[Filter: which units are eligible?]
    Filter --> Score[Score: rank eligible units by policy]
    Score --> Bind[Bind: create Allocation for best-ranked unit]
    Bind --> Retry{No eligible unit?}
    Retry -->|yes| Queue[Requeue / waitlist]
    Retry -->|no, bound| Done[Allocation created]
```

This filter-score-bind sequence is exactly how Kubernetes schedules Pods onto Nodes: filter out nodes that don't meet resource requirements (predicates), score remaining nodes by a policy (e.g., least-loaded), bind the pod to the winning node. A hotel's room-assignment-at-check-in process, an operating-room scheduler, and Kubernetes's `kube-scheduler` are the same algorithm shape wearing different domain vocabulary — this is the book's central thesis (Part I, Chapter 1) demonstrated concretely at the algorithmic level, not just the entity-modeling level.

### Policies

- **First-fit**: bind to the first eligible unit found. Simple, fast, fine for low-value assignment decisions (most meeting room systems).
- **Best-fit / scoring**: rank eligible units by a domain-specific score — minimize wasted capacity (bin-packing for VMs), maximize customer satisfaction (assign the upgraded room to loyalty-tier customers), minimize operational cost (shortest travel distance between successive warehouse dock assignments).
- **Batch/global optimization**: rather than assigning greedily one reservation at a time, solve for many reservations simultaneously (constraint solvers, integer programming) to reach a better global outcome — used when greedy first-fit/best-fit leaves value on the table (airline seat assignment optimizing total revenue, not just filling seats in request order).

### When scheduling runs

Scheduling can run synchronously (at reservation time, if allocation isn't actually deferred far — e.g., "assign a parking spot right now") or asynchronously as a recurring batch job (nightly room assignment run, hourly dock-scheduling optimization). The trigger is a direct consequence of the [Part I, Chapter 7](../../part-1-foundations/07-reservation-vs-allocation/README.md) allocation-timing decision: the further allocation is deferred, the more likely scheduling runs as a batch process rather than inline with the request.

### Handling scheduling failure

Not every reservation can be successfully scheduled — capacity might be double-counted, a last-minute cancellation of eligible units might occur, or the optimizer might simply fail to find a feasible assignment under given constraints. A production scheduler must have an explicit failure path: requeue for the next scheduling pass, escalate to a human (overbooking/bumping decisions), or notify the customer proactively rather than allowing the reservation to remain silently unallocated.

## Model / Design

```java
public interface SchedulingPolicy {
    Optional<ResourceId> selectUnit(List<ResourceId> eligibleUnits, ReservationItem item);
}

public class FirstFitPolicy implements SchedulingPolicy {
    public Optional<ResourceId> selectUnit(List<ResourceId> eligibleUnits, ReservationItem item) {
        return eligibleUnits.stream().findFirst();
    }
}

public class LeastLoadedPolicy implements SchedulingPolicy {
    private final LoadIndex loadIndex;   // e.g., current utilization per unit
    public Optional<ResourceId> selectUnit(List<ResourceId> eligibleUnits, ReservationItem item) {
        return eligibleUnits.stream().min(Comparator.comparing(loadIndex::currentLoad));
    }
}

public class SchedulerService {
    private final SchedulingPolicy policy;
    private final ResourcePoolQuery pool;

    public void runSchedulingPass(List<ReservationItem> pendingItems) {
        for (ReservationItem item : pendingItems) {
            List<ResourceId> eligible = pool.findEligible(item.categoryId(), item.itemWindow());
            policy.selectUnit(eligible, item)
                  .ifPresentOrElse(
                      unitId -> Allocation.bind(item.id(), unitId, item.itemWindow()),
                      () -> requeue(item));
        }
    }
}
```

`SchedulingPolicy` as a Strategy interface means swapping from first-fit to a bin-packing policy (or a full constraint solver) never touches `SchedulerService`'s orchestration logic — a direct application of Strategy ([Part V, Chapter 1](../../part-5-design-patterns/01-strategy-pattern/README.md)).

## Tradeoffs

| Policy | Pros | Cons |
|---|---|---|
| First-fit | Trivial to implement, fast, predictable | Leaves optimization value on the table |
| Best-fit / scoring | Better utilization/customer outcomes | More computation per assignment; scoring function needs tuning |
| Batch/global optimization | Best overall outcome | Complex to implement/maintain; higher latency; usually needs external solver libraries |

## Interview Angle

- Naming Kubernetes's scheduler explicitly, as the same filter-score-bind pattern applied to a different domain, is a strong way to demonstrate the book's central abstraction claim live in an interview — especially for infrastructure-adjacent roles.
- "What happens if scheduling fails to find a unit?" is a common, easily-missed follow-up — a complete answer includes requeue/waitlist logic and customer notification, not just the happy path.

## Key Takeaways

- Scheduling is deferred allocation's decision-making mechanism: filter eligible units, score them by policy, bind the winner.
- First-fit, best-fit/scoring, and batch/global optimization are the three policy tiers, chosen based on how much value is at stake in getting the assignment right.
- Kubernetes's Pod scheduler is the same filter-score-bind algorithm as a hotel's room-assignment logic — different vocabulary, identical mechanism.
- Scheduling failure needs an explicit path (requeue, escalate, notify) — silent non-allocation is a production incident waiting to happen.
- Next: [API Design](../06-api-design/README.md) covers how Reservation/Hold/Cancel operations are exposed over REST.
