# Optimistic Locking with Version Columns

> How one BIGINT column turns every concurrency conflict from a silent data corruption into a loud, retryable error — and when to give up on it and take a real lock instead.

**Depends on:** [Race Conditions on Concurrent Transitions](../01-race-conditions-on-concurrent-transitions/README.md), [Part II — Context](../../part-2-domain-model/02-context/README.md), [Part II — Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Part III — Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md)
**Used by:** [Distributed State Ownership](../03-distributed-state-ownership/README.md), [Idempotent Transition Handling](../04-idempotent-transition-handling/README.md), [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md), [Out-of-Order and Duplicate Event Handling](../09-out-of-order-and-duplicate-event-handling/README.md)

## Core Idea

Optimistic locking assumes conflicts are rare and detects them after the fact instead of preventing them up front. A monotonically increasing `version` column on the Context row is read along with the Status, echoed back in the `WHERE` clause of the write, and incremented on success. If another writer moved first, the version no longer matches, zero rows are affected, and the loser learns it lost — in time to avoid firing its Action. The entire mechanism is one column, one `WHERE` clause, and a bounded retry loop.

## Concept

### Why a version column and not just the Status

The previous chapter's conditional write already used `AND status = :expectedFrom`, and for many Transitions that is sufficient. The version column adds three things the Status cannot provide.

**It detects concurrent modification that does not change the Status.** A Trip in `IN_PROGRESS` can have its `driver_id` reassigned, its route updated, its `state_data` amended — all without leaving `IN_PROGRESS`. A writer that read the Trip before the reassignment and writes after it will pass `AND status = 'IN_PROGRESS'` while silently discarding the new driver. Version catches this; Status does not.

**It detects the A→B→A cycle.** Consider a vending machine that goes `Idle → HasMoney → Idle` (customer inserted a coin and cancelled) while a slow request was in flight. The slow request read `Idle`, and by the time it writes, the Status is `Idle` again — its `AND status = 'Idle'` passes, but the world has changed underneath it: a refund happened. The version has advanced by two, so the conditional write fails. This is the state-machine version of the ABA problem, and it is the reason cyclic machines need version even more than acyclic ones.

**It gives the API a concrete concurrency token.** A version is a value a client can hold, send back in an `If-Match` header, and reason about. "Status was `IN_PROGRESS` when I looked" is a weaker claim than "the Trip was at version 7 when I looked."

```mermaid
stateDiagram-v2
    [*] --> Idle : powerOn
    Idle --> HasMoney : insertMoney [amount > 0]
    HasMoney --> HasMoney : insertMoney [amount > 0]
    HasMoney --> Dispensing : selectProduct [balance >= price AND quantity >= 1]
    HasMoney --> Idle : cancel [balance > 0]
    Dispensing --> Idle : dispenseComplete
    note right of Idle
        A stale writer holding "status = Idle"
        cannot tell whether it is the same Idle
        it read, or a later Idle after a cancel.
        version can.
    end note
```

### The mechanism, precisely

```mermaid
sequenceDiagram
    autonumber
    participant A as Request A
    participant B as Request B
    participant DB as trips row 42

    A->>DB: SELECT status, version
    DB-->>A: IN_PROGRESS, v=7
    B->>DB: SELECT status, version
    DB-->>B: IN_PROGRESS, v=7
    A->>DB: UPDATE ... SET status='COMPLETED', version=8<br/>WHERE id=42 AND status='IN_PROGRESS' AND version=7
    DB-->>A: 1 row — A owns the Transition
    B->>DB: UPDATE ... SET status='CANCELLED', version=8<br/>WHERE id=42 AND status='IN_PROGRESS' AND version=7
    DB-->>B: 0 rows — conflict detected
    Note over B: B has NOT fired its Action.<br/>B re-reads: status is COMPLETED.<br/>B raises InvalidTransitionException.
```

Three invariants make this work and are worth stating as rules rather than observations:

1. **Version is incremented by every write to the Context row, including writes that do not change the Status.** A write that skips the increment creates a window where a stale reader appears current.
2. **Version is never reset, never reused, and never decremented.** It is not a business field; it has no meaning other than "how many times has this row been written."
3. **Version is read in the same statement, or the same transaction snapshot, as the data the Guard evaluates.** Reading the version separately from the Status reintroduces the gap the version exists to close.

The third rule is the one JPA violates by accident when an entity is loaded in one transaction, held in an HTTP session or a DTO across a user's think-time, and saved in another. That is not a bug — it is the *intended* use of optimistic locking for long conversations — but the conflict window is then minutes wide, and the retry strategy must be "tell the user their view is stale," not "loop and retry."

