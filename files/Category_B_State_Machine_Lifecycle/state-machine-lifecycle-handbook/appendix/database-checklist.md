# Database Checklist

The schema review list for a lifecycle system: what columns the Context table must have, what shape the Transition Log takes, which indexes the reaper and poller need, and what happens to a Context once it reaches a Terminal State.

Every item is PostgreSQL-specific and follows the naming conventions in [BOOK_STYLE_GUIDE.md](../BOOK_STYLE_GUIDE.md) section 4. The chapters that own the reasoning are [II.9](../part-2-domain-model/09-transition-log-and-history/README.md), [III.7](../part-3-architecture/07-persistence-strategies/README.md), [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md), and [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md).

---

## Section 1 — The Context table

### Naming

- [ ] The current-state column is named **`status`**, never `state`. It avoids a reserved-word clash in some SQL dialects and it keeps the book's distinction visible: the column holds the persisted **Status** projection, the in-memory `State` object is richer. → [BOOK_STYLE_GUIDE §4](../BOOK_STYLE_GUIDE.md), [I.4](../part-1-foundations/04-state-models/README.md)
- [ ] Table name is **plural snake_case** (`trips`, `atms`, `orders`); primary key is `id UUID`; foreign keys are `<entity>_id`.
- [ ] The table is named after the **domain noun whose lifecycle this is**, never `contexts` or `state_machines`. "Context" is a prose term, not a table. → [II.2](../part-2-domain-model/02-context/README.md)

### Mandatory columns

Every Context table carries these, whatever the domain.

```sql
CREATE TABLE trips (
    id                     UUID        PRIMARY KEY,
    rider_id               UUID        NOT NULL,
    status                 VARCHAR(32) NOT NULL,
    substatus              VARCHAR(32),                        -- only for composites
    state_data             JSONB       NOT NULL DEFAULT '{}'::jsonb,
    version                BIGINT      NOT NULL DEFAULT 0,
    terminal_kind          VARCHAR(16),                        -- SUCCESS | CANCELLED | FAILED
    transition_deadline_at TIMESTAMPTZ,                        -- set per Transition, not global
    in_flight_action_key   VARCHAR(256),
    recovery_attempts      INT         NOT NULL DEFAULT 0,
    definition_version     INT         NOT NULL DEFAULT 1,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    terminated_at          TIMESTAMPTZ
);
```

- [ ] **`version BIGINT NOT NULL DEFAULT 0`** — the optimistic-locking counter, incremented on every write, never reset. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] **`status_changed_at`** distinct from `updated_at`. A non-lifecycle field edit bumps `updated_at`; only a Transition bumps `status_changed_at`, which is what every dwell and stuck query filters on. → [II.2](../part-2-domain-model/02-context/README.md)
- [ ] **`terminal_kind`** as an enum-valued column rather than an `is_closed` boolean, because billing, compensation, and metrics all branch on the kind. `NULL` while non-terminal. → [II.8](../part-2-domain-model/08-terminal-state/README.md)
- [ ] **`transition_deadline_at`** set per Transition when entering a transient State, not derived from `status_changed_at + constant`. A dispense should confirm in 8 seconds and a registry submission may legitimately take an hour; one constant is wrong for both. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] **`state_data JSONB`** holding only the fields that some States carry, beside an indexable `status` discriminator — never a wide table of mostly-null per-State columns. → [I.4](../part-1-foundations/04-state-models/README.md)
- [ ] **`definition_version`** so a rolling deploy running two machine definitions at once remains interpretable. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)
- [ ] **No boolean flag that any Guard reads.** `is_paid`, `is_cancelled`, `is_active` beside `status` are undiscovered States multiplying the space invisibly. Generated columns for reporting convenience are acceptable; flags that participate in legality decisions are not. → [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md)
- [ ] **No `state` column, no `previous_status` column.** The previous Status lives in the Transition Log, where it has a sequence number and cannot silently drift out of sync. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)

### CHECK constraints

The database is the last line of defence against a Status the code never intended to write. All four of these are cheap and all four catch real defects.

