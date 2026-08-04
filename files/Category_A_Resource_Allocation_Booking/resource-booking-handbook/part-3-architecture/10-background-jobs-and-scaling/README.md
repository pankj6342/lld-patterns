# Background Jobs and Scaling

> Part III closing chapter: the recurring, non-request-driven work every booking system needs, and how the pieces built so far actually scale under load.

**Depends on:** [Part II — Reservation](../../part-2-domain-model/02-reservation/README.md), [Caching](../09-caching/README.md), [Scheduling](../05-scheduling/README.md)
**Used by:** Part IV entirely, Part VI case studies

## Core Idea

Not every state transition in Part II's lifecycle is triggered by a user request or a domain event from another service — some are triggered by time itself. Hold expiry, reminder notifications, and batch reallocation runs are all driven by scheduled background jobs, and designing these correctly (idempotent, resumable, monitored) is as important as the request-response paths the rest of Part III focused on.

## Concept

### The recurring jobs every booking system needs

| Job | Trigger | What it does |
|---|---|---|
| Hold expiry sweeper | Runs every few seconds/minutes | Finds `HELD` reservations past `holdExpiresAt` (Part II, Chapter 2's partial index), transitions to `EXPIRED`, releases inventory |
| Reminder dispatcher | Scheduled (e.g., hourly) | Finds upcoming confirmed reservations, triggers reminder notifications (Chapter 8) |
| Deferred allocation/scheduling pass | Scheduled or on-demand | Runs the scheduler (Chapter 5) against pending unallocated reservations |
| Reconciliation job | Scheduled (e.g., nightly) | Detects drift between cached/materialized availability and the authoritative source; corrects it |
| Payment retry sweep | Scheduled | Retries `PENDING`/failed payments per policy, before giving up and cancelling the hold |

### Idempotency and safe re-runs

Background jobs must tolerate being run twice for the same data — a job scheduler retry, a deployment overlap during a rolling restart, or manual re-triggering during an incident are all normal occurrences. The hold-expiry sweeper is a good concrete example:

```sql
UPDATE reservations
SET status = 'EXPIRED'
WHERE status = 'HELD'
  AND hold_expires_at < now()
RETURNING id;
```

This `UPDATE ... WHERE status = 'HELD'` is naturally idempotent: running it twice in quick succession only affects rows still in `HELD` state the second time — already-expired rows are simply not matched again. This mirrors the guard-condition idempotency discipline from Part II, Chapter 12.

### Distributing job execution safely

Running the same scheduled job on multiple instances (for availability/failover) risks duplicate execution — two instances of the hold-expiry sweeper racing to expire the same reservation is harmless given the `WHERE status = 'HELD'` guard above, but not every job is naturally idempotent this way. A distributed lock (leader election, or a simple `SELECT ... FOR UPDATE SKIP LOCKED` claiming pattern) prevents redundant work:

```sql
-- Claim a batch of jobs without blocking other workers
SELECT id FROM scheduled_tasks
WHERE status = 'PENDING' AND run_at <= now()
ORDER BY run_at
LIMIT 100
FOR UPDATE SKIP LOCKED;
```

`SKIP LOCKED` lets multiple worker instances pull from the same queue concurrently without contending on the same rows — each worker's `SELECT` simply skips rows another worker has already locked. This pattern reappears in [Part IV, Chapter 9](../../part-4-distributed-systems/09-retries-dlq-and-backpressure/README.md) for retry queue processing generally.

### Scaling the pieces built across Part III

| Component | Scaling lever |
|---|---|
| Availability reads | Cache (Chapter 9) + horizontal read replicas |
| Reservation writes | Vertical scaling of the primary DB up to a point; beyond that, sharding by resource category/region |
| Search | Dedicated search cluster (Chapter 7), scaled independently of the transactional store |
| Background jobs | Horizontal worker pool + `SKIP LOCKED` claiming, or a managed job queue (e.g., SQS-backed) |
| Notifications | Independently scaled consumer group, backpressure-aware (Part IV, Chapter 9) |

Sharding the Reservation/Allocation write path — by resource category, by region, or by tenant — is the deepest scaling lever available once vertical scaling and read replicas are exhausted, and it directly interacts with the `EXCLUDE USING gist` constraint from Part II, Chapter 4: that constraint only prevents double-booking within a single shard's database, so the sharding key must ensure any given resource unit's allocations always land in the same shard.

## Model / Design

```java
@Scheduled(fixedDelay = 5000)
public class HoldExpirySweeper {
    private final JdbcTemplate jdbc;
    private final DomainEventPublisher publisher;

    public void run() {
        List<ReservationId> expired = jdbc.queryForList(
            "UPDATE reservations SET status = 'EXPIRED' " +
            "WHERE status = 'HELD' AND hold_expires_at < now() RETURNING id",
            ReservationId.class);
        expired.forEach(id -> publisher.publish(new HoldExpired(id, Instant.now())));
    }
}
```

## Tradeoffs

| Decision | Cron-style scheduled job (fixed interval) | Event/queue-driven (e.g., delayed message with TTL) |
|---|---|---|
| Simplicity | Simple, easy to reason about | Requires delayed-message infrastructure |
| Latency to reaction | Bounded by poll interval | Can be near-immediate |
| Recommendation | Fine for hold expiry (seconds-level precision rarely matters) | Better for time-sensitive operational alerts |

## Interview Angle

- "How do you expire holds?" — a complete answer names both the mechanism (scheduled sweeper with a guarded, idempotent `UPDATE`) and the partial index from Part II, Chapter 2 that makes the query efficient at scale.
- "What if you run two instances of this job?" — the `SKIP LOCKED` pattern or the natural idempotency of the `WHERE status = 'HELD'` guard is the expected answer; a candidate proposing a global mutex for a naturally idempotent job is over-engineering.
- Sharding strategy questions ("how would you scale writes past one database") should reference the `EXCLUDE USING gist` constraint's per-shard scope — a detail that shows real depth connecting Part II's concurrency guarantees to Part III's scaling story.

## Key Takeaways

- Background jobs handle time-triggered lifecycle transitions (hold expiry, reminders, scheduling passes, reconciliation) that no request or domain event naturally triggers.
- Idempotent, guard-conditioned SQL (`WHERE status = 'HELD'`) makes jobs safely re-runnable without additional locking in most cases; `SKIP LOCKED` handles the cases that need explicit work-claiming across workers.
- Scaling the write path eventually requires sharding, which must be designed so a single resource unit's allocations always land in one shard — otherwise the double-booking-prevention constraint from Part II stops working across shard boundaries.
- Part III is complete. Next: [Part IV, Chapter 1 — Concurrency and Double Booking](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md) goes deep on the correctness guarantees this part has been assuming throughout.
