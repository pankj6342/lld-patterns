# Guard

> The boolean precondition that permits a Transition — why it must be pure, why it must return a reason rather than `false`, and how Guards compose.

**Depends on:** [Transition](../04-transition/README.md), [State](../03-state/README.md), [Part I — Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md)
**Used by:** [Trigger and Event](../06-trigger-and-event/README.md), [Action](../07-action/README.md), [Part V — Specification Pattern](../../part-5-design-patterns/10-specification-pattern/README.md)

## Core Idea

A Guard answers one question: *given this Context and this Trigger, is this Transition permitted right now?* It answers with a boolean and a reason, changes nothing, and is safe to call repeatedly. That purity is what makes it composable, testable in isolation, and usable to answer "what could this Context do next?" — a query that is impossible if evaluating a precondition has side effects.

## Concept

### Guards versus State legality

Two different rejections get conflated, and separating them clarifies both.

*Structural* legality is whether a Transition exists at all for `(currentStatus, trigger)`. Cancelling a `COMPLETED` Trip is not Guard-rejected; there is simply no such Transition in the table. The rejection is by absence.

*Conditional* legality is whether an existing Transition's precondition holds. Starting a `DRIVER_ASSIGNED` Trip is structurally legal, and rejected only because the driver is not at the pickup point yet. Same Trigger, same States, different day — it will succeed.

The distinction is operationally significant. A structural rejection is a client bug or a stale UI, and should surface as `409 Conflict` with "not permitted from this status." A Guard rejection is a *temporary* business condition, and should surface as `422 Unprocessable Entity` with a machine-readable reason the caller can act on. Collapsing both into one generic error is how support tickets become unanswerable.

```mermaid
flowchart TD
    T["Trigger arrives"] --> L{"Transition exists for<br/>(status, trigger)?"}
    L -->|no| SR["Structural rejection<br/>409 - not permitted from this status"]
    L -->|yes| G{"Guard passes?"}
    G -->|no| GR["Conditional rejection<br/>422 + reason code"]
    G -->|yes| OK["Apply Transition, fire Actions"]
```

### Purity, and what it buys

A Guard must not mutate the Context, must not write to a database, must not call a payment gateway, and must not consume anything. Three concrete capabilities depend on this.

**Enumerating available Transitions.** A UI asking "which buttons should be enabled?" evaluates every candidate Guard for the current State. If a Guard reserved inventory or decremented a counter, asking the question would change the answer.

**Retry and replay safety.** Guards are re-evaluated when an optimistic-lock conflict forces a retry ([Part IV](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)) and when reconstructing a Context after a crash. A Guard with side effects would apply them twice per retry.

**Testability.** A pure Guard is a function from `(Context, Trigger)` to a result, testable with in-memory objects and no framework.

Purity does not forbid *reading*. A Guard may read the Context, the Trigger payload, and — with care — other aggregates. Reading remotely is where purity gets subtle: `driverAvailable` may need the driver service. Two rules keep this honest. First, the read must be idempotent and non-reserving: checking availability is fine, *holding* the driver is an Action, not a Guard. Second, remote reads inside a Guard are on the critical path of every Transition attempt, so they need timeouts and a defined failure behaviour — and a Guard that cannot evaluate must **fail closed** (reject the Transition) rather than assume permission, because the alternative is a network blip authorising a withdrawal.

The stronger design, where it is available, is to pass the needed external facts *into* the Trigger payload so the Guard stays a local function. `assignDriver(driverId, driverLocationAtAssignmentTime)` lets `driverNearby` be pure arithmetic. This is not always possible, but it is worth reaching for, because it moves the remote call out of the Guard and into the caller, where it can be cached, batched, and retried independently.

### Return a reason, not a boolean

`boolean evaluate(...)` loses the only information the caller needs. Three separate consumers want the reason: the API, which must return an actionable error; the operator dashboard, which must explain why a Context is stuck; and the metrics pipeline, which reveals product problems through Guard-failure rates (a spike in `driverNearby` failures is a supply problem, not a bug).

```java
public sealed interface GuardResult {
    record Allowed() implements GuardResult { }
    record Denied(String code, String message) implements GuardResult { }
}
```

The `code` is a stable, machine-readable identifier (`INSUFFICIENT_FUNDS`, `DRIVER_NOT_AT_PICKUP`, `CASH_UNAVAILABLE`) that clients may branch on, and it should be treated as published API. The `message` is human text and may change freely.

