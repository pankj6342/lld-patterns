# Concurrency Control for Transitions

> Why "read the status, decide, write the status" is a race condition, and what the cheapest correct replacement looks like.

**Depends on:** [Part II — Context](../../part-2-domain-model/02-context/README.md), [Part II — Transition](../../part-2-domain-model/04-transition/README.md), [Part II — Guard](../../part-2-domain-model/05-guard/README.md), [Layered Architecture for Stateful Systems](../01-layered-architecture-for-stateful-systems/README.md), [Event-Driven State Transitions](../04-event-driven-state-transitions/README.md), [API Design for Stateful Resources](../05-api-design-for-stateful-resources/README.md)
**Used by:** [Persistence Strategies](../07-persistence-strategies/README.md), [Caching State](../09-caching-state/README.md), [Scaling Stateful Services](../10-scaling-stateful-services/README.md), [Part IV — Race Conditions on Concurrent Transitions](../../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md), [Part IV — Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)

## Core Idea

Every Transition is a read-modify-write on one row: read the current State, evaluate the Guard against it, write the new State. Between the read and the write, another thread can complete the entire sequence — and both writers will have evaluated their Guards against a State that is no longer current when they commit. The result is not a lost field update; it is a Transition that the machine definition forbids, committed successfully, with a Transition Log that records an impossible move.

## Concept

### The lost-update problem, stated for state machines

Classical lost update loses a *value*: two writers increment a counter, one increment vanishes. The state-machine version is worse, because what is lost is a *decision*.

Two support agents cancel the same Trip while the driver simultaneously completes it:

```mermaid
sequenceDiagram
    participant A as Request A (cancel)
    participant DB as trips row
    participant B as Request B (complete)

    A->>DB: SELECT status -> IN_PROGRESS
    B->>DB: SELECT status -> IN_PROGRESS
    Note over A: Guard: cancel legal from IN_PROGRESS? yes
    Note over B: Guard: complete legal from IN_PROGRESS? yes
    A->>DB: UPDATE status = CANCELLED
    B->>DB: UPDATE status = COMPLETED
    Note over DB: final status COMPLETED
    Note over A,B: Both Actions fired: cancellation fee charged<br/>AND the full fare charged. Log shows two<br/>Transitions out of IN_PROGRESS.
```

Three separate damages compound here, and it is worth separating them because different mitigations address different ones.

The **final Status is arbitrary** — determined by commit order, not by business rules. A Trip is `COMPLETED` even though a cancellation was accepted.

The **Transition Log becomes non-sequential**: two rows both claim `from_status = IN_PROGRESS`. Replaying that log ([Persistence Strategies](../07-persistence-strategies/README.md)) yields a contradiction, so the history is no longer a valid trace of the machine.

The **Actions both fired**. This is the expensive one. Money left the building twice, an SMS told the rider two incompatible things, and no rollback exists because Actions run after commit ([Chapter 1](../01-layered-architecture-for-stateful-systems/README.md)). Correctness at the row level is what prevents this, because the outbox row is written inside the same transaction — if the Transition does not commit, its Actions never enqueue.

### Why the Guard is what makes this different from ordinary lost updates

A Guard is a predicate over the Context's State. Evaluating it is only meaningful if the State it read is still the State at write time. Formally, the Transition needs the read and the write to be **one atomic decision**, which means the read must be *validated* at write time — either by holding a lock across the interval, or by making the write conditional on nothing having changed.

This is why "just wrap it in a transaction" is not sufficient. Under PostgreSQL's default `READ COMMITTED` isolation, both transactions read `IN_PROGRESS`, both pass their Guards, and both `UPDATE` — the second simply waits for the first's row lock, then overwrites. No error, no conflict, no protection. **A transaction gives atomicity of the write; it does not give validity of the read.** Only a lock, a conditional predicate, or `SERIALIZABLE` does.

### Four correct mechanisms

```mermaid
flowchart TD
    Q1{"Is a single UPDATE statement<br/>enough to express the whole move?"}
    Q1 -->|yes| CAS["Conditional UPDATE (compare-and-set)<br/>WHERE id = ? AND status = ?"]
    Q1 -->|no, need Guard logic in app| Q2{"Contention on one Context<br/>high or low?"}
    Q2 -->|low - the normal case| OPT["Optimistic locking<br/>WHERE id = ? AND version = ?"]
    Q2 -->|high, or long external work| PES["Pessimistic lock<br/>SELECT ... FOR UPDATE"]
    Q1 -->|move spans several rows| SER["SERIALIZABLE isolation<br/>or a single-writer partition"]
```