### Conflict rate determines whether optimism is justified

Optimistic locking is a bet: that the cost of occasional wasted work plus retry is lower than the cost of serializing every writer. The bet pays off when the conflict probability is low and loses badly when it is high, because under contention every writer burns a full read-evaluate-write cycle before discovering it lost, and retries add load exactly when the system is already hot.

| Context | Concurrent writers per Context | Conflict rate | Right choice |
|---|---|---|---|
| A single `Trip` | 2–3 (rider app, driver app, timers) | Low, bursty | Optimistic |
| A single `Order` | 2–5 (customer, warehouse, payment webhook) | Low | Optimistic |
| One physical `VendingMachine` | 1 device, plus admin | Near zero | Optimistic (or no locking at all) |
| A shared `CashInventory` row for a busy ATM | Every withdrawal | Moderate | Pessimistic, or move to conditional decrement |
| One `TrafficIntersection` coordinator | Every sensor tick | High | Neither — [single-writer ownership](../03-distributed-state-ownership/README.md) |
| A global sequence/counter row | All writers | Pathological | Never a row; use a sequence |

The rule of thumb: optimistic locking is right when the Context is *narrow* — when contention is naturally partitioned by the Context's own identity, so a million Trips generate a million independent low-contention rows. It is wrong when many logical operations funnel through one row.

### Why the retry loop must be bounded and jittered

A conflict means someone else won. Retrying immediately means racing the same winner's successors. Under load, an unbounded tight retry loop is a self-inflicted denial of service: N writers each retrying instantly produce N² wasted transactions and drive latency up until the retries themselves become the load.

A correct loop has four properties: a hard attempt cap (3–5), exponential backoff with jitter, a re-read of the Context on each attempt (retrying with a stale version is guaranteed to fail again), and — critically — a check on each attempt of whether the Transition is *still applicable*. If the re-read shows the Trip is now `COMPLETED`, the correct outcome is not "retry until it works" but "this Transition is no longer valid; classify and stop."

```mermaid
flowchart TD
    S["attempt = 0"] --> R["Re-read Context: status, version"]
    R --> G{"Transition still<br/>applicable from<br/>current status?"}
    G -->|no| I["InvalidTransitionException<br/>— do NOT retry"]
    G -->|yes| W["Conditional UPDATE<br/>WHERE status=? AND version=?"]
    W --> C{"rows = 1?"}
    C -->|yes| OK["Append log, commit,<br/>fire Actions"]
    C -->|no| B{"attempt < maxAttempts?"}
    B -->|yes| SL["sleep(backoff + jitter)<br/>attempt++"] --> R
    B -->|no| F["ConcurrentTransitionException<br/>— surface 409 to caller"]
```

The `G` decision is what distinguishes a state-machine retry loop from a generic one. A generic optimistic retry re-applies the same mutation. A Transition retry must re-ask whether the Transition is legal at all, because the winning writer may have moved the Context somewhere the Transition no longer applies. Retrying `complete` against a `CANCELLED` Trip forever is a worse bug than the race it was meant to fix.

### Pessimistic locking: `SELECT ... FOR UPDATE`

The pessimistic alternative acquires an exclusive row lock at read time. Concurrent readers of that row block until the holder commits, so the Guard cannot go stale — the read and the write are inside one lock's protection.

```sql
BEGIN;
SELECT id, status, version, balance
  FROM vending_machines
 WHERE id = :id
   FOR UPDATE;          -- other writers block here
-- Guard evaluated against data nobody else can change
UPDATE vending_machines SET status = 'DISPENSING', version = version + 1 WHERE id = :id;
INSERT INTO transition_log (...) VALUES (...);
COMMIT;                 -- lock released
```

Pessimistic locking is genuinely better in three situations, and worse in most others.

**Better when the Transition reads several rows and decides across them.** An ATM withdrawal Guard needs the account balance *and* the cash inventory. Optimistic locking would need version checks on both rows, and a conflict on either wastes the whole attempt; taking both locks in a fixed order (always accounts, then inventory — to avoid deadlock) is simpler and the contention is real anyway.

**Better when conflict probability is high.** Above roughly a 10–20% conflict rate, the wasted work of optimistic retries exceeds the lock-wait cost, and latency becomes less predictable than under queuing.

**Better when the work between read and write is long and expensive.** Discovering after 400 ms of computation that the version moved is worse than waiting 5 ms for a lock.

