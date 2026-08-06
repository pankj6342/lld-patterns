# Database Checklist

PostgreSQL schema checklist for event, notification, and pub-sub systems — the columns, indexes, constraints, and retention mechanics that this domain specifically requires.

Two properties make this domain's schema different from a typical CRUD schema: the highest-volume tables are **append-only ledgers** written at Delivery rate, and correctness depends on **constraints, not application code**, because retries mean every write happens more than once. Every item below follows from one of those two facts.

## The schema map

Two families of table with opposite treatment. Configuration tables are small, mutable, audited, and cached. Ledger tables are huge, append-only, partitioned by a custody timestamp, and purged by dropping partitions.

```mermaid
erDiagram
    TOPICS ||--o{ SUBSCRIPTIONS : "published to"
    TOPICS ||--o{ EVENTS : receives
    SUBSCRIPTIONS ||--o{ DELIVERY_ATTEMPTS : "produces"
    EVENTS ||--o{ NOTIFICATIONS : "expands into"
    NOTIFICATIONS ||--o{ DELIVERY_ATTEMPTS : "produces"
    RECIPIENTS ||--o{ PREFERENCES : owns
    RECIPIENTS ||--o{ NOTIFICATIONS : "addressed to"
    TEMPLATES ||--o{ NOTIFICATIONS : renders
    DELIVERY_ATTEMPTS ||--o| DEAD_LETTERS : "terminates in"
    OUTBOX_EVENTS ||--o| EVENTS : "relayed as"
    PROCESSED_EVENTS }o--|| DELIVERY_ATTEMPTS : "deduplicates"
```

```mermaid
flowchart LR
    subgraph CFG["Configuration: small, mutable, audited, cached"]
        T[topics]
        S[subscriptions]
        TM[templates]
        PR[preferences]
    end
    subgraph LED["Ledger: high volume, append-only, partitioned"]
        E[events]
        OB[outbox_events]
        N[notifications]
        DA[delivery_attempts]
        PE[processed_events]
        DL[dead_letters]
    end
    CFG -->|"read on every Delivery —<br/>cache with explicit invalidation"| LED
    LED -->|"retention by<br/>DROP PARTITION"| ARC["Archive or discard"]
```

---

## Naming and column conventions

- [ ] Tables plural snake_case (`events`, `subscriptions`, `delivery_attempts`, `notifications`, `dead_letters`) — [style guide §4](../BOOK_STYLE_GUIDE.md)
- [ ] Enum-like lifecycle column named **`status`**, never `state` — `state` is reserved for state-machine prose — [II.12](../part-2-domain-model/12-state-machines/README.md)
- [ ] Primary keys `id UUID`; foreign keys `<entity>_id`
- [ ] UUIDv7 (time-ordered) preferred over UUIDv4 for high-insert tables, to keep B-tree inserts local rather than scattering across the index
- [ ] All timestamps `TIMESTAMPTZ`, never `TIMESTAMP` — quiet hours and Recipient timezones make naive timestamps actively wrong — [II.10](../part-2-domain-model/10-preference/README.md)
- [ ] Native `CREATE TYPE ... AS ENUM` used for closed status sets where values change rarely; `VARCHAR` + `CHECK` where new values are expected often (adding an enum value is cheap, removing one is not) — [II.7](../part-2-domain-model/07-delivery-attempt/README.md)

## Three timestamps, three columns

- [ ] `occurred_at` — when the fact happened, supplied by the Publisher
- [ ] `recorded_at` — when the system took durable custody, `DEFAULT now()`
- [ ] `published_at` / `sent_at` — when the Message left for the Topic or Channel
- [ ] Confirmed these are **not** collapsed into one column; collapsing them makes ordering analysis and retention keying impossible — [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md)

```sql
-- The shape every event-carrying table shares.
occurred_at  TIMESTAMPTZ NOT NULL,                  -- Publisher's clock, domain meaning
recorded_at  TIMESTAMPTZ NOT NULL DEFAULT now(),    -- server clock, operational meaning
published_at TIMESTAMPTZ                            -- NULL until relayed
```

## Idempotency and deduplication columns

