# Race Conditions on Concurrent Transitions

> Why a Guard that was true when it was evaluated can be false by the time its Action runs — and how that single gap produces every double-dispense, double-withdraw, and lost-update bug in lifecycle systems.

**Depends on:** [Part I — Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md), [Part II — Transition](../../part-2-domain-model/04-transition/README.md), [Part II — Guard](../../part-2-domain-model/05-guard/README.md), [Part II — Action](../../part-2-domain-model/07-action/README.md), [Part III — Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md)
**Used by:** [Optimistic Locking with Version Columns](../02-optimistic-locking-with-version-columns/README.md), [Distributed State Ownership](../03-distributed-state-ownership/README.md), [Idempotent Transition Handling](../04-idempotent-transition-handling/README.md), [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md)

## Core Idea

A Transition is not one operation. It is a read of the Context, an evaluation of a Guard against what was read, a write of the new Status, and the firing of an Action. Between the read and the write, another request can complete the entire sequence. Both requests then observe the same Guard as satisfied, both write, and the Context ends up having taken a Transition twice — or having taken two mutually exclusive Transitions — while the Transition Log shows only one. Every concurrency bug in a state-machine system is a specific instance of this one shape.

## Concept

### The Transition is a read-modify-write, and nothing in the language says so

Part II presented the Transition as an atomic-looking method call: `trip.start()`, `machine.selectProduct(id)`, `atm.withdraw(amount)`. That framing was deliberate and, for single-threaded reasoning, correct. It is also the reason the bug is so common: the code *looks* atomic, because the read, the Guard evaluation, and the write are three adjacent lines with no visible seam.

```java
// Looks atomic. Is not.
var trip = repository.findById(tripId).orElseThrow();   // READ   — t0
if (trip.status() != IN_PROGRESS) {                     // GUARD  — t1
    throw new InvalidTransitionException(...);
}
trip.setStatus(COMPLETED);                              // MODIFY — t2
repository.save(trip);                                  // WRITE  — t3
paymentClient.charge(trip.fare());                      // ACTION — t4
```

Five distinct moments. Any other thread, any other pod, any other retry of the same client request can interleave at every one of them. The Guard at `t1` is a statement about the past by the time `t3` executes.

The formal name is a **lost update**: two transactions read the same value, both compute a new value from it, and the second write overwrites the first without ever having seen it. What makes it especially damaging in a state machine — as opposed to, say, a counter — is that the overwritten value is not a number but a *position in a lifecycle*. Losing an increment costs one unit. Losing a Transition costs the invariant that a Context occupies exactly one State and reaches each State at most once.

### The canonical interleaving

Two `complete` Triggers for one Trip, arriving 8 ms apart because the driver's app retried on a slow network.

```mermaid
sequenceDiagram
    autonumber
    participant R1 as Request A (pod-1)
    participant R2 as Request B (pod-2)
    participant DB as Postgres (trips)
    participant PAY as Payment service

    R1->>DB: SELECT * FROM trips WHERE id=42
    DB-->>R1: status=IN_PROGRESS
    R2->>DB: SELECT * FROM trips WHERE id=42
    DB-->>R2: status=IN_PROGRESS
    Note over R1,R2: Both Guards evaluate<br/>[status == IN_PROGRESS] → true
    R1->>DB: UPDATE trips SET status='COMPLETED' WHERE id=42
    R2->>DB: UPDATE trips SET status='COMPLETED' WHERE id=42
    Note over DB: Second UPDATE succeeds silently.<br/>No error. No conflict signal.
    R1->>PAY: charge(rider, 1840)
    R2->>PAY: charge(rider, 1840)
    Note over PAY: Rider charged twice.<br/>Transition Log may show<br/>one row or two.
```

The database reports success to both callers. There is no exception, no log line, no metric that fires. The only evidence is the duplicate charge, discovered days later by a customer.

### Why the Status column being "already correct" does not save you

A frequent first reaction is that the second `UPDATE` is harmless because it writes the same value: the Status was going to be `COMPLETED` either way, so the row is fine. The row *is* fine. The **Action** is not. The damage in this bug family is never in the `status` column — it is in the side effect that the Transition authorized:

