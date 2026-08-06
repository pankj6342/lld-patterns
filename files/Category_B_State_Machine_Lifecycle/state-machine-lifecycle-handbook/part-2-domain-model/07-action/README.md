# Action

> The side effects a Transition causes — entry, exit, and transition Actions, the order they run in, and why the ordering rule is a correctness requirement rather than a style preference.

**Depends on:** [Transition](../04-transition/README.md), [Guard](../05-guard/README.md), [Trigger and Event](../06-trigger-and-event/README.md), [Part I — Triggers vs Actions vs Side Effects](../../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md)
**Used by:** [Terminal State](../08-terminal-state/README.md), [Timeout and Timer-Driven Transitions](../10-timeout-and-timer-driven-transitions/README.md), [Composite and Hierarchical State](../11-composite-and-hierarchical-state/README.md), [Part IV — Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md)

## Core Idea

An Action is the effect a successful Transition causes: dispensing a can, charging a card, sending a notification, releasing a driver, cancelling a timer. Actions are where a state machine touches the world, which makes them the only part that cannot be undone by rolling back a transaction. Three rules follow: Actions run only after the Transition is committed, they run in a defined order, and every Action must be safe to run again — because the process will crash between two of them eventually.

## Concept

### Three kinds, distinguished by what they belong to

**Exit Action** belongs to the State being left, and runs on every departure from it regardless of destination. Its job is almost always cleanup: clear State-scoped data, cancel the timer this State scheduled, stop a meter. Declaring it once on the State rather than on each outgoing Transition is what prevents the classic leak where a new Transition is added and forgets to cancel a timer.

**Transition Action** belongs to a specific Transition and runs only for that `(from, trigger, to)` combination. `chargeCancellationFee` runs when a Trip goes `DRIVER_ASSIGNED → CANCELLED` but not on `REQUESTED → CANCELLED`, because the difference between the two paths *is* the fee.

**Entry Action** belongs to the State being entered, and runs on every arrival regardless of origin. `notifyRiderTripEnded` on `COMPLETED` runs however completion was reached. Entry Actions are the right home for anything that establishes the new State's preconditions — starting a timeout, initialising a counter, opening a session.

The choice between "on the Transition" and "on the State" is answered by one question: *would this still be correct if a new Transition into (or out of) this State were added tomorrow?* If yes, it belongs on the State. If it depends on where the Context came from, it belongs on the Transition.

```mermaid
stateDiagram-v2
    [*] --> DriverAssigned : assignDriver [driverAvailable]
    DriverAssigned --> InProgress : startTrip [driverAtPickup]
    DriverAssigned --> Cancelled : cancel
    DriverAssigned --> Requested : driverCancels [reassignmentAllowed]

    note right of DriverAssigned
      entry: startArrivalTimer, notifyRider
      exit: cancelArrivalTimer
    end note
    note right of Cancelled
      entry: releaseDriver, notifyBothParties
    end note
```

`cancelArrivalTimer` as an exit Action of `DriverAssigned` is correct for all three departures. If it were a Transition Action, it would have to be repeated three times, and the fourth Transition someone adds next quarter would leak a timer.

### Ordering is fixed, and the order matters

```mermaid
flowchart TD
    A["Trigger arrives"] --> B["Look up Transition for (status, trigger)"]
    B --> C["Evaluate Guard"]
    C --> D["Exit Actions of the source State"]
    D --> E["Transition Actions"]
    E --> F["Update status, version, statusChangedAt<br/>+ append Transition Log row"]
    F --> G["COMMIT"]
    G --> H["Entry Actions of the target State"]
    H --> I["External effects: notify, charge, dispense, publish"]
```

Exit before transition before entry is UML's order, and it is not arbitrary. Exit Actions clean up data the source State owned, so they must run while that data is still meaningful. Entry Actions establish the target State's preconditions, so they must run once the Context actually occupies it — an entry Action that starts a timeout for `DRIVER_ASSIGNED` must not fire before the Context is in `DRIVER_ASSIGNED`, or the timer's `expectedStatus` check will reject its own firing.