```sql
ALTER TABLE trips
    ADD CONSTRAINT trips_status_valid CHECK (
        status IN ('REQUESTED','DRIVER_ASSIGNED','IN_PROGRESS','SETTLING',
                   'COMPLETED','CANCELLED','EXPIRED','MANUAL_REVIEW')),

    ADD CONSTRAINT trips_version_non_negative CHECK (version >= 0),

    -- terminal_kind and terminated_at are set together or not at all
    ADD CONSTRAINT trips_terminal_consistent CHECK (
        (terminal_kind IS NULL) = (terminated_at IS NULL)),

    -- terminal_kind is set exactly when status is a Terminal State
    ADD CONSTRAINT trips_terminal_matches_status CHECK (
        (status IN ('COMPLETED','CANCELLED','EXPIRED','MANUAL_REVIEW'))
        = (terminal_kind IS NOT NULL)),

    ADD CONSTRAINT trips_recovery_attempts_sane CHECK (recovery_attempts BETWEEN 0 AND 100);
```

- [ ] **`status IN (...)`** listing every legal value. The migration that adds a State and forgets this constraint is the migration that lets a typo into production. → [III.7](../part-3-architecture/07-persistence-strategies/README.md)
- [ ] **Terminal consistency** asserted both ways: `terminal_kind` and `terminated_at` set together, and set exactly for Terminal Statuses. → [II.8](../part-2-domain-model/08-terminal-state/README.md)
- [ ] `version >= 0` and a sane bound on `recovery_attempts` — trivial constraints that catch an arithmetic bug in a repair script. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)

### Composite States: the status/substatus pair

When the machine is hierarchical, two columns and two constraints replace a single flattened enum. The pairing must be enforced in the database, because "a Context is never *in* a composite" is an invariant no amount of code review preserves.

```sql
CREATE TABLE atms (
    id                UUID PRIMARY KEY,
    location_code     VARCHAR(32) NOT NULL,
    status            VARCHAR(32) NOT NULL DEFAULT 'IDLE',
    substatus         VARCHAR(32),
    last_substatus    VARCHAR(32),                    -- shallow history, survives restart
    version           BIGINT      NOT NULL DEFAULT 0,
    state_data        JSONB       NOT NULL DEFAULT '{}'::jsonb,
    status_changed_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT atm_status_valid CHECK (status IN
        ('IDLE','SESSION_ACTIVE','CARD_RETAINED','OUT_OF_SERVICE')),

    -- The leaf must be recorded: substatus is non-null exactly for the composite.
    CONSTRAINT atm_substatus_required_for_composite CHECK (
        (status = 'SESSION_ACTIVE') = (substatus IS NOT NULL)),

    -- Only declared children may appear under the composite.
    CONSTRAINT atm_substatus_valid CHECK (
        substatus IS NULL OR substatus IN ('CARD_INSERTED','AUTHENTICATED','DISPENSING'))
);
```

- [ ] **`substatus IS NOT NULL` exactly when `status` is a composite** — the equality form of the constraint, not two independent `CHECK`s, so both directions are enforced. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] **Only declared children** may appear in `substatus`. If several composites exist, the constraint enumerates the legal pairs, not just the legal children.
- [ ] **`last_substatus`** persisted when the composite declares shallow history, because in-memory history does not survive a restart. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] Group-level and leaf-level queries both indexed: `(status)` for "how many machines are in a session", and a partial index on `(substatus, status_changed_at)` for "machines stuck mid-dispense".

Beyond two levels, stop using columns. A dotted path in the Transition Log plus two columns on the Context covers every hierarchy this book recommends building. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)

---

## Section 2 — The Transition Log

One table serves every Context type in the service, discriminated by `context_type`.