| Domain | Duplicated Action | Business consequence |
|---|---|---|
| ATM | `dispense(denominationPlan)` and `account.debit(amount)` | Cash handed out twice, or debited twice for one dispense |
| Vending Machine | `inventory.decrement()` + motor pulse | Two cans for one payment, or inventory drift |
| Trip | `pricing.charge(fare)` | Rider charged twice for one ride |
| Order | `warehouse.ship(order)` | Two shipments, one payment |
| Subscription | `invoice.generate()` | Duplicate invoice, duplicate dunning email |

This is exactly the boundary Part II drew: the Context row and its Transition Log entry are inside one transaction; the Action is outside it. Concurrency control protects the inside. It only protects the outside *transitively* — by ensuring that exactly one of the competing requests is ever told "your Transition was accepted, go ahead and fire the Action."

That is the whole discipline in one sentence: **an Action may only fire on behalf of a request that won an exclusive claim on the Transition.** Everything in the next two chapters is machinery for issuing that claim.

### The three distinct race shapes

Not all concurrency bugs in lifecycle systems are the same bug. Distinguishing them matters because they have different fixes.

**1. Duplicate Transition — same Trigger, twice.**
Two `complete` requests, as above. Both are valid in isolation; only one should take effect. Fixed by making the write conditional on the origin Status (this chapter), and by making the Trigger [Idempotent](../04-idempotent-transition-handling/README.md) so the loser can return the winner's result rather than an error.

**2. Divergent Transition — different Triggers, mutually exclusive.**
A `cancel` and a `complete` arrive simultaneously for a Trip in `IN_PROGRESS`. Both Guards pass. Whichever `UPDATE` lands second wins the `status` column, but *both* Actions fire: the rider is refunded and charged. There is no "correct" ordering to recover here — the fix is that only one Transition may be admitted, and the loser must receive a typed `InvalidTransitionException`, not a silent overwrite.

```mermaid
stateDiagram-v2
    [*] --> InProgress : startTrip [driver at pickup]
    InProgress --> Completed : complete [driver at dropoff]
    InProgress --> Cancelled : cancel [not yet completed]
    Completed --> [*]
    Cancelled --> [*]
    note right of InProgress
        Both outgoing Transitions have
        Guards that read only the current
        Status. Concurrently, both are
        satisfied — the Guards cannot
        see each other.
    end note
```

**3. Contended shared resource — Guard reads data outside the Context.**
A vending machine Guard reads `inventory.quantity >= 1`; an ATM Guard reads `cashInventory.canMake(amount)` and `account.balance >= amount`. Two Contexts (or two sessions on one Context) can both pass a Guard over the *same external* quantity. Locking the Context row does not help, because the contention is not on that row. This shape needs the *resource* to be the concurrency-control target — a conditional decrement (`UPDATE inventory SET quantity = quantity - 1 WHERE product_id = ? AND quantity >= 1`) whose zero-row result is itself the Guard failure.

The third shape is worth dwelling on because it is where most designs go wrong even after they have adopted optimistic locking. Locking `vending_machines` row 7 does nothing about two different machines drawing from a shared warehouse count, and locking the machine does nothing about the physical motor jamming. A Guard whose predicate spans two aggregates cannot be made safe by protecting one of them.

### Why "just use a transaction" is not the answer

Wrapping the five lines in `@Transactional` does not fix shape 1 or 2 under PostgreSQL's default `READ COMMITTED` isolation. Two concurrent transactions can both read `IN_PROGRESS`, both `UPDATE`, and both commit; the second `UPDATE` blocks only until the first commits, then proceeds against the new row and succeeds, because `status='COMPLETED'` is a valid write regardless of the current value. Transactions provide atomicity and durability. They do not, at this isolation level, provide the *mutual exclusion on a decision* that a Guard needs.

Raising isolation to `SERIALIZABLE` does fix it — PostgreSQL's SSI will abort one transaction with a serialization failure. That is a legitimate design (discussed in [the next chapter's tradeoffs](../02-optimistic-locking-with-version-columns/README.md)), but it converts a correctness problem into a retry problem across the entire application rather than at the one place that needs it, and it makes every read participate in conflict tracking.

