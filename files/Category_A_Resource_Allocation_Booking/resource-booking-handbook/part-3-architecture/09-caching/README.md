# Caching

> The full elaboration of the cached/authoritative AvailabilityReader split first introduced in Part II — invalidation strategy, TTLs, and where caching must never be applied.

**Depends on:** [Part II — Availability Entity](../../part-2-domain-model/07-availability-entity/README.md), [Search](../07-search/README.md)
**Used by:** [Part IV — Redis and Kafka](../../part-4-distributed-systems/03-redis-and-kafka-in-booking-systems/README.md)

## Core Idea

Caching in a booking system is safe and necessary for search/browse reads, and actively dangerous if it ever gates a write. This chapter takes the `CachedAvailabilityReader` / `AuthoritativeAvailabilityReader` split from Part II, Chapter 7 and specifies exactly how invalidation, TTLs, and cache-aside patterns work in practice, including the failure modes each choice introduces.

## Concept

### Cache-aside for availability reads

```mermaid
sequenceDiagram
    participant Client
    participant Cache as Redis
    participant DB as PostgreSQL (Inventory)

    Client->>Cache: GET availability:cat123:2026-06-01
    alt cache hit
        Cache-->>Client: cached value
    else cache miss
        Cache->>DB: query inventory_buckets
        DB-->>Cache: fresh value
        Cache->>Cache: SET with TTL
        Cache-->>Client: fresh value
    end
```

This is the standard cache-aside pattern, and it's the right default for the `CachedAvailabilityReader`. The **TTL choice is a direct tradeoff against staleness**: a 30-second TTL means a customer might see slightly stale availability for up to 30 seconds after a change, in exchange for absorbing the vast majority of read load without hitting PostgreSQL.

### Event-driven invalidation for hot items

TTL alone is often too coarse for high-demand items (a flash-sale flight route, a popular concert date) where staleness of even a few seconds causes visible confusion (repeatedly showing "3 seats left" long after sellout). For these, combine TTL with **active invalidation**: when an `InventoryChanged` event fires (Chapter 4's event bus), explicitly evict or update the corresponding cache key rather than waiting for TTL expiry.

```mermaid
flowchart LR
    Write[Reservation commits, Inventory decremented] -->|publish InventoryChanged| Bus[Event Bus]
    Bus --> Invalidator[Cache Invalidator]
    Invalidator -->|DEL or SET fresh value| Cache[(Redis)]
```

### Where caching must never be applied

The authoritative check inside a Hold/Reservation-creation transaction (Part I, Chapter 6) must **never** read from this cache. This isn't a performance optimization opportunity — using a cached value to gate the actual capacity-decrement write reintroduces the exact overselling bug the rest of this book's concurrency chapters (Part IV) work to prevent. The rule is mechanical and simple to enforce: `AuthoritativeAvailabilityReader` has no cache dependency injected into it at all, by construction, not by convention.

### Cache stampede protection

When a popular cache key expires, a burst of simultaneous requests can all miss the cache at once and hammer the database identically — a "thundering herd." Standard mitigations: request coalescing (only one of the simultaneous misses actually queries the DB; others wait on that result), or slightly randomized (jittered) TTLs so many keys don't expire in the same instant.

```java
public class CoalescingCache {
    private final Cache<String, CompletableFuture<AvailabilityView>> inFlight = new ConcurrentHashMap<>();

    public AvailabilityView get(String key, Supplier<AvailabilityView> loader) {
        CompletableFuture<AvailabilityView> future = inFlight.computeIfAbsent(key,
            k -> CompletableFuture.supplyAsync(loader).whenComplete((v, e) -> inFlight.remove(k)));
        return future.join();
    }
}
```

## Model / Design

```java
public class CachedAvailabilityReader implements AvailabilityReader {
    private final RedisTemplate<String, AvailabilityView> redis;
    private final AvailabilityReader fallback;   // reads the DB on miss
    private static final Duration TTL = Duration.ofSeconds(30);

    public AvailabilityView read(ResourceCategoryId categoryId, TimeWindow window) {
        String key = cacheKey(categoryId, window);
        AvailabilityView cached = redis.opsForValue().get(key);
        if (cached != null) return cached;

        AvailabilityView fresh = fallback.read(categoryId, window);
        redis.opsForValue().set(key, fresh, TTL);
        return fresh;
    }
}

// Used ONLY inside the Hold/Reservation transaction — no cache involved, by construction
public class AuthoritativeAvailabilityReader implements AvailabilityReader {
    private final InventoryRepository inventory;
    public AvailabilityView read(ResourceCategoryId categoryId, TimeWindow window) {
        return inventory.queryWithinCurrentTransaction(categoryId, window);
    }
}
```

## Tradeoffs

| Strategy | Pros | Cons |
|---|---|---|
| TTL-only | Simple, no event-wiring needed | Staleness window equal to TTL, felt strongly on hot items |
| TTL + event-driven invalidation | Much fresher for hot items | More moving parts; invalidation itself can race/fail |
| No caching | Always fresh | Doesn't scale past moderate read volume |

| TTL length | Pros | Cons |
|---|---|---|
| Short (seconds) | Fresher | More cache misses, more DB load |
| Long (minutes) | Less DB load | More visible staleness |

## Interview Angle

- "Would you cache availability?" — yes, unconditionally for search/browse, but the answer must include the explicit statement that the commit-time check never reads from that cache. Interviewers listen specifically for this boundary.
- Naming cache stampede/thundering herd and a concrete mitigation (coalescing or jitter) when discussing a flash-sale scenario is a strong, specific signal.

## Key Takeaways

- Cache-aside with a TTL is the default for availability search reads; event-driven invalidation supplements TTL for high-demand items where staleness is especially visible.
- The authoritative, commit-time availability check must have zero cache dependency, enforced structurally (separate class/implementation), not by convention.
- Cache stampede protection (request coalescing, jittered TTLs) matters specifically for popular/scarce items — exactly the high-contention case from Part I's classification framework.
- Next: [Background Jobs and Scaling](../10-background-jobs-and-scaling/README.md) closes Part III with the operational processes (hold expiry, reminders, reallocation) and scaling strategy overall.