### Composition

Real preconditions are conjunctions. Completing a Trip requires: the Trip is `IN_PROGRESS`, the driver is at the dropoff, the route is closed, and the fare has been computed. Writing that as one Guard produces an unreadable method with four nested returns; writing it as four composed Guards gives four independently testable predicates and — importantly — a *precise* failure reason.

`and` short-circuits, which means the *first* failing Guard determines the reported reason, and therefore the declaration order is user-facing: check the cheapest and most explanatory condition first. Reporting "cash unavailable" when the account also lacked funds is technically true and unhelpful.

```mermaid
flowchart LR
    A["tripInProgress"] --> B["driverAtDropoff"] --> C["routeClosed"] --> D["fareComputed"] --> R["Allowed"]
    A -.->|Denied: NOT_IN_PROGRESS| X["first failure wins"]
    B -.->|Denied: NOT_AT_DROPOFF| X
    C -.->|Denied: ROUTE_OPEN| X
    D -.->|Denied: FARE_NOT_COMPUTED| X
```

`or` is legitimate but rarer, and it has a reporting problem: when both branches fail, which reason is returned? The workable convention is to return both codes, or a composite code naming the disjunction. `not` is legitimate; a negated Guard needs its own denial code, because "not(driverAvailable)" failing means a driver *was* available, which is a confusing message to auto-generate.

An `all` combinator that evaluates every Guard and collects *all* failures is worth having alongside `and`, for the specific case of a form-like Trigger where the caller wants every problem at once rather than one at a time. It costs the short-circuit optimisation, so it is opt-in.

### Guard versus invariant versus validation

Three checks that look alike and belong in different places.

**Validation** rejects a malformed Trigger: negative amount, missing driver id, unparseable timestamp. It happens before the machine is consulted, at the API boundary, and does not depend on the Context's State.

**Guard** rejects a well-formed Trigger that is not permitted *now*. It depends on both Context and Trigger, and its answer changes over time.

**Invariant** is a property that must hold *after* every Transition — a Trip in `COMPLETED` has a fare; a machine in `IDLE` holds no balance. Invariants are assertions, not Guards: if one fails, the code is wrong, and the correct response is to abort the transaction, not to return a friendly error. [Part I — Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md) draws the theory; the practical marker is that a Guard failure is an *expected* outcome and an invariant failure is a *bug*.

### Forward reference: Guard as Specification

A Guard is the Specification pattern with a narrower job. Both are composable boolean predicates over a domain object; the Specification pattern additionally supports translation to a query (finding all objects satisfying it) and is used for selection as well as validation. Guards get a whole chapter of pattern treatment in [Part V — Specification Pattern](../../part-5-design-patterns/10-specification-pattern/README.md), including when the extra machinery is worth it. For Part II, the relevant point is that composability is not an accident of the interface design — it is the reason the interface has exactly one method.

## Model / Design

### Fields

A Guard is a definition, not a row. Its "fields" are its identity and metadata:

| Field | Type | Notes |
|---|---|---|
| `name` | String | Stable identifier; referenced by `transition_definitions.guard_name` |
| `denialCode` | String | Published, machine-readable reason returned on failure |
| `inputs` | Context + Trigger | The only permitted inputs; no ambient time, no static clocks |
| `externalReads` | list of dependencies | Documented explicitly; each needs a timeout and a fail-closed default |
| `composedOf` | Guard list (optional) | For composite Guards built from `and` / `or` / `not` |
| `evaluationCost` | cheap / remote | Drives ordering within a composition |

Time deserves a note: a Guard that reads `Instant.now()` internally is not pure with respect to its inputs and cannot be tested deterministically. Inject a `Clock`, or better, put the evaluation timestamp on the Trigger. This becomes a correctness issue, not merely a testing one, in [Part IV — Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md).

### Relationships

| Related concept | Cardinality | Nature |
|---|---|---|
| [Transition](../04-transition/README.md) | 1 Transition → 0..1 Guard (possibly composite) | Precondition of |
| [Trigger](../06-trigger-and-event/README.md) | reads its payload | Input |
| [Context](../02-context/README.md) | reads its fields | Input; never mutated |
| Other Guards | 0..* | Composed via `and` / `or` / `not` / `all` |
| `guard_violations` table | 0..* records | Optional telemetry of denials |