The targeted answer is to make the *write itself* express the Guard. Instead of "check, then write," write "write only if the check still holds":

```sql
UPDATE trips
   SET status = 'COMPLETED', version = version + 1, status_changed_at = now()
 WHERE id = :id AND status = 'IN_PROGRESS' AND version = :expectedVersion;
```

If this affects zero rows, this request lost. Zero rows is the signal that was missing from the original code — the conflict becomes observable, and the losing request can be rejected before its Action fires.

### The Action gap remains

Even with a perfect conditional write, one gap survives:

```mermaid
sequenceDiagram
    autonumber
    participant S as TripService
    participant DB as Postgres
    participant PAY as Payment service
    S->>DB: UPDATE ... WHERE status='IN_PROGRESS' (1 row)
    DB-->>S: committed — this request won
    S--xS: process crashes
    Note over S,PAY: Status is COMPLETED.<br/>charge() never ran.<br/>No retry knows it is owed.
```

The Context is in a State whose Action never executed. No amount of locking prevents this, because the crash is between two systems. This is the subject of [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md), and the reason the Transition Log must record *intent* and not only *outcome*.

## Model / Design

### Anatomy of a safe Transition

The safe shape has four properties, and every mechanism in Part IV is an implementation of one of them.

```mermaid
flowchart TD
    A["1. Claim<br/>conditional write on (id, status, version)"] --> B{"rows affected = 1?"}
    B -->|no| C["Lost the race →<br/>InvalidTransitionException or<br/>ConcurrentTransitionException"]
    B -->|yes| D["2. Record<br/>append Transition Log entry<br/>in the same transaction"]
    D --> E["3. Commit"]
    E --> F["4. Act<br/>fire Actions, at-least-once,<br/>each independently idempotent"]
    C --> G["Caller decides:<br/>retry, or return winner's result"]
```

1. **Claim** — acquire exclusive right to this Transition with a single conditional statement. The condition encodes the origin State and, where present, the [Version](../02-optimistic-locking-with-version-columns/README.md).
2. **Record** — append the Transition Log entry in the same transaction as the claim, so the history cannot diverge from the Status.
3. **Commit** — the point at which the Transition is a fact.
4. **Act** — fire Actions after commit, accepting at-least-once semantics and requiring each Action to be independently safe to repeat.

Steps 1–3 are one atomic unit; step 4 is not, and pretending otherwise is the second-most-common mistake after ignoring the race entirely.

### Which Guards are safe inside the claim

A Guard whose predicate is a function only of the Context row can be folded into the `WHERE` clause and becomes race-free for free. A Guard that reads anything else cannot.

| Guard predicate | Example | Foldable into the claim? |
|---|---|---|
| Current Status only | `status == IN_PROGRESS` | Yes — `AND status = 'IN_PROGRESS'` |
| Context column | `balance >= price` | Yes — `AND balance >= :price` |
| Context + immutable input | `amount <= dailyLimit` where limit is on the row | Yes |
| Another aggregate's mutable data | `inventory.quantity >= 1` | No — needs a conditional write on *that* row too |
| External service reply | `fraudService.approve(txn)` | No — must be resolved *before* the claim, and re-validated after |
| Wall-clock deadline | `now() < expiresAt` | Yes, but see [Clock-Driven Transitions and Drift](../10-clock-driven-transitions-and-drift/README.md) |

The design rule that follows: **push every Guard you can into the claim's `WHERE` clause, and for the ones you cannot, make the external check advisory and the authoritative check a conditional write on the contended row.** An external fraud check performed at `t0` is advice; the `UPDATE ... WHERE status = 'PENDING_REVIEW'` at `t3` is the decision.

### The ATM double-withdraw, worked

The seed problem's `AuthenticatedState.selectTransaction` reads the account balance, computes a denomination plan from the cash inventory, dispenses, then debits. Three separate contended quantities: the ATM's session State, the account balance, and the machine's cash inventory. A single retry from a flaky card reader touches all three.