```sql
CREATE TABLE transition_log (
    id             UUID         NOT NULL,
    context_id     UUID         NOT NULL,
    context_type   VARCHAR(48)  NOT NULL,
    sequence_no    BIGINT       NOT NULL,
    from_status    VARCHAR(32),                    -- null only for the initial Transition
    to_status      VARCHAR(32)  NOT NULL,
    transition_name VARCHAR(96) NOT NULL,          -- business-named, not FROM_TO
    trigger        VARCHAR(48)  NOT NULL,
    trigger_id     VARCHAR(128),
    trigger_mode   VARCHAR(8)   NOT NULL,          -- COMMAND | EVENT | TIMER
    actor          VARCHAR(128),
    guard_name     VARCHAR(64),
    definition_version INT      NOT NULL DEFAULT 1,
    metadata       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    occurred_at    TIMESTAMPTZ  NOT NULL,
    recorded_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    correlation_id VARCHAR(128),

    PRIMARY KEY (id, recorded_at),                 -- partition key must be in the PK
    CONSTRAINT tl_mode_valid CHECK (trigger_mode IN ('COMMAND','EVENT','TIMER')),
    CONSTRAINT tl_seq_positive CHECK (sequence_no >= 1)
) PARTITION BY RANGE (recorded_at);
```

### Shape

- [ ] **`sequence_no`** gapless per Context, starting at 1, and **`UNIQUE (context_id, sequence_no)`**. Ordering is a database guarantee, and a concurrent double-append fails on this index rather than producing two rows claiming the same position. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] **Both `from_status` and `to_status`** stored, with `from_status` null only for the initial Transition. Storing only `to_status` makes verifying the log against the machine definition impossible. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] **`transition_name`** is the business name (`trip.cancel-after-assignment`), not derived from source and target. Two Transitions can share `DRIVER_ASSIGNED → CANCELLED` — one charging a fee, one not — and analytics must be able to tell them apart. → [I.5](../part-1-foundations/05-transition-models/README.md)
- [ ] **`trigger_mode`** recorded, so "how many of these Transitions came from a timer rather than a person" is answerable. → [II.6](../part-2-domain-model/06-trigger-and-event/README.md)
- [ ] **`actor`** and **`guard_name`** recorded — who did it and which Guard permitted it. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] **`occurred_at` and `recorded_at` separate.** The first is when the Trigger fired (possibly on a device, possibly earlier); the second is when the row landed. Conflating them makes device-uploaded history unrepresentable. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] **Every value derived from mutable external data recorded in `metadata` at write time** — the fare, the tax rate, the surge multiplier, the distance. Recomputing during replay reproduces today's answer, not history's. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)
- [ ] Nested current States stored as a **dotted path** (`SESSION_ACTIVE.DISPENSING`) so prefix queries answer group-level questions. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] **Rejected Triggers do not appear here.** The log records Transitions that happened; rejections go to `guard_violations`. This is what keeps replay a pure, unconditional fold. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md), [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)

### Immutability

- [ ] **Append-only enforced by the database**, not by convention:

```sql
CREATE RULE tl_no_update AS ON UPDATE TO transition_log DO INSTEAD NOTHING;
CREATE RULE tl_no_delete AS ON DELETE TO transition_log DO INSTEAD NOTHING;
```

- [ ] The application role has **`INSERT` and `SELECT` only** on `transition_log`; deletion of aged partitions is a separate, privileged operation (`DROP TABLE` on the partition, not `DELETE`). → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)

### Indexes

```sql
-- Ordering guarantee + concurrent-append detection.
CREATE UNIQUE INDEX idx_tl_seq ON transition_log (context_id, sequence_no, recorded_at);

-- Permanent deduplication, outliving any dedup-table retention window.
CREATE UNIQUE INDEX idx_tl_trigger_id ON transition_log (context_id, trigger_id, recorded_at)
    WHERE trigger_id IS NOT NULL;

-- The hot read: one Context's history, newest first.
CREATE INDEX idx_tl_context ON transition_log (context_id, sequence_no DESC);

-- Analytics: Transition volume by target Status over time.
CREATE INDEX idx_tl_analytics ON transition_log (context_type, to_status, recorded_at DESC);
```