The commit boundary in the middle of that chain is the important part. Everything above it is in-memory and transactional; everything below it is not. Actions that are pure in-memory mutations of the Context (clearing `selectedProductId`) can and should run before the commit, so they are part of the same atomic write. Actions with external effects must run *after*, because holding a database transaction open across a payment-gateway call is how a connection pool dies.

### The dual-write problem, stated once

If the Transition commits and then the process dies before `capturePayment` runs, the Trip is `COMPLETED` with no payment. If the Action ran before the commit and the commit failed, the customer is charged for a Trip that never completed. There is no ordering of two non-transactional systems that avoids this; the choice is only *which* failure mode is preferred.

The standard resolution is the transactional outbox: within the Transition's transaction, insert a row describing the Action into an `action_outbox` table. That insert is atomic with the status change. A separate dispatcher reads the outbox and executes Actions with retries. The Transition can then never commit without its Actions being *scheduled*, and the Actions themselves are retried until they succeed.

The cost is that Actions become asynchronous and at-least-once, which is why the next requirement is unavoidable.

### Every Action must be idempotent

At-least-once execution means every Action will run twice at some point. The three mechanisms, in order of preference:

**Natural idempotency.** `releaseDriver(driverId)` sets availability to true; running it twice is harmless. Prefer designing Actions this way — it is free.

**Provider-side idempotency keys.** Payment gateways accept an idempotency key; pass a key derived from the Transition (`{contextId}:{sequenceNo}:{actionName}`) so the provider deduplicates. Deriving it deterministically from the Transition Log's sequence number rather than generating a UUID at dispatch time is what makes a *retry* carry the same key.

**Local execution ledger.** For Actions with neither property, record execution in a table keyed on the same deterministic id and check before acting.

Physically irreversible Actions — dispensing a can, opening a cash shutter — cannot be made idempotent by any of these, because the world does not have an idempotency key. These require the Action to be *split*: a State that means "I have committed to dispensing but have not confirmed it" plus a hardware confirmation Trigger, so a crash leaves the Context in `DISPENSING` and recovery can ask the hardware what happened rather than guessing. The vending and ATM case studies work this through; the modelling consequence here is that irreversible Actions justify their own State.

[Part IV — Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) develops all of this. What Part II fixes is the *obligation*: an Action declared without an idempotency story is an incomplete design.

### Actions must not transition their own Context

An Action that calls back into the machine to transition the same Context creates a re-entrancy problem: the outer Transition may not have committed, the version has moved, and the Transition Log's ordering becomes ambiguous. If completing a Trip should immediately move it to `SETTLING`, that is a second Transition driven by a fresh Trigger, not a nested call.

Actions *may* transition *other* Contexts — `releaseDriver` transitions a Driver aggregate — and this is the normal mechanism for cross-aggregate effects, consistent with the boundary rule from [Chapter 1](../01-entities-aggregates-relationships/README.md). The consistency is eventual, and if the driver release fails permanently, the Trip is still complete and a compensating process must reconcile.

### Failure of an Action does not roll back the Transition

This is counter-intuitive and load-bearing. If `notifyRider` fails, the Trip is still `COMPLETED`. The State change reflects a fact about the world (the ride ended); the notification failing does not un-end it.

Consequently Actions need a declared failure policy, and it must be per-Action rather than global:

| Policy | Behaviour on failure | Use for |
|---|---|---|
| `RETRY_FOREVER` | Backoff, retry indefinitely, alert after a threshold | Payments, ledger writes, anything financially material |
| `RETRY_BOUNDED` | *N* attempts, then dead-letter | Notifications, webhooks, analytics |
| `BEST_EFFORT` | Log and drop | Metrics, non-critical cache warming |
| `COMPENSATE` | Trigger a compensating Transition | Actions whose failure genuinely invalidates the State |

`COMPENSATE` is the escape hatch for the case where an Action's failure really does mean the State is wrong — a payment capture that hard-declines should move the Order to `PAYMENT_FAILED`, which is a *new Transition* driven by the failure, not a rollback of the old one. Modelling it as a forward Transition keeps the Transition Log honest: the log shows the Order was `PAID` and then became `PAYMENT_FAILED`, which is what actually happened, rather than pretending it was never `PAID`.

