# Guards and Invariants

> A Guard answers "is this Transition permitted from here, right now?" — a question that input validation cannot answer and must not be confused with.

**Depends on:** [State Models](../04-state-models/README.md), [Transition Models](../05-transition-models/README.md)
**Used by:** [Triggers vs Actions vs Side Effects](../07-triggers-vs-actions-vs-side-effects/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Specification Pattern](../../part-5-design-patterns/10-specification-pattern/README.md)

## Core Idea

A Guard is a pure boolean precondition attached to a Transition, evaluated after the Trigger is understood and before any State change or Action. It exists because "the request is well-formed" and "the request is permitted" are different questions with different answers, different error codes, and different retry semantics.

The rule that makes Guards useful rather than decorative: a failed Guard rejects the Transition with a typed result that names which Guard failed and why. A Guard that returns `false` and lets the caller silently proceed, or that throws a generic `IllegalStateException("invalid")`, has converted a designed refusal into a debugging problem.

## Concept

### Guard versus validation

Both reject requests. They differ in what they examine, when they can be evaluated, and what a failure means.

| | Input validation | Guard |
|---|---|---|
| Examines | The request payload alone | The Context's current State plus its data, and the payload |
| Evaluable without loading the Context | Yes | No |
| Failure means | The request is malformed and will never be accepted as-is | The request is well-formed but not permitted *now* |
| Retry with identical payload | Pointless | May succeed later |
| HTTP status | 400 Bad Request | 409 Conflict (or 422 if permanently impossible) |
| Where it runs | Controller / DTO binding | Domain, inside the Transition |
| Example | `amount` is negative or not a multiple of 10 | `cashInventory.canMakeExactly(amount)` |

The ATM example makes the difference concrete. `withdraw(-500)` is invalid input: negative amounts are never meaningful, the caller must change the request, HTTP 400. `withdraw(500)` when the account holds 200 is a *Guard* failure: the request is perfectly well-formed, it is refused because of the Context's current condition, and the same request would succeed after a deposit. Returning 400 for the second case tells the client to fix its payload, which is wrong advice and produces a support ticket.

The consequence for layering is direct. Validation belongs at the edge and can run before any database read. Guards cannot run at the edge, because they need the Context, and attempting to run them there produces the classic time-of-check-to-time-of-use race: a controller that checks `balance >= amount` and then calls a service which checks it again is a controller doing the domain's job badly. The check that counts is the one inside the transaction that also writes the new State.

```mermaid
flowchart TD
    REQ[Request arrives] --> V{Input validation<br/>payload only}
    V -->|malformed| E400[400 Bad Request]
    V -->|well-formed| LOAD[Load Context in a transaction]
    LOAD --> LOOKUP{Transition defined for<br/>source State + Trigger?}
    LOOKUP -->|no| E409A[409 Invalid Transition]
    LOOKUP -->|yes| G{Guard holds?}
    G -->|no| E409B[409 with failed Guard named]
    G -->|yes| APPLY[Change State + append log + fire Action]
    APPLY --> OK[200 with new Status]
```

Two distinct 409s appear, and they are worth distinguishing in the response body even if the code is the same: "no such Transition from this State" means the Trigger is meaningless here, while "Guard failed" means the Trigger is meaningful but currently refused. A client can retry the second; retrying the first will never help unless the State changes for another reason.

### Invariants versus Guards

An invariant is a property that must be true of the Context at *every* observable moment. A Guard is a condition that must be true at *one* moment for *one* Transition.

They are related in a specific way: **Guards exist to preserve invariants.** The invariant "an ATM never dispenses more cash than it holds" is preserved by the Guard `cashInventory.canMakeExactly(amount)` on the `Dispensing` Transition. The invariant is the *reason*; the Guard is the *mechanism*.

Making this relationship explicit is worth the effort, because it produces a checklist. For each invariant, ask which Transitions could violate it, and confirm each of those has a Guard. Invariants without a corresponding Guard on every threatening Transition are the ones that break in production.