### Guards across the seed domains

| Domain | Guard | Reads | Denial code |
|---|---|---|---|
| Vending Machine | `sufficientBalance` | Context balance, product price | `INSUFFICIENT_FUNDS` |
| Vending Machine | `productInStock` | Inventory (other aggregate — read-only, non-reserving) | `OUT_OF_STOCK` |
| Vending Machine | `changeAvailable` | Coin inventory | `EXACT_CHANGE_ONLY` |
| Traffic Light | `minimumGreenElapsed` | `statusChangedAt`, clock from Trigger | `MIN_GREEN_NOT_MET` |
| Traffic Light | `conflictingDirectionsRed` | Sibling lights' Status | `CONFLICTING_GREEN` |
| ATM | `pinAttemptsRemaining` | Context attempt counter | `CARD_LOCKED` |
| ATM | `sufficientAccountBalance` | Account aggregate (read-only) | `INSUFFICIENT_FUNDS` |
| ATM | `denominationPlanExists` | Cash inventory | `CASH_UNAVAILABLE` |
| Trip | `driverAtPickup` | Trigger payload location, pickup geofence | `DRIVER_NOT_AT_PICKUP` |
| Trip | `reassignmentAllowed` | Context reassignment count | `REASSIGNMENT_LIMIT_REACHED` |

`changeAvailable` and `denominationPlanExists` illustrate a subtlety: both are Guards that must *compute* something (a coin breakdown) to decide. Computing is fine; the result must be recomputed or passed forward to the Action, because the Guard may not reserve the coins. If reserving is genuinely required to avoid a race with a concurrent customer, that reservation is an Action inside the transaction, and the Guard's job reduces to "a plan exists" — the race is then handled by the concurrency mechanism, not by the Guard.

### Common mistakes

**Side effects in a Guard.** The archetype: `pinAttemptsRemaining` increments the attempt counter while checking it. Now enumerating available Triggers locks cards, and every optimistic-lock retry burns an attempt. The increment is an Action on the failure Transition.

The correct shape makes the counter increment a visible Transition rather than a hidden effect:

```mermaid
stateDiagram-v2
    [*] --> CardInserted : insertCard [cardNotLocked]
    CardInserted --> Authenticated : enterPin [pinCorrect]
    CardInserted --> CardInserted : enterPin [pinWrong && attemptsRemaining > 1]
    CardInserted --> CardRetained : enterPin [pinWrong && attemptsRemaining == 1]
    CardInserted --> Idle : ejectCard
    Authenticated --> Idle : ejectCard
    CardRetained --> Idle : cardCollectedByOperator
```

The self-transition on `CardInserted` carries the increment as its Action. The Guard `attemptsRemaining > 1` only reads. Because the two failure paths lead to different States, the "third wrong PIN retains the card" rule is visible in the machine instead of buried in a counter check.

**Guards that duplicate structural legality.** `if (status != IN_PROGRESS) return Denied(...)` inside the `completeTrip` Guard, when the Transition table already keys on `IN_PROGRESS`. Harmless but redundant, and it drifts: someone adds the Transition from another State and forgets the internal check.

**Returning `false` with no reason.** Discussed above; the cost is paid later, in support.

**Failing open on an unavailable dependency.** A `try/catch` around a remote read that returns `Allowed` on timeout. This turns a network problem into an unauthorised Transition.

**Guards that read mutable global state.** `LocalDateTime.now()`, a static feature-flag holder, a thread-local tenant. Each makes the Guard non-deterministic and its failures unreproducible.

**One giant Guard per Transition.** A 60-line method with eight conditions and one denial code. Decompose; the composition machinery exists for exactly this.

## Code

