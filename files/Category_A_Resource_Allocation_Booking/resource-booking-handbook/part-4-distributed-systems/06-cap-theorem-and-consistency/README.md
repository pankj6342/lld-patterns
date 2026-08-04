# CAP Theorem and Consistency

> Different parts of a booking system should make different CAP tradeoffs — treating "consistency vs. availability" as one system-wide decision is the mistake this chapter corrects.

**Depends on:** [Saga and Outbox](../05-saga-and-outbox/README.md), [Part I — Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md)
**Used by:** [Inventory Synchronization](../07-inventory-synchronization/README.md)

## Core Idea

CAP theorem states that under a network partition, a distributed system must choose between consistency (every read sees the latest write) and availability (every request gets a response, possibly stale). The mistake most designs make is answering this question once for "the system" — the right level of granularity is per bounded context, because Reservation/Allocation and Availability/Search have genuinely different correctness requirements.

## Concept

### Where booking systems must choose consistency (CP)

The Allocation write path — the moment a specific unit is bound to a reservation — cannot tolerate serving a stale "yes, available" answer that leads to a committed double-booking. This is a **CP** requirement: under a partition, this path must refuse to proceed (return an error, degrade to a smaller-scope operation) rather than risk an inconsistent commit. This is precisely why Part IV, Chapters 1-2 anchor correctness in database-level atomicity and constraints — those mechanisms are how a single-node/single-shard database achieves strong consistency for the write path without needing to reason about partitions at the application level at all (the partition tolerance question is pushed down to the database's own replication/consensus mechanism, e.g. PostgreSQL's synchronous replication or a distributed SQL engine's consensus protocol).

### Where booking systems should choose availability (AP)

The Availability *read* path (search/browse, Part III Chapters 7 and 9) should remain available even if it's serving slightly stale data during a partition — refusing to show search results because one cache replica is unreachable is a worse customer experience than showing a five-second-stale availability count. This is the CAP-theorem-level justification for the cached/authoritative split that's been a recurring theme since Part I, Chapter 6: the two reads have different CAP requirements, so they should be architected differently, not uniformly.

```mermaid
flowchart TD
    subgraph CP[CP: prioritize consistency]
        Alloc[Allocation write path]
        Payment[Payment capture]
    end
    subgraph AP[AP: prioritize availability]
        Search[Search / browse availability]
        Notif[Notification delivery]
    end
```

### PACELC — the more complete framing

CAP only describes behavior during a partition, but partitions are rare; the more common day-to-day tradeoff is latency vs. consistency even when the network is healthy (the "ELC" of PACELC: Else, Latency, or Consistency). A synchronously-replicated database gives strong consistency but pays a latency cost on every write (waiting for replica acknowledgment); an asynchronously-replicated one is faster but can lose recent writes or serve stale reads from a lagging replica. This is the more relevant day-to-day framing for most booking-system infrastructure decisions — e.g., choosing synchronous vs. asynchronous replication for the Reservation database — since actual network partitions are rarer than the everyday latency-vs-freshness tradeoff of replica lag.

### Consistency models in practice

| Model | Where used | Guarantee |
|---|---|---|
| Strong/linearizable | Allocation commit (within one DB/shard) | Every read sees the latest committed write |
| Read-your-own-writes | Customer viewing their own just-created reservation | The customer sees their own write immediately, even if global replication lags |
| Eventual consistency | Search index, cached availability, analytics | Converges to correct state eventually; no bound on staleness beyond operational targets |

"Read-your-own-writes" deserves particular attention: it's a common, achievable middle ground that avoids the customer-facing confusion of "I just booked this, why does the page still show it as available" without paying for global strong consistency — typically implemented by routing a user's own subsequent reads to the primary/leader (or a replica guaranteed caught up) for some short window after their own write.

## Model / Design

```java
public interface ConsistencyPolicy {
    // Which node/replica should serve this read?
}

public class ReadYourOwnWritesPolicy implements ConsistencyPolicy {
    // Route to primary if the customer's own write happened within the last N seconds;
    // otherwise route to nearest replica for lower latency.
}
```

This is less about a specific code snippet and more an infrastructure/routing decision (database driver read-preference settings, or an application-level "sticky session to primary" rule after a write) — worth stating plainly rather than over-engineering into a false abstraction.

## Tradeoffs

| Path | CAP choice | Justification |
|---|---|---|
| Allocation/Payment commit | CP | Overselling/double-charging is a worse failure than temporary unavailability |
| Search/browse availability | AP | Stale-but-available beats unavailable; staleness window is bounded and acceptable |
| Notification delivery | AP | A delayed notification is far preferable to blocking the booking flow (Part III, Chapter 8) |

## Interview Angle

- "Is this system CP or AP?" is often a trick question if answered for "the system" as a whole — the strong answer names the specific components and justifies each independently, exactly as this chapter does.
- PACELC, mentioned by name, is a genuine differentiator in interviews — most candidates stop at CAP and never address the latency-consistency tradeoff that applies even without a partition.
- "How do you avoid the 'I just booked it but it still shows available' problem?" is a direct probe for read-your-own-writes — naming this pattern specifically, rather than a vague "just make it consistent," is the strong answer.

## Key Takeaways

- CAP tradeoffs should be made per bounded context, not once for the whole system — Allocation/Payment need CP; Search/Availability-reads should be AP.
- PACELC is the more relevant day-to-day framing since network partitions are rare but latency-vs-consistency tradeoffs (e.g., replication lag) are constant.
- Read-your-own-writes is a practical middle ground that solves the most visible customer-facing staleness complaint without requiring global strong consistency.
- Next: [Inventory Synchronization](../07-inventory-synchronization/README.md) applies these consistency choices concretely to keeping multiple inventory representations (cache, search index, external channels) aligned.