```mermaid
sequenceDiagram
    autonumber
    participant A1 as ATM session (retry 1)
    participant A2 as ATM session (retry 2)
    participant CORE as Core banking (accounts)
    participant CASH as ATM cash inventory

    A1->>CORE: read balance → 5000
    A2->>CORE: read balance → 5000
    Note over A1,A2: Guard [balance >= 4000] true for both
    A1->>CASH: computeBreakdown(4000) → plan
    A2->>CASH: computeBreakdown(4000) → plan
    A1->>CASH: deduct(plan) — succeeds
    A2->>CASH: deduct(plan) — succeeds (inventory now wrong)
    A1->>CORE: debit(4000) → 1000
    A2->>CORE: debit(4000) → -3000
    Note over CORE: Account overdrawn.<br/>Two dispenses, one intended withdrawal.
```

The correct decomposition introduces a second Context — a `Withdrawal` with its own lifecycle — precisely so that there is a row to claim:

```mermaid
stateDiagram-v2
    [*] --> Requested : requestWithdrawal [session authenticated]
    Requested --> Authorized : authorize [balance >= amount AND cash plan exists]
    Authorized --> Dispensing : beginDispense [claim won]
    Dispensing --> Completed : dispenseConfirmed [motor reported success]
    Dispensing --> Reversing : dispenseFailed [motor error or timeout]
    Reversing --> Reversed : creditConfirmed
    Authorized --> Declined : authorizationExpired [now > expiresAt]
    Completed --> [*]
    Reversed --> [*]
    Declined --> [*]
```

Each Transition here is claimable with one conditional `UPDATE` on `withdrawals`, and the debit is authorized exactly once because `Requested → Authorized` can only be won once. The physical dispense is still at-least-once against the hardware, which is why `Dispensing → Reversing` exists — the machine reconciles rather than assuming.

## Code

The unsafe version, annotated, followed by the claim-based version. Both use the exception hierarchy from the style guide.

```java
package com.handbook.statemachine.trip;

// ANTI-PATTERN — read-modify-write with a Guard evaluated on stale data.
@Service
@RequiredArgsConstructor
public class UnsafeTripService {

    private final TripRepository repository;
    private final PaymentClient payments;

    @Transactional
    public void complete(UUID tripId) {
        Trip trip = repository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));

        if (trip.getStatus() != TripStatus.IN_PROGRESS) {      // Guard on stale read
            throw new InvalidTransitionException(trip.getStatus(), Trigger.COMPLETE);
        }

        trip.setStatus(TripStatus.COMPLETED);                  // unconditional write
        repository.save(trip);
        payments.charge(trip.getRiderId(), trip.getFare());    // may fire twice
    }
}
```

The claim-based version. The Guard lives in the `WHERE` clause; a zero-row result is the conflict signal.

```java
package com.handbook.statemachine.trip;

public interface TripTransitionRepository extends Repository<Trip, UUID> {

    /**
     * Atomic claim: succeeds for exactly one concurrent caller.
     * Returns the number of rows affected — 1 means this caller owns the Transition.
     */
    @Modifying
    @Query("""
           UPDATE Trip t
              SET t.status = :to,
                  t.version = t.version + 1,
                  t.statusChangedAt = :now
            WHERE t.id = :id
              AND t.status = :expectedFrom
           """)
    int claimTransition(@Param("id") UUID id,
                        @Param("expectedFrom") TripStatus expectedFrom,
                        @Param("to") TripStatus to,
                        @Param("now") Instant now);
}
```

