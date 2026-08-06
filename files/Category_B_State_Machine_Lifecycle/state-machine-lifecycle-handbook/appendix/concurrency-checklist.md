# Concurrency Checklist

The correctness review list for a lifecycle system under concurrency: what goes in the claim's `WHERE` clause, when pessimism beats optimism, how a duplicate or reordered Trigger is defended against, and who resolves a Context whose process died mid-Transition.

The single sentence this whole list defends: **a Transition is a read-modify-write plus an external Action, and the Guard is evaluated at read time but only binding at write time.** Everything below closes some part of that gap. Owning chapters: [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md), [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md), [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md), [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md).

---

## Section 0 — Find the race sites first

- [ ] **Every State with outgoing Transitions from two different Trigger sources is a race site.** That set, enumerated from the transition table, *is* the concurrency test plan — not a guess about which endpoints are busy. → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)
- [ ] The three race shapes are distinguished, because they need different fixes: → [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md)
  - **Duplicate Transition** — the same Trigger twice, both passing their Guards. Fixed by the claim plus idempotency.
  - **Divergent Transition** — two mutually exclusive Triggers (rider `cancel`, driver `start`) from the same source State. Fixed by the claim; exactly one wins and the other gets `409`.
  - **Contended external resource** — the Guard reads *another* aggregate (an account balance, a till, an inventory count). The claim on the Context does not help; the conditional write must be on *those* rows.
- [ ] **Contention is measured per aggregate, not per system.** An ATM session row is uncontended while the account it debits is not; a Trip is uncontended while the driver-supply pool is not. → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)
- [ ] The damage is understood to be **in the Action, not in the `status` column.** An arbitrary final Status is bad; two charges or two dispenses is the incident. Concurrency control's job is to ensure exactly one request is ever authorized to fire the Action. → [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md)

```mermaid
sequenceDiagram
    autonumber
    participant R as Rider app
    participant D as Driver app
    participant S as Trip service
    participant DB as Database

    R->>S: POST /trips/42/cancel
    D->>S: POST /trips/42/start
    S->>DB: read trip 42 -> DRIVER_ASSIGNED, version 3
    S->>DB: read trip 42 -> DRIVER_ASSIGNED, version 3
    Note over S: both Guards pass against the same read
    S->>DB: UPDATE ... WHERE status='DRIVER_ASSIGNED' AND version=3
    DB-->>S: 1 row  (cancel wins, version -> 4)
    S->>DB: UPDATE ... WHERE status='DRIVER_ASSIGNED' AND version=3
    DB-->>S: 0 rows (start loses)
    Note over S,DB: exactly one outbox row written; the meter never starts
```

---

## Section 1 — The claim

The mechanism at the centre of everything: the Guard is not merely evaluated, it is **re-asserted inside the write**.

- [ ] Every Transition commits through a **conditional `UPDATE` whose predicate contains both `status` and `version`**, and zero rows affected is the conflict signal. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)

```sql
UPDATE trips
   SET status                 = :toStatus,
       substatus              = :toSubstatus,
       version                = version + 1,
       status_changed_at      = now(),
       updated_at             = now(),
       transition_deadline_at = :deadline,
       terminal_kind          = :terminalKind,
       terminated_at          = :terminatedAt
 WHERE id      = :id
   AND status  = :expectedFromStatus
   AND version = :expectedVersion;
```

- [ ] **Both columns, not one.** `status` alone misses the ABA cycle (the Context left the State and came back) and misses writes that change no Status. `version` alone cannot distinguish a concurrency conflict from an Invalid Transition — and those must be reported differently to the client. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] Guards over the **Context's own row are folded into the claim for free** — add them as extra `AND` clauses and the read-time evaluation becomes write-time enforcement at no cost. → [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md)
- [ ] Guards over **other aggregates are enforced by a conditional write on those rows.** A conditional decrement is both Guard and Action in one statement:

```sql
-- Guard "till can make the amount" and the Action "reserve the notes" in one atomic step.
UPDATE atm_cash_bins
   SET reserved_cents = reserved_cents + :amount
 WHERE atm_id = :atmId
   AND available_cents - reserved_cents >= :amount;
```

- [ ] **`@Transactional` alone is understood not to fix any of this.** At `READ COMMITTED`, two transactions can both read the same row, both pass their Guards, and both commit. A transaction gives atomicity of the write, not validity of the read. → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)
- [ ] The **Transition Log append and the outbox write are in the same transaction as the claim.** The `UNIQUE (context_id, sequence_no)` index means a concurrent double-append fails at the database rather than producing two rows claiming the same position. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] **Nothing external is invoked inside the transaction.** Guard facts are gathered before it opens; Actions are dispatched after it commits. A remote call inside a lock becomes a lock convoy and then connection-pool exhaustion. → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)

---

## Section 2 — Optimistic or pessimistic

- [ ] **Optimistic locking is the default** for request-driven lifecycles: read `version`, echo it in the `WHERE`, increment on write, treat zero rows as `ConcurrentTransitionException`. It detects rather than prevents, which is the right bet when contention partitions by Context identity. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] **Pessimistic `SELECT ... FOR UPDATE` is chosen** when any of these hold: → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
  - the Guard spans several rows and must see a consistent set;
  - the measured conflict rate is high enough that retries dominate;
  - expensive computation sits between the read and the write and repeating it is worse than waiting.
- [ ] Where pessimistic locking is used, **lock acquisition order is globally fixed** and documented, or two Transitions will deadlock. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] **A pessimistic lock never wraps a network call.** This is the rule that most often gets broken by an innocuous-looking "just check with the payment service while we hold the row." → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)
- [ ] **Conflict rate is measured per Context type** and exported as a metric, so the choice can be revisited with data rather than re-argued from intuition. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] If JPA `@Version` is used, it is understood to give **only the version predicate** — the `status` predicate and the Invalid Transition distinction still have to be written explicitly. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)

| Signal | Choose |
|---|---|
| Contention partitions by Context id; conflicts are rare | Optimistic on `(status, version)` |
| Guard is fully SQL-expressible over one row | Conditional `UPDATE`, no read first |
| Guard spans several rows | Pessimistic, fixed lock order |
| High-frequency device Context with local Guards | Pessimistic, or in-process single-threading per Context |
| Expensive computation between read and write | Pessimistic |
| Many operations funnel through one hot row | Neither — reshape the model (see [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md)) |

---

## Section 3 — The retry loop

- [ ] The retry loop is **bounded** (a small fixed attempt cap), **jittered**, and gives up with a `409` rather than looping forever. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] Each attempt **re-reads the Context and re-evaluates legality.** Retrying with the stale `version` is not a retry, and retrying without re-checking legality can apply a Transition that became illegal in the interim. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] **`InvalidTransitionException` is never retried.** Only `ConcurrentTransitionException` is. Conflating them turns a permanent rejection into a retry storm. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] After losing a race, the outcome is classified honestly: the Transition may now be **already satisfied** (return success — the other writer did what this caller wanted) or **newly forbidden** (return `409`). → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)

