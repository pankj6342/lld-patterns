# Cloud VM Capacity Reservation

> Infrastructure-domain booking where the "customer" is a workload and allocation is fully automated bin-packing — the payoff chapter for Part III's scheduling material.

**Depends on:** [Part III — Scheduling](../../part-3-architecture/05-scheduling/README.md), [Sports Facilities](../10-sports-facilities/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Fungible (any host with enough free capacity satisfies a VM request) |
| Time model | Duration, often open-ended (no fixed end time until explicitly terminated) |
| Contention | High during capacity crunches (regional shortages of a popular instance type) |
| Allocation timing | Deferred, resolved by an automated scheduler, typically within milliseconds |
| Cancellation cost | Free, usually billed by actual usage duration |

## Why this is the payoff chapter for Part III's scheduler

Everything in [Part III, Chapter 5](../../part-3-architecture/05-scheduling/README.md) was written with this exact system in mind: a request for capacity ("2 vCPU, 4GB RAM, us-east") is filtered against hosts with sufficient free resources, scored by a bin-packing objective (minimize fragmentation, or spread for fault tolerance, depending on policy), and bound to a winning host — the filter-score-bind sequence, unmodified, is literally how Kubernetes's `kube-scheduler` and most cloud providers' VM placement services work. There is no human "browsing availability" here; the scheduler runs continuously against a stream of placement requests.

```mermaid
flowchart TD
    Request[VM placement request: 2 vCPU, 4GB] --> Filter[Filter: hosts with >= 2 vCPU, 4GB free]
    Filter --> Score[Score: bin-packing density or fault-tolerance spread]
    Score --> Bind[Bind: place VM on winning host]
    Bind --> Fail{No host fits?}
    Fail -->|yes| Queue[Queue / trigger autoscale / reject with capacity error]
```

## Template Method subclass

```java
public class VmCapacityBookingFlow extends BookingFlowTemplate {
    protected AvailabilityView checkAvailability(BookingRequest request) {
        return hostCapacityReader.aggregateFreeCapacity(request.instanceType(), request.region());
    }
    protected Reservation createHold(BookingRequest request) {
        return Reservation.createHold(request.workloadId(), request.window(), Duration.ofSeconds(5));
        // extremely short hold TTL — placement decisions happen in milliseconds, not minutes
    }
    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        List<HostId> eligible = hostPool.filterByCapacity(hold.instanceType());
        HostId winner = binPackingPolicy.selectUnit(eligible, hold.items().get(0))
            .orElseThrow(() -> new InsufficientCapacityException());
        return Allocation.bind(hold.items().get(0).id(), winner, hold.window());
    }
    protected PaymentResult collectPayment(Reservation hold) {
        return PaymentResult.deferredToUsageBilling();  // billed after the fact by actual duration, not upfront
    }
}
```

Both overrides of `collectPayment` (this one, and Restaurant's in Chapter 5) demonstrate the same Template Method extension point solving genuinely different problems — a further concrete instance of Part V's "methods with a default, selectively overridden" guidance.

## Data model

```sql
CREATE TABLE hosts (id UUID PRIMARY KEY, region VARCHAR(32), total_vcpu INT, total_mem_gb INT);
CREATE TABLE vm_allocations (
    id UUID PRIMARY KEY, host_id UUID NOT NULL REFERENCES hosts(id),
    vcpu INT NOT NULL, mem_gb INT NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'RUNNING',
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(), terminated_at TIMESTAMPTZ
);

-- Free capacity per host, computed, not stored:
SELECT h.id, h.total_vcpu - COALESCE(SUM(v.vcpu), 0) AS free_vcpu
FROM hosts h LEFT JOIN vm_allocations v ON v.host_id = h.id AND v.status = 'RUNNING'
GROUP BY h.id;
```

This aggregate query is the direct realization of [Part I, Chapter 6](../../part-1-foundations/06-availability/README.md)'s "availability is computed, not stored" principle at very high write volume — at real cloud-provider scale, this aggregation is typically maintained incrementally (a materialized/cached free-capacity-per-host view updated on each allocation change) rather than recomputed from scratch per placement decision, exactly the caching discipline from Part III, Chapter 9, applied here because placement decisions happen far too frequently to tolerate a full aggregation query each time.

## Sequence

```mermaid
sequenceDiagram
    participant Workload
    participant Sched as Scheduler
    participant Hosts

    Workload->>Sched: request 2 vCPU, 4GB
    Sched->>Hosts: filter hosts with sufficient free capacity
    Sched->>Sched: score by bin-packing policy
    Sched->>Hosts: bind VM to winning host
    alt no host fits
        Sched-->>Workload: InsufficientCapacityException
        Sched->>Sched: trigger autoscale (provision new host) if policy allows
    else
        Sched-->>Workload: VM running on Host X
    end
```

## API

```
POST /v1/vm-requests   { instanceType, region }
DELETE /v1/vm-allocations/{id}
```

## Concurrency and scaling notes

Placement decisions happen at extremely high frequency compared to any other case study in this book — the free-capacity view must be both fast to read and safe under massive write concurrency, making this the strongest real-world case for optimistic locking with retry (Part IV, Chapter 2) on the per-host capacity row, since pessimistic locking at this request volume would serialize placement decisions unacceptably. Insufficient capacity triggering autoscaling (provisioning new hosts) is this domain's version of the "scheduling failure escalation path" from Part III, Chapter 5 — rather than a human-facing waitlist, the escalation is an automated infrastructure-provisioning action.

## Key Takeaways

- Cloud VM placement is the clearest real-world instance of Part III's filter-score-bind scheduler, running continuously and automatically rather than triggered by a human booking action.
- Free capacity is computed, not stored, but at this request volume it's typically maintained incrementally/cached rather than aggregated fresh per decision.
- Optimistic locking is the practical default here given placement request volume; pessimistic locking would serialize unacceptably.
- Scheduling failure (no host fits) escalates to automated autoscaling rather than a human waitlist — the same escalation concept from Part III, domain-appropriately automated.
- Next: [Warehouse Dock Scheduling](../12-warehouse-dock-scheduling/README.md) covers a system optimizing sequence/ordering of resource use, not just occupancy.