```java
@Service
@RequiredArgsConstructor
public class TripService {

    private final TripTransitionRepository transitions;
    private final TransitionLogRepository log;
    private final ApplicationEventPublisher publisher;
    private final Clock clock;

    /** Steps 1-3 of the safe shape: claim, record, commit. */
    @Transactional
    public TransitionResult complete(UUID tripId) {
        Instant now = clock.instant();

        int claimed = transitions.claimTransition(
                tripId, TripStatus.IN_PROGRESS, TripStatus.COMPLETED, now);

        if (claimed == 0) {
            // Either the Trip was never IN_PROGRESS, or a concurrent request won.
            // Distinguishing the two requires re-reading; the reason matters to the caller.
            throw ConcurrentTransitionException.orInvalid(tripId, Trigger.COMPLETE);
        }

        log.append(TransitionLogEntry.of(
                tripId, TripStatus.IN_PROGRESS, TripStatus.COMPLETED, Trigger.COMPLETE, now));

        // Step 4 is deferred until after commit — never inside the transaction.
        publisher.publishEvent(new TripCompleted(tripId, now));
        return TransitionResult.accepted(TripStatus.COMPLETED);
    }
}
```

The Action listener runs after commit, which is what makes the "claim then act" ordering real rather than aspirational:

```java
@Component
@RequiredArgsConstructor
class TripCompletedActions {

    private final PaymentClient payments;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void charge(TripCompleted event) {
        // At-least-once. The payment client must be idempotent on (tripId, "TRIP_FARE").
        payments.charge(event.tripId(), IdempotencyKey.of(event.tripId(), "TRIP_FARE"));
    }
}
```

Distinguishing "lost the race" from "was never in the right State" matters to the API contract. A lost race should usually surface as `409 Conflict` and be retried by the client; a genuinely Invalid Transition should surface as `422` and never be retried. The cheap way to tell them apart is to re-read the row once after a zero-row claim:

```java
private RuntimeException classifyFailedClaim(UUID id, Trigger trigger, TripStatus expectedFrom) {
    TripStatus actual = transitions.findStatusById(id)
            .orElseThrow(() -> new TripNotFoundException(id));
    return switch (actual) {
        case COMPLETED -> new ConcurrentTransitionException(id, trigger, actual);  // someone won
        case CANCELLED -> new InvalidTransitionException(actual, trigger);          // diverged
        default        -> new InvalidTransitionException(actual, trigger);
    };
}
```

The `switch` is exhaustive over the Status enum, so adding a State forces this classification to be revisited — a deliberate use of Java 21 exhaustiveness as a design pressure rather than a formality.

## Database

The contended-resource shape (race type 3) is solved by making the decrement itself the Guard. This is the vending machine's inventory, and it needs no lock at all:

```sql
-- The Guard [quantity >= 1] and the Action "decrement" are one statement.
-- Zero rows affected == Guard failed. Never two cans for one payment.
UPDATE vending_inventory
   SET quantity = quantity - 1,
       updated_at = now()
 WHERE machine_id = :machineId
   AND product_id = :productId
   AND quantity  >= 1;
```

The same idea as a `CHECK` constraint, so the invariant survives a buggy query written by someone who has not read this chapter:

```sql
ALTER TABLE vending_inventory
    ADD CONSTRAINT vending_inventory_non_negative CHECK (quantity >= 0);
```

Detecting races that already happened is an operational necessity, because a system that has been running the unsafe pattern has damage in it. Two queries find it. Duplicate Transitions into the same Status for one Context:

```sql
SELECT context_id, to_status, count(*) AS entries
  FROM transition_log
 WHERE to_status = 'COMPLETED'
 GROUP BY context_id, to_status
HAVING count(*) > 1;
```

And Contexts whose Status contradicts their own history — the signature of a lost update where the log row was written but the conditional write was not used:

```sql
SELECT t.id, t.status AS current_status, l.to_status AS last_logged
  FROM trips t
  JOIN LATERAL (
        SELECT to_status
          FROM transition_log
         WHERE context_id = t.id
         ORDER BY sequence_no DESC
         LIMIT 1
       ) l ON true
 WHERE t.status <> l.to_status;
```

Both should return zero rows on a correct system, and both belong in a nightly consistency check rather than in a dashboard nobody reads.

## Tradeoffs