```java
@Service
public class TripTransitionService {

    private static final int MAX_ATTEMPTS = 4;

    private final TripRepository trips;
    private final TransitionEngine<TripStatus> engine;
    private final GuardFactGatherer facts;

    public TransitionOutcome handle(UUID id, Trigger trigger) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            // Facts are gathered OUTSIDE the transaction, once per attempt.
            GuardFacts f = facts.gather(id, trigger);
            try {
                return attemptOnce(id, trigger, f);
            } catch (ConcurrentTransitionException e) {
                if (attempt == MAX_ATTEMPTS) throw e;
                sleepJittered(attempt);      // e.g. (10ms << attempt) +/- 50% jitter
            }
            // InvalidTransitionException and GuardFailedException propagate: never retried.
        }
        throw new IllegalStateException("unreachable");
    }

    @Transactional
    TransitionOutcome attemptOnce(UUID id, Trigger trigger, GuardFacts f) {
        Trip trip = trips.findForDecision(id)                 // primary, never a replica
                         .orElseThrow(() -> new ContextNotFoundException(id));

        TransitionDefinition<TripStatus> def =
                engine.resolve(trip.status(), trigger.type())   // throws InvalidTransition
                      .guardOrThrow(trip, trigger, f);          // throws GuardFailed

        int rows = trips.claim(id, trip.status(), trip.version(), def.target(), trigger);
        if (rows == 0) throw new ConcurrentTransitionException(id, trip.version());

        long seq = trips.appendTransitionLog(id, trip, def, trigger);
        def.externalActions().forEach(a ->
                trips.enqueueOutbox(id, seq, a, trigger.id() + ":" + a.type()));
        return new TransitionOutcome(trips.reload(id), false);
    }
}
```

- [ ] Guard facts are gathered **per attempt**, not once before the loop — a retry exists because the world changed, so re-reading the world is the point. → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)
- [ ] The decision read uses a **primary-only repository method** (`findForDecision`), so a Guard can never be evaluated against a lagging replica. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)

---

## Section 4 — Idempotency

Idempotency and concurrency are **different problems with different fixes**: the claim decides who wins a race between two distinct Triggers; an **Idempotent Transition** decides what happens when the *same* Trigger arrives twice. Solving one does not solve the other. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)

- [ ] The idempotency key is **`(contextId, triggerId)`** — an identity of the *attempt*, supplied by the client or derived deterministically for events and timers. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] Timer keys are derived as **`{contextId}:{timerName}:{fireAt}`** so an at-least-once timer redelivery is recognized as a duplicate. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
- [ ] The **dedup row is inserted inside the Transition's transaction.** A dedup row committed separately either lets a duplicate through (inserted after) or blocks retries forever (inserted before, transaction then fails). → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] Rejecting an Invalid Transition **rolls the dedup row back with it** — correct, because the Trigger was not processed and a later retry should be allowed to try again against a possibly-changed Status. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] The **partial unique index on `transition_log (context_id, trigger_id)`** is in place as the permanent backstop that outlives the dedup table's retention. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] A **request fingerprint** detects key reuse with a different body (`422`). → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] The **in-flight case is handled**: a dedup row exists with no stored result means the first attempt has not committed. Either block on the row lock briefly or return `409 Retry-After: 0` — never assume it succeeded and never assume it failed. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] **Dedup retention exceeds the broker's redelivery horizon**, not the client's timeout. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] **Every Action is separately idempotent**, keyed `{triggerId}:{ACTION_TYPE}`, because Transition-level idempotency does not make an at-least-once outbox dispatch safe. → [II.7](../part-2-domain-model/07-action/README.md)
- [ ] The dedup decision is made **before** the legality check and **before** the claim — cheapest and broadest check first. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)

---

## Section 5 — Out-of-order Triggers

Duplication and reordering look similar and are not. Idempotency solves duplication and does **nothing** for two distinct Triggers arriving in the wrong order. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)

- [ ] **First defence: the Guard already checks current State**, which rejects a late Trigger whose source State the Context has left — with no extra machinery. This handles the majority of reordering for free. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)
- [ ] **Second defence, only where needed: a per-field, sender-assigned sequence number** compared on write, for two Triggers that are both legal from the same current State (two destination updates, two fare adjustments). → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)
- [ ] Sequence numbers are **scoped to the field or concern they protect, never global per Context.** A global counter reintroduces the coordination problem it was meant to remove. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)
- [ ] The check order is fixed: **duplication → State legality → field-level staleness.** Each is progressively more expensive and progressively narrower in what it catches. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)
- [ ] Discarded stale events are **logged to `guard_violations`, not the Transition Log**, and their rate is monitored as a measure of how often the transport is actually reordering traffic. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)
- [ ] **Timestamps are never used to establish order across nodes.** Replay order is `sequence_no`; staleness is a sequence comparison. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md), [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)