| Invariant | Threatened by | Guard that preserves it |
|---|---|---|
| Dispensed cash ≤ cash held | `selectWithdrawal` | `cashInventory.canMakeExactly(amount)` |
| Account balance never negative | `selectWithdrawal`, `transfer` | `account.balance >= amount` |
| A driver has at most one active Trip | `assignDriver` | `driver.activeTripCount == 0` |
| Opposing directions never both green | `timerExpired` on a light | `intersection.conflictingApproachesAllRed()` |
| A product is never dispensed below stock zero | `selectProduct` | `inventory.quantityOf(productId) > 0` |
| Fare is charged exactly once | `completeTrip` | source State is `IN_PROGRESS` (structural) plus Trigger-id uniqueness |

The last row shows something important: some invariants are preserved *structurally* by the State machine rather than by an explicit Guard. Because `COMPLETED` is a [Terminal State](../../part-2-domain-model/08-terminal-state/README.md) with no outgoing Transitions, and `completeTrip` is only defined from `IN_PROGRESS`, the fare-charging Action is unreachable twice through legal paths. Structural preservation is stronger than a Guard, because it cannot be bypassed by forgetting to attach something — which is a good argument for expressing conditions as State topology when possible rather than as Guards.

Some invariants also belong in the database, where they survive application bugs entirely. `CHECK (balance >= 0)` on an accounts table is an invariant enforced at the last line of defense, and it should exist even with a correct Guard, because the Guard protects the designed path and the constraint protects every path.

### Compound Guards

Real Guards are conjunctions. `selectProduct` requires the product to exist, be in stock, and be affordable at the current balance. Three shapes exist for expressing this, and the choice determines the quality of the error message.

**Fused boolean.** One expression, one answer.

```java
boolean permitted = product != null && product.quantity() > 0 && machine.balance() >= product.price();
```

Cheap and unusable. When it returns `false`, the reason is gone, so the machine cannot tell the user whether to insert more money or pick something else — which is the entire content of the interaction.

**Named composite.** A list of named Guards evaluated in order, first failure wins and is reported.

```java
Guard<VendingMachine, SelectProduct> selectProductGuard = Guards.all(
    Guards.named("PRODUCT_EXISTS",     (m, t) -> m.inventory().contains(t.productId())),
    Guards.named("IN_STOCK",           (m, t) -> m.inventory().quantityOf(t.productId()) > 0),
    Guards.named("SUFFICIENT_BALANCE", (m, t) -> m.balance() >= m.priceOf(t.productId()))
);
```

This is the default worth adopting. Each clause is independently testable, the failing clause name goes into the rejection and the metric, and ordering matters — `IN_STOCK` must not be evaluated before `PRODUCT_EXISTS` or it throws instead of rejecting. Short-circuiting is therefore semantic, not an optimization.

**Collect-all.** Evaluate every clause and return all failures, as validation frameworks do for forms.

Occasionally right — an approval workflow may usefully report "three prerequisites are unmet" so the submitter fixes them in one pass. Usually wrong for state machines, because later clauses often presuppose earlier ones and evaluating them unconditionally either throws or produces nonsense. Use collect-all only where the clauses are genuinely independent.

### A Guard must be pure

Three prohibitions, each corresponding to a real class of bug.

**A Guard must not mutate.** A Guard that decrements inventory while checking it has performed half a Transition that may then be rejected by a later clause. Reservation-like effects belong in the Action.

**A Guard must not have side effects, including logging that implies success.** Guards run on rejected paths too. A Guard that publishes an event or writes an audit row produces records for Transitions that never happened.

**A Guard should be a function of (State, Context data, Trigger payload) — not of ambient environment.** This is the determinism requirement from [Chapter 3](../03-classification-framework/README.md) in its most practical form. A Guard reading `Instant.now()` or calling a remote scoring service cannot be replayed, cannot be unit-tested without mocks that hide the coupling, and can produce a different answer microseconds apart.

The fix for time is to pass it in. The Trigger carries `occurredAt`, and the Guard compares against that:

```java
// Not this — untestable and non-replayable.
Guard<Trip, MatchingTimeout> bad = (trip, t) ->
        Duration.between(trip.requestedAt(), Instant.now()).toSeconds() >= 120;

// This — the Trigger carries the instant, the Guard is pure.
record MatchingTimeout(Instant firedAt) { }
Guard<Trip, MatchingTimeout> good = (trip, t) ->
        Duration.between(trip.requestedAt(), t.firedAt()).toSeconds() >= 120;
```

The fix for remote data is the same shape: fetch it in the Trigger-construction step, put the answer in the payload, and let the Guard be pure over it. This also makes the fetched value part of the persisted Trigger payload in the Transition Log, so the decision can be explained months later.

### Failed Guards must produce a typed rejection

The failure mode this prevents is the silent no-op:

```java
// The bug: the caller believes the trip was completed.
public void complete(UUID tripId) {
    Trip trip = repository.findById(tripId).orElseThrow();
    if (trip.status() != IN_PROGRESS) {
        return;                      // silently does nothing
    }
    // ...
}
```

The caller receives HTTP 200 and a Trip that was not completed. No metric fires, no log line distinguishes this from success, and the discrepancy surfaces days later as a revenue gap. The silent-return pattern is often introduced deliberately in the name of idempotency, which is the confusion worth dismantling: absorbing a duplicate of the Transition *that produced the current State* is idempotency; silently ignoring a Trigger that is illegal from the current State is data loss. `complete` on a `CANCELLED` Trip is not a duplicate — it is a contradiction, and it must be visible.

A typed rejection carries enough to act on:

```java
public sealed interface GuardResult {
    record Permitted() implements GuardResult { }
    record Rejected(String guardName, String reason, boolean retryable) implements GuardResult { }

    static GuardResult permitted() { return new Permitted(); }
    static GuardResult reject(String guardName, String reason, boolean retryable) {
        return new Rejected(guardName, reason, retryable);
    }
    default boolean permitted() { return this instanceof Permitted; }
}
```

`retryable` is the field that earns its place. `INSUFFICIENT_BALANCE` on a vending machine is retryable — insert another coin. `CANNOT_CANCEL_COMPLETED_TRIP` is not, and never will be. A client that cannot distinguish these either retries forever or gives up on recoverable failures. The same bit decides whether an event-driven Trigger goes back on the queue or straight to the dead-letter path.

```mermaid
stateDiagram-v2
    [*] --> Authenticated : enterPin [pinValid]
    Authenticated --> Dispensing : selectWithdrawal [amountIsMultipleOf10 and balanceSufficient and cashCanBeMadeExactly]
    Authenticated --> Authenticated : selectWithdrawal [balanceInsufficient] 
    Authenticated --> Authenticated : selectWithdrawal [cashCannotBeMadeExactly]
    Authenticated --> Idle : ejectCard
    Dispensing --> Idle : dispenseComplete
```

The two self-Transitions are the rejected paths made visible. They are internal Transitions — the State does not change — but they are not no-ops: each fires an Action that displays a distinct message. Modelling rejections as labeled self-Transitions rather than as absent edges is what makes "what does the user see when it fails" a design decision instead of an oversight.

## Model / Design

Guards compose into a small algebra, which is the Specification pattern applied to Transitions ([Part V](../../part-5-design-patterns/10-specification-pattern/README.md)).

```mermaid
classDiagram
    class Guard~C, T~ {
        <<interface>>
        +evaluate(C, T) GuardResult
        +and(Guard) Guard
        +or(Guard) Guard
        +negate() Guard
    }
    class NamedGuard~C, T~ {
        +String name
        +BiPredicate predicate
    }
    class AllOfGuard~C, T~ {
        +List~Guard~ clauses
    }
    class GuardResult {
        <<sealed>>
    }
    Guard <|.. NamedGuard
    Guard <|.. AllOfGuard
    AllOfGuard --> Guard : composes, ordered
    Guard --> GuardResult : returns
```

Three design rules for the algebra. Composition is *ordered* — `AllOfGuard` short-circuits on the first failure and that ordering is part of the specification, because later clauses may presuppose earlier ones. Every leaf Guard has a *stable name*, because that name appears in API responses, metrics, and dashboards and must not change when the code is refactored. And `or` composition needs a naming convention for what to report on failure; the honest answer is the names of all failed branches, since no single one was decisive.