- [ ] The **partial unique index on `trigger_id`** exists. It is the permanent deduplication mechanism and it is what makes a dedup table's short retention safe. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] The **`(context_id, sequence_no DESC)`** index exists — every history read and every fold uses it.
- [ ] No index on `occurred_at` is used for ordering. **Replay order is `sequence_no`**; wall clocks are not monotonic and will reorder correctly-written entries. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)

### Partitioning

- [ ] **Range-partitioned on `recorded_at`** (monthly is the usual granularity), with the partition key in the primary key. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)

```sql
CREATE TABLE transition_log_2026_08 PARTITION OF transition_log
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');
CREATE TABLE transition_log_2026_09 PARTITION OF transition_log
    FOR VALUES FROM ('2026-09-01') TO ('2026-10-01');
```

- [ ] Partition creation is **automated ahead of time**. A missing future partition is an outage on the write path, not a degraded read.
- [ ] For **cyclic machines** (traffic lights, devices, media sessions) partitioning is mandatory rather than optional — they generate Transitions forever. If the log is unbounded, ask whether the real Context is missing: the *session*, not the device, is usually the thing with a lifecycle worth recording. → [III.7](../part-3-architecture/07-persistence-strategies/README.md)

### The snapshot/log invariant

- [ ] **`version` is defined to equal the newest `sequence_no`** for that Context. That alignment turns divergence detection into one query and reconciliation into a scheduled job. → [III.7](../part-3-architecture/07-persistence-strategies/README.md)

```sql
-- Divergence detector: run on a schedule, alert on any row returned.
SELECT t.id, t.status, t.version, l.max_seq, l.last_status
  FROM trips t
  JOIN (SELECT context_id,
               max(sequence_no) AS max_seq,
               (array_agg(to_status ORDER BY sequence_no DESC))[1] AS last_status
          FROM transition_log
         WHERE context_type = 'TRIP'
         GROUP BY context_id) l
    ON l.context_id = t.id
 WHERE t.version <> l.max_seq
    OR t.status  <> l.last_status;
```

---

## Section 3 — Supporting tables

### Timers

```sql
CREATE TABLE pending_timer (
    id            UUID PRIMARY KEY,
    context_id    UUID         NOT NULL,
    context_type  VARCHAR(48)  NOT NULL,
    timer_name    VARCHAR(64)  NOT NULL,
    kind          VARCHAR(24)  NOT NULL,   -- TIMEOUT|PHASE|DEADLINE|RENEWAL|DWELL_ALERT
    trigger       VARCHAR(48)  NOT NULL,
    duration_ms   BIGINT,                  -- intent, for relative timers
    deadline_at   TIMESTAMPTZ,             -- intent, for absolute deadlines
    timezone      VARCHAR(64),
    fire_at       TIMESTAMPTZ  NOT NULL,   -- derived from the intent above
    expected_status  VARCHAR(32) NOT NULL, -- the fence
    expected_version BIGINT      NOT NULL, -- the fence
    status        VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    claimed_by    VARCHAR(128),
    claimed_until TIMESTAMPTZ,

    CONSTRAINT pt_intent_present CHECK (duration_ms IS NOT NULL OR deadline_at IS NOT NULL),
    CONSTRAINT pt_timezone_with_deadline CHECK (deadline_at IS NULL OR timezone IS NOT NULL),
    CONSTRAINT pt_status_valid CHECK (status IN ('PENDING','FIRED','CANCELLED','SUPERSEDED'))
);

-- The poller's only query, kept small by the partial predicate.
CREATE INDEX idx_pt_due ON pending_timer (fire_at) WHERE status = 'PENDING';
CREATE INDEX idx_pt_context ON pending_timer (context_id) WHERE status = 'PENDING';
```