**Conditional UPDATE (compare-and-set on `status`).** The cheapest correct primitive, and the one most often overlooked. One statement, no read phase, no version column:

```sql
UPDATE trips SET status = 'IN_PROGRESS', version = version + 1, status_changed_at = now()
 WHERE id = $1 AND status = 'DRIVER_ASSIGNED';
```

If `rowsAffected = 0`, either the Context does not exist or it was not in the expected origin State — indistinguishable without a second read, which is the mechanism's main limitation. Its other limitation is that the Guard must be expressible in SQL. For Guards that are pure functions of columns (`reassign_count < 3`, `balance >= price`) that is fine and even elegant. For Guards needing external facts, it is not.

**Optimistic locking on `version`.** Read the Context (including `version`), evaluate arbitrary Guards in application code, then write conditionally on the version being unchanged. Zero locks held during evaluation, and the failure mode is an explicit conflict the caller can retry. This is the correct default for a request-driven lifecycle, where two concurrent Transitions on the *same* Context are rare and the cost of an occasional retry is negligible. Its full mechanics — retry policy, interaction with JPA's `@Version`, ABA hazards, and the difference between a version conflict and a semantic conflict — are [Part IV, Chapter 2](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md).

**Pessimistic locking (`SELECT ... FOR UPDATE`).** Take the row lock before evaluating, so no one else can read-decide-write in the window. Correct and simple to reason about, and the right choice when contention on a single Context is genuinely high — a vending machine row being hit by a coin sensor and a button press, or a hot ATM cash inventory. The danger is the one flagged in [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md): if Guard fact-gathering does I/O *while holding the lock*, a 2-second remote call becomes a 2-second lock hold, and under load the connection pool exhausts and the whole service stalls. Gather facts before locking, always.

**Serializable isolation, or single-writer partitioning.** Needed when a Transition's correctness spans more than one row — the traffic-light case where "this light may go Green only if the opposing light is Red" reads a row it does not write. Row-level version checks cannot see that; `SERIALIZABLE` can (at the cost of retryable serialization failures), and routing all Transitions for one intersection to a single writer avoids the problem entirely. That second option is the sharding argument in [Scaling Stateful Services](../10-scaling-stateful-services/README.md).

### The window is longer than it looks

The read-decide-write window in a naive implementation is not microseconds. In a Spring service that loads an entity, calls two microservices for Guard facts, then saves, the window is the p99 of those calls — hundreds of milliseconds. At even modest per-Context request rates, collisions become routine rather than theoretical. Two structural moves shrink it: gather facts before opening the transaction (window becomes DB-only), and make the write conditional so a lost race is *detected* rather than silently accepted.

```mermaid
flowchart LR
    subgraph BAD["Naive: window = 400ms"]
        B1["load Trip"] --> B2["call driver service"] --> B3["call pricing service"] --> B4["save"]
    end
    subgraph GOOD["Correct: window = 3ms, and validated"]
        G1["call driver service"] --> G2["call pricing service"] --> G3["BEGIN; load Trip+version"] --> G4["evaluate Guard"] --> G5["UPDATE ... WHERE version = ?"] --> G6["COMMIT"]
    end
```

### Idempotency and concurrency are different problems

They are constantly conflated because both involve "the same Transition happening twice." The distinction:

- **Idempotency** protects against the *same* logical attempt arriving twice (a retry). Solved by `trigger_id` deduplication ([Chapter 4](../04-event-driven-state-transitions/README.md)).
- **Concurrency control** protects against *different* logical attempts overlapping in time. Solved by a version check or a lock.

Both are required, and neither substitutes for the other. Two distinct cancel requests with different idempotency keys arriving simultaneously are not duplicates — they are a race, and dedup will not stop them. Conversely, a version check will not stop a retried request that arrives after the first has committed, because by then there is no concurrency, just a duplicate.

### What the caller does with a conflict

A detected conflict is a `409` with `retryable: true` ([API Design for Stateful Resources](../05-api-design-for-stateful-resources/README.md)), but the *server* should usually retry first, because the client cannot resolve the conflict any better than the server can. The retry must re-read and **re-evaluate**, never blindly re-apply: after losing the race, the Context may be in a State from which the Transition is no longer legal, and the correct outcome is then an Invalid Transition rejection, not a successful retry.