## Code

```java
package com.handbook.statemachine.guard;

@FunctionalInterface
public interface Guard<C, T> {
    GuardResult evaluate(C context, T trigger);

    default Guard<C, T> and(Guard<C, T> other) {
        return (c, t) -> {
            GuardResult first = evaluate(c, t);
            return first.permitted() ? other.evaluate(c, t) : first;
        };
    }
}

public final class Guards {

    public static <C, T> Guard<C, T> named(String name, BiPredicate<C, T> predicate, boolean retryable) {
        return (c, t) -> predicate.test(c, t)
                ? GuardResult.permitted()
                : GuardResult.reject(name, "guard %s did not hold".formatted(name), retryable);
    }

    @SafeVarargs
    public static <C, T> Guard<C, T> all(Guard<C, T>... clauses) {
        return (c, t) -> Arrays.stream(clauses)
                .map(g -> g.evaluate(c, t))
                .filter(r -> !r.permitted())
                .findFirst()                      // ordered short-circuit
                .orElseGet(GuardResult::permitted);
    }

    public static <C, T> Guard<C, T> always() {
        return (c, t) -> GuardResult.permitted();
    }
}
```

The ATM withdrawal Guard, assembled:

```java
@Component
class AtmGuards {

    Guard<Atm, SelectWithdrawal> withdrawalPermitted() {
        return Guards.<Atm, SelectWithdrawal>all(
            Guards.named("ACCOUNT_BALANCE_SUFFICIENT",
                (atm, t) -> atm.sessionAccount().balance().isAtLeast(t.amount()), true),
            Guards.named("DAILY_LIMIT_NOT_EXCEEDED",
                (atm, t) -> atm.withdrawnToday().plus(t.amount()).isAtMost(atm.dailyLimit()), false),
            Guards.named("CASH_INVENTORY_CAN_MAKE_EXACT_AMOUNT",
                (atm, t) -> atm.cashInventory().breakdownFor(t.amount()).isPresent(), true)
        );
    }
}
```

Three details. `DAILY_LIMIT_NOT_EXCEEDED` is marked non-retryable, because retrying within the same day cannot succeed — the client should be told to stop, not to back off. `CASH_INVENTORY_CAN_MAKE_EXACT_AMOUNT` is retryable in the weak sense that a smaller amount may work, which is the message the UI should render. And `breakdownFor` returns an `Optional` rather than a boolean, so the Action can reuse the computed plan without recomputing it — but note the Guard discards it, because a Guard returning data is a Guard doing the Action's job. The clean resolution is that the Action recomputes it inside the same transaction, or the Trigger carries it after being computed once at the edge.

Mapping rejections to HTTP:

```java
@ExceptionHandler(GuardFailedException.class)
ResponseEntity<ProblemDetail> onGuardFailed(GuardFailedException ex) {
    HttpStatus status = ex.retryable() ? HttpStatus.CONFLICT : HttpStatus.UNPROCESSABLE_ENTITY;
    ProblemDetail body = ProblemDetail.forStatusAndDetail(status, ex.reason());
    body.setTitle("Transition not permitted");
    body.setProperty("guard", ex.guardName());
    body.setProperty("currentStatus", ex.currentStatus());
    body.setProperty("trigger", ex.triggerName());
    body.setProperty("retryable", ex.retryable());
    return ResponseEntity.status(status).body(body);
}
```

`currentStatus` in the response is what turns a support escalation into a self-service fix — the client learns not just that it was refused but from where.

## Database

Rejections are worth persisting, separately from the Transition Log, because the log records what happened and this records what was refused.

```sql
CREATE TABLE guard_violations (
    id            BIGSERIAL   PRIMARY KEY,
    context_type  VARCHAR(64) NOT NULL,
    context_id    UUID        NOT NULL,
    from_status   VARCHAR(32) NOT NULL,
    trigger_type  VARCHAR(96) NOT NULL,
    guard_name    VARCHAR(96) NOT NULL,
    reason        TEXT        NOT NULL,
    retryable     BOOLEAN     NOT NULL,
    actor         VARCHAR(96),
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now()
) PARTITION BY RANGE (occurred_at);

CREATE TABLE guard_violations_2026_08 PARTITION OF guard_violations
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

CREATE INDEX idx_guard_violations_guard ON guard_violations (guard_name, occurred_at DESC);
CREATE INDEX idx_guard_violations_context ON guard_violations (context_type, context_id, occurred_at DESC);
```