- [ ] **Intent stored, not just the derived `fire_at`** — `duration_ms`, or `deadline_at` plus a timezone. Without it, live timers cannot be re-priced when a policy changes and calendar deadlines break across DST. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
- [ ] **`expected_status` and `expected_version` stored as the fence.** Re-checked when the timer fires, which makes a stale timer harmless rather than wrong. Version fencing is mandatory for cyclic machines. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
- [ ] **Partial index `WHERE status = 'PENDING'`.** The table is overwhelmingly `FIRED`; the poller's index must not be. → [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md)
- [ ] Due-ness compared against the **database server's clock** (`fire_at < now()` evaluated server-side), not each poller's local clock. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
- [ ] A **claim lease** (`claimed_by`, `claimed_until`) so timers stranded by a dead poller are reclaimable. → [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md)
- [ ] Timers armed and cancelled **inside the arming Transition's transaction**. Timers are the one Action type that can be transactional, and must therefore be. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)

### Idempotency

```sql
CREATE TABLE transition_idempotency (
    context_id             UUID         NOT NULL,
    idempotency_key        VARCHAR(200) NOT NULL,
    trigger                VARCHAR(64)  NOT NULL,
    request_fingerprint    CHAR(64)     NOT NULL,     -- SHA-256 of the canonical body
    resulting_status       VARCHAR(32),               -- null while in flight
    resulting_version      BIGINT,
    transition_sequence_no BIGINT,
    stored_response        JSONB,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at           TIMESTAMPTZ,
    PRIMARY KEY (context_id, idempotency_key, created_at)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_idem_created ON transition_idempotency (created_at);

-- Detects processors that died mid-Transition.
CREATE INDEX idx_idem_in_flight ON transition_idempotency (created_at)
    WHERE completed_at IS NULL;
```

- [ ] The key is **scoped per Context** (`PRIMARY KEY (context_id, idempotency_key, ...)`), so two Trips may reuse a client-generated key without colliding. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] **`request_fingerprint`** stored, so key reuse with a *different* body is detected and returned as `422` rather than silently replaying the first result. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **`stored_response`** stored, so a replay returns the recorded outcome — including a recorded rejection. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] The dedup row is **inserted inside the Transition's transaction**, so rejecting an Invalid Transition discards the dedup row and a later retry may try again against a changed Status. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] **Retention exceeds the broker's redelivery horizon**, not the client's timeout, and is implemented as partition drops rather than row deletes. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] The **in-flight partial index** exists — it is one of the three stall-detection sources. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

### Outbox

```sql
CREATE TABLE transition_outbox (
    id            UUID PRIMARY KEY,
    context_id    UUID         NOT NULL,
    context_type  VARCHAR(48)  NOT NULL,
    sequence_no   BIGINT       NOT NULL,        -- the Transition that owes this Action
    action_type   VARCHAR(64)  NOT NULL,
    payload       JSONB        NOT NULL,
    derived_idempotency_key VARCHAR(256) NOT NULL,
    status        VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    attempts      INT          NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error    TEXT,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at       TIMESTAMPTZ,

    CONSTRAINT outbox_status_valid CHECK (status IN ('PENDING','SENT','FAILED')),
    CONSTRAINT outbox_action_unique UNIQUE (derived_idempotency_key)
);

CREATE INDEX idx_outbox_due ON transition_outbox (next_attempt_at) WHERE status = 'PENDING';
```

- [ ] **`derived_idempotency_key` unique**, derived as `{triggerId}:{ACTION_TYPE}`. This is what makes re-firing by a reaper safe and what prevents two outbox rows for the same effect. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] The row is written **in the Transition's transaction**; dispatch happens after commit. → [II.7](../part-2-domain-model/07-action/README.md)
- [ ] **Partial index on `next_attempt_at WHERE status = 'PENDING'`** — the dispatcher's only query.
- [ ] Backlog age is **alerted on**: `PENDING` rows past `next_attempt_at` with high `attempts` mean a failing Action or a dead dispatcher. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

### Guard violations

```sql
CREATE TABLE guard_violations (
    id           BIGSERIAL PRIMARY KEY,
    context_id   UUID        NOT NULL,
    context_type VARCHAR(48) NOT NULL,
    from_status  VARCHAR(32) NOT NULL,
    trigger      VARCHAR(48) NOT NULL,
    trigger_id   VARCHAR(128),
    guard_name   VARCHAR(64),
    reason       VARCHAR(32) NOT NULL,   -- NO_TRANSITION | GUARD_FAILED | STALE_SEQUENCE
    retryable    BOOLEAN     NOT NULL,
    actor        VARCHAR(128),
    occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_gv_recent ON guard_violations (context_type, guard_name, occurred_at DESC);
```