## Model / Design

### Fields

| Field | Type | Notes |
|---|---|---|
| `name` | String | Stable identifier; referenced from Transition definitions and the outbox |
| `kind` | ENTRY / EXIT / TRANSITION | Determines when it runs |
| `phase` | IN_TRANSACTION / AFTER_COMMIT | In-memory Context mutations vs external effects |
| `order` | int | Position within its kind; declaration order by default |
| `idempotencyMode` | NATURAL / KEYED / LEDGER / IRREVERSIBLE | Required; `IRREVERSIBLE` demands a dedicated State |
| `failurePolicy` | RETRY_FOREVER / RETRY_BOUNDED / BEST_EFFORT / COMPENSATE | Per-Action, never global |
| `maxAttempts` | int | For bounded retry |
| `compensatingTrigger` | TriggerType | Required when policy is COMPENSATE |
| `inputs` | Context snapshot + Trigger payload | Actions read the *committed* snapshot, not live state |

The `inputs` row matters more than it looks. An Action dispatched from the outbox thirty seconds later must act on the Context as it was at Transition time, not as it is now — the Trip may already have been re-opened by a dispute. Snapshot the fields the Action needs into the outbox row.

### Relationships

| Related concept | Cardinality | Nature |
|---|---|---|
| [Transition](../04-transition/README.md) | 0..* per Transition, ordered | Transition Actions |
| [State](../03-state/README.md) | 0..* entry, 0..* exit | Owned by the State |
| [Trigger](../06-trigger-and-event/README.md) | payload is an input | Read by |
| Other aggregates | 0..* | Transitioned by; eventual consistency |
| `action_outbox` | 1 Action instance → 1 row | Durable scheduling |
| Pending timer | scheduled/cancelled by | Entry Actions schedule, exit Actions cancel |

### Actions across the seed domains

| Domain | Action | Kind | Idempotency | Failure policy |
|---|---|---|---|---|
| Vending | `dispenseProduct` | TRANSITION | IRREVERSIBLE — needs `Dispensing` State + hardware confirm | COMPENSATE (refund) |
| Vending | `returnChange` | TRANSITION | IRREVERSIBLE — coin-hopper counter reconciliation | RETRY_FOREVER + alert |
| Vending | `resetBalance` | EXIT of `Dispensing` | NATURAL (in-transaction) | n/a |
| Traffic Light | `setLampOutput` | ENTRY | NATURAL — writing a lamp state is absorbing | RETRY_FOREVER |
| Traffic Light | `schedulePhaseTimer` | ENTRY | KEYED on `(lightId, phase, scheduledAt)` | RETRY_BOUNDED |
| ATM | `debitAccount` | TRANSITION | KEYED on withdrawal id | RETRY_FOREVER |
| ATM | `openCashShutter` | TRANSITION | IRREVERSIBLE — needs `Dispensing` State | COMPENSATE (reversal) |
| ATM | `incrementPinAttempts` | TRANSITION (self) | NATURAL (in-transaction) | n/a |
| Trip | `capturePayment` | ENTRY of `COMPLETED` | KEYED on `(tripId, sequenceNo)` | COMPENSATE → `PAYMENT_FAILED` |
| Trip | `releaseDriver` | ENTRY of `COMPLETED`/`CANCELLED` | NATURAL (idempotent set) | RETRY_FOREVER |
| Trip | `notifyRider` | ENTRY | KEYED on notification id | RETRY_BOUNDED |
| Trip | `cancelArrivalTimer` | EXIT of `DRIVER_ASSIGNED` | NATURAL | BEST_EFFORT (stale timers self-check) |

Two patterns are visible. Timers are always scheduled by entry Actions and cancelled by exit Actions, which is why [Chapter 10](../10-timeout-and-timer-driven-transitions/README.md) depends on this one. And every `IRREVERSIBLE` Action has a State named after it — that correspondence is not a coincidence but the design rule.

### Common mistakes