```mermaid
flowchart TD
    A["Attempt Transition"] --> B{"rowsAffected = 1?"}
    B -->|yes| C["Committed"]
    B -->|no| D{"attempts < 3?"}
    D -->|no| E["409 retryable to caller"]
    D -->|yes| F["Re-read Context (fresh status + version)"]
    F --> G{"Trigger still legal<br/>from the new status?"}
    G -->|yes| A
    G -->|no, already applied by rival| H["Return current state: 200,<br/>the outcome the caller wanted"]
    G -->|no, now forbidden| I["409 InvalidTransition, not retryable"]
```

Branch H is important and frequently missed: if the rival transaction performed *the same* Transition, the caller's intent is already satisfied and returning success is correct. Branch I is the case where the rival did something else — a cancel beat a complete — and the honest answer is a rejection.

## Model / Design

Contention profiles differ enormously across the four seed domains, and the mechanism should follow the profile rather than a house style.

| Domain | Concurrent writers per Context | Guard needs external facts | Recommended mechanism |
|---|---|---|---|
| Vending Machine | 2 (coin sensor, keypad) on one device | no — all facts are local | Pessimistic `FOR UPDATE`, or in-process lock on the device actor |
| Traffic Light | 1 per light, but a coordinator reads siblings | no | Single-writer per intersection; `SERIALIZABLE` if multi-writer |
| ATM session | 1 (one physical user) — but the *account* has many | yes (host authorization) | Optimistic on the session Context; the account is a separate aggregate with its own control |
| Trip | 3+ (rider app, driver app, timer, support tool) | yes | Optimistic on `version` — the default |
| Order | many (payment webhook, warehouse, support, timer) | yes | Optimistic on `version`, plus conditional `status` predicate |

The ATM row shows the recurring insight: **contention is per aggregate, not per system.** The ATM session Context is essentially uncontended; the bank account it debits is highly contended and belongs to a different aggregate with its own concurrency strategy. Designing one mechanism for "the ATM system" is the error.

### The Trip machine with concurrency-relevant edges highlighted

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    Requested --> Cancelled : cancel [actor == rider]
    Requested --> Expired : noDriverTimeout [elapsed > 5min]
    DriverAssigned --> InProgress : startTrip [driverNearPickup]
    DriverAssigned --> Cancelled : cancel [feeAcknowledged]
    InProgress --> Completed : completeTrip [dropoffConfirmed]
    InProgress --> Cancelled : supportCancel [supervisorApproval]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Every State with two or more outgoing Transitions from *different* Trigger sources is a race site. Here that is all three non-Terminal States: `Requested` races rider-cancel against driver-assignment against the expiry timer; `DriverAssigned` races start against cancel; `InProgress` races complete against support-cancel. A useful design review habit is to read the diagram and mark every such node, because that set *is* the concurrency test plan.

## Code

The conditional update, exposed as a repository method. This is the primitive; everything else composes it.

```java
public interface TripRepository extends Repository<Trip, UUID> {

    /** Compare-and-set on both status and version. Returns 1 on success, 0 on conflict. */
    @Modifying
    @Query("""
        UPDATE Trip t
           SET t.status = :to, t.version = t.version + 1, t.statusChangedAt = :now
         WHERE t.id = :id AND t.status = :expectedFrom AND t.version = :expectedVersion
        """)
    int compareAndSetStatus(UUID id, TripStatus expectedFrom, long expectedVersion,
                            TripStatus to, Instant now);
}
```

Checking both `status` and `version` is deliberate belt-and-braces. `version` alone is sufficient to detect *any* concurrent modification; adding `status` makes the intent self-documenting and protects against a version-bumping write that did not change the Status (an attribute `PATCH`) needlessly failing a Transition — in that case the version check would reject a Transition that is still perfectly legal. Which of the two predicates should win is a real design choice: version-only is stricter and simpler; status-only permits harmless concurrent attribute edits. Include both when attribute edits are rare, and drop the version predicate when they are frequent.

The applier with bounded retry and re-evaluation:

```java
@Service
class ConcurrencySafeApplier {

    private static final int MAX_ATTEMPTS = 3;

    /** Facts are gathered by the caller BEFORE this method — no I/O inside the retry loop. */
    TransitionOutcome apply(UUID tripId, Trigger trigger, GuardFacts facts) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return attemptOnce(tripId, trigger, facts);
            } catch (ConcurrentTransitionException e) {
                if (attempt == MAX_ATTEMPTS) throw e;
                // loop: re-read and re-evaluate, never blind re-apply
            }
        }
        throw new IllegalStateException("unreachable");
    }

    @Transactional
    protected TransitionOutcome attemptOnce(UUID tripId, Trigger trigger, GuardFacts facts) {
        Trip trip = trips.findById(tripId).orElseThrow(() -> new ContextNotFoundException(tripId));

        var result = engine.evaluate(trip.snapshot(), trigger, facts);
        if (!(result instanceof TransitionResult.Permitted<TripStatus> p)) {
            return TransitionOutcome.rejected(trip, result);   // includes the "rival did it" case
        }

        int rows = trips.compareAndSetStatus(
                tripId, p.from(), trip.version(), p.to(), Instant.now());
        if (rows == 0) throw new ConcurrentTransitionException(tripId, trip.version());

        log.append(TransitionLogEntry.of(tripId, trip.version() + 1, p.from(), p.to(), trigger));
        outbox.enqueue(tripId, p.actions(), trigger);          // same transaction
        return TransitionOutcome.applied(trip, p);
    }
}
```

Two details carry the correctness. The `rows == 0` check throws *before* the log and outbox writes, so a lost race enqueues no Actions — which is what prevents the double charge. And the retry loop wraps the whole transaction including re-evaluation, so a rival's Transition is seen on the next pass and may legitimately turn a retry into a rejection.

Pessimistic variant, for the high-contention device case:

```java
public interface VendingMachineRepository extends Repository<VendingMachine, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM VendingMachine m WHERE m.id = :id")
    Optional<VendingMachine> findByIdForUpdate(UUID id);
}

@Transactional(timeout = 3)      // never hold a device row lock indefinitely
public void insertMoney(UUID machineId, Money amount) {
    var machine = machines.findByIdForUpdate(machineId).orElseThrow();
    // All Guard facts here are local to the machine row — no network call inside the lock.
    var result = engine.evaluate(machine.snapshot(), Trigger.of(INSERT_MONEY, amount), GuardFacts.none());
    // ...
}
```

The explicit transaction timeout is not optional decoration. A pessimistic lock without a timeout turns any slow path into an outage; with one, it turns into a bounded error rate.

## Database

The columns concurrency control needs, and the constraint that makes a corrupted log detectable.

```sql
ALTER TABLE trips ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

-- The Transition Log's sequence is the ordering witness. A UNIQUE constraint here means
-- two concurrent Transitions cannot both append at the same position — one fails loudly.
ALTER TABLE transition_log
    ADD CONSTRAINT transition_log_seq_unique UNIQUE (context_id, sequence_no);
```

That unique constraint is a second, independent line of defense: even if a bug bypasses the version check, two concurrent Transitions cannot both write `sequence_no = 5`, so one transaction aborts. Defense in depth matters here because the failure being prevented is a double charge.

```sql
-- Conditional UPDATE as the whole Transition, when the Guard is expressible in SQL.
-- The vending machine's dispense Guard: in stock AND sufficient balance.
UPDATE vending_machines m
   SET status = 'DISPENSING',
       selected_product_id = $2,
       version = version + 1,
       status_changed_at = now()
 WHERE m.id = $1
   AND m.status = 'HAS_MONEY'
   AND m.balance_cents >= (SELECT price_cents FROM products WHERE id = $2)
   AND (SELECT quantity FROM inventory WHERE machine_id = $1 AND product_id = $2) > 0
RETURNING version;
```

An empty result means one of three things — wrong State, insufficient balance, out of stock — and the caller must re-read to produce a useful error message. That ambiguity is the tax for collapsing evaluation into one statement, and it is why this form suits hardware controllers (where a generic "unable to dispense" is acceptable) more than customer-facing APIs (where the `422` body must name the Guard).

A diagnostic query worth having permanently, because it detects the damage this chapter prevents:

```sql
-- Any Context whose newest log row disagrees with its current status is corrupted.
SELECT t.id, t.status AS current_status, l.to_status AS last_logged, l.sequence_no
  FROM trips t
  JOIN LATERAL (
      SELECT to_status, sequence_no FROM transition_log
       WHERE context_id = t.id ORDER BY sequence_no DESC LIMIT 1
  ) l ON true
 WHERE t.status <> l.to_status;

-- Two Transitions claiming the same origin State — the signature of a lost update.
SELECT context_id, from_status, count(*)
  FROM transition_log
 GROUP BY context_id, from_status
HAVING count(*) > 1 AND from_status IS NOT NULL;
```

The second query has a legitimate-hit caveat: cyclic machines revisit States, so a vending machine will show many rows with `from_status = 'IDLE'`. For acyclic lifecycles (Trip, Order) any hit is a genuine defect, which is another reason acyclic machines are easier to operate.

## Tradeoffs

| Mechanism | Correct under concurrency | Guard expressiveness | Cost | When to choose |
|---|---|---|---|---|
| Read-decide-write, no protection | **No** | any | none | Never — this is the bug |
| Transaction at `READ COMMITTED` only | **No** | any | none | Never sufficient by itself |
| Conditional `UPDATE` on `status` | Yes | SQL-expressible only | cheapest — one round trip | Device controllers, simple Guards, hot rows |
| Optimistic locking on `version` | Yes | any | one retry on conflict | **Default** for request-driven lifecycles |
| Pessimistic `SELECT ... FOR UPDATE` | Yes | any | lock held for evaluation | High per-Context contention, short local evaluation |
| `SERIALIZABLE` isolation | Yes, including multi-row | any | retries, throughput cost | Guards that read rows they do not write |
| Single-writer partition per Context | Yes, by construction | any | throughput ceiling per Context | Coordinated groups (intersections, elevator banks) |

Additional positions worth stating without hedging. Retry limits belong in the application, not the client: three attempts, then a `409`. Pessimistic locks always carry an explicit transaction timeout. And no Guard fact gathering ever happens inside a lock or a retry loop — it happens once, before, and the same facts are reused across retries so that the retry is a concurrency retry rather than a semantically different attempt.

## Interview Angle

- The setup to listen for is a candidate writing `if (trip.getStatus() == IN_PROGRESS) { trip.setStatus(COMPLETED); save(trip); }`. Ask "two requests hit this at the same instant" and see whether they identify that *both Guards pass* — the insight is not "a write is lost" but "a forbidden Transition commits."
- Ask what the transaction alone protects. Believing `@Transactional` prevents this is the single most common misconception; the correct answer is that the default isolation level allows both reads to see the stale State.
- Ask how idempotency and optimistic locking differ. Candidates who treat them as the same mechanism will build a system that is safe against retries and unsafe against genuine races.
- Ask what happens on retry after a conflict. "Retry the update" is incomplete; the strong answer re-reads and re-evaluates, and recognizes the case where the rival already performed the same Transition and success should be returned.
- Probe the lock-plus-network-call anti-pattern: "the Guard needs the driver's location, and you hold `FOR UPDATE` — what happens under load?" Connection-pool exhaustion is the answer.
- The multi-row case (traffic light reading its sibling's State) is a good senior-level escalation, because it is the one case row-level versioning cannot cover.

## Key Takeaways

- A Transition is a read-modify-write, and an unvalidated read makes the Guard meaningless: two concurrent writers can both pass their Guards and both commit, producing a Transition the machine forbids.
- The damage is threefold — an arbitrary final Status, a non-sequential Transition Log, and both Actions firing. The last is why row-level correctness must gate the outbox write.
- A transaction gives atomicity of the write, not validity of the read. `READ COMMITTED` provides no protection here.
- Optimistic locking on `version` is the default for request-driven lifecycles; a conditional `UPDATE ... WHERE status = ?` is the cheapest correct primitive when the Guard is SQL-expressible; pessimistic locking suits high-contention device Contexts with local Guards.
- Gather Guard facts before opening the transaction. A remote call inside a lock converts latency into a lock convoy and then into connection-pool exhaustion.
- Retry means re-read and re-evaluate. After losing a race the Transition may be satisfied already (return success) or newly forbidden (return `409`).
- Contention is per aggregate, not per system: the ATM session is uncontended while the account it debits is not.
- Every State with outgoing Transitions from two different Trigger sources is a race site, and that set is the concurrency test plan.