- [ ] Rejections recorded here, **never in `transition_log`**. Their rate per Guard name is an operational health signal — a Guard that starts failing 40% of the time is either a broken upstream or a wrong rule. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)
- [ ] Stale-event discards (`STALE_SEQUENCE`) recorded here too; their rate measures how often the transport is actually reordering traffic. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)

### Ownership (distributed deployments only)

```sql
CREATE TABLE context_ownership (
    context_id       UUID PRIMARY KEY,
    context_type     VARCHAR(64)  NOT NULL,
    owner_node       VARCHAR(128) NOT NULL,
    fence_token      BIGINT       NOT NULL DEFAULT 1,
    lease_expires_at TIMESTAMPTZ  NOT NULL,
    acquired_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ownership_fence_positive CHECK (fence_token > 0)
);

CREATE INDEX idx_ownership_expiry ON context_ownership (lease_expires_at);
```

- [ ] **`fence_token` minted by the acquisition statement itself**, in one round trip, so no gap exists between winning the lease and knowing the token. → [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md)
- [ ] An **`ownership_history`** table with `UNIQUE (context_id, fence_token)` and a `release_reason` — indispensable when investigating a split brain. → [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md)
- [ ] Only added when ownership is genuinely partitioned. **The default architecture — stateless nodes over one authoritative store with optimistic locking — needs none of this.** → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)

### Per-field sequence numbers

- [ ] Where two Triggers are both legal from the same State and may arrive reordered, a **per-field, sender-assigned sequence number** is compared on write:

```sql
ALTER TABLE trips
    ADD COLUMN last_destination_update_seq BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN last_fare_update_seq        BIGINT NOT NULL DEFAULT 0;

-- Stale update is discarded by the predicate, not by application logic.
UPDATE trips
   SET destination = :dest,
       last_destination_update_seq = :seq,
       version = version + 1
 WHERE id = :id
   AND last_destination_update_seq < :seq;
```

- [ ] Sequence numbers are **scoped to the field or concern they protect, never global per Context** — a global counter reintroduces the coordination problem it was meant to remove. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)

---

## Section 4 — Indexes for the operational queries

The three queries that keep a lifecycle system alive, each with the partial index that makes it cheap. The pattern is the same in all three: **only non-Terminal or transient rows are ever scanned, so the index stays small however large the table grows.**

```sql
-- 1. Live working set: "what is currently in flight?"
CREATE INDEX idx_trips_live ON trips (status, status_changed_at)
    WHERE terminal_kind IS NULL;

-- 2. Stuck detection: the reaper's hot query.
CREATE INDEX idx_trips_stuck ON trips (transition_deadline_at)
    WHERE status IN ('SETTLING','DISPENSING','RECONCILING','REFUNDING')
      AND transition_deadline_at IS NOT NULL;

-- 3. Terminal reporting, kept off the live index.
CREATE INDEX idx_trips_terminated ON trips (terminal_kind, terminated_at DESC)
    WHERE terminal_kind IS NOT NULL;
```

- [ ] **Every hot index is partial.** In a mature system Terminal rows are the overwhelming majority; an unqualified index on `status` makes the reaper's plan degrade year over year. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] The reaper's claim query uses **`FOR UPDATE SKIP LOCKED`** so N reapers partition the backlog without contending:

```sql
SELECT id, status, version, in_flight_action_key, transition_deadline_at, recovery_attempts
  FROM trips
 WHERE status IN ('SETTLING','DISPENSING','RECONCILING','REFUNDING')
   AND transition_deadline_at < now()
 ORDER BY transition_deadline_at
 LIMIT 50
   FOR UPDATE SKIP LOCKED;
```