It is worse when the transaction spans a network call to another service (holding a row lock across an HTTP request is how connection pools die), when the conversation includes user think-time (never hold a lock across a user's decision), and when read throughput matters — `FOR UPDATE` blocks other `FOR UPDATE` readers even when they would not have conflicted.

`SELECT ... FOR UPDATE SKIP LOCKED` deserves separate mention: it is the right primitive for *worker* patterns, not for Transitions on a specific Context. A [reaper job](../08-recovery-after-crash-mid-transition/README.md) claiming stuck Contexts uses `SKIP LOCKED` so N workers partition the backlog without contending. A request handler acting on a named Context does not, because skipping is not an acceptable outcome when the caller asked about that specific Trip.

### The two failure signals mean different things to the client

A zero-row conditional write is ambiguous, and collapsing the ambiguity is an API design decision, not an implementation detail.

| Cause | HTTP status | Client should retry? | Exception |
|---|---|---|---|
| Version moved, Status still permits the Transition | `409 Conflict` | Yes, immediately | `ConcurrentTransitionException` |
| Status moved to one that forbids the Transition | `422 Unprocessable Entity` | No | `InvalidTransitionException` |
| Status moved to the *target* Status already | `200 OK` (idempotent replay) | No — already done | none; return the winner's result |
| Row does not exist | `404 Not Found` | No | `ContextNotFoundException` |
| Retries exhausted | `409 Conflict` with `Retry-After` | Yes, with backoff | `ConcurrentTransitionException` |

The third row is the subtle and important one. If a duplicate `complete` arrives after the first succeeded, the honest answer is not an error — the caller's intent has been satisfied. Returning `409` there causes clients to alarm on their own successful retries. Turning that row into a first-class behaviour is the subject of [Idempotent Transition Handling](../04-idempotent-transition-handling/README.md); optimistic locking is the mechanism that makes it *detectable*, and idempotency is what makes it *pleasant*.

## Model / Design

### Where the version lives in the model

```mermaid
classDiagram
    class Trip {
        <<aggregate root>>
        +UUID id
        +TripStatus status
        +long version
        +UUID driverId
        +Instant statusChangedAt
    }
    class TransitionAttempt {
        <<value>>
        +UUID contextId
        +Trigger trigger
        +TripStatus expectedFrom
        +long expectedVersion
    }
    class TransitionResult {
        <<value>>
        +boolean accepted
        +TripStatus resultingStatus
        +long resultingVersion
        +int attempts
    }
    class TransitionLogEntry {
        +UUID id
        +UUID contextId
        +long sequenceNo
        +long contextVersionAfter
    }
    TransitionAttempt ..> Trip : claims
    Trip ..> TransitionResult : produces
    Trip "1" --> "0..*" TransitionLogEntry : appends
```

`TransitionAttempt` carries `expectedVersion` explicitly rather than letting the framework infer it. This matters because the expected version may come from three different places: the row the service just read (short conflict window), an `If-Match` header from a client (long window, user think-time), or a Trigger message's payload (the version the producer observed). Making it an explicit field forces the caller to say which.

Note also `contextVersionAfter` on the Transition Log entry. Recording the version the Context reached lets an operator join history to row state and detect the one anomaly optimistic locking cannot prevent: a write that skipped the increment. If log sequence numbers advance but `contextVersionAfter` repeats, some code path is writing the row without bumping version.

### Version versus sequence number

These are two different counters and conflating them causes real confusion.

| | `trips.version` | `transition_log.sequence_no` |
|---|---|---|
| Counts | Writes to the Context row | Transitions appended to history |
| Increments on | Any modification, Status-changing or not | Only a successful Transition |
| Purpose | Conflict detection | Ordering and replay of history |
| Gaps possible | Yes (a failed transaction may consume nothing, but an updated-then-rolled-back row leaves no gap; gaps arise from writes that are later purged) | Must not have gaps — it defines replay order |
| Read by | The optimistic write's `WHERE` | [Event sourcing](../05-event-sourcing-for-state-history/README.md) replay |

They advance together for Status-changing writes and diverge for everything else. The style guide's terminology table names this distinction explicitly for exactly this reason.

## Code

### The retry loop, generically

```java
package com.handbook.statemachine.concurrency;

/** Bounded, jittered retry around an optimistically-locked Transition. */
@Component
public class OptimisticTransitionExecutor {

    private static final int MAX_ATTEMPTS = 4;
    private static final Duration BASE_BACKOFF = Duration.ofMillis(20);

    private final TransactionTemplate tx;

    public OptimisticTransitionExecutor(PlatformTransactionManager txManager) {
        this.tx = new TransactionTemplate(txManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Runs {@code attempt} inside its own transaction, retrying on conflict.
     * The supplier must re-read the Context itself — retrying with a stale
     * version can only fail again.
     */
    public <R> R execute(UUID contextId, Supplier<R> attempt) {
        RuntimeException last = null;
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            try {
                return tx.execute(status -> attempt.get());
            } catch (ConcurrentTransitionException | OptimisticLockingFailureException e) {
                last = (RuntimeException) e;
                sleepWithJitter(i);
            }
            // InvalidTransitionException deliberately NOT caught — it is not retryable.
        }
        throw new ConcurrentTransitionException(contextId, MAX_ATTEMPTS, last);
    }

    private void sleepWithJitter(int attempt) {
        long base = BASE_BACKOFF.toMillis() << attempt;                  // 20, 40, 80, 160
        long jittered = ThreadLocalRandom.current().nextLong(base / 2, base + 1);
        try {
            Thread.sleep(jittered);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new ConcurrentTransitionException("interrupted while retrying", ie);
        }
    }
}
```

Catching `InvalidTransitionException` in this loop would be the classic mistake: it would retry a Transition that the current Status forbids, until the attempt cap, then report a conflict for what is actually a permanent rejection.

### The per-attempt body

```java
@Service
@RequiredArgsConstructor
public class TripTransitionService {

    private final TripRepository trips;
    private final TransitionLogRepository log;
    private final TripMachineDefinition definition;
    private final OptimisticTransitionExecutor executor;
    private final ApplicationEventPublisher publisher;
    private final Clock clock;

    public TransitionResult apply(UUID tripId, Trigger trigger) {
        return executor.execute(tripId, () -> attemptOnce(tripId, trigger));
    }

    private TransitionResult attemptOnce(UUID tripId, Trigger trigger) {
        TripSnapshot current = trips.findSnapshot(tripId)
                .orElseThrow(() -> new ContextNotFoundException(tripId));

        // Re-ask legality on every attempt, not just the first.
        TransitionDefinition def = definition.find(current.status(), trigger)
                .orElseThrow(() -> new InvalidTransitionException(current.status(), trigger));

        GuardResult guard = def.guard().evaluate(current, trigger);
        if (!guard.satisfied()) {
            throw new GuardFailedException(trigger, guard.reason());
        }

        Instant now = clock.instant();
        int rows = trips.claim(tripId, current.status(), def.to(), current.version(), now);
        if (rows == 0) {
            throw new ConcurrentTransitionException(tripId, trigger, current.version());
        }

        long sequenceNo = log.append(TransitionLogEntry.builder()
                .contextId(tripId)
                .fromStatus(current.status())
                .toStatus(def.to())
                .trigger(trigger.type())
                .triggerId(trigger.triggerId())
                .contextVersionAfter(current.version() + 1)
                .occurredAt(now)
                .build());

        publisher.publishEvent(new TransitionCommitted(tripId, def, sequenceNo, now));
        return TransitionResult.accepted(def.to(), current.version() + 1);
    }
}
```

### The claim statement

```java
public interface TripRepository extends Repository<Trip, UUID> {

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
           UPDATE trips
              SET status = :to,
                  version = version + 1,
                  status_changed_at = :now,
                  updated_at = :now
            WHERE id = :id
              AND status = :from
              AND version = :expectedVersion
           """, nativeQuery = true)
    int claim(@Param("id") UUID id,
              @Param("from") String from,
              @Param("to") String to,
              @Param("expectedVersion") long expectedVersion,
              @Param("now") Instant now);
}
```

Both `status` and `version` appear in the `WHERE` clause even though `version` alone would suffice. The redundancy is deliberate: it makes the statement self-documenting about which Transition it implements, and it means a code path that forgot to bump version somewhere else still cannot drive an illegal Transition.

### The JPA `@Version` alternative

Hibernate implements the same mechanism declaratively:

```java
@Entity
@Table(name = "trips")
public class Trip {

    @Id private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private TripStatus status;

    @Version
    @Column(nullable = false)
    private long version;     // Hibernate appends AND version = ? to every UPDATE
    // ...
}
```

This is convenient and correct for the common case, and it throws `OptimisticLockingFailureException` (Spring's translation of `StaleObjectStateException`) on conflict. Its limitation is that Hibernate's check is `AND version = ?` only — it will not include `AND status = ?`, so it cannot distinguish "someone modified the row" from "someone moved the Context to a Status where my Transition is illegal." For a state machine, that distinction is the whole point. The practical compromise: use `@Version` on the entity so *every* incidental write is protected, and use an explicit native claim statement for Status-changing Transitions where the origin Status must be asserted.

### Choosing pessimistic locking when the Guard spans rows

```java
public interface AtmCashRepository extends Repository<CashInventory, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM CashInventory c WHERE c.atmId = :atmId")
    Optional<CashInventory> findForUpdate(@Param("atmId") UUID atmId);
}
```

```java
@Transactional
public DenominationPlan authorizeWithdrawal(UUID atmId, UUID accountId, long amount) {
    // Fixed lock ordering — accounts before inventory — everywhere in the codebase.
    Account account = accounts.findForUpdate(accountId)
            .orElseThrow(() -> new ContextNotFoundException(accountId));
    if (account.availableBalance() < amount) {
        throw new GuardFailedException(Trigger.AUTHORIZE, "insufficient funds");
    }

    CashInventory cash = cashRepository.findForUpdate(atmId)
            .orElseThrow(() -> new ContextNotFoundException(atmId));
    DenominationPlan plan = cash.computeBreakdown(amount)
            .orElseThrow(() -> new GuardFailedException(Trigger.AUTHORIZE, "cannot make amount"));

    account.hold(amount);
    cash.reserve(plan);
    return plan;   // locks released at commit
}
```

Two rules this snippet encodes. Locks are acquired in one globally fixed order, which is the only practical defence against deadlock between two code paths that need the same two rows. And no network call occurs between the first lock and the commit — the fraud check, if any, happens before this method is entered, and its result is re-validated by the Guards inside.

## Database

```sql
CREATE TABLE trips (
    id                UUID PRIMARY KEY,
    rider_id          UUID        NOT NULL,
    driver_id         UUID,
    status            VARCHAR(32) NOT NULL,
    version           BIGINT      NOT NULL DEFAULT 0,
    fare_minor_units  BIGINT,
    state_data        JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT trips_version_non_negative CHECK (version >= 0),
    CONSTRAINT trips_status_valid CHECK (status IN
        ('REQUESTED','DRIVER_ASSIGNED','IN_PROGRESS','COMPLETED','CANCELLED'))
);
```

A trigger is the cheapest defence against a code path that updates the row without bumping the version. It costs a small amount of write throughput and removes an entire class of bug:

```sql
CREATE OR REPLACE FUNCTION enforce_version_increment() RETURNS trigger AS $$
BEGIN
    IF NEW.version <= OLD.version THEN
        RAISE EXCEPTION 'version must strictly increase (old=%, new=%) for trips.id=%',
            OLD.version, NEW.version, OLD.id;
    END IF;
    NEW.updated_at := now();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trips_version_guard
    BEFORE UPDATE ON trips
    FOR EACH ROW
    WHEN (OLD.* IS DISTINCT FROM NEW.*)
    EXECUTE FUNCTION enforce_version_increment();
```

Observability is not optional for optimistic locking, because a rising conflict rate is the signal that the optimism bet has stopped paying. Recording losses in the log lets the rate be measured:

```sql
CREATE TABLE transition_conflicts (
    id             BIGSERIAL PRIMARY KEY,
    context_id     UUID        NOT NULL,
    context_type   VARCHAR(64) NOT NULL,
    trigger        VARCHAR(64) NOT NULL,
    expected_from  VARCHAR(32) NOT NULL,
    observed_from  VARCHAR(32),
    expected_version BIGINT    NOT NULL,
    attempt_no     INT         NOT NULL,
    outcome        VARCHAR(24) NOT NULL,   -- RETRIED | EXHAUSTED | INVALID
    occurred_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_conflicts_recent ON transition_conflicts (occurred_at DESC);
```

```sql
-- Which (Context type, Trigger) pairs are contended enough to need a different strategy?
SELECT context_type, trigger,
       count(*)                                              AS conflicts,
       count(*) FILTER (WHERE outcome = 'EXHAUSTED')          AS gave_up,
       round(100.0 * count(*) FILTER (WHERE outcome = 'EXHAUSTED') / count(*), 2) AS pct_gave_up
  FROM transition_conflicts
 WHERE occurred_at > now() - interval '1 day'
 GROUP BY 1, 2
 ORDER BY conflicts DESC;
```

Any pair with a nontrivial `pct_gave_up` is telling you it should be pessimistic, single-writer, or redesigned so the contention moves off that row.

## Tradeoffs

| Dimension | Optimistic (`version`) | Pessimistic (`FOR UPDATE`) |
|---|---|---|
| Cost with no conflict | Zero extra round-trips | One lock acquisition, held to commit |
| Cost with conflict | Full attempt wasted, then retry | Lock wait, then proceed |
| Best conflict rate | Below ~10% | Above ~20% |
| Multi-row Guards | Awkward — needs a version per row | Natural, with fixed lock ordering |
| Long transactions | Fails late, wastes work | Blocks others, risks pool exhaustion |
| Across a network call | Safe (nothing is held) | Never do this |
| Across user think-time | The correct choice (`If-Match`) | Impossible |
| Deadlock risk | None | Real; needs global lock ordering |
| Read throughput impact | None | Blocks concurrent `FOR UPDATE` readers |
| Failure visibility | Explicit `409` to the client | Invisible latency |
| Fairness | None — a hot writer can starve | Roughly FIFO via lock queue |

| Decision | Position |
|---|---|
| Default mechanism for Context Transitions | Optimistic, with `status` **and** `version` in the `WHERE` clause |
| `@Version` on the JPA entity | Yes, in addition — it protects incidental writes the explicit claim does not cover |
| Retry attempts | 3–5, exponential backoff with jitter, re-read every attempt |
| Retry on `InvalidTransitionException` | Never — it is a permanent rejection |
| Guard spanning two aggregates | Pessimistic with fixed lock order, or a conditional decrement on the contended row |
| `SERIALIZABLE` isolation | Only when Guards are genuinely relational (aggregate constraints across many rows) |
| `SKIP LOCKED` | For reaper/worker claim patterns only, never for a named Context's Transition |
| Exposing version to clients | Yes, as an `ETag`/`If-Match` pair, for any UI with think-time |

## Interview Angle

- "How does the version column help if I already check the Status?" is the discriminating question. The answers that matter are the ABA cycle (`Idle → HasMoney → Idle`) and modifications that do not change the Status at all.
- Candidates who describe the retry loop but not the re-read inside it are describing a loop that cannot succeed. Candidates who retry an `InvalidTransitionException` are describing a loop that will hammer the database for a permanently illegal Transition.
- Ask when pessimistic locking is *better*. A candidate who says "never, optimistic is always better" has not built an ATM. Multi-row Guards and high conflict rates are the honest answers.
- The `409` versus `422` distinction shows API maturity: a lost race is retryable, an Invalid Transition is not, and a duplicate of an already-applied Transition is arguably a success. Conflating all three into `400 Bad Request` is the common wrong answer.
- A strong candidate will mention that holding a `FOR UPDATE` lock across an outbound HTTP call is how a service takes itself down, and will explain the connection-pool mechanics.

## Key Takeaways

- Optimistic locking detects rather than prevents: read `version`, echo it in the `WHERE` clause, increment on write, treat zero rows affected as a conflict.
- Include both `status` and `version` in the claim. Status alone misses the ABA cycle and non-Status-changing writes; version alone cannot distinguish a conflict from an Invalid Transition.
- The retry loop must be bounded, jittered, re-read the Context each attempt, and re-check whether the Transition is still legal. `InvalidTransitionException` is never retried.
- Optimism is a bet on low contention. It is correct when contention partitions by Context identity, and wrong when many operations funnel through one row — measure the conflict rate and switch strategies when it climbs.
- Pessimistic `SELECT ... FOR UPDATE` wins for Guards spanning multiple rows, for high conflict rates, and for expensive computation between read and write. It requires globally fixed lock ordering and must never wrap a network call.
- `version` (write counter, conflict detection) and `transition_log.sequence_no` (Transition counter, replay order) are different counters serving different purposes.
- Next: [Distributed State Ownership](../03-distributed-state-ownership/README.md) covers what to do when the authoritative State is not in a database row at all, and row-level locking has nothing to lock.

## Further Reading

- Martin Kleppmann, *Designing Data-Intensive Applications*, Chapter 7 — "Preventing Lost Updates" covers compare-and-set, explicit locking, and automatic conflict detection as the same family this chapter narrows to state machines.
- PostgreSQL documentation, "Explicit Locking" — the precise semantics of `FOR UPDATE`, `FOR NO KEY UPDATE`, and `SKIP LOCKED`.
- Hibernate ORM documentation, "Optimistic and pessimistic locking" — including `OPTIMISTIC_FORCE_INCREMENT`, useful when a child-collection change must bump the parent's version.