- [ ] A dedicated dedup table (`processed_events`) rather than dedup flags smeared across business tables — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Dedup key is **composite and explicit**: `eventId : consumerGroup : channel : recipientId` — a global `eventId` key means one Subscription suppresses another
- [ ] Dedup row carries `status` **and** a lease (`owner_id`, `lease_expires_at`) — existence-only records lose Events when a worker dies after claiming
- [ ] `provider_ref` recorded on completion, so an external side effect is auditable after the fact
- [ ] Claim implemented as a **single conditional upsert**, never `SELECT` then `INSERT`
- [ ] API-level idempotency stored separately, keyed `(tenant, endpoint, key)` with a `request_hash` so a reused key with a different body can be rejected — [III.7](../part-3-architecture/07-api-design/README.md)
- [ ] Business-level uniqueness that expresses idempotency declared as a constraint, e.g. `UNIQUE (event_id, recipient_id, channel)` on `notifications` — [II.8](../part-2-domain-model/08-notification/README.md)

```sql
CREATE TABLE processed_events (
    key              TEXT        PRIMARY KEY,   -- eventId:consumerGroup:channel:recipientId
    status           VARCHAR(16) NOT NULL,      -- CLAIMED | COMPLETED
    owner_id         VARCHAR(128),
    lease_expires_at TIMESTAMPTZ,
    provider_ref     VARCHAR(128),
    first_seen_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ
) PARTITION BY RANGE (first_seen_at);
```

## Immutability of the Event log

- [ ] Events immutable **in the database**, not by convention — [II.2](../part-2-domain-model/02-event/README.md)
- [ ] Purge path is `DROP TABLE` on a partition, which bypasses the update/delete rules by design
- [ ] Corrections modeled as a new compensating Event, never as an `UPDATE` to the original

```sql
CREATE RULE events_no_update AS ON UPDATE TO events DO INSTEAD NOTHING;
CREATE RULE events_no_delete AS ON DELETE TO events DO INSTEAD NOTHING;
```

## Partial indexes for the working set

The defining index pattern of this domain: the tables are huge, but the rows a worker cares about are the few thousand that are pending. A partial index keyed on the claim predicate stays small even as the table grows to billions of rows.

