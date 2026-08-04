# Database Checklist

Schema and query design checklist, consolidated from [Part II](../part-2-domain-model/01-entities-aggregates-relationships/README.md) and [Part IV](../part-4-distributed-systems/01-concurrency-and-double-booking/README.md).

## Schema design

- [ ] Primary keys are UUIDs; foreign keys named `<entity>_id`
- [ ] Tables named plural snake_case; status columns named `status`, not `state`
- [ ] Soft-delete (`deleted_at`) used for any entity referenced by historical records (Resource, Reservation) — never hard-delete
- [ ] Price/rate fields are snapshotted (denormalized) at the point of booking, not live-referenced to a pricing table
- [ ] JSONB used only for long-tail, rarely-filtered attributes; frequently-queried attributes promoted to real columns

## Constraints as correctness guarantees

- [ ] `CHECK` constraints enforce capacity invariants (`committed_count <= total_capacity`) as a backstop to application logic
- [ ] `EXCLUDE USING gist` constraints prevent overlapping allocations for identity-specific resources sharing a time range
- [ ] `UNIQUE` constraints used where a plain equality conflict (not a range overlap) is the actual invariant (e.g., `seat_id, showtime_id` for instant-time-model resources)
- [ ] `UNIQUE` constraint on idempotency keys backs every retry-safety mechanism

## Concurrency-safe writes

- [ ] Inventory/capacity decrements use a single guarded `UPDATE ... WHERE committed_count < total_capacity` statement, never a separate read-then-write
- [ ] `version` column present on any entity using optimistic locking, incremented on every write
- [ ] `SELECT ... FOR UPDATE` used only for genuinely high-contention, short transactions — not as a default

## Indexing

- [ ] Partial indexes used for narrow, frequently-scanned subsets (e.g., `WHERE status = 'HELD'` for hold-expiry sweeps)
- [ ] GiST indexes present on any range-typed column used in exclusion constraints or overlap queries
- [ ] Foreign key columns indexed for join performance (`reservation_id`, `resource_category_id`, etc.)

## Multi-row / multi-bucket transactions

- [ ] Multi-night/multi-bucket bookings (hotel-style) commit all affected bucket rows in one transaction, or via a saga if sharded across nodes
- [ ] Sharding key (if used) keeps a single resource unit's allocations within one shard, preserving the exclusion constraint's guarantee

## Audit and append-only data

- [ ] Invoices and Payments are append-only; corrections are new linked records, not in-place edits
- [ ] Event-sourced entities (if used) enforce strict per-aggregate sequence-number uniqueness

Full reasoning: [Part II, Chapters 2-11](../part-2-domain-model/02-reservation/README.md), [Part IV, Chapters 1-2](../part-4-distributed-systems/01-concurrency-and-double-booking/README.md).
