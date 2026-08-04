# Redis and Kafka in Booking Systems

> Two specific infrastructure components booking systems reach for constantly — distributed locks/rate limiting via Redis, and durable event streaming via Kafka — with the correctness hazards each introduces.

**Depends on:** [Locking Strategies](../02-locking-strategies/README.md), [Part III — Caching](../../part-3-architecture/09-caching/README.md), [Part III — Event-Driven Architecture](../../part-3-architecture/04-event-driven-architecture-and-cqrs/README.md)
**Used by:** [Saga and Outbox](../05-saga-and-outbox/README.md)

## Core Idea

Redis and Kafka show up in nearly every real booking system's infrastructure diagram, but for different reasons and with different correctness hazards: Redis is used for caching (already covered), distributed locks, and rate limiting; Kafka is used as the durable, ordered transport for the domain events from Part II's coupling table. Using either without understanding its specific failure modes reintroduces exactly the bugs Part IV exists to prevent.

## Concept

### Distributed locks with Redis

A database row lock (Chapter 2) only works within one database. Coordinating exclusivity across services — e.g., ensuring only one instance of a scheduling job processes a given reservation at a time — needs a lock that multiple processes, potentially talking to different databases, can agree on. Redis is the standard choice, using `SET key value NX EX ttl` (set-if-not-exists with a TTL):

```
SET lock:reservation:5e21 worker-7 NX EX 30
```

If this succeeds, `worker-7` holds the lock for 30 seconds. Any other worker's identical `SET ... NX` fails, meaning it doesn't hold the lock and should back off.

### The hazard: lock expiry vs. process pause

If `worker-7` is paused (GC pause, network partition, slow disk) for longer than the TTL, the lock expires while `worker-7` still believes it holds it — a second worker (`worker-12`) can then acquire the same lock and proceed concurrently with `worker-7`'s eventual resumption. This is not a theoretical concern; GC pauses and network hiccups of several seconds are routine in production JVMs and cloud networks, and a 30-second TTL is not a large safety margin.

```mermaid
sequenceDiagram
    participant W7 as Worker 7
    participant Redis
    participant W12 as Worker 12

    W7->>Redis: SET lock NX EX 30 (succeeds)
    Note over W7: GC pause / network stall, 35 seconds
    Redis->>Redis: lock TTL expires at 30s
    W12->>Redis: SET lock NX EX 30 (succeeds - lock was free)
    Note over W7: resumes, still believes it holds the lock
    Note over W7,W12: Both now proceed concurrently - the bug this lock was meant to prevent
```

Mitigations: attach a monotonically increasing "fencing token" to the lock and require downstream operations (e.g., the database write) to check that the token is still the current one before committing — this converts the distributed lock from the sole source of correctness into a hint, backed by a real, checkable guarantee at the point of consequence (typically a database `WHERE` clause comparing the fencing token). In practice, for the specific problem of preventing double-booking, the database-level defenses from Chapters 1-2 (atomic `UPDATE ... WHERE`, exclusion constraints) should remain the actual source of truth — a Redis lock is an optimization to avoid wasted work (e.g., skip a redundant scheduling attempt), not the last line of defense.

### Rate limiting with Redis

During a flash sale, protecting the availability-check/hold-creation path from being overwhelmed is itself a concurrency concern — not because it causes double-booking directly, but because an overloaded system degrades in ways that make correctness harder to reason about (timeouts, partial failures, retries piling up). A Redis-backed token bucket or sliding-window counter is the standard mechanism, enforced at the API gateway or application layer, connecting directly to the `429` status code introduced in [Part III, Chapter 6](../../part-3-architecture/06-api-design/README.md).

### Kafka as the event bus

Part III, Chapter 4 established events as the transport for cross-aggregate reactions. Kafka is the typical implementation: a durable, partitioned, ordered log. Two properties matter specifically for this domain:

- **Partitioning by aggregate ID** (e.g., partition by `reservationId`) guarantees all events for one reservation are processed in order by the same consumer instance — critical, because processing `PaymentSucceeded` before `HoldCreated` for the same reservation, out of order, would be a correctness bug.
- **At-least-once delivery** is Kafka's default guarantee, not exactly-once in the general case — this is precisely why [Part II, Chapter 12](../../part-2-domain-model/12-state-machines/README.md)'s idempotent-handler requirement exists. Kafka does not remove the need for idempotency; it makes idempotency the mechanism that turns "at least once" into an effectively-once outcome from the domain's perspective.

## Model / Design

```java
public class RedisDistributedLock {
    private final RedisTemplate<String, String> redis;

    public Optional<String> tryLock(String key, Duration ttl) {
        String token = UUID.randomUUID().toString();
        Boolean acquired = redis.opsForValue().setIfAbsent(key, token, ttl);
        return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
    }

    public void unlock(String key, String token) {
        // Lua script: only delete if the value still matches our token
        // (prevents releasing a lock we no longer actually hold)
        String script = "if redis.call('get', KEYS[1]) == ARGV[1] then " +
                         "return redis.call('del', KEYS[1]) else return 0 end";
        redis.execute(new DefaultRedisScript<>(script, Long.class), List.of(key), token);
    }
}
```

The Lua script for `unlock` matters: without it, a naive `DEL key` could delete a lock that a *different* worker has since legitimately acquired (after this worker's own lock already expired) — the compare-and-delete pattern prevents releasing someone else's lock.

## Tradeoffs

| | Redis distributed lock | Database row lock (`FOR UPDATE`) |
|---|---|---|
| Scope | Cross-service, cross-database | Single database only |
| Correctness guarantee | Best-effort; needs fencing tokens for strong guarantees | Strong, transactional |
| Recommendation for double-booking prevention | Use as an optimization/fast-path only | This should remain the actual source of truth |

## Interview Angle

- "How would you implement a distributed lock?" — naming `SET NX EX` is table stakes; naming the expiry-vs-pause hazard and fencing tokens is what separates a strong answer.
- A sharp, correct position to take: for the specific problem of preventing double-booking, don't rely on a Redis lock as the sole defense — the database-level mechanisms from Chapters 1-2 should remain authoritative, with Redis locks used only to reduce wasted work, not to guarantee correctness.
- "Does Kafka guarantee exactly-once processing?" — the precise answer is at-least-once delivery, with idempotent handlers making the net effect exactly-once from the domain's perspective; conflating "exactly-once semantics" (a Kafka producer feature for writes) with end-to-end business idempotency is a common and important distinction to get right.

## Key Takeaways

- Redis distributed locks are useful for cross-service coordination but have a fundamental hazard (lock expiry during a process pause) that database transactions don't have — use fencing tokens, and never make them the sole defense against double-booking.
- Kafka partitioned-by-aggregate-ID guarantees ordered delivery for a given reservation's events, which matters because out-of-order event processing is a real correctness risk.
- Kafka's at-least-once delivery is exactly why idempotent event handlers (Part II, Chapter 12) are mandatory, not optional hardening.
- Next: [Event Sourcing](../04-event-sourcing/README.md) covers modeling entity state as a sequence of events rather than a mutable row — a natural extension of the event infrastructure just covered.