**Actions inside the transaction.** A payment call holding a database transaction open. The transaction lives for the gateway's latency, and under load the connection pool exhausts before the gateway times out.

**No idempotency, plus at-least-once dispatch.** Duplicate charges. This is the most expensive bug class in this chapter.

**Rolling back the Transition when an Action fails.** Produces a Context whose State contradicts reality, and a Transition Log with a gap where the failure happened.

**Actions that transition their own Context.** Re-entrancy, ambiguous log ordering, and occasionally infinite loops.

**Exit-Action cleanup written as Transition Actions.** Works until a new outgoing Transition is added and the cleanup is forgotten. This is how timers leak and how `selectedProductId` survives into the next customer's session.

**Ordering by accident.** Two Actions where one depends on the other's effect, with the order determined by list position that nobody documented. Make the dependency explicit or merge them.

**One `default` failure policy for all Actions.** Notifications retried forever fill a queue; payments retried three times and dropped lose money.

## Code

```java
package com.handbook.statemachine.domain;

public interface Action<C, T> {

    String name();

    /** Executed with the committed snapshot, not live state. */
    void execute(ActionContext<C, T> ctx);

    default ActionPhase phase() { return ActionPhase.AFTER_COMMIT; }

    default FailurePolicy failurePolicy() { return FailurePolicy.RETRY_BOUNDED; }

    default int maxAttempts() { return 5; }

    /**
     * Deterministic per (Context, Transition, Action) so a retry reuses the key.
     * A random UUID here would defeat provider-side deduplication.
     */
    default String idempotencyKey(ActionContext<C, T> ctx) {
        return ctx.contextId() + ":" + ctx.sequenceNo() + ":" + name();
    }
}

public enum ActionPhase { IN_TRANSACTION, AFTER_COMMIT }
public enum FailurePolicy { RETRY_FOREVER, RETRY_BOUNDED, BEST_EFFORT, COMPENSATE }
```

An in-transaction Action — pure Context mutation, safe to include in the atomic write:

```java
@Component
public class ResetBalanceAction implements Action<VendingMachine, VendingTrigger> {

    public String name() { return "resetBalance"; }

    public ActionPhase phase() { return ActionPhase.IN_TRANSACTION; }

    public void execute(ActionContext<VendingMachine, VendingTrigger> ctx) {
        ctx.context().clearBalance();          // no I/O, rolls back with the transaction
        ctx.context().clearSelection();
    }
}
```

An after-commit Action with a keyed provider call and a compensating policy:

```java
@Component
public class CapturePaymentAction implements Action<Trip, TripTrigger> {

    private final PaymentGateway gateway;

    public String name() { return "capturePayment"; }

    public FailurePolicy failurePolicy() { return FailurePolicy.COMPENSATE; }

    public void execute(ActionContext<Trip, TripTrigger> ctx) {
        Trip snapshot = ctx.context();          // as at Transition time
        CaptureResult result = gateway.capture(
                snapshot.paymentMethodId(),
                snapshot.fareCents(),
                ctx.idempotencyKey());          // gateway deduplicates on this

        if (result.hardDeclined()) {
            // Not a rollback: a NEW forward Transition recording what happened.
            throw new CompensationRequiredException(TripTriggerType.PAYMENT_FAILED,
                    result.declineCode());
        }
        if (!result.succeeded()) {
            throw new RetryableActionException(result.message());
        }
    }
}
```

The applier, which is the one place the ordering and the commit boundary are enforced:

```java
@Service
public class TransitionApplier {

    @Transactional
    public TransitionOutcome apply(Trip trip, TripTrigger trigger) {
        var def = machine.find(trip.status(), trigger.type())
                .orElseThrow(() -> new InvalidTransitionException(trip.status(), trigger.type()));

        GuardResult guard = def.guard().evaluate(trip, trigger);
        if (guard instanceof GuardResult.Denied d) {
            throw new GuardFailedException(d.code(), d.message());
        }

        // 1. Exit Actions of the source State (in-transaction ones execute now)
        runInTransaction(states.exitActions(trip.status()), trip, trigger);

        // 2. Transition Actions
        runInTransaction(def.actions(), trip, trigger);

        // 3. The atomic write: status, version, and the log row together
        trip.applyTransition(def.to(), trigger.occurredAt());
        long seq = transitionLog.append(trip, def, trigger);
        trip.assertInvariants();

        // 4. Entry Actions of the target State + all after-commit Actions go to the outbox,
        //    inserted inside this same transaction so they cannot be lost.
        outbox.enqueueAll(afterCommitActions(def, states.entryActions(def.to())),
                          snapshotOf(trip), trigger, seq);

        return new TransitionOutcome.Applied(def.from(), def.to(), trip.version());
    }
}
```

