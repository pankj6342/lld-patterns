# Chain of Responsibility

> How does a Transition check eight independent preconditions without one 60-line Guard method?

**Depends on:** [Guard](../../part-2-domain-model/05-guard/README.md), [Template Method Pattern](../03-template-method-pattern/README.md), [Command Pattern](../06-command-pattern/README.md), [Factory Pattern](../07-factory-pattern/README.md)
**Used by:** [Specification Pattern](../10-specification-pattern/README.md)

## Core Idea

A real [Guard](../../part-2-domain-model/05-guard/README.md) is rarely one boolean. "May this trip be cancelled?" decomposes into: is the Status cancellable, is the actor authorized, is the cancellation window open, is a fee required and accepted, is the rider's account in good standing, is there an in-flight payment to void. Chain of Responsibility makes each of those a separate, independently testable link, evaluated in a declared order, short-circuiting on the first failure with a specific reason code. The alternative — one method of nested `if`s — produces Guards nobody can reorder, reuse, or test in isolation.

## Concept

### What the monolithic Guard costs

```java
protected GuardResult checkGuard(Trip trip, CancelTripTrigger t) {
    if (trip.status() == Status.COMPLETED || trip.status() == Status.CANCELLED) {
        return GuardResult.fail("NOT_CANCELLABLE", "trip already finished");
    }
    if (!t.actorId().equals(trip.riderId()) && !t.actorId().equals(trip.driverId())
            && !permissions.isSupport(t.actorId())) {
        return GuardResult.fail("NOT_AUTHORIZED", "actor may not cancel this trip");
    }
    if (trip.status() == Status.DRIVER_ASSIGNED) {
        Duration since = Duration.between(trip.assignedAt(), clock.instant());
        if (since.compareTo(policy.freeWindow(trip.cityCode())) > 0 && !t.feeAccepted()) {
            return GuardResult.fail("FEE_NOT_ACCEPTED", "cancellation fee must be accepted");
        }
    }
    if (paymentService.hasInFlightAuthorization(trip.id()) && !t.forceVoid()) {
        return GuardResult.fail("PAYMENT_IN_FLIGHT", "an authorization is pending");
    }
    // ... four more
}
```

This works. It also has five specific defects that compound as the list grows past four checks.

**Untestable in isolation.** Testing the fee rule requires constructing a Trip that passes the Status check and the authorization check first. Every test of check *n* depends on checks 1 through *n*−1, so the test suite's setup cost grows quadratically.

**Unreusable.** The authorization check is identical for `cancelTrip`, `completeTrip`, and `revertTrip`. Here it is copied three times, and the day support-agent permissions change, two of the three copies get updated.

**Unreorderable.** Order matters: an unauthorized caller should get `NOT_AUTHORIZED`, not `PAYMENT_IN_FLIGHT`, because the second leaks information about a trip the caller has no right to see. The order is implicit in the code layout and impossible to assert on.

**Uninspectable.** "Why can't I cancel?" needs an answer before the user tries. A monolithic method can only be run, not enumerated; there is no way to ask "which checks would fail right now?" without executing the whole Transition.

**Unconfigurable.** If one market requires an extra compliance check, the method grows a conditional that every other market pays to read.

### The chain

```mermaid
flowchart TD
    T["Trigger: cancelTrip"] --> L1["1. StatusCancellableLink<br/>status in REQUESTED, DRIVER_ASSIGNED"]
    L1 -->|pass| L2["2. ActorAuthorizedLink<br/>rider, driver, or support"]
    L1 -->|"fail: NOT_CANCELLABLE"| X[Reject]
    L2 -->|pass| L3["3. CancellationWindowLink<br/>free window or fee accepted"]
    L2 -->|"fail: NOT_AUTHORIZED"| X
    L3 -->|pass| L4["4. PaymentNotInFlightLink"]
    L3 -->|"fail: FEE_NOT_ACCEPTED"| X
    L4 -->|pass| L5["5. AccountStandingLink"]
    L4 -->|"fail: PAYMENT_IN_FLIGHT"| X
    L5 -->|pass| OK["Guard passes:<br/>proceed to exit Actions"]
    L5 -->|"fail: ACCOUNT_SUSPENDED"| X
```