---

## Section 6 — Distributed ownership

Only applicable when the authoritative State is *not* a database row that everyone can conditionally update. The default architecture — stateless nodes over one authoritative store with optimistic locking — needs none of this and scales further than most systems ever require. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)

- [ ] **Exactly one named writer per Context.** Two owners is worse than zero: it produces two divergent histories that optimistic locking detects and nothing resolves. → [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md)
- [ ] Ownership is granted by a **lease**, and every write by the owner carries a **fencing token** that the store rejects if lower than the highest seen. A lease alone is insufficient: a paused process resumes believing it still owns the Context. → [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md)
- [ ] The **token is minted by the acquisition statement itself**, in one round trip, so no gap exists between winning the lease and knowing the token:

```sql
UPDATE context_ownership
   SET owner_node       = :nodeId,
       lease_expires_at = now() + interval '10 seconds',
       fence_token      = fence_token + 1,
       acquired_at      = now()
 WHERE context_id = :contextId
   AND (owner_node = :nodeId OR lease_expires_at < now())
RETURNING fence_token;
```

- [ ] **The conditional write remains the final arbiter** even with ownership in place, so a partitioning or routing bug degrades to a `409` rather than to divergent state. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)
- [ ] Leases are **generous and renewed early**, so realistic clock drift cannot expire one mid-operation. A clock wrong enough to break this is an infrastructure fault to alert on, not a case to silently compensate for. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
- [ ] Ownership is itself modelled as a **state machine** with a history table (`UNIQUE (context_id, fence_token)`, a `release_reason`), because a split-brain investigation needs the episode record. → [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md)
- [ ] Sharding is by the **coordination group** — the smallest set of Contexts that must be decided together — not by an arbitrary hash of something convenient. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)
- [ ] Where possible, **enlarging the aggregate replaces locking entirely.** A traffic-light model in which conflicting greens have no State cannot exhibit them, and needs no cross-Context lock. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)

```mermaid
stateDiagram-v2
    [*] --> Unowned : contextCreated [no live lease]
    Unowned --> Acquiring : acquireLease [lease_expires_at < now OR owner is self]
    Acquiring --> Owned : leaseGranted [fence_token minted AND returned]
    Acquiring --> Unowned : acquireLost [another node won the UPDATE]
    Owned --> Owned : renewLease [now < lease_expires_at - safetyMargin]
    Owned --> Releasing : shutdownRequested [graceful drain]
    Owned --> Unowned : leaseExpired [renewal missed AND lease elapsed]
    Owned --> Fenced : staleWriteAttempted [fence_token < highest seen]
    Releasing --> Unowned : leaseReleased [checkpoint written]
    Fenced --> Unowned : ownerStepsDown [must re-acquire before any write]
```

---

## Section 7 — Crash mid-Transition

- [ ] The order is fixed: **commit the State first, dispatch the Action from a durable outbox row written in the same transaction.** Action-first leaves an external effect that the system's own records deny — the one situation distributed systems handle worst. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] **Every Transition whose Action can outlive the process has its own explicit in-flight State** (`SETTLING`, `DISPENSING`, `SUBMITTING`, `RECONCILING`) with a stored `transition_deadline_at`. An unnamed in-flight step cannot be queried and cannot be alerted on; the only detection is a customer complaint. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] The extra Status is accepted as the **correct trade**: an extra Status is cheap, an undetectable crash window is not. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] **Three stall-detection sources are all wired**, because each catches a different failure: → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

