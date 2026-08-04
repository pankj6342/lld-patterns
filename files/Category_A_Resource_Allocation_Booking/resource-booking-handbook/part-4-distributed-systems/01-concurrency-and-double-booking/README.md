# Concurrency and Double Booking

> The single failure mode every prior chapter has been building defenses against. This chapter names it precisely and enumerates every place it can occur.

**Depends on:** [Part II — Allocation](../../part-2-domain-model/04-allocation/README.md), [Part I — Availability](../../part-1-foundations/06-availability/README.md)
**Used by:** [Locking Strategies](../02-locking-strategies/README.md), all of Part IV

## Core Idea

Double booking is what happens when two concurrent operations both believe they've successfully claimed the same unit of capacity, and both proceed to commit. It is not a bug that occasionally slips through poorly written code — it's the default outcome of a naive "check availability, then write" sequence under any real concurrency, and every technique in this chapter exists to close a specific gap in that sequence.

## Concept

### The canonical race condition

```mermaid
sequenceDiagram
    participant T1 as Request A
    participant T2 as Request B
    participant DB as Database

    T1->>DB: SELECT remaining_capacity (returns 1)
    T2->>DB: SELECT remaining_capacity (returns 1)
    T1->>DB: capacity looks fine, proceed to book
    T2->>DB: capacity looks fine, proceed to book
    T1->>DB: INSERT allocation (succeeds)
    T2->>DB: INSERT allocation (succeeds)
    Note over DB: Two allocations now exist for one unit of capacity
```

Both requests read the same pre-commit state, both make the same correct decision given what they saw, and both proceed — the read was **stale by the time the write happened**, and nothing enforced exclusivity between the read and the write. This is precisely the gap Part I, Chapter 6 flagged: an availability read that isn't authoritative and atomic with the subsequent write cannot prevent this outcome, no matter how "correct" the check-then-act logic looks in isolation.

### Where this race can occur in a booking system

| Location | Concrete scenario |
|---|---|
| Hold creation | Two customers click "book" on the last seat simultaneously |
| Allocation binding | Deferred allocation picks the same free unit for two different reservations in the same scheduling pass |
| Inventory decrement | Two concurrent reservations both read `committed_count = 9` against `total_capacity = 10`, both decide there's room |
| Multi-service saga | A distributed transaction spanning Reservation and Allocation services has a window where one service has committed and the other hasn't yet checked |

### Why this is worse under high contention, and why it's specifically a booking-systems problem

Most CRUD systems rarely have two users trying to mutate the exact same row at the exact same instant. Booking systems for popular, scarce resources (concert tickets, flash-sale flights) have this as the *normal* case for the last few units of inventory — hundreds or thousands of concurrent requests genuinely racing for a handful of remaining slots. This is why the classification framework's contention axis (Part I, Chapter 3) is load-bearing: a low-contention system can tolerate a rare, gracefully-handled conflict; a high-contention system needs the concurrency control mechanisms this chapter and the next are about to establish, because conflicts aren't rare edge cases — they're the busiest moment of the system's life (a flash sale) hitting the exact code path most vulnerable to this race.

### The general shape of a correct solution

Every correct fix to this race condition does one of two things: either it makes the check-and-write a single atomic operation (so no other transaction can interleave between them), or it makes the check pessimistic by acquiring an exclusive claim on the row *before* checking, so a competing transaction is forced to wait rather than proceeding on stale data. These are, respectively, optimistic and pessimistic concurrency control — the subject of the next chapter — and the guarded, atomic SQL pattern already used throughout Part II:

```sql
UPDATE inventory_buckets
SET committed_count = committed_count + 1
WHERE resource_category_id = :categoryId
  AND bucket_date = :date
  AND committed_count < total_capacity;
-- 0 rows affected => sold out; this check-and-write is now one atomic statement
```

This single-statement `UPDATE ... WHERE` is the minimal correct fix for the counter-based case: the database, not the application, guarantees that the read (`committed_count < total_capacity`) and the write (`committed_count + 1`) happen as one atomic unit, with the database's own row-level locking preventing any interleaving. This is the pattern first introduced in Part I, Chapter 5 — this chapter names precisely *why* it works: it collapses "check, then act" into one atomic act.

### For identity-specific resources: the exclusion constraint, revisited

For unit-ledger inventory, the equivalent atomic guarantee is the `EXCLUDE USING gist` constraint from Part II, Chapter 4 — it makes the database reject, at commit time, any attempt to create two overlapping `CONFIRMED` allocations for the same unit, regardless of what the application layer believed when it decided to proceed. This is the strongest possible defense: even a badly-racy application, one with no locking discipline whatsoever, cannot produce a double-booked seat if this constraint is in place — the worst outcome becomes a failed `INSERT` on the losing transaction, not silent data corruption.

## Tradeoffs

| Defense | Guarantees | Cost |
|---|---|---|
| Application-level check-then-act (no atomicity) | None under real concurrency | Fast, simple, wrong |
| Single atomic `UPDATE ... WHERE` guard | Correct for counter-based inventory | Requires rethinking "check then write" as one statement |
| DB exclusion constraint | Correct for unit-ledger inventory, even against buggy application code | PostgreSQL-specific; requires range types |
| Explicit locking (next chapter) | Correct for more complex multi-step transactions | Higher latency, contention under very high load |

## Interview Angle

- When asked "how do you prevent double booking," resist the urge to jump straight to "use a lock." The strongest answers first name the race condition precisely (stale read, non-atomic check-then-act), then present the atomic-statement or constraint-based fix as the *minimal* correct solution, reserving explicit locking for cases genuinely too complex for a single atomic statement.
- A common interviewer trap: "what if the check and the write can't be one SQL statement, because there's business logic in between?" — this is the actual motivation for the locking strategies covered next; recognize it as the natural continuation of this chapter, not a stumping question.

## Key Takeaways

- Double booking is the default outcome of any non-atomic check-then-act sequence under concurrency — it is not a rare bug, it's the expected behavior of naive code under load.
- The fix is always some form of atomicity: either collapse check-and-write into one statement/transaction, or acquire an exclusive claim before checking (pessimistic locking, next chapter).
- Counter-based inventory: a guarded, single-statement `UPDATE ... WHERE` is the minimal correct fix.
- Unit-ledger inventory: a database exclusion constraint is the strongest available defense, correct even against buggy application code.
- High-contention systems (Part I, Chapter 3) experience this race constantly during their busiest, highest-value moments — this is precisely why the classification axis matters for deciding how much concurrency-control investment is justified.
- Next: [Locking Strategies](../02-locking-strategies/README.md) covers optimistic vs. pessimistic locking for cases too complex for a single atomic statement.