- [ ] A **`stuck_contexts` view** exists so "what is stuck right now" is one query rather than tribal knowledge:

```sql
CREATE VIEW stuck_contexts AS
SELECT t.id,
       t.status,
       now() - t.transition_deadline_at AS overdue_by,
       t.recovery_attempts,
       o.action_type,
       o.attempts   AS action_attempts,
       o.last_error,
       (SELECT max(sequence_no) FROM transition_log tl
         WHERE tl.context_id = t.id) AS last_seq
  FROM trips t
  LEFT JOIN transition_outbox o
         ON o.context_id = t.id AND o.status = 'PENDING'
 WHERE t.transition_deadline_at < now()
   AND t.terminal_kind IS NULL;
```

- [ ] A **covering index for the authoritative read** is attempted before any distributed cache is introduced. Making the primary read cheap often removes the need for a cache and the correctness surface it brings. → [III.9](../part-3-architecture/09-caching-state/README.md)

---

## Section 5 — Retention and archival

Terminal Contexts are safe to move precisely because a Terminal State has no outgoing Transitions — nothing will ever need to write that row again. That is the whole justification, and it is why the `terminal_kind` column earns its keep.

```sql
-- Archive table mirrors the live table, partitioned by termination month.
CREATE TABLE trips_archive (LIKE trips INCLUDING DEFAULTS INCLUDING CONSTRAINTS)
    PARTITION BY RANGE (terminated_at);

CREATE TABLE trips_archive_2026_07 PARTITION OF trips_archive
    FOR VALUES FROM ('2026-07-01') TO ('2026-08-01');

-- Move in bounded batches, inside one transaction per batch.
WITH moved AS (
    DELETE FROM trips
     WHERE terminal_kind IS NOT NULL
       AND terminated_at < now() - INTERVAL '90 days'
     RETURNING *
)
INSERT INTO trips_archive SELECT * FROM moved;
```

- [ ] Archival keyed on **`terminal_kind IS NOT NULL` plus an age on `terminated_at`**, never on `updated_at`. → [II.8](../part-2-domain-model/08-terminal-state/README.md)
- [ ] Batches are **bounded** and each batch is its own transaction, so an archival job can be stopped at any point without leaving the table half-moved. → [III.7](../part-3-architecture/07-persistence-strategies/README.md)
- [ ] **Transition Log rows are not archived on the Context's schedule.** The log has its own retention driven by audit obligation, and dropping a log partition is independent of moving a Context row. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] The **read path for an archived Context is defined** — a union view, a separate endpoint, or an explicit `404`-with-hint. Silently returning "not found" for a Trip that completed last year generates support tickets. → [II.8](../part-2-domain-model/08-terminal-state/README.md)
- [ ] Retention periods are **written down per table** with their justification: Context rows (product), Transition Log (audit/legal), dedup records (redelivery horizon), timers (immediately after firing), outbox (after `SENT` plus a short window), `guard_violations` (operational, weeks).
- [ ] If **GDPR erasure** applies, the mechanism is designed rather than discovered: crypto-shredding of `metadata` and payload columns, keeping the Transition topology (which is not personal data) intact. Erasure is the one requirement that genuinely complicates an append-only log. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)

---

## Section 6 — Migrations

Schema changes to a live machine are the most dangerous class of change in a lifecycle system, because Contexts are mid-lifecycle while the migration runs.

- [ ] **Adding a State**: extend the `CHECK` constraint *before* deploying code that writes it; the constraint change and the code deploy are two releases, not one.
- [ ] **Removing a State**: only after `SELECT status, count(*) FROM trips GROUP BY status` shows it empty *and* no live timer references it. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)
- [ ] **Renaming a State**: forbidden as a single step. Add the new value, dual-write, migrate rows, then drop the old value — and remember the Transition Log keeps the old name forever, which is correct and must not be rewritten. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] **Machine changes are additive** during a rolling deploy, because two definitions run simultaneously; `definition_version` on each log row is what makes the result interpretable afterwards. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)
- [ ] **Introducing `version` to an existing table**: `DEFAULT 0 NOT NULL`, backfilled, and only then does the claim predicate start including it. A claim referencing a null `version` matches nothing. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] **Introducing the Transition Log to an existing system**: backfill what is inferable from `updated_at` and audit rows, mark it as inferred in `metadata`, and never let inferred history be mistaken for recorded history. → [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md)
- [ ] New `CHECK` constraints added with **`NOT VALID`** then validated separately, so the migration does not hold an `ACCESS EXCLUSIVE` lock while scanning a large table.