Nothing external is called inside `@Transactional`. The outbox insert is the only durable link to the Actions, and because it is in the same transaction, a committed Transition always has its Actions scheduled and a rolled-back one never does.

The dispatcher, which supplies at-least-once and honours per-Action policy:

```java
@Scheduled(fixedDelay = 500)
@Transactional
public void dispatchPending() {
    for (OutboxRow row : outbox.claimBatch(100)) {          // SKIP LOCKED
        Action<Trip, TripTrigger> action = registry.byName(row.actionName());
        try {
            action.execute(row.toActionContext());
            outbox.markCompleted(row.id());
        } catch (CompensationRequiredException e) {
            outbox.markCompleted(row.id());
            transitions.handle(compensatingTrigger(row, e));   // a new forward Transition
        } catch (RetryableActionException e) {
            outbox.scheduleRetry(row.id(), backoff(row.attempts()), action.failurePolicy());
        }
    }
}
```

## Database

```sql
CREATE TABLE action_outbox (
    id              UUID PRIMARY KEY,
    context_id      UUID         NOT NULL,
    context_type    VARCHAR(48)  NOT NULL,
    sequence_no     BIGINT       NOT NULL,   -- the Transition Log row that caused this
    action_name     VARCHAR(64)  NOT NULL,
    action_kind     VARCHAR(12)  NOT NULL,   -- ENTRY | EXIT | TRANSITION
    idempotency_key VARCHAR(160) NOT NULL,
    payload         JSONB        NOT NULL,   -- snapshot of what the Action needs
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    attempts        INT          NOT NULL DEFAULT 0,
    max_attempts    INT          NOT NULL DEFAULT 5,
    failure_policy  VARCHAR(16)  NOT NULL,
    next_attempt_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_error      TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at    TIMESTAMPTZ,

    CONSTRAINT outbox_status_valid CHECK (status IN
        ('PENDING','IN_FLIGHT','COMPLETED','DEAD_LETTERED')),
    CONSTRAINT outbox_kind_valid CHECK (action_kind IN ('ENTRY','EXIT','TRANSITION')),
    CONSTRAINT outbox_policy_valid CHECK (failure_policy IN
        ('RETRY_FOREVER','RETRY_BOUNDED','BEST_EFFORT','COMPENSATE')),

    -- The same Action for the same Transition can only ever be enqueued once.
    CONSTRAINT outbox_once_per_transition
        UNIQUE (context_id, sequence_no, action_name)
);

-- The dispatcher's only query. Partial index keeps it small as COMPLETED rows accumulate.
CREATE INDEX idx_outbox_due ON action_outbox (next_attempt_at, id)
    WHERE status = 'PENDING';

CREATE INDEX idx_outbox_context ON action_outbox (context_id, sequence_no);

-- Operational: what has given up?
CREATE INDEX idx_outbox_dead ON action_outbox (context_type, action_name, created_at)
    WHERE status = 'DEAD_LETTERED';
```

`UNIQUE (context_id, sequence_no, action_name)` is the constraint that makes double-enqueue impossible even if the applier is retried: the Transition Log's `sequence_no` is unique per Context, so the triple identifies exactly one intended execution.

Claiming work without two dispatchers colliding:

```sql
UPDATE action_outbox
   SET status = 'IN_FLIGHT', attempts = attempts + 1
 WHERE id IN (
     SELECT id FROM action_outbox
      WHERE status = 'PENDING' AND next_attempt_at <= now()
      ORDER BY next_attempt_at
      LIMIT 100
      FOR UPDATE SKIP LOCKED
 )
RETURNING *;
```

