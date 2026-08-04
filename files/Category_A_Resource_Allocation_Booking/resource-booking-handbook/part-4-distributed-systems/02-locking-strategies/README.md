# Locking Strategies

> When the fix can't be a single atomic SQL statement, you need an actual lock. Optimistic or pessimistic — and at what granularity?

**Depends on:** [Concurrency and Double Booking](../01-concurrency-and-double-booking/README.md), [Part II — Reservation](../../part-2-domain-model/02-reservation/README.md) (the `version` column)

## Core Idea

Pessimistic locking prevents conflicts by making competing transactions wait; optimistic locking allows them to proceed and detects conflicts at commit time, retrying the loser. Neither is universally correct — the choice depends on contention level and transaction length, both classification-framework concerns from Part I, Chapter 3.

## Concept

### Pessimistic locking

A transaction acquires an exclusive lock on the row(s) it needs before doing anything else, forcing any competing transaction to block until the lock is released.

```sql
BEGIN;
SELECT * FROM inventory_buckets
WHERE resource_category_id = :categoryId AND bucket_date = :date
FOR UPDATE;               -- blocks other transactions from locking this row

-- application checks capacity, decides to proceed
UPDATE inventory_buckets SET committed_count = committed_count + 1
WHERE resource_category_id = :categoryId AND bucket_date = :date;
COMMIT;                    -- lock released
```

`FOR UPDATE` is the mechanism: any other transaction attempting `SELECT ... FOR UPDATE` on the same row blocks until this transaction commits or rolls back. This guarantees correctness by construction, at the cost of serializing all contending requests through this row — exactly what you want for the last unit of a flash-sale flight, and exactly what you don't want for a high-traffic but low-conflict-probability path.

### Optimistic locking

A transaction reads data including a `version` column (Part II, Chapter 2 introduced this on `Reservation`), does its work without holding any lock, and on write, checks that the version hasn't changed — if it has, the write fails and the caller retries.

```sql
UPDATE reservations
SET status = 'CONFIRMED', version = version + 1
WHERE id = :id AND version = :expectedVersion;
-- 0 rows affected => someone else modified this reservation first; caller must reload and retry
```

Optimistic locking never blocks — it fails fast at commit time, and the cost of conflict is a retry (cheap) rather than a wait (which can compound under high contention, since queued waiters increase the time everyone else waits too). It's the right default for **most** of the domain: updates to a specific Reservation by its own customer rarely race against another update to the *same* reservation, so paying for a lock upfront is wasted cost in the common case.

### Choosing per Part I's contention axis

```mermaid
flowchart TD
    Q1{High contention on this specific row/resource?} -->|Yes| Pessimistic[Pessimistic locking]
    Q1 -->|No| Q2{Is the transaction short and simple?}
    Q2 -->|Yes| Optimistic[Optimistic locking]
    Q2 -->|No, complex multi-step| Pessimistic
```

The last unit of a scarce, high-demand resource (Part I, Chapter 3's high-contention case) is exactly where pessimistic locking earns its cost: many competing transactions for one row means most of them would fail and retry under optimistic locking anyway, and retries under extreme contention can thrash (repeatedly losing the race) rather than making progress. For the vast majority of reservation operations — a customer viewing/modifying their own booking, a typical (non-flash-sale) capacity check — optimistic locking's lower overhead wins.

### Locking granularity

Locking an entire `resource_category` row for every booking attempt serializes unrelated requests unnecessarily if the underlying model could be more fine-grained (e.g., locking only the specific calendar bucket-date being booked, not the whole category). Correct granularity means locking exactly the smallest unit of data whose consistency actually matters for the operation — over-broad locking is a common, avoidable source of throughput collapse under load that looks identical to a genuine contention problem until profiled.

### Distributed locks (preview)

When the resource being protected isn't a single database row — e.g., coordinating a multi-step scheduling pass across services (Part III, Chapter 5) — a database row lock isn't available, and a distributed lock (typically Redis-based) is used instead. This is covered fully in [Chapter 3](../03-redis-and-kafka-in-booking-systems/README.md), because it introduces its own correctness hazards (lock expiry vs. process pause, split-brain) beyond what a single-database transaction has to worry about.

## Model / Design

```java
@Retryable(maxAttempts = 3, backoff = @Backoff(delay = 50))
public void confirmReservation(ReservationId id) {
    Reservation r = repository.findById(id).orElseThrow();  // includes version
    r.confirm();
    int updated = repository.updateWithVersionCheck(r);      // optimistic
    if (updated == 0) {
        throw new OptimisticLockException("Reservation was modified concurrently");
        // @Retryable causes this method to re-run: reload, re-check, retry
    }
}

public void bindLastUnitPessimistically(ResourceCategoryId categoryId, LocalDate date) {
    jdbcTemplate.execute("SELECT 1 FROM inventory_buckets " +
        "WHERE resource_category_id = ? AND bucket_date = ? FOR UPDATE", categoryId, date);
    // proceed with commit logic while holding the row lock; released on transaction commit
}
```

## Tradeoffs

| | Pessimistic | Optimistic |
|---|---|---|
| Blocking behavior | Competing transactions wait | No waiting; conflicts detected at write time |
| Throughput under low contention | Unnecessary overhead from lock acquisition | Best — no lock overhead at all |
| Throughput under very high contention on one row | Predictable, serialized | Can thrash — many retries competing for the same write |
| Implementation | `SELECT ... FOR UPDATE` | `version` column + conditional `UPDATE` |
| Best fit | Last-few-units-of-scarce-resource scenarios | The general case — most reservation operations |

## Interview Angle

- "Optimistic or pessimistic locking for the booking flow?" — the strongest answer is "it depends on contention for that specific resource," followed by the concrete criterion from this chapter, rather than a blanket preference.
- A good follow-up to raise proactively: retries under optimistic locking need a cap and backoff (shown in the `@Retryable` example) — infinite retry under sustained high contention just becomes a different flavor of thrashing.
- Locking granularity (row-level vs. category-level vs. whole-table) is a favorite probing question; naming that over-broad locks masquerade as "contention problems" when they're really granularity problems is a strong, specific insight.

## Key Takeaways

- Pessimistic locking (`SELECT ... FOR UPDATE`) blocks competitors and guarantees correctness by construction — best for a small number of rows under extreme, sustained contention.
- Optimistic locking (version column + conditional update) never blocks, fails fast, and is the right default for the majority of reservation operations where conflicts are the exception, not the rule.
- Lock at the smallest granularity whose consistency actually matters — over-broad locking creates apparent "contention" that's really a granularity mistake.
- Distributed (cross-service, cross-database) locking is a related but distinct problem with its own hazards, covered next.
- Next: [Redis and Kafka in Booking Systems](../03-redis-and-kafka-in-booking-systems/README.md) covers distributed locks and event streaming infrastructure.
