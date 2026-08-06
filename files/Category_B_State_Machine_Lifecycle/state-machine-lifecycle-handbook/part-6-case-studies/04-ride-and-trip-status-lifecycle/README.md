# Ride and Trip Status Lifecycle

> A mostly-linear lifecycle whose Triggers arrive from two independent mobile clients over unreliable networks, so the design problem is less "what are the States" than "which of these events do I believe."

**Depends on:** [Part II — State Machines Consolidated](../../part-2-domain-model/12-state-machines-consolidated/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [Part III — Event-Driven State Transitions](../../part-3-architecture/04-event-driven-state-transitions/README.md), [Part IV — Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md), [Part V — Strategy Pattern](../../part-5-design-patterns/02-strategy-pattern/README.md)
**Used by:** [Order Lifecycle (E-Commerce)](../05-order-lifecycle-ecommerce/README.md)

## Core Idea

The trip lifecycle looks like the order lifecycle from [State Machines Consolidated](../../part-2-domain-model/12-state-machines-consolidated/README.md) — forward through a sequence, with cancellation reachable from most non-terminal States — and shares its Guard-heavy shape. What makes it a distinct case study is the Trigger source: every Transition is requested by a phone in a moving vehicle, so events arrive late, duplicated, out of order, and occasionally from a client whose view of the trip is thirty seconds stale. The machine must be correct anyway, and it must reach a Terminal State even when both humans stop cooperating.

## Concept

### The lifecycle

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip [riderVerified && !riderHasActiveTrip] / publishToMatching, armTimer(matchTimeout 90s)

    Requested --> DriverAssigned : assignDriver [driverAvailable && driverWithinRadius && !driverHasActiveTrip] / holdDriver, notifyRider, armTimer(arrivalTimeout 12m)
    Requested --> Cancelled : riderCancel / releaseNothing, recordCancellation
    Requested --> Expired : matchTimeout [noDriverFound] / notifyRider, refundNothing

    DriverAssigned --> DriverArrived : driverAtPickup [withinGeofence(pickup, 100m)] / notifyRider, armTimer(waitTimeout 5m)
    DriverAssigned --> Requested : driverCancel [reassignmentAllowed && attempts < 3] / releaseDriver, penalizeDriver, republishToMatching
    DriverAssigned --> Cancelled : driverCancel [attempts >= 3] / releaseDriver, notifyRider
    DriverAssigned --> Cancelled : riderCancel [!withinFreeCancelWindow] / releaseDriver, chargeCancellationFee
    DriverAssigned --> Cancelled : riderCancel [withinFreeCancelWindow] / releaseDriver
    DriverAssigned --> Cancelled : arrivalTimeout / releaseDriver, penalizeDriver, notifyRider

    DriverArrived --> InProgress : startTrip [riderPresent or driverConfirmsPickup] / cancelWaitTimeout, startFareMeter
    DriverArrived --> Cancelled : riderNoShow [waitTimeout elapsed] / releaseDriver, chargeNoShowFee
    DriverArrived --> Cancelled : riderCancel / releaseDriver, chargeCancellationFee

    InProgress --> Completed : completeTrip [atOrNearDropoff or driverOverride] / calculateFare, capturePayment, releaseDriver, requestRating
    InProgress --> Cancelled : riderCancel [safetyIncident] / calculatePartialFare, releaseDriver, openSafetyCase
    InProgress --> Abandoned : progressTimeout [noLocationUpdateFor 30m] / calculateEstimatedFare, releaseDriver, openSupportCase

    Abandoned --> Completed : supportResolved [fareAgreed] / capturePayment
    Abandoned --> Cancelled : supportResolved [tripVoided] / voidAuthorization

    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Four States in that diagram are absent from the seed model, and each earns its place by making an otherwise-unrepresentable situation representable.

`DriverArrived` separates "a driver is coming" from "a driver is waiting", and the separation is load-bearing because the two have completely different timers, different cancellation economics, and different notifications. Without it, the wait-timeout that produces a no-show fee has to be implemented as a timestamp comparison inside the `DriverAssigned` handler, which is exactly the implicit-State modelling [Explicit vs Implicit Modeling](../../part-3-architecture/03-explicit-vs-implicit-modeling/README.md) argues against.

`Expired` is distinct from `Cancelled` because nobody cancelled. Collapsing them destroys the metric that matters most to a marketplace — unmatched demand — and gives support agents a `Cancelled` trip that neither party cancelled.

`Abandoned` is the trip-shaped counterpart of the ATM's `Unknown`: the trip started, location updates stopped, and the system cannot determine whether the rider arrived. It is settled by a support process, not by a Guard. Every long-running lifecycle driven by client heartbeats needs this State, and designs without it either leave trips `InProgress` forever (which corrupts every driver-utilization metric and holds the driver's supply capacity) or auto-complete them (which charges riders for trips that may not have happened).

The `DriverAssigned → Requested` edge is the cycle. It is the one place this lifecycle is not linear, and it is where most of the interesting design lives.

### The reassignment cycle, and the counter that stops it

When an assigned driver cancels, the trip returns to `Requested` for rematching. That is a cycle back to an earlier State, and cycles in an otherwise-linear lifecycle need three things the forward edges do not.

**A bound.** `[attempts < 3]` prevents an infinite reassignment loop when a rider is in a location every driver rejects. The attempt count is Context data on the trip, incremented by the cycling Transition, and the third failure routes to `Cancelled` instead. Without the bound, a trip can cycle indefinitely, and each cycle costs a driver hold and a notification.

**Actions that undo the previous entry's Actions.** Entering `DriverAssigned` holds a driver; the cycle back must release that driver, or driver supply leaks one unit per reassignment. This is the general obligation from [Action](../../part-2-domain-model/07-action/README.md): a cycle is only safe if the entry Actions of the States it re-enters are idempotent *and* the exit Actions genuinely release everything entry acquired. A useful audit is to list every resource acquired on entry to a State inside a cycle and confirm each has a release on every outgoing edge.

**A distinguishable history.** `Requested` reached for the first time and `Requested` reached after two failed assignments are the same State with very different context. The `status` column cannot tell them apart, and it should not try — that is what the [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md) is for, plus an `assignment_attempts` counter for the Guard. Adding `RequestedAfterDriverCancel` as a distinct State is the State explosion this book warns about repeatedly; the correct move is data plus history.