`SKIP LOCKED` is what allows horizontal scaling of the dispatcher with no coordination — each worker claims a disjoint batch. A crash while rows are `IN_FLIGHT` leaves them stranded, so a sweeper returns rows `IN_FLIGHT` for longer than a timeout back to `PENDING`; this is deliberately at-least-once and is precisely why idempotency is mandatory.

For Actions with neither natural nor provider-side idempotency:

```sql
CREATE TABLE action_execution_ledger (
    idempotency_key VARCHAR(160) PRIMARY KEY,
    action_name     VARCHAR(64)  NOT NULL,
    context_id      UUID         NOT NULL,
    result          JSONB,
    executed_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
```

The Action inserts here first; a primary-key violation means it has already run, and the recorded `result` is returned instead of re-executing.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Action timing | Inside the transaction | After commit via outbox | Outbox for external effects; in-transaction only for in-memory Context mutation |
| Dual-write resolution | Best-effort call after commit | Transactional outbox | Outbox; a committed Transition must never lose its Actions |
| Delivery semantics | At-most-once | At-least-once + idempotency | At-least-once; at-most-once silently loses payments |
| Action failure | Roll back the Transition | Keep the State, retry or compensate | Keep the State; a failed notification does not un-complete a Trip |
| Compensation | Reverse the Transition | New forward Transition | Forward Transition; the log must record what happened, not a fiction |
| Failure policy | One global default | Per-Action | Per-Action; payments and analytics have nothing in common |
| Cleanup placement | On each outgoing Transition | Exit Action on the State | Exit Action; per-Transition cleanup leaks the moment a Transition is added |
| Irreversible Actions | Fire and hope | Dedicated State + confirmation Trigger | Dedicated State; hardware has no idempotency key |
| Action inputs | Read live Context at dispatch | Snapshot in the outbox row | Snapshot; the Context may have moved on by dispatch time |
| Nested Transitions | Action transitions its own Context | New Trigger | New Trigger; nesting breaks log ordering and version accounting |

## Interview Angle

- "What happens if the notification fails after the Order is marked shipped?" A candidate who rolls back the State change has not separated fact from effect. The right answer keeps the State and retries the Action.
- The dual-write problem is the centrepiece. Candidates who name the transactional outbox unprompted are demonstrating production experience; those who say "call the gateway then update the row" should be asked what happens if the process dies between the two.
- Idempotency keys derived deterministically from the Transition versus generated at dispatch time is a subtle discriminator — a random key means every retry looks like a new charge to the provider.
- Ask where a timer gets cancelled. If the answer is "in the cancel handler," follow up with "and in the start handler, and in the reassign handler?" until they arrive at the exit Action.
- Physically irreversible Actions are the sharpest probe available: "the ATM crashed after opening the shutter — what state is the withdrawal in?" The answer requires a dedicated `DISPENSING` State and a reconciliation path, and it is where the vending/ATM seed problems earn their place.

## Key Takeaways

- Exit Actions belong to the State being left, entry Actions to the State being entered, Transition Actions to a specific move. Cleanup belongs on exit, not on each Transition.
- The fixed order is exit → transition → commit → entry → external effects. The commit sits in the middle, and external calls never happen inside the transaction.
- Resolve the dual-write problem with a transactional outbox: Actions are enqueued atomically with the status change and dispatched separately.
- At-least-once dispatch makes idempotency mandatory. Prefer naturally idempotent Actions, then provider keys derived deterministically from `(contextId, sequenceNo, actionName)`, then a local ledger.
- An Action's failure does not roll back the Transition. Where failure genuinely invalidates the State, model a new forward Transition, never a reversal.
- Failure policy is per-Action. Payments retry forever, notifications retry boundedly, metrics are best-effort.
- Physically irreversible Actions require their own State plus a confirmation Trigger, because the world cannot be deduplicated.
- Next: [Terminal State](../08-terminal-state/README.md) covers what it means for a Context to stop, and what guarantees terminality provides.