```java
package com.handbook.statemachine.domain;

@FunctionalInterface
public interface Guard<C, T> {

    GuardResult evaluate(C context, T trigger);

    default Guard<C, T> and(Guard<C, T> other) {
        return (c, t) -> {
            GuardResult first = this.evaluate(c, t);
            return (first instanceof GuardResult.Denied) ? first : other.evaluate(c, t);
        };
    }

    default Guard<C, T> or(Guard<C, T> other) {
        return (c, t) -> {
            GuardResult first = this.evaluate(c, t);
            if (first instanceof GuardResult.Allowed) return first;
            GuardResult second = other.evaluate(c, t);
            if (second instanceof GuardResult.Allowed) return second;
            return new GuardResult.Denied(
                    ((GuardResult.Denied) first).code() + "_OR_" + ((GuardResult.Denied) second).code(),
                    "Neither alternative condition was satisfied");
        };
    }

    default Guard<C, T> negate(String code, String message) {
        return (c, t) -> this.evaluate(c, t) instanceof GuardResult.Allowed
                ? new GuardResult.Denied(code, message)
                : new GuardResult.Allowed();
    }

    static <C, T> Guard<C, T> always() {
        return (c, t) -> new GuardResult.Allowed();
    }

    /** Collects every failure instead of short-circuiting; opt-in, for form-like Triggers. */
    static <C, T> Guard<C, T> all(List<Guard<C, T>> guards) {
        return (c, t) -> {
            List<GuardResult.Denied> denials = guards.stream()
                    .map(g -> g.evaluate(c, t))
                    .filter(GuardResult.Denied.class::isInstance)
                    .map(GuardResult.Denied.class::cast)
                    .toList();
            return denials.isEmpty()
                    ? new GuardResult.Allowed()
                    : new GuardResult.Denied("MULTIPLE_CONDITIONS_FAILED",
                        denials.stream().map(GuardResult.Denied::code).collect(joining(", ")));
        };
    }
}
```

`negate` requires an explicit code and message rather than deriving them, because auto-generated negative messages ("not not driver available") are worse than none.

Concrete Guards, as a Spring component so dependencies are injected once rather than looked up per evaluation:

```java
@Component
public class TripGuards {

    private final DriverAvailabilityQuery drivers;   // read-only port
    private final GeofenceService geofences;

    public TripGuards(DriverAvailabilityQuery drivers, GeofenceService geofences) {
        this.drivers = drivers;
        this.geofences = geofences;
    }

    /** Pure: reads only the Trigger payload and the Context. Cheap — declare it first. */
    public Guard<Trip, TripTrigger> driverAtPickup() {
        return (trip, trigger) -> {
            Location reported = trigger.payload().location();
            return geofences.within(reported, trip.pickupLocation(), Meters.of(75))
                    ? new GuardResult.Allowed()
                    : new GuardResult.Denied("DRIVER_NOT_AT_PICKUP",
                        "Driver is not within 75m of the pickup point");
        };
    }

    /** Remote read: non-reserving, timeout-bounded, and it fails CLOSED. */
    public Guard<Trip, TripTrigger> driverAvailable() {
        return (trip, trigger) -> {
            try {
                return drivers.isAvailable(trigger.payload().driverId(), Duration.ofMillis(200))
                        ? new GuardResult.Allowed()
                        : new GuardResult.Denied("DRIVER_UNAVAILABLE", "Driver is not available");
            } catch (TimeoutException e) {
                return new GuardResult.Denied("DRIVER_AVAILABILITY_UNKNOWN",
                        "Could not verify driver availability; transition rejected");
            }
        };
    }

    public Guard<Trip, TripTrigger> reassignmentAllowed() {
        return (trip, trigger) -> trip.reassignmentCount() < 3
                ? new GuardResult.Allowed()
                : new GuardResult.Denied("REASSIGNMENT_LIMIT_REACHED",
                    "Trip has already been reassigned 3 times");
    }
}
```

Enumerating what a Context may do next — only possible because Guards are pure:

```java
public List<TriggerType> availableTriggers(Trip trip) {
    return machine.permittedTriggers(trip.status()).stream()
            .filter(t -> machine.find(trip.status(), t)
                    .map(def -> def.guard().evaluate(trip, TriggerType.probe(t)))
                    .orElse(new GuardResult.Denied("NO_TRANSITION", ""))
                    instanceof GuardResult.Allowed)
            .toList();
}
```

This is what powers a UI that greys out impossible buttons instead of letting the user discover impossibility by clicking. It is also the reason a Guard requiring a remote call is a design smell: rendering one screen would fan out to *N* driver-service calls.

## Database

Guards are code and have no table. Their *denials* are worth recording, because Guard-failure rates are among the highest-signal product metrics a lifecycle system produces:

```sql
CREATE TABLE guard_violations (
    id            UUID PRIMARY KEY,
    context_id    UUID        NOT NULL,
    context_type  VARCHAR(48) NOT NULL,
    from_status   VARCHAR(32) NOT NULL,
    trigger       VARCHAR(48) NOT NULL,
    guard_name    VARCHAR(64) NOT NULL,
    denial_code   VARCHAR(48) NOT NULL,
    actor         VARCHAR(128),
    trigger_payload JSONB     NOT NULL DEFAULT '{}'::jsonb,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now()
) PARTITION BY RANGE (occurred_at);

CREATE TABLE guard_violations_2026_08 PARTITION OF guard_violations
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

CREATE INDEX idx_gv_context   ON guard_violations (context_id, occurred_at DESC);
CREATE INDEX idx_gv_analytics ON guard_violations (context_type, denial_code, occurred_at DESC);
```

Partitioned by time because this table is high-volume and purely operational — a rejected Transition is not part of the Context's lifecycle and must not go in the [Transition Log](../09-transition-log-and-history/README.md), which records what *happened*, not what was refused. Keeping them separate preserves the log's property that its rows reconstruct the Context's actual path.

Writing this row must not be in the Transition's transaction — there is no transaction, because nothing was committed. Write it asynchronously, or accept losing some under load; it is telemetry, not a ledger.

```sql
-- Which Guard is blocking the most Transitions this week?
SELECT guard_name, denial_code, count(*) AS denials
  FROM guard_violations
 WHERE context_type = 'TRIP'
   AND occurred_at >= now() - INTERVAL '7 days'
 GROUP BY guard_name, denial_code
 ORDER BY denials DESC
 LIMIT 20;
```

A sustained top entry of `DRIVER_UNAVAILABLE` is a marketplace-supply finding. A sudden appearance of `DRIVER_AVAILABILITY_UNKNOWN` is an outage in the driver service, visible here before it is visible anywhere else.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Guard return type | `boolean` | `GuardResult` with a code | `GuardResult` — the reason has three consumers |
| Remote reads in Guards | Allowed with timeouts | Forbidden; pass facts in the Trigger | Prefer facts in the Trigger; allow remote reads with a fail-closed default |
| Dependency failure | Fail open (allow) | Fail closed (deny) | Fail closed, always |
| Composition semantics | Short-circuit `and` | Collect-all failures | Short-circuit by default; `all` opt-in for form-like Triggers |
| Denial-reason ordering | Arbitrary | Cheapest and most explanatory first | Explanatory first — declaration order is user-facing |
| Guard granularity | One Guard per Transition | Many small composed Guards | Many small ones; reasons get precise and tests get simple |
| Recording denials | In the Transition Log | Separate `guard_violations` | Separate — the Transition Log records what happened, not what was refused |
| Structural vs conditional rejection | One error type | Distinct types (409 vs 422) | Distinct; they have different causes and different client remedies |

## Interview Angle

- "Where does the check go?" is the whole question. A candidate who puts the check inside the Action (after the Transition has been applied) has inverted the design and will produce Contexts in impossible States.
- A Guard that mutates — the incrementing PIN-attempt counter — is a reliably productive trap. Most candidates write it, and the good ones catch it when asked "what happens if this Guard is evaluated twice by a retry?"
- Ask what happens when the Guard's dependency times out. "Fail closed" should be immediate; anyone who hesitates has not thought about a network blip authorising a withdrawal.
- Returning a reason code rather than `false` is a small answer that signals production experience: it is the difference between an API a client can program against and one that only says "no."
- Distinguishing 409 (no such Transition from this Status) from 422 (Guard denied) is the API-design payoff and connects to [Part III — API Design for Stateful Resources](../../part-3-architecture/05-api-design-for-stateful-resources/README.md).

## Key Takeaways

- A Guard is a pure predicate over (Context, Trigger). Purity is what enables Transition enumeration, safe retries, and isolated tests.
- Return a reason code, not a boolean. The API, the operator console, and the metrics pipeline all consume it.
- Structural rejection (no such Transition) and conditional rejection (Guard denied) are different failures with different HTTP statuses.
- Compose small Guards with short-circuiting `and`; declaration order determines the reported reason, so order it for explanatory value.
- A Guard that cannot evaluate must fail closed. Prefer passing external facts in the Trigger payload over calling out from inside the Guard.
- Guards may compute but must not reserve. Reserving is an Action inside the transaction.
- Guard denials go to `guard_violations`, never to the Transition Log.
- Next: [Trigger and Event](../06-trigger-and-event/README.md) examines what actually arrives to request a Transition, and how a command differs from an external event.