- [ ] Retry/claim index is **partial** on the pending predicate, not a full index on `status` — [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
- [ ] Stuck-lease recovery index partial on the in-flight predicate — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Outbox relay index partial on `published_at IS NULL` — [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)
- [ ] Failure-triage index restricted to failed statuses, ordered by time descending
- [ ] Confirmed no unbounded-growth index whose only purpose is to find a bounded working set

```sql
-- The retry queue: hot, small, and independent of table size.
CREATE INDEX idx_notifications_due ON notifications (next_attempt_at)
    WHERE status = 'PENDING';

-- Abandoned claims: doubles as a monitoring query and a recovery query.
CREATE INDEX idx_attempts_stuck ON delivery_attempts (started_at)
    WHERE status = 'IN_FLIGHT';

-- Outbox drain: relay by status, never by a sequence watermark.
CREATE INDEX idx_outbox_unpublished ON outbox_events (created_at)
    WHERE published_at IS NULL;

-- Operational triage: "what is failing right now, and how?"
CREATE INDEX idx_attempts_failures ON delivery_attempts (channel, error_class, created_at DESC)
    WHERE status IN ('FAILED_TRANSIENT','FAILED_PERMANENT');
```

## Claim queries

- [ ] Workers claim with `FOR UPDATE SKIP LOCKED` and a bounded `LIMIT`, giving disjoint batches without blocking — [II.7](../part-2-domain-model/07-delivery-attempt/README.md), [III.10](../part-3-architecture/10-background-workers-and-scaling/README.md)
- [ ] `ORDER BY` in the claim query matches the partial index's ordering, or the index is not used
- [ ] Claim and status transition happen in one statement or one transaction — never claim, return to the application, then update
- [ ] Attempt uniqueness enforced by `UNIQUE (target_type, target_id, attempt_number)`, so a double-claiming worker fails **before** the provider call — [II.7](../part-2-domain-model/07-delivery-attempt/README.md)

```sql
SELECT id, channel, recipient_id, attempt_count
FROM notifications
WHERE status = 'PENDING' AND next_attempt_at <= now()
ORDER BY next_attempt_at
FOR UPDATE SKIP LOCKED
LIMIT 100;
```

## Partitioning strategy for high-volume tables

- [ ] Every table written at Event or Delivery rate is `PARTITION BY RANGE` on a time column — [II.2](../part-2-domain-model/02-event/README.md), [II.7](../part-2-domain-model/07-delivery-attempt/README.md)
- [ ] Partition key is the **custody** timestamp (`recorded_at`, `created_at`, `first_seen_at`), never the domain timestamp (`occurred_at`) — a backdated Event must land in today's partition, not in one already dropped
- [ ] Partition period chosen from retention granularity: monthly for Events, daily or weekly for `delivery_attempts` at high volume
- [ ] Future partitions **pre-created by a scheduled job**, with alerting — a missing partition is an insert failure, meaning a hard publish outage
- [ ] Partition key present in the primary key / unique constraints, since PostgreSQL requires it for partitioned uniqueness
- [ ] Accepted that global uniqueness across partitions is not available; uniqueness that must be global (an API idempotency key) belongs in an unpartitioned table

| Table | Volume driver | Partition by | Period |
|---|---|---|---|
| `events` | publish rate | `recorded_at` | month |
| `delivery_attempts` | Deliveries × attempts | `created_at` | week or day |
| `notifications` | Events × fan-out | `created_at` | month |
| `processed_events` | Deliveries | `first_seen_at` | month |
| `outbox_events` | state changes | `created_at` | week |
| `subscriptions`, `templates`, `preferences` | configuration | not partitioned | — |

## Retention and archival

- [ ] Retention enforced by `DROP TABLE` on old partitions, not bulk `DELETE` — a mass delete generates enormous WAL and bloat, and autovacuum falls behind exactly when the system is busiest — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Retention period **derived**, per table, and written down:
  - [ ] `processed_events` ≥ DLQ replay horizon (a 24-hour window with a 14-day DLQ re-sends everything on replay)
  - [ ] `delivery_attempts` ≥ support investigation window; failures kept longer than successes
  - [ ] `events` ≥ the longest source-replay window operators actually rely on
  - [ ] `dead_letters` ≥ the time it realistically takes to ship a fix and replay
- [ ] Detach-then-archive path for partitions that must survive their online retention (`ALTER TABLE ... DETACH PARTITION`, then export to object storage)
- [ ] Retention job monitored for *not running*; silent failure shows up months later as a full disk
- [ ] Confirmed no table grows unboundedly with total Event volume and has no retention policy at all

```sql
-- Monthly maintenance, in this order.
CREATE TABLE events_2026_10 PARTITION OF events
    FOR VALUES FROM ('2026-10-01') TO ('2026-11-01');   -- create ahead
ALTER TABLE events DETACH PARTITION events_2026_04;      -- archive if required
DROP TABLE events_2026_04;                               -- reclaim
```

## Payload storage

- [ ] Payloads stored as `JSONB`, because shape varies per Event `type` and normalizing would need a table per type — [II.2](../part-2-domain-model/02-event/README.md)
- [ ] Expression or GIN indexes added only for payload fields actually queried, not speculatively
- [ ] Large payloads (over a few kB) kept out of the hot ledger — store a reference, keep the body in object storage
- [ ] Dead letters store the **full original payload**; a dead letter without it is a tombstone that cannot be replayed — [II.11](../part-2-domain-model/11-dead-letter/README.md)
- [ ] `TOAST` implications acknowledged: wide `JSONB` rows push the payload out of line, so index-only scans on metadata are worth designing for

## Configuration tables and validity

- [ ] `subscriptions` carries the full answer set (guarantee, ordering scope, retry policy, dedup policy, concurrency) so behaviour is configuration rather than code — [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md)
- [ ] Cross-field invalid combinations blocked by `CHECK` constraints, not by review — a dedup guarantee with no dedup policy, or per-key ordering with `max_concurrency > 1`
- [ ] `UNIQUE (topic, subscriber_id)` so a Subscriber cannot silently hold two Subscriptions to the same Topic — [II.4](../part-2-domain-model/04-subscription/README.md)
- [ ] Template versions immutable rows with a separate mutable "active version" pointer — never an in-place `UPDATE` to a live Template — [II.9](../part-2-domain-model/09-template/README.md)
- [ ] Preference stores a **tri-state**: `NULL` (never chosen) is distinct from `FALSE` (chose off), because defaults differ per category — [II.10](../part-2-domain-model/10-preference/README.md)
- [ ] Channel addresses carry their own verification status and disable reason, driven by the bounce feedback loop — [II.10](../part-2-domain-model/10-preference/README.md)

## Audit columns

- [ ] `created_at TIMESTAMPTZ NOT NULL DEFAULT now()` on every table without exception
- [ ] `updated_at` on mutable tables only (configuration); absent on append-only ledgers, where its presence signals a design error
- [ ] `version INT` on rows updated concurrently, for optimistic locking and version-guarded writes — [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md)
- [ ] Actor recorded (`created_by`, `changed_by`) on Preference, Subscription, and Template changes — consent changes are compliance evidence
- [ ] Soft delete (`deleted_at`) used for configuration entities whose history matters, with partial indexes filtered on `deleted_at IS NULL`; hard delete for ledger rows, via partition drop
- [ ] Separate `*_audit` history table for Preference and Subscription changes, because "when did they opt out?" is a real question — [II.10](../part-2-domain-model/10-preference/README.md)
- [ ] `manual_replay BOOLEAN` (or equivalent) on Delivery Attempts, so operator-driven replays are distinguishable from automatic retries — [II.7](../part-2-domain-model/07-delivery-attempt/README.md)

## Constraints that carry correctness

- [ ] Every uniqueness rule that prevents a duplicate side effect is a **database constraint**, not an application check
- [ ] Foreign keys present on configuration relationships; considered carefully on partitioned ledgers, where they add per-insert cost at Delivery rate
- [ ] `CHECK` constraints on counters (`attempt_number >= 1`) and on status/field coherence (a `SUCCEEDED` attempt must have `completed_at`)
- [ ] Status transitions guarded either in a single conditional `UPDATE ... WHERE status = :expected` or by the state machine layer — never a blind `SET status = ...` — [II.12](../part-2-domain-model/12-state-machines/README.md)

## Operational queries worth having ready

```sql
-- Retry queue depth and age: the health of the delivery pipeline.
SELECT count(*) AS pending,
       min(next_attempt_at) AS oldest_due
  FROM notifications
 WHERE status = 'PENDING';

-- Claims abandoned by dead workers: a direct measure of crash-window incidents.
SELECT key, owner_id, first_seen_at
  FROM processed_events
 WHERE status = 'CLAIMED' AND lease_expires_at < now() - INTERVAL '10 minutes';

-- Outbox lag: how far behind is publication from occurrence?
SELECT now() - min(created_at) AS oldest_unpublished
  FROM outbox_events
 WHERE published_at IS NULL;

-- Failure mix per Channel over the last hour: is this one provider or everything?
SELECT channel, error_class, count(*)
  FROM delivery_attempts
 WHERE created_at > now() - INTERVAL '1 hour'
   AND status IN ('FAILED_TRANSIENT','FAILED_PERMANENT')
 GROUP BY 1, 2
 ORDER BY 3 DESC;
```

## Anti-patterns to check for explicitly

| Anti-pattern | Consequence | Correct form |
|---|---|---|
| Mutable `last_status` on the parent, no attempt rows | Delivery history is unrecoverable | Append-only `delivery_attempts` — [II.7](../part-2-domain-model/07-delivery-attempt/README.md) |
| `DELETE FROM events WHERE recorded_at < ...` | WAL flood, bloat, autovacuum backlog | Partition + `DROP` |
| Full index on `status` | Index size grows with total volume | Partial index on the pending predicate |
| Outbox relay by sequence watermark | `BIGSERIAL` commits out of order; rows are skipped | Relay by `published_at IS NULL` — [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) |
| `OFFSET`-based pagination over the ledger | Drifts under concurrent inserts, degrades linearly | Cursor pagination — [III.7](../part-3-architecture/07-api-design/README.md) |
| Dedup row = existence only | Crash after claim loses the Event permanently | Status + lease — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| `state` as a column name | Collides with state-machine terminology | `status` |
| Boolean `opted_in NOT NULL DEFAULT false` | "Never asked" is indistinguishable from "said no" | Nullable tri-state — [II.10](../part-2-domain-model/10-preference/README.md) |
| No pre-created future partition | Insert failure — a hard publish outage | Scheduled partition creation with alerting |

---

Full reasoning: [Part II](../part-2-domain-model/01-entities-aggregates-relationships/README.md) for entity schemas, [Part IV, Chapters 5–8](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) for outbox, idempotency, and DLQ storage, [Part III, Chapter 10](../part-3-architecture/10-background-workers-and-scaling/README.md) for claim and scaling mechanics. Related: [Design Checklist](design-checklist.md), [Concurrency Checklist](concurrency-checklist.md), [Glossary](glossary.md).