```mermaid
sequenceDiagram
    autonumber
    participant D1 as Driver 1 app
    participant TS as TripService
    participant M as Matching service
    participant R as Rider app
    participant D2 as Driver 2 app

    Note over TS: Trip 42: DRIVER_ASSIGNED, driver=D1, attempts=1
    D1->>TS: driverCancel(tripId=42, reason=TOO_FAR)
    TS->>TS: Guard [reassignmentAllowed && attempts < 3] -> pass
    TS->>M: releaseDriver(D1)  — supply returns to the pool
    TS->>D1: penalizeDriver(acceptanceRate--)
    TS->>TS: DRIVER_ASSIGNED -> REQUESTED, attempts = 2
    TS->>M: republish(trip 42, excludeDrivers=[D1])
    TS->>R: notify("finding you another driver")
    Note over TS: arrivalTimeout cancelled;<br/>matchTimeout re-armed for the new search
    M->>TS: assignDriver(trip 42, D2)
    TS->>TS: REQUESTED -> DRIVER_ASSIGNED, attempts = 2
    TS->>R: notify(driver D2, ETA 4 min)
```

`excludeDrivers=[D1]` is a small detail with a large effect: without it the matcher may reassign the same driver who just cancelled, producing an immediate second cancellation and burning one of the three attempts for nothing. Cycles need to carry forward what was already tried.

The driver-matching side of this — how a driver is chosen, how supply is held, how a hold expires — is a resource-allocation problem rather than a lifecycle problem, and it is the subject of the sibling handbook: see [Category A — Allocation](../../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-2-domain-model/04-allocation/README.md) and [Category A — Concurrency and Double Booking](../../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-4-distributed-systems/01-concurrency-and-double-booking/README.md). The clean boundary is that matching *proposes* a driver and the trip machine *accepts or rejects* via a Guard; the trip machine never searches, and the matcher never sets trip status.

### Cancellation: one Trigger, seven Transitions

The seed model's `cancel()` checks that the trip is not completed and otherwise sets `CANCELLED`. Real cancellation is the most Guard-dense part of the machine, because who cancelled, when, and from which State determine the money.

| Origin State | Actor | Guard | Fee | Driver compensation |
|---|---|---|---|---|
| `Requested` | rider | — | none | none (no driver held) |
| `DriverAssigned` | rider | `[withinFreeCancelWindow]` (≤ 2 min since assignment) | none | none |
| `DriverAssigned` | rider | `[!withinFreeCancelWindow]` | cancellation fee | partial payout |
| `DriverAssigned` | driver | `[attempts < 3]` | none | acceptance-rate penalty |
| `DriverArrived` | rider | — | cancellation fee | payout |
| `DriverArrived` | system | `[waitTimeout elapsed]` → no-show | no-show fee | full payout |
| `InProgress` | rider | `[safetyIncident]` | partial fare | fare-based payout |

Seven rows, one Trigger name per actor. This is the pattern [Transition](../../part-2-domain-model/04-transition/README.md) describes as "one Trigger, several Transitions, disambiguated by origin State and Guard", and the reason to keep the Trigger name singular is that the client's contract stays simple: the rider app calls `cancel`, and the server decides the consequences. Pushing the decision to the client — `cancelFree` versus `cancelWithFee` — puts fee policy in an app release, which is unshippable.

`InProgress → Cancelled` is the edge that looks wrong and is right. A trip in progress with a safety incident must be terminable immediately, and the fare must reflect distance actually travelled. Designs that make `InProgress → Completed` the only exit force safety cancellations to be modelled as completions with a zero fare, which corrupts both the trip-completion metric and the safety audit trail.

### Fare calculation as an Action, with a pluggable Strategy

Fare is computed exactly once, on the Transition into `Completed`, as an Action. That placement is the design decision, and it has three consequences worth naming.

Fare is not computed in `InProgress`, because a fare that updates continuously is a value that can be read mid-trip and disputed. It is not computed on entry to a `Settling` State either, because that would introduce a State whose only purpose is to hold a computation — a State with no distinct legal Trigger set, which fails the test from [State](../../part-2-domain-model/03-state/README.md).

The calculation itself varies by city, product tier, promotion, and time of day, which is the textbook case for [Strategy](../../part-5-design-patterns/02-strategy-pattern/README.md):

```java
package com.handbook.statemachine.trip;

public interface PricingStrategy {
    Fare calculate(TripSnapshot trip);
    String name();
}

@Component
public class DistanceTimePricing implements PricingStrategy {
    public Fare calculate(TripSnapshot t) {
        var money = t.tariff().baseFare()
                .plus(t.tariff().perKm().times(t.distanceKm()))
                .plus(t.tariff().perMinute().times(t.durationMinutes()))
                .plus(t.tariff().waitingCharge().times(t.waitingMinutes()))
                .plus(t.tolls());
        var surged = money.times(t.surgeMultiplier());
        return new Fare(surged.atLeast(t.tariff().minimumFare()), breakdownOf(t), name());
    }
    public String name() { return "DISTANCE_TIME"; }
}
// UpfrontQuotedPricing — honours the quote given at request time; absorbs route variance
// PerSecondPricing      — some regulated markets require it
// FlatRatePricing        — airport routes
// SubscriptionPricing    — capped fare for pass holders
```

The strategy is selected at *request* time and pinned to the trip, not selected at completion time. This matters: a rider quoted an upfront fare under one strategy must not be billed under another because a config flag flipped mid-trip. Pinning the strategy identifier on the trip row makes the pricing decision auditable and reproducible, which is what a billing dispute requires.

The follow-up "how would you recalculate fare if the actual route deviates from the estimate" has a specific answer under upfront pricing. The quote is honoured within a tolerance band — say ±20% of quoted distance — and outside it the trip is repriced on actuals with the reason recorded. That tolerance is a Guard on which pricing path the completion Action takes:

```java
Fare fare = switch (trip.pricingMode()) {
    case UPFRONT -> {
        var quoted = trip.quote();
        boolean withinBand = t.distanceKm() <= quoted.distanceKm() * 1.20
                          && t.durationMinutes() <= quoted.durationMinutes() * 1.30;
        yield withinBand
            ? quoted.asFare()                                   // honour the quote
            : repricing.calculate(t).withReason("ROUTE_DEVIATION");
    }
    case METERED -> metered.calculate(t);
};
```