Each link answers one question, knows nothing about its neighbours, and returns pass or a coded failure. The chain evaluates in order and stops at the first failure.

### Ordering is a design decision, not an accident

Once order is explicit, it can be chosen deliberately. Three ordering principles, applied in this priority:

**Cheap before expensive.** A Status check is a field comparison; the payment check is a network call. Ordering cheap-first means the common rejection costs nothing. This is the same reasoning as short-circuit boolean evaluation, made explicit.

**Authorization before information disclosure.** Any failure message reveals something. `PAYMENT_IN_FLIGHT` tells the caller a payment exists on this trip. Authorization must precede every check whose failure message leaks state, or the Guard becomes an information-disclosure vector — a real finding in security reviews of workflow APIs.

**Specific before generic.** The most actionable message should win. If both `FEE_NOT_ACCEPTED` and `ACCOUNT_SUSPENDED` hold, the fee message is the one the user can act on, so it comes first — unless the account suspension is the actual blocker, in which case the order encodes a product decision. Either way, the decision is now visible in one list instead of buried in nesting.

### Short-circuit versus collect-all

Two evaluation modes, both needed, for different callers.

**Short-circuit** is correct when executing a Transition. The first failure rejects; evaluating the rest wastes network calls and risks side effects.

**Collect-all** is correct when answering "what can I do with this Context?" — the query that drives a UI's enabled/disabled buttons and the "why is this greyed out?" tooltip. A UI needs every failing reason, not the first.

```mermaid
stateDiagram-v2
    [*] --> Requested
    Requested --> DriverAssigned : assignDriver [chain: driverAvailable, driverNotSuspended, vehicleValid]
    Requested --> Cancelled : cancelTrip [chain: statusCancellable, actorAuthorized]
    DriverAssigned --> InProgress : startTrip [chain: actorIsDriver, withinPickupRadius, riderConfirmed]
    DriverAssigned --> Cancelled : cancelTrip [chain: statusCancellable, actorAuthorized, feeAccepted, noPaymentInFlight]
    InProgress --> Completed : completeTrip [chain: actorIsDriver, atDropoff, meterStopped]
    Completed --> [*]
    Cancelled --> [*]
```

Note that `cancelTrip` has a different chain depending on the source Status: cancelling from `REQUESTED` skips the fee and payment links entirely because no driver was assigned and no authorization exists. Chains are per (source Status, Trigger) pair, not per Trigger — which is exactly the granularity the state diagram already has.

### Chain of Responsibility versus Specification versus filter chain

Three related shapes, easily confused.

**Chain of Responsibility** here is a *linear, ordered, short-circuiting* sequence, each link producing a coded failure. It is the right shape when order matters and failures need distinct reason codes.

**Specification** ([Specification Pattern](../10-specification-pattern/README.md)) is a *composable boolean tree* — AND, OR, NOT over predicates. It is the right shape when the logic itself is compositional ("(A and B) or (C and not D)"), which a linear chain cannot express.

**A servlet-style filter chain** wraps and can modify the request. Guards must not modify anything; a link that mutates the Context has become an Action running before the Guard passed, which is the ordering violation [Template Method Pattern](../03-template-method-pattern/README.md) exists to prevent.

The practical relationship: a chain is the degenerate case of a Specification tree where the operator is always AND and evaluation is ordered. Start with a chain; move to Specification when a genuine OR appears.

### Link purity

One non-negotiable rule: a link is a pure predicate over the Context, the Trigger, and injected read-only queries. It may read, including over the network. It must not write, publish, or mutate.