---

## The schema as a diagram

```mermaid
erDiagram
    TRIPS ||--o{ TRANSITION_LOG : "accumulates (sequence_no)"
    TRIPS ||--o{ PENDING_TIMER : "arms (fenced on status+version)"
    TRIPS ||--o{ TRANSITION_OUTBOX : "owes external Actions"
    TRIPS ||--o{ TRANSITION_IDEMPOTENCY : "dedups Triggers"
    TRIPS ||--o{ GUARD_VIOLATIONS : "records rejections"
    TRIPS ||--o| CONTEXT_OWNERSHIP : "owned by one node"
    TRIPS {
        uuid id PK
        varchar status "never 'state'"
        varchar substatus "leaf of a composite"
        bigint version "optimistic lock"
        varchar terminal_kind "SUCCESS|CANCELLED|FAILED"
        timestamptz transition_deadline_at "reaper input"
    }
    TRANSITION_LOG {
        uuid context_id FK
        bigint sequence_no "gapless, unique per context"
        varchar from_status
        varchar to_status
        varchar trigger_id "partial unique index"
        jsonb metadata "values frozen at write time"
    }
    PENDING_TIMER {
        uuid context_id FK
        timestamptz fire_at "compared to DB clock"
        varchar expected_status "fence"
        bigint expected_version "fence"
    }
    TRANSITION_OUTBOX {
        uuid context_id FK
        varchar derived_idempotency_key "unique"
        varchar status "PENDING|SENT|FAILED"
    }
```

## Which States each table's constraints protect

The lifecycle, annotated with the schema element that makes each edge safe. Every transient State on this diagram is a row the reaper can find.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip [noActiveTripForRider]
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    Requested --> Expired : noDriverTimeout [pending_timer fence matches status+version]
    DriverAssigned --> InProgress : startTrip [driverWithin100mOfPickup]
    InProgress --> Settling : completeTrip [dropoffConfirmed]
    Settling --> Completed : fareCaptured [outbox row SENT]
    Settling --> ManualReview : reaperTimeout [transition_deadline_at passed AND attempts >= 3]
    Requested --> Cancelled : cancel [actor == rider]
    DriverAssigned --> Cancelled : cancel [feeAcknowledged]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
    ManualReview --> [*]
```

| Element | Schema element that enforces or supports it |
|---|---|
| The eight Status values | `trips_status_valid` CHECK |
| `Settling` is findable after a crash | `transition_deadline_at` + `idx_trips_stuck` partial index |
| `fareCaptured` fires once | `transition_outbox.derived_idempotency_key` UNIQUE |
| `noDriverTimeout` cannot fire into a moved Context | `pending_timer.expected_status` + `expected_version` |
| `assignDriver` cannot apply twice | `idx_tl_trigger_id` partial unique index |
| Two concurrent `cancel`s cannot both win | `version` in the claim predicate |
| Terminal rows are archivable | `terminal_kind` + `terminated_at` + `trips_terminal_consistent` |
| "How did this Trip get here?" | `transition_log` with `(context_id, sequence_no)` UNIQUE |
| A rejected `startTrip` is still visible | `guard_violations` |

## Related lists

- Terminology: [Glossary](glossary.md)
- The design questions this schema answers: [Design Checklist](design-checklist.md)
- The endpoints over this schema: [API Checklist](api-checklist.md)
- The claim predicates and reaper design: [Concurrency Checklist](concurrency-checklist.md)
- Snapshot versus event-sourced: [Decision Trees](decision-trees.md)