| Mechanism | Detects duplicate Transition | Detects divergent Transition | Protects external Guards | Cost |
|---|---|---|---|---|
| `@Transactional` alone (READ COMMITTED) | No | No | No | Zero — and zero benefit for this problem |
| Conditional `UPDATE ... WHERE status = ?` | Yes | Yes | No | One statement; no extra column |
| Conditional `UPDATE` + `version` check | Yes | Yes, plus concurrent field edits | No | One column, retry loop |
| `SELECT ... FOR UPDATE` | Yes | Yes | Only if the other row is locked too | Serialized writers, lock-wait latency |
| `SERIALIZABLE` isolation | Yes | Yes | Yes, if all reads are in the transaction | Global retry burden, throughput loss |
| Conditional decrement on the contended row | N/A | N/A | Yes, for that row | One statement per resource |
| Single-writer ownership per Context | Yes | Yes | Yes, within the owner | Routing, [ownership machinery](../03-distributed-state-ownership/README.md) |

Position: the default for a database-backed lifecycle system is a conditional `UPDATE` including both `status` and `version`, with Actions fired after commit and made idempotent. Reach for `SELECT ... FOR UPDATE` only when the Transition must read several rows and decide across them; reach for single-writer ownership only when the Context's State is not in a database at all (an in-memory traffic-intersection coordinator, a game session).

Two positions worth stating plainly. First, **retry-on-conflict is not a workaround, it is the design** — conflicts are expected under concurrency and the correct response is a bounded retry, not an alert. Second, **a Guard that reads a second aggregate is a design smell before it is a concurrency bug**; if `complete` needs to check driver availability, the check belongs in the driver aggregate's own claimable Transition, invoked as an Action.

## Interview Angle

- The question "what happens if two `complete` requests arrive at the same time?" is the single highest-signal follow-up in a lifecycle design interview. Candidates who answer "the second one fails the Guard" have not seen production; the second one *passes* the Guard, because it read the same row.
- Watch for the reflex of adding `@Transactional` and declaring the problem solved. Ask which isolation level, and what specifically the second `UPDATE` does. `READ COMMITTED` — the default nearly everywhere — permits the lost update outright.
- The strongest answers separate the `status` column damage (none — it was going to be `COMPLETED` anyway) from the Action damage (a duplicate charge). That separation shows the candidate understands why the transaction boundary sits where it does.
- A candidate who reaches immediately for a distributed lock in Redis is over-engineering and simultaneously under-solving: the database row already provides a perfectly good mutual-exclusion primitive, and a Redis lock without fencing tokens has its own [split-brain problem](../03-distributed-state-ownership/README.md).
- Good probe for depth: "your `UPDATE` succeeded and then the pod died before charging. Now what?" The answer must involve the Transition Log recording intent, not just outcome — which is [Chapter 8](../08-recovery-after-crash-mid-transition/README.md).

## Key Takeaways

- A Transition is a read-modify-write plus an external Action. The Guard is evaluated at read time and can be stale by write time; that gap is the entire bug family.
- The damage is in the Action, not the `status` column. Concurrency control's job is to ensure exactly one request is ever authorized to fire the Action.
- Three distinct races: duplicate Transition (same Trigger twice), divergent Transition (mutually exclusive Triggers), and contended external resource (Guard reads another aggregate). They need different fixes.
- `@Transactional` at `READ COMMITTED` does not prevent any of them. The fix is to move the Guard into the write: `UPDATE ... WHERE status = :expectedFrom`, treating zero rows affected as the conflict signal.
- Guards over the Context row fold into the claim for free. Guards over other aggregates must be enforced by a conditional write on *those* rows — a conditional decrement is both Guard and Action in one statement.
- Next: [Optimistic Locking with Version Columns](../02-optimistic-locking-with-version-columns/README.md) turns the conditional write into a general mechanism with a retry loop, and contrasts it with pessimistic row locking.

## Further Reading

- Jim Gray and Andreas Reuter, *Transaction Processing: Concepts and Techniques* — Chapter 7 on isolation anomalies; the lost update is anomaly A1.
- Martin Kleppmann, *Designing Data-Intensive Applications*, Chapter 7 — "Preventing Lost Updates" and the distinction between write skew and lost update, which maps exactly onto the divergent-Transition shape here.
- PostgreSQL documentation, "Transaction Isolation" — the precise behaviour of `UPDATE` under `READ COMMITTED` when a concurrent transaction has modified the target row.