| Source | Query | Catches |
|---|---|---|
| Context deadline | transient Status past `transition_deadline_at` | crash between commit and Action completion |
| Outbox backlog | `PENDING` past `next_attempt_at` with high `attempts` | failing Action, or a dead dispatcher |
| Dedup limbo | dedup rows with `completed_at IS NULL` past a lease | attempt that crashed before committing its Transition |

- [ ] **Unknown is never treated as failed.** Recovery probes the participant with the original derived idempotency key. Treating a timed-out debit as failed and refunding it is how a customer gets both the cash and the money back. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] Each stall resolves into exactly one of four outcomes: **resume** (re-fire with the same key), **complete forward** (effect confirmed, only bookkeeping missing), **compensate** (pre-pivot and compensable), or **escalate** to `MANUAL_REVIEW`. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] A **rollback is a forward-recorded backward Transition** with its own log entry and compensating Action — never a quiet overwrite of `status`, which destroys the only evidence of the incident. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] After a restart, a node **rehydrates from the authority** (the `status` column, or a fold of the log) and **re-acquires ownership with a fresh fencing token** before transitioning anything. Nothing in memory is trusted. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] For machines with physical state, rehydration **reads the hardware** (motor position, drop sensor); where no sensor exists, the intent is recorded before actuating and the restart escalates. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

### Reaper design

- [ ] The reaper **writes through the ordinary transition service.** A reaper doing `UPDATE trips SET status = ...` bypasses Guards, the version check, and the Transition Log — and reapers are the single most common source of impossible State in production, precisely because they get written as "just a cleanup script." → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] It **claims work** with `FOR UPDATE SKIP LOCKED` so N instances partition the backlog without contending, and a crashed reaper's rows return to the pool when its transaction aborts. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] **One short transaction per Context**, so a reaper crash loses at most one unit of work. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] **Attempts are bounded** (`recovery_attempts`), then routed to `MANUAL_REVIEW`. An unbounded recovery loop against a broken dependency generates load exactly when the system can least absorb it, and hides the incident. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] **One poisoned Context never stops the sweep** — each resolution is wrapped so an exception increments a metric and the loop continues. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] The **due-work index is partial**, covering only transient Statuses, so the plan does not degrade as Terminal rows accumulate. → [Database Checklist](database-checklist.md)

```java
@Component
public class StuckTransitionReaper {

    private static final int BATCH = 50;
    private static final int MAX_RECOVERY_ATTEMPTS = 3;

    private final StuckContextRepository stuck;
    private final ActionOutcomeProbe probe;            // queries participants by key
    private final TripTransitionService transitions;   // the SAME service live traffic uses
    private final MeterRegistry metrics;

    @Scheduled(fixedDelay = 5_000)
    public void sweep() {
        for (StuckContext ctx : stuck.claimBatch(BATCH)) {   // FOR UPDATE SKIP LOCKED
            try {
                resolve(ctx);
            } catch (RuntimeException e) {
                metrics.counter("recovery.error", "status", ctx.status().name()).increment();
            }
        }
    }

    @Transactional
    void resolve(StuckContext ctx) {
        RecoveryDecision decision = ctx.recoveryAttempts() >= MAX_RECOVERY_ATTEMPTS
                ? new RecoveryDecision.Escalate("recovery attempts exhausted")
                : classify(ctx);                        // probes; never assumes failure
        apply(decision, ctx);                           // always via transitions.apply(...)
        stuck.recordAttempt(ctx.contextId());
    }
}
```

- [ ] Abandoned dedup claims are released by a **query that proves nothing happened** — no Transition Log row exists for that key — which is what makes deletion safe: → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

```sql
DELETE FROM transition_idempotency
 WHERE completed_at IS NULL
   AND created_at < now() - :lease
   AND NOT EXISTS (
       SELECT 1 FROM transition_log tl
        WHERE tl.context_id = transition_idempotency.context_id
          AND tl.trigger_id = transition_idempotency.idempotency_key);
```

---

## Section 8 — Timers under concurrency