Payment capture is a separate Action from fare calculation, and it is the one that can fail. Calculating a fare is local and deterministic; capturing it involves a payment processor. The trip therefore reaches `Completed` when the ride ends and the fare is known, and payment settlement runs as its own small lifecycle afterward — a failed capture produces an outstanding balance on the rider account, not a trip stuck out of `Completed`. Blocking the trip's Terminal State on a remote payment call is a common and costly mistake: it makes the driver's next dispatch depend on a payment gateway's availability.

### Out-of-order and duplicate events

Two mobile clients, cellular networks, and background app suspension guarantee the following will all happen daily at any real scale.

**Duplicate `complete`.** The driver's app sends `completeTrip`, the response is lost, the app retries. Without dedup, the fare is calculated twice and the rider is charged twice. As [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) notes, `complete` occurs at most once in any legal path through this machine, so `(tripId, COMPLETE)` is a sound natural idempotency key requiring no client cooperation. The second request finds the trip already `Completed` and returns the stored result — a `200` with the same fare, not a `409`.

`assignDriver` is the opposite case: it can legitimately fire several times because of the reassignment cycle, so it needs a client-supplied key (the matcher's assignment id). Applying the natural-key shortcut there would silently drop the second, valid assignment.

**`startTrip` arriving after `completeTrip`.** The driver's phone loses signal at pickup, queues `startTrip`, regains signal at the destination, and sends both — with the start possibly arriving second. A machine that processes them in arrival order rejects `completeTrip` from `DriverArrived` and then applies `startTrip`, leaving the trip `InProgress` with the driver already gone.

The fix is the event-sequence discipline from [Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md): every client event carries a client-assigned monotonic sequence number and an event timestamp, the trip records the highest sequence applied per client, and events are ordered by sequence rather than by arrival.

```mermaid
sequenceDiagram
    autonumber
    participant DA as Driver app
    participant Q as Event ingest
    participant TS as TripService
    participant DB as PostgreSQL

    Note over DA: offline at pickup — events queued locally
    DA->>DA: queue startTrip (seq=7, t=10:02:14)
    DA->>DA: queue completeTrip (seq=8, t=10:24:51)
    Note over DA: signal returns; both flush,<br/>arriving out of order
    Q->>TS: completeTrip (seq=8)
    TS->>DB: last_driver_seq = 6; seq 8 > 7 expected
    TS->>DB: INSERT pending_events (trip 42, seq 8) — buffered, not applied
    TS-->>Q: 202 Accepted (buffered)
    Q->>TS: startTrip (seq=7)
    TS->>DB: seq 7 == expected -> apply
    TS->>DB: DRIVER_ARRIVED -> IN_PROGRESS, last_driver_seq = 7
    TS->>TS: drain buffer: seq 8 now applicable
    TS->>DB: IN_PROGRESS -> COMPLETED, last_driver_seq = 8
    Note over TS: fare uses the event timestamps (10:02:14 -> 10:24:51),<br/>not server receipt times
```

Two details in that flow are the ones that get missed. The buffer needs its own timeout — an event waiting for a predecessor that never arrives must eventually be either applied out of order or dead-lettered, because a permanently buffered `completeTrip` leaves the trip `InProgress` forever. And fare must be computed from *event* timestamps, not server receipt times, or a rider whose driver had poor signal is charged for the twenty minutes the events spent in a queue. That is the general rule for client-generated Triggers: the client's clock determines the domain facts, and the server's clock determines only the audit ordering — with sanity Guards, because a client clock can be wrong or adversarial.

**Stale-view cancellation.** A rider whose app has not refreshed presses cancel while the trip is already `InProgress`. The correct response is not a silent success and not a generic error but a rejection carrying the current State, so the app can refresh and show the truth: `409` with `{"currentStatus": "IN_PROGRESS", "version": 5, "allowedTriggers": ["completeTrip", "cancelForSafety"]}`. Returning the current State and legal Triggers on rejection is the API discipline from [API Design for Stateful Resources](../../part-3-architecture/05-api-design-for-stateful-resources/README.md), and it is what lets a mobile client self-heal instead of showing a dead-end error.

### Timers: the machine must terminate without cooperation

Every non-terminal State has a timeout, because at any point either human can put their phone in a pocket and walk away.

| State | Timer | Duration | Fires |
|---|---|---|---|
| `Requested` | `matchTimeout` | 90 s | → `Expired` |
| `DriverAssigned` | `arrivalTimeout` | 12 min | → `Cancelled`, driver penalized |
| `DriverArrived` | `waitTimeout` | 5 min | → `Cancelled` as no-show, fee charged |
| `InProgress` | `progressTimeout` | 30 min without a location update | → `Abandoned` |

The invariant this produces is worth asserting explicitly, exactly as the vending machine asserts refund reachability: **every non-Terminal State has at least one self-generated outgoing Transition.** A State without one can hold a trip forever if both clients go quiet, which holds driver supply, corrupts marketplace metrics, and produces the support ticket category every ride-hailing company has.

```java
@Test
void everyNonTerminalStateCanTerminateWithoutClientCooperation() {
    for (var state : TripState.all()) {
        if (state.terminal()) continue;
        assertThat(machine.outgoingTriggers(state))
            .as("State %s can be held forever by silent clients", state.status())
            .anyMatch(TripTrigger::timerDriven);
    }
}
```

`progressTimeout` keying off location updates rather than wall-clock duration is deliberate: a genuine two-hour intercity trip is normal, and a trip with no location update for thirty minutes is not. The Trigger should watch the signal that actually indicates abandonment.

### Why this machine stays flat

Three of these States — `DriverAssigned`, `DriverArrived`, `InProgress` — share an outgoing `riderCancel` edge and a common obligation (a driver is held and must be released), which is exactly the pattern that motivates a [Composite State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md). It is still the wrong tool here, for a specific reason: the shared edge is not actually shared. `riderCancel` from those three States produces three *different* Transitions with three different fee outcomes and three different driver payouts, so a single parent-declared edge would have to branch inside its Action — which is the branching-Action smell hierarchy is supposed to remove.

What the three States genuinely share is the release obligation, and that is enforced here by the `holdsDriverSupply()` predicate plus a machine-wide test rather than by a parent's exit Action. That is the honest trade: a Composite would enforce it structurally at the cost of a `substatus` column and a resolution algorithm, and for a four-edge obligation the predicate-plus-test is cheaper and equally reliable. The threshold from Part II — nest at four or more genuinely *identical* shared declarations — is not met, because these declarations only look identical.

## Model / Design

```mermaid
classDiagram
    class Trip {
        +UUID id
        +UUID riderId
        +UUID driverId
        +Status status
        +long version
        +int assignmentAttempts
        +String pricingStrategy
        +JSONB quote
        +Money fareMinor
        +long lastRiderSeq
        +long lastDriverSeq
        +Instant nextTimerAt
        +String timerName
        +apply(TripTrigger) TransitionResult
    }
    class TripLocation {
        +UUID tripId
        +double lat
        +double lng
        +Instant recordedAt
        +double accuracyMeters
    }
    class Fare {
        +Money totalMinor
        +JSONB breakdown
        +String strategyName
        +String repricingReason
    }
    class DriverHold {
        +UUID driverId
        +UUID tripId
        +Instant expiresAt
    }
    class CancellationRecord {
        +UUID tripId
        +String actor
        +String fromStatus
        +String reasonCode
        +Money feeMinor
        +Money driverPayoutMinor
    }
    class TransitionLogEntry {
        +UUID tripId
        +String fromStatus
        +String toStatus
        +String trigger
        +String actor
        +long sequenceNo
        +Instant eventAt
        +Instant recordedAt
    }
    Trip "1" --> "*" TripLocation
    Trip "1" --> "0..1" Fare
    Trip "1" --> "0..1" DriverHold
    Trip "1" --> "0..1" CancellationRecord
    Trip "1" --> "*" TransitionLogEntry
```

`TransitionLogEntry` carries both `eventAt` and `recordedAt` — the client's timestamp and the server's. Keeping both is what allows a support agent to distinguish "the driver arrived late" from "the driver's phone reported late", and it is a small schema decision that resolves a large fraction of disputes.

`CancellationRecord` exists as its own row rather than as fields on the trip because a cancellation has an actor, a reason, a fee, and a driver payout, and because cancellations are queried as a population ("what is our driver-cancel rate by city this week") independently of trips.

### Happy path

```mermaid
sequenceDiagram
    autonumber
    participant R as Rider app
    participant TS as TripService
    participant M as Matching service
    participant D as Driver app
    participant P as Payment service
    participant LOG as Transition Log

    R->>TS: POST /trips (pickup, dropoff, productTier)
    TS->>TS: Guard [riderVerified && !riderHasActiveTrip] -> pass
    TS->>TS: pin pricingStrategy = UPFRONT, store quote
    TS->>LOG: -> REQUESTED, actor=RIDER
    TS->>M: publish(trip 42)
    Note over TS: arm matchTimeout(90s)

    M->>TS: assignDriver(trip 42, driver 7, assignmentId=a1)
    TS->>TS: Guard [driverAvailable && withinRadius && !driverHasActiveTrip] -> pass
    TS->>LOG: REQUESTED -> DRIVER_ASSIGNED, actor=SYSTEM
    Note over TS: cancel matchTimeout, arm arrivalTimeout(12m)
    TS->>R: driver 7, ETA 4 min
    TS->>D: trip 42 assigned

    D->>TS: driverAtPickup (seq=4, geofence ok)
    TS->>LOG: DRIVER_ASSIGNED -> DRIVER_ARRIVED
    Note over TS: cancel arrivalTimeout, arm waitTimeout(5m)

    D->>TS: startTrip (seq=5)
    TS->>LOG: DRIVER_ARRIVED -> IN_PROGRESS
    Note over TS: cancel waitTimeout, arm progressTimeout(30m),<br/>re-armed on each location update

    D->>TS: completeTrip (seq=6, at dropoff)
    TS->>TS: PricingStrategy(UPFRONT): distance within band -> honour quote
    TS->>LOG: IN_PROGRESS -> COMPLETED, fare = ₹247
    TS->>M: releaseDriver(7)
    TS->>P: capture(₹247, key=trip42:FARE)  [after commit, async]
    TS->>R: receipt, rating prompt
```

Driver release happens on the Transition into `Completed`, inside the transaction, and payment capture happens after commit. That ordering is the point: driver supply returns to the marketplace immediately and unconditionally, and a payment gateway outage delays a charge rather than a dispatch.

### The failure path: duplicate completion racing a cancellation

```mermaid
sequenceDiagram
    autonumber
    participant D as Driver app
    participant R as Rider app
    participant TS as TripService
    participant DB as PostgreSQL

    Note over DB: Trip 42: IN_PROGRESS, version = 5

    D->>TS: completeTrip (key=trip42:COMPLETE)
    R->>TS: riderCancel (safetyIncident)
    TS->>DB: INSERT idempotency (trip42, COMPLETE) — claim succeeds
    TS->>DB: UPDATE trips SET status='COMPLETED', version=6<br/>WHERE id=42 AND status='IN_PROGRESS' AND version=5
    DB-->>TS: 1 row
    TS->>DB: UPDATE trips SET status='CANCELLED', version=6<br/>WHERE id=42 AND status='IN_PROGRESS' AND version=5
    DB-->>TS: 0 rows — lost the race
    TS-->>R: 409 {currentStatus: COMPLETED, version: 6,<br/>allowedTriggers: [disputeFare]}

    D->>TS: completeTrip retry (key=trip42:COMPLETE)
    TS->>DB: INSERT idempotency -> unique violation
    TS->>DB: SELECT stored_response
    TS-->>D: 200 {status: COMPLETED, fare: 24700}
    Note over TS: fare calculated once, captured once
```

Both defences are present and neither is redundant. The idempotency key stops the duplicate `completeTrip` from calculating a second fare. The conditional `UPDATE` on `(status, version)` stops the concurrent, *differently-keyed* cancellation from overwriting a completion. As [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) puts it, one mechanism handles the same intent twice and the other handles two different intents at once.

The rider's `409` carries `allowedTriggers: [disputeFare]`, which is what turns a dead-end error into a usable product: the safety concern is real and still needs a path, and that path is a dispute on a completed trip rather than a cancellation of one.

## Code

```java
package com.handbook.statemachine.trip;

public sealed interface TripState
        permits TripState.Requested, TripState.DriverAssigned, TripState.DriverArrived,
                TripState.InProgress, TripState.Completed, TripState.Cancelled,
                TripState.Expired, TripState.Abandoned {

    record Requested(int assignmentAttempts, Set<UUID> excludedDrivers, Instant requestedAt)
            implements TripState { }
    record DriverAssigned(UUID driverId, String assignmentId, int assignmentAttempts,
                          Instant assignedAt) implements TripState { }
    record DriverArrived(UUID driverId, Instant arrivedAt) implements TripState { }
    record InProgress(UUID driverId, Instant startedAt, Instant lastLocationAt)
            implements TripState { }
    record Completed(Fare fare, Instant completedAt) implements TripState { }
    record Cancelled(String actor, String reasonCode, Money feeMinor) implements TripState { }
    record Expired(Instant expiredAt) implements TripState { }
    record Abandoned(UUID supportCaseId, Money estimatedFare) implements TripState { }

    default boolean terminal() {
        return this instanceof Completed || this instanceof Cancelled || this instanceof Expired;
    }

    default boolean holdsDriverSupply() {
        return this instanceof DriverAssigned || this instanceof DriverArrived
            || this instanceof InProgress;
    }
}
```

`holdsDriverSupply()` is the predicate that makes the release obligation auditable: any Transition out of a State where it is true, into one where it is false, must carry a `releaseDriver` Action. That is checkable mechanically rather than by review:

```java
@Test
void everyTransitionThatDropsSupplyReleasesTheDriver() {
    for (var edge : machine.allEdges()) {
        if (edge.from().holdsDriverSupply() && !edge.to().holdsDriverSupply()) {
            assertThat(edge.actionNames())
                .as("edge %s -> %s leaks driver supply", edge.from().status(), edge.to().status())
                .contains("releaseDriver");
        }
    }
}
```

The cancellation logic, where all seven Transitions live:

```java
@Component
public class TripTransitionFunction {

    private final PricingStrategyRegistry pricing;
    private final CancellationPolicy policy;

    public TransitionResult apply(TripState current, TripTrigger trigger, TripView view) {
        return switch (current) {
            case TripState.Requested s      -> fromRequested(s, trigger, view);
            case TripState.DriverAssigned s -> fromDriverAssigned(s, trigger, view);
            case TripState.DriverArrived s  -> fromDriverArrived(s, trigger, view);
            case TripState.InProgress s     -> fromInProgress(s, trigger, view);
            case TripState.Abandoned s      -> fromAbandoned(s, trigger, view);
            case TripState.Completed s      -> new Rejected("TERMINAL", "Trip already completed");
            case TripState.Cancelled s      -> new Rejected("TERMINAL", "Trip already cancelled");
            case TripState.Expired s        -> new Rejected("TERMINAL", "Trip request expired");
        };
    }

    private TransitionResult fromDriverAssigned(TripState.DriverAssigned s, TripTrigger t,
                                                TripView view) {
        return switch (t) {
            case TripTrigger.DriverAtPickup dap when !view.withinGeofence(dap.location(), 100) ->
                    new Rejected("NOT_AT_PICKUP", "Driver is %dm from pickup"
                            .formatted(view.distanceToPickup(dap.location())));
            case TripTrigger.DriverAtPickup dap -> new Applied(
                    new TripState.DriverArrived(s.driverId(), dap.eventAt()),
                    List.of(ActionSpec.of("cancelTimer", "arrivalTimeout"),
                            ActionSpec.of("armTimer", "waitTimeout", Duration.ofMinutes(5)),
                            ActionSpec.of("notifyRider", "DRIVER_WAITING")));

            // The reassignment cycle, bounded by an attempt counter.
            case TripTrigger.DriverCancel dc when s.assignmentAttempts() < 3 -> new Applied(
                    new TripState.Requested(s.assignmentAttempts() + 1,
                            union(view.excludedDrivers(), s.driverId()), view.requestedAt()),
                    List.of(ActionSpec.of("releaseDriver", s.driverId()),
                            ActionSpec.of("penalizeDriver", s.driverId(), dc.reason()),
                            ActionSpec.of("cancelTimer", "arrivalTimeout"),
                            ActionSpec.of("armTimer", "matchTimeout", Duration.ofSeconds(90)),
                            ActionSpec.of("republishToMatching",
                                          union(view.excludedDrivers(), s.driverId())),
                            ActionSpec.of("notifyRider", "FINDING_ANOTHER_DRIVER")));

            case TripTrigger.DriverCancel dc -> new Applied(
                    new TripState.Cancelled("DRIVER", "REASSIGNMENT_EXHAUSTED", Money.ZERO),
                    List.of(ActionSpec.of("releaseDriver", s.driverId()),
                            ActionSpec.of("notifyRider", "NO_DRIVER_AVAILABLE"),
                            ActionSpec.of("refundAuthorization")));

            case TripTrigger.RiderCancel rc -> {
                var outcome = policy.evaluate(s, rc, view);   // fee + payout, by origin State
                yield new Applied(
                        new TripState.Cancelled("RIDER", rc.reason(), outcome.feeMinor()),
                        List.of(ActionSpec.of("releaseDriver", s.driverId()),
                                ActionSpec.of("chargeCancellationFee", outcome.feeMinor()),
                                ActionSpec.of("payDriver", outcome.driverPayoutMinor()),
                                ActionSpec.of("recordCancellation", outcome)));
            }

            case TripTrigger.ArrivalTimeout at -> new Applied(
                    new TripState.Cancelled("SYSTEM", "DRIVER_NEVER_ARRIVED", Money.ZERO),
                    List.of(ActionSpec.of("releaseDriver", s.driverId()),
                            ActionSpec.of("penalizeDriver", s.driverId(), "NO_ARRIVAL"),
                            ActionSpec.of("notifyRider", "TRIP_CANCELLED_DRIVER_ISSUE"),
                            ActionSpec.of("refundAuthorization")));

            default -> new Rejected("INVALID_TRANSITION", "Not legal in DRIVER_ASSIGNED");
        };
    }

    private TransitionResult fromInProgress(TripState.InProgress s, TripTrigger t, TripView view) {
        return switch (t) {
            case TripTrigger.LocationUpdate lu -> new Applied(
                    new TripState.InProgress(s.driverId(), s.startedAt(), lu.eventAt()),
                    List.of(ActionSpec.of("appendLocation", lu),
                            ActionSpec.of("rearmTimer", "progressTimeout")));

            case TripTrigger.CompleteTrip ct -> {
                var strategy = pricing.get(view.pinnedPricingStrategy());
                var fare = strategy.calculate(view.snapshot());
                yield new Applied(new TripState.Completed(fare, ct.eventAt()),
                        List.of(ActionSpec.of("cancelTimer", "progressTimeout"),
                                ActionSpec.of("persistFare", fare),
                                ActionSpec.of("releaseDriver", s.driverId()),
                                ActionSpec.afterCommit("capturePayment", fare.totalMinor(),
                                                       "trip:%s:FARE".formatted(view.tripId())),
                                ActionSpec.afterCommit("requestRating")));
            }

            case TripTrigger.RiderCancel rc when rc.safetyIncident() -> {
                var partial = pricing.get(view.pinnedPricingStrategy())
                                     .calculate(view.snapshot().truncatedAt(rc.eventAt()));
                yield new Applied(
                        new TripState.Cancelled("RIDER", "SAFETY_INCIDENT", partial.totalMinor()),
                        List.of(ActionSpec.of("releaseDriver", s.driverId()),
                                ActionSpec.of("persistFare", partial),
                                ActionSpec.afterCommit("openSafetyCase", rc.details())));
            }

            case TripTrigger.ProgressTimeout pt -> new Applied(
                    new TripState.Abandoned(UUID.randomUUID(),
                            pricing.get(view.pinnedPricingStrategy())
                                   .calculate(view.snapshot()).totalMinor()),
                    List.of(ActionSpec.of("releaseDriver", s.driverId()),
                            ActionSpec.afterCommit("openSupportCase", "NO_LOCATION_30M")));

            default -> new Rejected("INVALID_TRANSITION", "Not legal in IN_PROGRESS");
        };
    }
}
```

The sequencing gate that makes out-of-order events safe, applied before the transition function ever sees a Trigger:

```java
@Service
public class TripEventIngest {

    @Transactional
    public IngestResult ingest(UUID tripId, ClientEvent event) {
        var trip = trips.lockForUpdate(tripId);
        long expected = event.actor() == Actor.DRIVER
                ? trip.getLastDriverSeq() + 1
                : trip.getLastRiderSeq() + 1;

        if (event.seq() < expected) return IngestResult.duplicate();      // already applied
        if (event.seq() > expected) {                                      // gap: buffer it
            pending.save(new PendingEvent(tripId, event));
            return IngestResult.buffered(event.seq() - expected);
        }
        var result = tripService.fire(tripId, event.toTrigger());
        advanceSequence(trip, event);
        drainBuffer(tripId, event.actor());                                // apply now-contiguous events
        return IngestResult.applied(result);
    }

    /** A predecessor that never arrives must not wedge the trip. */
    @Scheduled(fixedDelay = 5_000)
    public void releaseStaleBufferedEvents() {
        for (var pe : pending.olderThan(Duration.ofSeconds(45))) {
            log.warn("applying event out of order after gap timeout: trip={} seq={}",
                     pe.tripId(), pe.seq());
            tripService.fire(pe.tripId(), pe.toTrigger());   // Guards still protect correctness
            pending.delete(pe);
        }
    }
}
```

The gap timeout is what keeps the buffer from becoming the new failure mode. Applying out of order after 45 seconds is safe because the Guards still run: a `completeTrip` applied while the trip is `DriverArrived` is rejected as an Invalid Transition and routed to support, which is a bounded, visible outcome rather than a trip silently stuck `IN_PROGRESS` for a week.

## Database

```sql
CREATE TABLE trips (
    id                    UUID PRIMARY KEY,
    rider_id              UUID NOT NULL REFERENCES riders(id),
    driver_id             UUID REFERENCES drivers(id),
    status                VARCHAR(24) NOT NULL DEFAULT 'REQUESTED',
    version               BIGINT      NOT NULL DEFAULT 0,
    assignment_attempts   INTEGER     NOT NULL DEFAULT 0 CHECK (assignment_attempts <= 3),
    excluded_driver_ids   UUID[]      NOT NULL DEFAULT '{}',
    pricing_strategy      VARCHAR(32) NOT NULL,
    quote                 JSONB,
    fare_minor            BIGINT,
    fare_breakdown        JSONB,
    repricing_reason      VARCHAR(40),
    cancellation_fee_minor BIGINT,
    last_rider_seq        BIGINT      NOT NULL DEFAULT 0,
    last_driver_seq       BIGINT      NOT NULL DEFAULT 0,
    pickup_point          GEOGRAPHY(POINT, 4326) NOT NULL,
    dropoff_point         GEOGRAPHY(POINT, 4326) NOT NULL,
    timer_name            VARCHAR(32),
    next_timer_at         TIMESTAMPTZ,
    requested_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT trip_status_valid CHECK (status IN
        ('REQUESTED','DRIVER_ASSIGNED','DRIVER_ARRIVED','IN_PROGRESS',
         'COMPLETED','CANCELLED','EXPIRED','ABANDONED')),
    -- A driver is held exactly in the supply-holding States.
    CONSTRAINT trip_driver_pairing CHECK (
        (status IN ('DRIVER_ASSIGNED','DRIVER_ARRIVED','IN_PROGRESS')) = (driver_id IS NOT NULL)
        OR status IN ('COMPLETED','CANCELLED','ABANDONED')),
    CONSTRAINT trip_fare_when_completed CHECK ((status = 'COMPLETED') = (fare_minor IS NOT NULL)),
    -- Every non-Terminal State must have a scheduled escape.
    CONSTRAINT trip_timer_when_active CHECK (
        status IN ('COMPLETED','CANCELLED','EXPIRED','ABANDONED') OR next_timer_at IS NOT NULL),
    CONSTRAINT trip_terminal_no_timer CHECK (
        status NOT IN ('COMPLETED','CANCELLED','EXPIRED') OR next_timer_at IS NULL)
);

-- One active trip per rider and per driver: the marketplace's core invariant,
-- enforced by the database rather than by a Guard that reads then writes.
CREATE UNIQUE INDEX idx_trip_one_active_per_rider ON trips (rider_id)
    WHERE status IN ('REQUESTED','DRIVER_ASSIGNED','DRIVER_ARRIVED','IN_PROGRESS');
CREATE UNIQUE INDEX idx_trip_one_active_per_driver ON trips (driver_id)
    WHERE status IN ('DRIVER_ASSIGNED','DRIVER_ARRIVED','IN_PROGRESS');

CREATE TABLE trip_transition_log (
    id            BIGSERIAL PRIMARY KEY,
    trip_id       UUID        NOT NULL REFERENCES trips(id),
    sequence_no   BIGINT      NOT NULL,
    from_status   VARCHAR(24) NOT NULL,
    to_status     VARCHAR(24) NOT NULL,
    trigger       VARCHAR(32) NOT NULL,
    actor         VARCHAR(16) NOT NULL,
    actor_id      UUID,
    payload       JSONB       NOT NULL DEFAULT '{}'::jsonb,
    event_at      TIMESTAMPTZ NOT NULL,       -- the client's clock: domain truth
    recorded_at   TIMESTAMPTZ NOT NULL DEFAULT now(),  -- the server's clock: audit order

    CONSTRAINT ttl_sequence_unique UNIQUE (trip_id, sequence_no),
    CONSTRAINT ttl_actor_valid CHECK (actor IN ('RIDER','DRIVER','SYSTEM','SUPPORT'))
) PARTITION BY RANGE (recorded_at);

CREATE TABLE trip_idempotency (
    trip_id         UUID        NOT NULL REFERENCES trips(id),
    idempotency_key VARCHAR(80) NOT NULL,
    trigger         VARCHAR(32) NOT NULL,
    stored_response JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (trip_id, idempotency_key)
);

CREATE TABLE cancellations (
    trip_id             UUID PRIMARY KEY REFERENCES trips(id),
    actor               VARCHAR(16) NOT NULL,
    from_status         VARCHAR(24) NOT NULL,
    reason_code         VARCHAR(40) NOT NULL,
    fee_minor           BIGINT      NOT NULL DEFAULT 0,
    driver_payout_minor BIGINT      NOT NULL DEFAULT 0,
    cancelled_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_trip_due_timers ON trips (next_timer_at)
    WHERE status NOT IN ('COMPLETED','CANCELLED','EXPIRED','ABANDONED');
CREATE INDEX idx_trip_rider_history ON trips (rider_id, requested_at DESC);
CREATE INDEX idx_trip_stuck ON trips (status_changed_at)
    WHERE status IN ('IN_PROGRESS','ABANDONED');
CREATE INDEX idx_ttl_by_trip ON trip_transition_log (trip_id, sequence_no);
```

The two partial unique indexes are the most valuable lines in this schema. "A driver can be on at most one trip" and "a rider can have at most one active trip" are exactly the invariants a read-then-write Guard cannot hold under concurrency, and a partial unique index enforces them absolutely at the cost of one index — which is why [Race Conditions on Concurrent Transitions](../../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md) recommends promoting uniqueness invariants into constraints wherever the State set allows it. Two matcher instances assigning the same driver to two trips simultaneously produce one success and one constraint violation, which the matcher retries against another driver.

`trip_timer_when_active` is the schema-level statement of the termination invariant: a non-Terminal trip without a scheduled timer is a trip that can be held forever by two silent phones.

```sql
-- Marketplace funnel, straight from the Transition Log. Note EXPIRED is distinguishable
-- from CANCELLED, which is the whole reason it is a separate State.
SELECT to_status, count(*) AS trips,
       round(100.0 * count(*) / sum(count(*)) OVER (), 1) AS pct
  FROM trip_transition_log
 WHERE to_status IN ('COMPLETED','CANCELLED','EXPIRED','ABANDONED')
   AND recorded_at > now() - INTERVAL '24 hours'
 GROUP BY 1 ORDER BY 2 DESC;

-- Reassignment pressure: where do drivers cancel after accepting?
SELECT payload->>'reason' AS reason, count(*) AS cancels,
       round(avg((payload->>'attemptNumber')::numeric), 2) AS avg_attempt
  FROM trip_transition_log
 WHERE trigger = 'DriverCancel' AND from_status = 'DRIVER_ASSIGNED'
   AND recorded_at > now() - INTERVAL '7 days'
 GROUP BY 1 ORDER BY 2 DESC;

-- Client clock skew: events whose own timestamp disagrees badly with receipt time.
-- Large negative values indicate a client clock ahead of the server; large positive
-- values indicate queued offline events (expected) or a client clock behind (not).
SELECT trip_id, trigger, actor,
       EXTRACT(EPOCH FROM (recorded_at - event_at)) AS lag_seconds
  FROM trip_transition_log
 WHERE recorded_at > now() - INTERVAL '1 hour'
   AND abs(EXTRACT(EPOCH FROM (recorded_at - event_at))) > 300
 ORDER BY abs(EXTRACT(EPOCH FROM (recorded_at - event_at))) DESC
 LIMIT 100;

-- Trips holding driver supply far longer than plausible: the sweeper's worklist.
SELECT t.id, t.driver_id, t.status, now() - t.status_changed_at AS held_for,
       max(l.recorded_at) AS last_location_at
  FROM trips t LEFT JOIN trip_locations l ON l.trip_id = t.id
 WHERE t.status IN ('DRIVER_ASSIGNED','DRIVER_ARRIVED','IN_PROGRESS')
 GROUP BY t.id, t.driver_id, t.status, t.status_changed_at
HAVING now() - t.status_changed_at > INTERVAL '3 hours'
 ORDER BY held_for DESC;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| `DriverArrived` | fold into `DriverAssigned` with a timestamp | a distinct State | Distinct. Different timers, different cancellation economics, different notifications — the definition of a State. |
| Unmatched requests | `Cancelled` | `Expired` | `Expired`. Nobody cancelled; conflating them destroys the unmatched-demand metric. |
| Trips that go silent mid-ride | leave `InProgress` | `Abandoned`, settled by support | `Abandoned`. Leaving them `InProgress` holds driver supply and corrupts every utilization metric. |
| Driver cancellation | terminate the trip | cycle back to `Requested`, bounded | Cycle, bounded at three attempts, carrying an exclusion list so the same driver is not re-offered. |
| Reassignment history | a `RequestedAfterCancel` State | counter plus Transition Log | Counter plus log. A State per history path is State explosion. |
| Cancellation variants | `cancelFree` / `cancelWithFee` Triggers | one `cancel` per actor, Guarded by origin State | One Trigger. Fee policy in the client means policy changes ship as app releases. |
| Safety cancellation mid-trip | model as a zero-fare completion | `InProgress → Cancelled` | Real edge. A zero-fare completion corrupts both completion metrics and the safety audit trail. |
| Fare computation point | continuously during the trip | once, as the completion Action | Once. A continuously-updating fare is a mid-trip readable number that invites disputes. |
| Pricing selection | chosen at completion | pinned at request time | Pinned. A rider must be billed under the strategy they were quoted, reproducibly. |
| Route deviation under upfront pricing | always honour the quote | honour within a tolerance band, else reprice with a recorded reason | Tolerance band. Always honouring is unbounded loss on pathological routes. |
| Payment capture | inside the completion transaction | after commit, as its own lifecycle | After commit. A gateway outage must delay a charge, never a driver's next dispatch. |
| `complete` idempotency key | client-supplied | natural `(tripId, COMPLETE)` | Natural. It occurs at most once in any legal path, so no client cooperation is needed. |
| `assignDriver` idempotency key | natural `(tripId, ASSIGN)` | client-supplied assignment id | Client-supplied. Reassignment means it fires more than once; the natural key would drop valid assignments. |
| Out-of-order client events | apply in arrival order | sequence-gate with a bounded buffer | Sequence-gate, with a gap timeout so a missing predecessor cannot wedge the trip. |
| Timestamps for fare | server receipt time | client event time | Client event time, with sanity Guards. Otherwise queued offline events inflate the fare. |
| Stale-client rejection | generic `409` | `409` carrying `currentStatus`, `version`, and `allowedTriggers` | Carry the State. It is what lets a mobile client self-heal rather than dead-end. |
| One-active-trip invariant | Guard reading then writing | partial unique index | Index. A read-then-write Guard cannot hold this under two concurrent matchers. |
| Termination guarantee | rely on clients | every non-Terminal State has a timer | Timers everywhere, asserted as a test. Both humans can go silent at any moment. |

## Interview Angle

- Ask what happens when the driver cancels after accepting. The seed answer — go back to `REQUESTED` — is only half of it; the strong answer adds the attempt bound, the driver release, the exclusion list, and the observation that a cycle must undo the entry Actions of the State it re-enters.
- Ask how a duplicate `complete` event is handled, then ask whether the same mechanism works for `assignDriver`. This is the single best probe for whether a candidate understands idempotency keys or has merely memorized the phrase: `complete` has a sound natural key and `assignDriver` does not, for a reason that comes directly from the machine's shape.
- Ask what happens if `startTrip` arrives after `completeTrip`. Candidates who process events in arrival order have designed a system that strands trips `IN_PROGRESS`. Sequence numbers plus a bounded buffer is the answer, and asking "what if the missing event never arrives" separates people who have run such a system from people who have read about one.
- Ask where fare is calculated. "Continuously" and "in a `SETTLING` state" are both weaker than "once, as the Action on the Transition into `Completed`, using a Strategy pinned at request time."
- Ask whether payment capture belongs inside the completion transaction. The reasoning that matters is that driver supply must be released unconditionally while payment can be retried — a good, concrete instance of separating transactional from after-commit Actions.
- Ask how "a driver can only be on one trip at a time" is enforced. A Guard that reads the driver's current trip is the common answer and is wrong under two concurrent matchers; a partial unique index is right and is worth recognizing as a general technique.
- Ask what stops a trip from living forever. If every non-terminal State does not have a timer, both phones going into pockets is enough to leak driver supply indefinitely.
- A strong candidate will connect the matching side to a resource-allocation problem and decline to design it inside the trip machine — the boundary being that matching proposes and the trip machine's Guard accepts.

## Key Takeaways

- Add the States that make real situations representable: `DriverArrived` (different timers and economics from `DriverAssigned`), `Expired` (nobody cancelled), and `Abandoned` (the trip went silent and only support can settle it).
- A cycle in an otherwise-linear lifecycle needs three things a forward edge does not: an attempt bound, Actions that release everything the re-entered State's entry acquired, and history carried in the Transition Log rather than in new State names.
- Keep one Trigger name per actor and let origin State plus Guard determine consequences. Seven cancellation Transitions behind one `cancel` keeps fee policy on the server, where it can change without an app release.
- Compute fare exactly once, as the Action on the Transition into `Completed`, using a pricing Strategy pinned at request time so billing is reproducible and quotes are honourable.
- Separate the Terminal State from the payment: release driver supply inside the transaction, capture payment after commit, so a gateway outage delays a charge rather than a dispatch.
- Choose idempotency keys from the machine's shape — natural `(tripId, COMPLETE)` works because completion occurs at most once, and the same shortcut is wrong for `assignDriver` because reassignment makes it repeatable.
- Sequence-gate client events with a bounded buffer and a gap timeout, and compute domain facts from client event timestamps while ordering the audit by server time.
- Promote uniqueness invariants — one active trip per rider, per driver — into partial unique indexes; a read-then-write Guard cannot hold them under concurrent matchers.
- Every non-Terminal State needs a self-generated escape, because both participants are humans holding phones that can go quiet at any moment.
- Next: [Order Lifecycle (E-Commerce)](../05-order-lifecycle-ecommerce/README.md) takes the same linear-with-cancellation shape into a domain where the Context fans out into many independently-progressing line items.

## Further Reading

- Category A — [Allocation](../../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-2-domain-model/04-allocation/README.md) and [Concurrency and Double Booking](../../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-4-distributed-systems/01-concurrency-and-double-booking/README.md) — the driver-matching half of this system, treated as the resource-allocation problem it is.
- Category E — [Ordering Guarantees](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-4-distributed-systems/04-ordering-guarantees/README.md) — the transport-level view of the out-of-order problem this chapter solves at the domain level with sequence numbers.
