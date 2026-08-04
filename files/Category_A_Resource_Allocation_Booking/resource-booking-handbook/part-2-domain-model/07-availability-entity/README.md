# Availability Entity

> Availability was defined in Part I as a computed answer, not a stored fact. So what, concretely, is the "entity" here?

**Depends on:** [Part I — Availability](../../part-1-foundations/06-availability/README.md), [Resource](../06-resource/README.md), [Inventory](../05-inventory/README.md)
**Used by:** [Part III — Caching](../../part-3-architecture/09-caching/README.md), [Part IV — Concurrency and Double Booking](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md)

## Core Idea

There is no `Availability` table to persist as source of truth — but there is a well-defined `AvailabilityView`, a read model computed from Inventory and Allocation, that deserves its own entity-shaped treatment because of how heavily it's queried, cached, and materialized. This chapter defines that read model precisely, so later chapters (caching, CQRS) have a concrete object to work with.

## Responsibilities

`AvailabilityView` (a DTO/read-model, not an aggregate) answers "how much capacity is free for category X over window W" by combining Inventory's committed counts (or Allocation's overlap query, for unit-ledger models) with the requested window. It has no write operations — it is derived, always, from the underlying Inventory/Allocation write paths.

## Fields

| Field | Type | Notes |
|---|---|---|
| `resourceCategoryId` | `ResourceCategoryId` | |
| `window` | `TimeWindow` | The queried interval |
| `remainingCapacity` | `int` | |
| `computedAt` | `Instant` | Freshness marker — critical if this view is cached |

## Model / Design

```java
public record AvailabilityView(
    ResourceCategoryId categoryId,
    TimeWindow window,
    int remainingCapacity,
    Instant computedAt
) {
    public boolean canSatisfy(int requestedQuantity) {
        return remainingCapacity >= requestedQuantity;
    }
}

public interface AvailabilityReader {
    AvailabilityView read(ResourceCategoryId categoryId, TimeWindow window);
}

// Two implementations, per Part I Chapter 6's read-write asymmetry discussion
public class CachedAvailabilityReader implements AvailabilityReader { /* backed by Redis, Part IV Ch. 3 */ }
public class AuthoritativeAvailabilityReader implements AvailabilityReader { /* reads DB inside the commit transaction */ }
```

The two-implementation split here is not incidental — it's the direct code consequence of Part I, Chapter 6's "optimistic display, pessimistic commit" principle. `CachedAvailabilityReader` backs search/browse; `AuthoritativeAvailabilityReader` is the only one ever called from inside a Hold/Reservation creation transaction.

## Database — the query behind the entity

For calendar inventory:

```sql
SELECT total_capacity - committed_count AS remaining
FROM inventory_buckets
WHERE resource_category_id = :categoryId
  AND bucket_date BETWEEN :windowStart AND :windowEnd;
-- multi-day window: remaining = MIN(remaining) across all buckets in range
```

For unit-ledger (identity-specific) inventory:

```sql
SELECT COUNT(*) AS remaining
FROM resources r
WHERE r.parent_id = :categoryId
  AND r.operational_status = 'ACTIVE'
  AND NOT EXISTS (
      SELECT 1 FROM allocations a
      WHERE a.unit_id = r.id
        AND a.status = 'CONFIRMED'
        AND a.window_start < :windowEnd
        AND a.window_end > :windowStart
  );
```

The `NOT EXISTS` + overlap condition is the entity-level realization of the interval-overlap query first shown in Part I, Chapter 6 — here it's the actual availability computation, not just a validity check for one candidate unit.

## Tradeoffs

| Approach | When to use |
|---|---|
| Compute on every read (no materialization) | Low query volume, or correctness matters more than latency (rare edge-case queries) |
| Cache with TTL + event-driven invalidation | High-read systems (typical search/browse traffic) — the default for most real systems |
| Fully materialized view, refreshed on write | Very high read:write ratios where even cache computation is too slow; requires more write-path complexity |

This table is a refinement of Part I, Chapter 6's caching discussion, now with the entity/query shape to hang each option on — fully elaborated in [Part III, Chapter 9](../../part-3-architecture/09-caching/README.md).

## Common Mistakes

- **Persisting `AvailabilityView` as a table updated in lockstep with Inventory writes**, then treating that table as authoritative — reintroduces the exact dual-write drift problem Part I, Chapter 6 warned against. If a materialized table is used for performance, it must be clearly documented and monitored as a cache, with the write path (Inventory/Allocation) as the real source of truth.
- **Using the cached reader inside a commit-path transaction** — the single most direct way to reintroduce overselling despite having "solved" it with DB constraints elsewhere.

## Interview Angle

- If you propose caching availability (you should, for any system with meaningful read traffic), immediately state which reader is used where — cached for search, authoritative for commit. Interviewers listen for this split specifically.
- "How fresh does availability need to be?" is a probe for whether you understand that search-time staleness is acceptable but commit-time staleness is not — answer accordingly rather than giving one blanket freshness guarantee.

## Key Takeaways

- AvailabilityView is a read model derived from Inventory/Allocation, never an independent source of truth, even when materialized for performance.
- Two reader implementations are standard: a cached one for search/browse, an authoritative one for the commit path — never let the cached one gate a write.
- The interval-overlap query pattern from Part I reappears here as the actual availability computation for unit-ledger resources.
- Next: [Ticket](../08-ticket/README.md) covers the artifact issued once a Reservation is confirmed and paid.