- [ ] Timers are armed and cancelled **inside the arming Transition's transaction** — cancel before the mutation, arm after it with the new `version`. They are the one Action type that can be transactional, and must therefore be. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
- [ ] **Every timer is fenced on `(expectedStatus, expectedVersion)`.** Cancellation is an optimization; the fence is the correctness mechanism, and it makes a stale timer harmless rather than wrong. Version fencing is mandatory for cyclic machines, where the Status alone repeats. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
- [ ] A timer whose fence no longer matches is **absorbed silently** — a superseded intention, not an error. → [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md)
- [ ] A fired timer **passes through the same Guard pipeline as every other Trigger.** Special-casing a timeout to bypass the Guard is how a delayed timer resurrects a Context that already legitimately moved on. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
- [ ] The poller claims due timers with **`FOR UPDATE SKIP LOCKED`**, and stranded claims have a **lease reaper**. → [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md)
- [ ] **Elapsed time and due time use different clocks**: a monotonic clock for "how long has this taken" (never persisted, never compared across processes), wall-clock for "when should this fire" (persisted, comparable). Conflating them is the most common timer defect in the book. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
- [ ] The **"is it due" comparison is centralized on one authoritative clock**, normally the database server's, which removes inter-node skew from the correctness-critical decision entirely. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
- [ ] Where a shared clock is unreachable (edge devices), an explicit **tolerance window** is used and the local decision is reconciled through the ordinary State Guard at the point of consequence. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
- [ ] **Actual drift is measured in production.** A tolerance window chosen once and never validated against observed drift is a guess. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
- [ ] **Timer storms are considered**: a thousand Contexts whose deadline is the same round hour will all fire together. Jitter the `fire_at` where the exact instant does not matter. → [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md)

---

## Section 9 — Distributed lifecycles (saga)

- [ ] The saga is **orchestrated, with the coordinator as an ordinary Context** — `status`, `version`, Transition Log — so everything in this checklist applies to it unchanged. Choreography leaves the State nowhere. → [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md)
- [ ] Steps are **ordered around the pivot**: every compensable step precedes it, everything after it is forward-recoverable by retry. → [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md)
- [ ] **Intent is recorded durably before firing a step**, in its own committed transaction, because recovery can only reason about steps it knows might be in flight. → [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md)
- [ ] **A step timeout means unknown, not failed** — resolved by querying the participant with the step's idempotency key, which means every participant needs a query-by-key endpoint. → [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md)
- [ ] **Forward steps may give up and compensate; compensations may never give up.** Retry them indefinitely with backoff and escalate to a human. → [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md)
- [ ] Participants take **semantic locks** — intermediate States (`RESERVED`, `SETTLING`) that make an in-flight saga visible, since sagas have no isolation. → [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md)
- [ ] **Timeouts belong to the coordinator**, not to each participant independently. → [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md)

---

## Section 10 — Consistency boundaries

- [ ] The **linearizable zone is small and explicit**: Context row read, Guard inputs, claim, Transition Log append, dedup write. Everything else — dashboards, search, analytics, notifications — is eventual. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] **A Guard reading a stale replica is not a Guard.** If a Guard needs another service's data, either move that data into the aggregate or convert the check into a remote claim — never read it eventually. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] **Weak read consistency manufactures duplicate Triggers**: a client that cannot see its own write fires again. Return `version` from every mutation and accept it as a freshness hint. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] Projection writes are **monotonic in the source `version`**, so an out-of-order projection update cannot move a dashboard backwards. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] **Partition posture is chosen deliberately**: refuse when Actions are irreversible, degrade within a bounded loss envelope when offline value is real, fail safe when physics is involved — and `503` (unavailable) is distinguished from `409` (illegal) at the API. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] **State machines are not assumed to be CRDTs.** Competing Terminal States have no natural join; merge only provably monotonic State spaces. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] Cached Status is understood as a **correctness surface, not a performance tradeoff**: on the decision path, staleness is not degradation, it is incorrectness. → [III.9](../part-3-architecture/09-caching-state/README.md)