This table is a product-analytics asset, not just a debugging one. A spike in `CASH_INVENTORY_CAN_MAKE_EXACT_AMOUNT` at one ATM is a cassette refill signal hours before the machine actually empties. A steady rate of `INSUFFICIENT_BALANCE` on a vending machine at one location suggests the price is wrong for that market. Volume is high and value decays fast, so it is partitioned by time and dropped by partition rather than deleted row by row.

It is deliberately a separate table from `transition_log`. Mixing refused attempts into the log of applied Transitions would break the gapless `sequence_no` invariant and make "reconstruct the Context by replaying the log" wrong.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Guard failure signal | Return `false` | Typed `GuardResult` with a name | Typed; a bare boolean loses the only information the caller needs |
| Rejection delivery | Silent no-op | Exception or explicit result | Never silent; the silent no-op is data loss dressed as idempotency |
| Compound Guards | One fused boolean | Ordered named clauses | Ordered named clauses; ordering is semantic, not an optimization |
| All failures vs first | Collect every failure | Short-circuit on the first | Short-circuit; later clauses usually presuppose earlier ones |
| Time in Guards | Read `Instant.now()` | Pass `firedAt` on the Trigger | Pass in; otherwise the Guard is untestable and unreplayable |
| Remote data in Guards | Call the service inside the Guard | Fetch first, put in the Trigger payload | Fetch first; the decision then survives in the log |
| Guard placement | Also check in the controller | Only inside the transaction | Only inside; an edge check is a race, not a safeguard |
| Invariant enforcement | Guard only | Guard plus DB `CHECK` | Both; the Guard protects the designed path, the constraint protects every path |
| Persisting rejections | Not at all | `guard_violations`, partitioned | Persist; it is an operational early-warning signal |
| Rejection HTTP code | Always 409 | 409 retryable, 422 permanent | Split them; a client cannot back off correctly otherwise |

## Interview Angle

- Distinguishing input validation from a Guard, with the negative-amount versus insufficient-funds example, answers a question interviewers frequently ask indirectly by proposing a check in the wrong layer.
- "What happens when the Guard fails?" is the real question. The strong answer is a typed rejection naming the failed Guard and whether it is retryable — not `return false`, and not a bare `IllegalStateException`.
- Volunteering that Guards must be pure, and that time is passed in via the Trigger rather than read from the clock, pre-empts both the testability follow-up and the replay/event-sourcing follow-up.
- A common trap is being asked to "make it idempotent" and responding with a silent early return on unexpected States. Absorbing a duplicate of the *current* Transition is idempotency; swallowing an illegal Trigger is data loss, and conflating them is the mistake being tested.
- Mentioning that some conditions are better enforced by State topology than by a Guard — `COMPLETED` being terminal makes double-charging structurally unreachable — shows an understanding that the machine itself is a correctness mechanism.

## Key Takeaways

- Validation examines the payload and yields 400; a Guard examines the Context's State and yields 409 or 422. The same request can pass one and fail the other.
- Guards exist to preserve invariants; every invariant should be traced to a Guard on each Transition that could violate it, or to State topology that makes the violation unreachable.
- Compound Guards are ordered lists of named clauses, and the ordering is semantic because later clauses presuppose earlier ones.
- A Guard must be pure: no mutation, no side effects, no ambient clock or remote calls — time and external data arrive in the Trigger payload.
- A failed Guard produces a typed rejection carrying the Guard name, reason, current Status, and a retryable flag; a silent no-op is data loss.
- Guards run only inside the transaction that writes the new State; an identical check in a controller is a time-of-check-to-time-of-use race.
- Next: [Triggers vs Actions vs Side Effects](../07-triggers-vs-actions-vs-side-effects/README.md) separates what requests a Transition from what happens because one succeeded.
