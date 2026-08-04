# Availability

> Is availability a stored fact or a computed answer — and why does getting this wrong cause most booking-system correctness bugs?

**Depends on:** [Inventory Models](../05-inventory-models/README.md)
**Used by:** [Reservation vs Allocation](../07-reservation-vs-allocation/README.md), [Part III Chapter 9 (Caching)](../../part-3-architecture/09-caching/README.md), [Part IV](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md)

## Core Idea

Availability is a **derived, time-scoped answer**, not a stored fact: it is Inventory minus everything currently committed against it (confirmed Reservations, active Holds, and in some models, in-flight Allocations). Treating availability as an independently-stored value that's updated in parallel with inventory — rather than computed from it — is the single most common source of the "why does the UI say available but booking fails" bug class.

## Concept

### Availability as a query, not a table

The temptation is to maintain an `availability` table updated whenever a reservation is made. This duplicates state that inventory already encodes, and the two copies drift under concurrent writes, retries, and partial failures. The correct mental model:

```
Availability(resource, time_window) = Inventory.capacity(resource, time_window)
                                       - Σ committed_claims(resource, time_window)
```

Where `committed_claims` includes confirmed Reservations, active Allocations, and (per the Chapter 2 lifecycle) active Holds — because a Hold must reduce visible availability, or two customers could simultaneously "see" and check out the same last unit.

This doesn't mean availability can't be cached (it usually must be, for read performance — see [Caching](../../part-3-architecture/09-caching/README.md)) — it means the cache must be explicitly understood as a derived, potentially-stale view, with the inventory commit path as the single source of truth, never the reverse.

### The read-write asymmetry

Availability is read far more often than inventory is written — every search, every page load of a hotel or flight listing, queries availability, while writes only happen at the point of Hold/Reservation/Cancellation. This asymmetry (often 100:1 or higher in read:write ratio) is why availability computation is one of the most heavily cache-and-index-optimized paths in any booking system, and why Part III dedicates a full chapter to caching strategy specifically because of this chapter's implications.

```mermaid
flowchart LR
    Search1[Search request] --> Cache{Cached availability?}
    Cache -->|hit, fresh| Return1[Return cached answer]
    Cache -->|miss/stale| Compute[Compute from Inventory]
    Compute --> Return2[Return + refresh cache]
    Write[Reservation/Cancellation] --> Invalidate[Invalidate/update cache]
    Invalidate --> Compute
```

### Optimistic display, pessimistic commit

A subtle but important asymmetry: the availability shown during *search* can be optimistic (slightly stale, cached, eventually consistent) because no commitment is being made yet. The availability check performed at the moment of *Hold or Reservation creation* must be pessimistic/authoritative — it is the one read that gates a write, and it must be consistent with whatever concurrency control protects the actual commit (Part IV, Chapters 1-2). Many real incidents trace back to conflating these two reads: using the cached search-time availability number as the gate for the commit, instead of re-checking against the source of truth inside the transaction that creates the Hold/Reservation.

### Interval overlap availability

For calendar/duration inventory (Chapter 5, Model 2), computing availability for a requested window `[start, end)` means checking that no bucket in that range is exhausted — or, for range-table inventory, that no existing committed interval overlaps the requested one:

```sql
-- Range-table overlap check (PostgreSQL range types)
SELECT COUNT(*) = 0 AS is_available
FROM reservations
WHERE resource_id = :resourceId
  AND status IN ('RESERVED', 'ALLOCATED', 'CONFIRMED')
  AND during && tstzrange(:requestedStart, :requestedEnd);
```

The `&&` operator is PostgreSQL's range-overlap operator; pairing it with a `GiST` index on `during` makes this efficient even with large numbers of reservations per resource.

## Model / Design

```java
public interface AvailabilityService {
    AvailabilityResult check(ResourceCategoryId categoryId, TimeWindow window, int quantity);
}

public record AvailabilityResult(boolean available, int remainingCapacity, Instant computedAt) {}
```

Two implementations typically coexist: a cached, eventually-consistent one for search (`SearchAvailabilityService`), and an authoritative one used only inside the Hold/Reservation write path (`AuthoritativeAvailabilityService`) that reads with the same isolation guarantees as the commit itself — this split is revisited concretely in [Part IV, Chapter 1](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md).

## Tradeoffs

| Approach | Pros | Cons |
|---|---|---|
| Compute availability on every read, no cache | Always correct | Doesn't scale to high search QPS |
| Cache availability, invalidate on write | Scales for search | Requires careful invalidation; must never be used as the commit-time gate |
| Precompute/materialize availability (e.g., nightly or event-driven) | Very fast reads | Freshness lag; needs a reconciliation job |

## Interview Angle

- "How do you make search fast without overselling?" is testing exactly this chapter: cached/optimistic reads for search, authoritative re-check at commit time. Candidates who propose a single mechanism for both are missing the read-write asymmetry.
- A very common interview bug scenario: "the UI showed 1 seat available, two people clicked book, what happens?" The correct answer is that the *authoritative* check happens inside the transaction/lock that performs the Hold, and only one of the two commit attempts succeeds — the UI-level number was never a guarantee.
- Naming "availability is derived, not stored" explicitly is a strong, concise signal of seniority.

## Key Takeaways

- Availability = Inventory capacity minus committed claims (Reservations, Allocations, active Holds); it is computed, not independently stored.
- Search-time availability can be cached/optimistic; commit-time availability check must be authoritative and consistent with the concurrency control protecting the write.
- The read:write ratio for availability is typically very high, which is why caching strategy (Part III) is a dedicated concern.
- For calendar/duration models, availability is an interval-overlap question, efficiently answered with range types and GiST indexes in PostgreSQL.
- Next: [Reservation vs Allocation](../07-reservation-vs-allocation/README.md) formalizes the distinction this chapter has been assuming throughout.