---

## Section 11 — Testing and observability

- [ ] The race-site list from Section 0 has a **concurrency test per site**: two threads, same Context, conflicting Triggers, assert exactly one success and exactly one outbox row. → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)
- [ ] A test asserts **exactly-once Action firing** under N concurrent duplicate Triggers with the same key. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] A test **kills the process between commit and dispatch** (or simulates it) and asserts the reaper resolves the Context correctly. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] A test asserts a **stale timer fires harmlessly** after the Context has moved on. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
- [ ] A test asserts a **reordered pair of field updates** leaves the newer value in place. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)
- [ ] Metrics exported: **conflict rate per Context type, retry-attempt histogram, Guard-rejection rate by Guard name, stale-event discard rate, outbox backlog age, reaper decision counts by kind, `MANUAL_REVIEW` arrivals per hour.** → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] Two alerts exist from day one: **Contexts overdue past their deadline by more than five minutes** (catches a dead dispatcher) and **`MANUAL_REVIEW` arrivals in the last hour** (catches a dependency returning unknowns). → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] **Clock drift per node** is measured and alerted, rather than assumed to be within NTP's nominal bound. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)

---

## The four crash windows, as a lifecycle

The ATM withdrawal, with each intermediate State existing precisely so a crash inside it is findable. Every edge is labelled with its Trigger and Guard.

```mermaid
stateDiagram-v2
    [*] --> Authenticated : pinVerified [attempts < 3]
    Authenticated --> Dispensing : withdraw [balance >= amount AND till can make amount]
    Dispensing --> Completed : dispenseConfirmed [notes taken]
    Dispensing --> Reconciling : reaperTimeout [transition_deadline_at passed]
    Reconciling --> Completed : gatewayAndSensorAgreeDispensed [probe returns APPLIED]
    Reconciling --> Refunding : sensorReportsNoNotesDispensed [probe returns NOT_APPLIED]
    Reconciling --> ManualReview : evidenceInconclusive [probe UNKNOWN OR attempts >= 3]
    Refunding --> Authenticated : creditReversed [session still valid]
    Refunding --> ManualReview : creditFailed [retries exhausted]
    Completed --> [*]
    ManualReview --> [*]
```

| Window | Crash point | What survives | Resolution |
|---|---|---|---|
| W1 | before the claim | nothing | none needed |
| W2 | after `DISPENSING` commits, before the debit | Context row + log row + outbox row | dispatcher drains the outbox; no special code |
| W3 | after the debit, before dispensing | debit exists at the participant | probe by key → resume the dispense |
| W4 | after dispensing, before `COMPLETED` | cash is out | probe confirms → complete forward with a recovery marker |

`RECONCILING` exists so recovery **establishes facts before deciding**, and `MANUAL_REVIEW` exists so automation that cannot resolve a case stops loudly rather than retrying forever.

## The six-item version

1. What is in the claim's `WHERE` clause? If it is not `id + status + version`, the Guard is advisory. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
2. Which Guards read data this Context does not own? Each one is a coordination point that a row lock does not cover. → [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md)
3. Where does the idempotency key come from, and is the dedup row written in the same transaction? → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
4. Which States can a crash leave the Context in, and which query finds them? → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
5. Does the reaper go through the transition service, and are its attempts bounded? → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
6. Which clock decides that a timer is due, and what happens when that timer fires into the wrong State? → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)

## Related lists

- Terminology: [Glossary](glossary.md)
- Design-level decisions: [Design Checklist](design-checklist.md)
- The tables and indexes referenced above: [Database Checklist](database-checklist.md)
- How conflicts surface to clients: [API Checklist](api-checklist.md)
- Optimistic versus pessimistic as a tree: [Decision Trees](decision-trees.md)