The reason is that a chain is partially evaluated by construction — links after the failure never run. A link that wrote something leaves the system half-modified for a Transition that was then rejected, with no rollback path (the Guard runs before the transaction's meaningful work in some designs, and rejections do not roll back reads). Purity is also what makes the collect-all mode safe: running all eight links to build a UI response must be free of consequences.

## Model / Design

```mermaid
classDiagram
    class GuardLink~C, T~ {
        <<interface>>
        +String code()
        +int order()
        +boolean appliesTo(Status from, String trigger)
        +GuardResult evaluate(C ctx, T trigger)
    }
    class GuardChain~C, T~ {
        -List~GuardLink~ links
        +GuardResult evaluate(C, T)
        +List~GuardResult~ evaluateAll(C, T)
    }
    class StatusCancellableLink
    class ActorAuthorizedLink
    class CancellationWindowLink
    class PaymentNotInFlightLink
    class AccountStandingLink
    GuardChain --> GuardLink : ordered, short-circuits
    GuardLink <|.. StatusCancellableLink
    GuardLink <|.. ActorAuthorizedLink
    GuardLink <|.. CancellationWindowLink
    GuardLink <|.. PaymentNotInFlightLink
    GuardLink <|.. AccountStandingLink
```

`appliesTo(Status from, String trigger)` is what lets one link serve multiple Transitions while keeping the chain per (Status, Trigger). `ActorAuthorizedLink` applies to every Trigger; `CancellationWindowLink` applies only to `cancelTrip` from `DRIVER_ASSIGNED`.

`order()` returns an explicit integer rather than relying on bean-definition order or class name sorting. Implicit ordering is the defect that the pattern was adopted to remove; reintroducing it via component-scan order defeats the purpose.

## Code

```java
package com.handbook.statemachine.guard;

public interface GuardLink<C extends StatefulContext, T extends Trigger> {

    /** Stable failure code, surfaced to API clients. */
    String code();

    /** Explicit position. Cheap checks low, network checks high, authorization before disclosure. */
    int order();

    /** Which (source Status, Trigger) pairs this link participates in. */
    boolean appliesTo(Status from, String triggerName);

    /** Pure: may read, must never write, publish, or mutate. */
    GuardResult evaluate(C ctx, T trigger);
}

public record GuardResult(boolean passed, String code, String message, Map<String, Object> detail) {
    public static GuardResult pass() { return new GuardResult(true, null, null, Map.of()); }
    public static GuardResult fail(String code, String message) {
        return new GuardResult(false, code, message, Map.of());
    }
    public static GuardResult fail(String code, String message, Map<String, Object> detail) {
        return new GuardResult(false, code, message, detail);
    }
    public boolean failed() { return !passed; }
}
```

Four links from the cancellation chain, each small enough to test with no setup beyond its own inputs.

```java
@Component
class StatusCancellableLink implements GuardLink<Trip, CancelTripTrigger> {
    private static final Set<Status> CANCELLABLE = Set.of(Status.REQUESTED, Status.DRIVER_ASSIGNED);

    @Override public String code() { return "NOT_CANCELLABLE"; }
    @Override public int order() { return 10; }                       // cheapest, and no disclosure
    @Override public boolean appliesTo(Status from, String trigger) { return "cancelTrip".equals(trigger); }

    @Override public GuardResult evaluate(Trip trip, CancelTripTrigger t) {
        return CANCELLABLE.contains(trip.status())
                ? GuardResult.pass()
                : GuardResult.fail(code(), "trip in status " + trip.status() + " cannot be cancelled");
    }
}

@Component
class ActorAuthorizedLink implements GuardLink<Trip, CancelTripTrigger> {
    private final PermissionChecker permissions;

    @Override public String code() { return "NOT_AUTHORIZED"; }
    @Override public int order() { return 20; }                       // before ANY disclosing check
    @Override public boolean appliesTo(Status from, String trigger) { return true; }

    @Override public GuardResult evaluate(Trip trip, CancelTripTrigger t) {
        String actor = t.actorId();
        boolean allowed = actor.equals(trip.riderId())
                || actor.equals(trip.driverId())
                || permissions.hasRole(actor, "SUPPORT_AGENT");
        return allowed ? GuardResult.pass()
                       : GuardResult.fail(code(), "actor is not a party to this trip");
    }
}

@Component
class CancellationWindowLink implements GuardLink<Trip, CancelTripTrigger> {
    private final CancellationPolicy policy;      // Strategy, per Chapter 2
    private final Clock clock;

    @Override public String code() { return "FEE_NOT_ACCEPTED"; }
    @Override public int order() { return 30; }
    @Override public boolean appliesTo(Status from, String trigger) {
        return "cancelTrip".equals(trigger) && from == Status.DRIVER_ASSIGNED;
    }

    @Override public GuardResult evaluate(Trip trip, CancelTripTrigger t) {
        Duration elapsed = Duration.between(trip.assignedAt(), clock.instant());
        Duration free = policy.freeWindow(trip.cityCode());
        if (elapsed.compareTo(free) <= 0 || t.feeAccepted()) return GuardResult.pass();
        Money fee = policy.feeFor(trip, t.actor());
        // Detail travels to the client so the UI can render "Cancel for $5.00?"
        return GuardResult.fail(code(), "cancellation fee applies and was not accepted",
                Map.of("feeAmount", fee.amount(), "currency", fee.currency(),
                       "freeWindowSeconds", free.toSeconds()));
    }
}

@Component
class PaymentNotInFlightLink implements GuardLink<Trip, CancelTripTrigger> {
    private final PaymentQuery payments;          // read-only query, no side effects

    @Override public String code() { return "PAYMENT_IN_FLIGHT"; }
    @Override public int order() { return 90; }                       // network call, so last
    @Override public boolean appliesTo(Status from, String trigger) {
        return "cancelTrip".equals(trigger) && from == Status.DRIVER_ASSIGNED;
    }

    @Override public GuardResult evaluate(Trip trip, CancelTripTrigger t) {
        return payments.hasInFlightAuthorization(trip.id()) && !t.forceVoid()
                ? GuardResult.fail(code(), "an authorization is pending; retry after it settles")
                : GuardResult.pass();
    }
}
```

The chain itself. Spring injects every applicable link; the chain sorts by `order()` and filters by `appliesTo`.

```java
@Component
public class GuardChain<C extends StatefulContext, T extends Trigger> {

    private final List<GuardLink<C, T>> links;

    public GuardChain(List<GuardLink<C, T>> links) {
        this.links = links.stream()
                .sorted(comparingInt(GuardLink::order))
                .toList();
        assertNoDuplicateOrders(this.links);      // ambiguous order is a startup failure
    }

    /** Execution mode: stop at the first failure. */
    public GuardResult evaluate(C ctx, T trigger) {
        for (GuardLink<C, T> link : applicable(ctx, trigger)) {
            GuardResult r = link.evaluate(ctx, trigger);
            if (r.failed()) return r;
        }
        return GuardResult.pass();
    }

    /** Inspection mode: run everything, for "why is this button disabled?" */
    public List<GuardResult> evaluateAll(C ctx, T trigger) {
        return applicable(ctx, trigger).stream()
                .map(link -> link.evaluate(ctx, trigger))
                .filter(GuardResult::failed)
                .toList();
    }

    private List<GuardLink<C, T>> applicable(C ctx, T trigger) {
        return links.stream()
                .filter(l -> l.appliesTo(ctx.status(), trigger.name()))
                .toList();
    }

    private static void assertNoDuplicateOrders(List<? extends GuardLink<?, ?>> links) {
        Map<Integer, List<String>> byOrder = links.stream()
                .collect(groupingBy(GuardLink::order, mapping(GuardLink::code, toList())));
        byOrder.forEach((order, codes) -> {
            if (codes.size() > 1) {
                throw new IllegalStateException(
                        "ambiguous guard order " + order + " shared by " + codes);
            }
        });
    }
}
```

`assertNoDuplicateOrders` fails at startup rather than producing nondeterministic evaluation order. Two links with `order() == 20` would be sorted arbitrarily, and the resulting error code would vary between deploys — a bug that is nearly impossible to reproduce.

Plugging into the Transition pipeline is one line, which is the point:

```java
@Component
public class CancelTripTransition extends TransitionTemplate<Trip, CancelTripTrigger> {

    private final GuardChain<Trip, CancelTripTrigger> chain;

    @Override protected Set<Status> permittedFrom() {
        return Set.of(Status.REQUESTED, Status.DRIVER_ASSIGNED);
    }
    @Override protected Status targetState(Trip trip, CancelTripTrigger t) { return Status.CANCELLED; }

    @Override protected GuardResult checkGuard(Trip trip, CancelTripTrigger t) {
        return chain.evaluate(trip, t);
    }
}
```

And the inspection endpoint the collect-all mode exists for:

```java
@GetMapping("/trips/{tripId}/available-actions")
List<ActionAvailability> availableActions(@PathVariable UUID tripId, Principal principal) {
    Trip trip = trips.require(tripId);
    return registry.triggersFor(trip.status()).stream()
            .map(triggerName -> {
                List<GuardResult> failures = chainFor(triggerName)
                        .evaluateAll(trip, probeTrigger(triggerName, principal));
                return new ActionAvailability(triggerName, failures.isEmpty(), failures);
            })
            .toList();
}
```

This endpoint is only implementable because links are pure. If `PaymentNotInFlightLink` had a side effect, rendering a screen would cause it.

## Database

Chain configuration is data when markets differ, and the failure history is worth persisting for product analysis.

```sql
-- Per-market chain composition. Absent a row, the code's default order() applies.
CREATE TABLE guard_chain_config (
    id            UUID        PRIMARY KEY,
    context_type  VARCHAR(32) NOT NULL,
    from_status   VARCHAR(32) NOT NULL,
    trigger_name  VARCHAR(64) NOT NULL,
    link_code     VARCHAR(64) NOT NULL,
    eval_order    INT         NOT NULL,
    enabled       BOOLEAN     NOT NULL DEFAULT TRUE,
    market_code   VARCHAR(8)  NOT NULL DEFAULT 'GLOBAL',
    version       BIGINT      NOT NULL DEFAULT 0
);

-- One position per link within a chain, and no two links sharing a position.
CREATE UNIQUE INDEX idx_guard_chain_link
    ON guard_chain_config (context_type, from_status, trigger_name, market_code, link_code);
CREATE UNIQUE INDEX idx_guard_chain_order
    ON guard_chain_config (context_type, from_status, trigger_name, market_code, eval_order)
    WHERE enabled;

CREATE TABLE guard_violations (
    id           UUID        PRIMARY KEY,
    context_id   UUID        NOT NULL,
    context_type VARCHAR(32) NOT NULL,
    from_status  VARCHAR(32) NOT NULL,
    trigger_name VARCHAR(64) NOT NULL,
    link_code    VARCHAR(64) NOT NULL,
    actor_id     VARCHAR(64),
    detail       JSONB       NOT NULL DEFAULT '{}'::jsonb,
    occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now()
) PARTITION BY RANGE (occurred_at);

CREATE TABLE guard_violations_2026_08 PARTITION OF guard_violations
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

CREATE INDEX idx_guard_violations_link ON guard_violations (link_code, occurred_at DESC);
CREATE INDEX idx_guard_violations_context ON guard_violations (context_id, occurred_at DESC);
```

`guard_violations` is separate from `transition_log`. The log records that a Transition attempt was rejected; this table records *which link* rejected it and with what detail, at a volume high enough to justify partitioning. The two most valuable queries it enables:

```sql
-- Which link blocks users most? Often reveals a policy that is too strict
-- rather than users behaving badly.
SELECT link_code, count(*) AS blocks, count(DISTINCT context_id) AS contexts
FROM guard_violations
WHERE trigger_name = 'cancelTrip' AND occurred_at > now() - INTERVAL '7 days'
GROUP BY link_code
ORDER BY blocks DESC;

-- Users who retried after a specific block: measures how actionable the error message is.
SELECT v.actor_id, count(*) AS retries
FROM guard_violations v
WHERE v.link_code = 'FEE_NOT_ACCEPTED'
  AND v.occurred_at > now() - INTERVAL '1 day'
GROUP BY v.actor_id
HAVING count(*) > 3;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Guard structure | One method with nested `if`s | Ordered chain of links | Chain beyond ~3 checks; below that the method is clearer |
| Evaluation | Short-circuit | Collect all failures | Both, as two methods: short-circuit to execute, collect-all to inspect |
| Ordering source | Bean-definition or class-name order | Explicit `order()` integer | Explicit, with a startup assertion against duplicates |
| Link scope | One link per Transition | Links shared via `appliesTo` | Shared — authorization and Status checks recur across every Trigger |
| Link purity | May perform side effects | Read-only predicate | Read-only, absolutely; partial evaluation makes side effects unrecoverable |
| Chain composition | Hardcoded in code | Config table per market | Code default with optional config override; fully dynamic chains are hard to reason about |
| Failure signalling | Boolean | Coded `GuardResult` with detail map | Coded with detail; "false" cannot render "Cancel for $5.00?" |
| Failure recording | Only in the Transition Log | Dedicated partitioned `guard_violations` | Dedicated table; volume and query patterns differ from the log's |
| Compositional logic | Longer chain | Specification tree | Chain for AND-only, ordered logic; Specification once OR or NOT appears |

### Where not to use it

- **Two or three checks.** A chain of two links is more machinery than a method with two `if`s, and the indirection costs more than it saves.
- **Genuinely compositional conditions.** "Either the rider is premium, or the trip is under 2 km and the driver has not moved" is a boolean tree. Forcing it into a linear chain produces links with names like `PremiumOrShortTripLink`, which is the tree flattened badly. Use [Specification Pattern](../10-specification-pattern/README.md).
- **Where the checks are interdependent.** If check 4 needs a value computed by check 2, they are one check, or a preceding computation step, not two links. Passing state between links via a mutable context object reintroduces the coupling the pattern removed.
- **Performance-critical inner loops.** Per-evaluation stream filtering and sorting is fine at API request rates and wasteful at per-frame or per-tick rates. An embedded controller's tick loop should not build a chain 50 times a second; precompute the applicable list once.
- **Anything mutating.** A "link" that reserves inventory or holds funds is an Action. Guards decide; Actions do.

## Interview Angle

- The trigger for this pattern in an interview is the interviewer stacking preconditions: "also check the rider isn't suspended… also check no payment is pending." Continuing to add `if`s while the list grows is the weak path; naming the chain and its ordering rules is the strong one.
- Ordering authorization before any check whose failure message reveals state is a genuine security point and is rarely volunteered. It reliably impresses.
- The two evaluation modes — short-circuit to execute, collect-all to render a UI — answer the very common follow-up "how does the client know which buttons to show?" without inventing a parallel rules engine.
- Insisting that links are pure, with the partial-evaluation argument for why, distinguishes design thinking from pattern recall.
- A common wrong answer is a mutable context object threaded through the links so each can stash results for the next. Point out that this makes links order-dependent again and untestable in isolation, which is the entire problem being solved.

## Key Takeaways

- Decompose a multi-condition Guard into ordered, independently testable links, each returning a specific failure code rather than a bare boolean.
- Order links deliberately: cheap before expensive, authorization before any check whose failure message discloses state, most actionable message first.
- Make order an explicit integer and fail at startup on duplicates; implicit ordering via component scanning is the defect the pattern was adopted to fix.
- Provide two evaluation modes: short-circuit for executing a Transition, collect-all for answering "what can I do with this Context right now?"
- Links must be pure read-only predicates. A chain is partially evaluated by construction, so a link with side effects leaves the system half-modified for a rejected Transition.
- Record which link blocked which attempt in a partitioned `guard_violations` table; the resulting "most-blocking link" query often reveals over-strict policy rather than user error.
- A chain is the AND-only, ordered special case of a Specification tree — graduate to [Specification Pattern](../10-specification-pattern/README.md) when a real OR appears.
