# Strategy Pattern

> When behavior varies by policy rather than by current condition, which pattern applies — and why is it not State?

**Depends on:** [State Pattern](../01-state-pattern/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Transition](../../part-2-domain-model/04-transition/README.md), [Guard](../../part-2-domain-model/05-guard/README.md)
**Used by:** [Template Method Pattern](../03-template-method-pattern/README.md), [Specification Pattern](../10-specification-pattern/README.md)

## Core Idea

Strategy and State are structurally identical — an interface, several implementations, a holder that delegates — and conceptually opposite. State selects behavior by **which condition the Context is currently in**, and the Context's own Transitions change that selection. Strategy selects behavior by **which policy has been configured**, and the Context never changes the selection on its own. Confusing the two produces state machines with pricing rules baked into State classes and pricing engines that pretend surge is a State.

## Concept

### The distinguishing test

Ask two questions about the varying behavior.

**Who chooses the implementation?** If the object's own lifecycle chooses it — the Context moved to `Dispensing`, so dispensing behavior now applies — it is State. If something outside the lifecycle chooses it — configuration, a tenant setting, a feature flag, the city the trip happens in — it is Strategy.

**Does the choice change as the object progresses?** State implementations are swapped by Transitions, many times over one Context's life. A Strategy is typically bound once, at construction or at the moment of use, and the Context is indifferent to which one it got.

| | State | Strategy |
|---|---|---|
| Selected by | The Context's own Transitions | Configuration, tenant, policy, request context |
| Number of implementations active over a lifetime | Many, in sequence | Usually one |
| Implementations know about each other | Yes — a State names its successor | No — Strategies are mutually ignorant |
| Adding an implementation means | A new node on the state diagram | No change to the state diagram at all |
| Interface method names | Trigger names (`selectProduct`, `enterPin`) | A domain computation (`calculateFare`, `planDenominations`) |

The last row is the fastest diagnostic in code review. If the interface's methods are named after Triggers, it is a State. If they are named after a calculation or a decision, it is a Strategy.

### Where Strategy appears in a lifecycle system

The seed problem states it directly: a trip's fare "is calculated only once the trip completes, using a pluggable pricing strategy." That sentence contains both patterns and the seam between them.

```mermaid
stateDiagram-v2
    [*] --> Requested
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    Requested --> Cancelled : cancel
    DriverAssigned --> InProgress : startTrip [driverAtPickup]
    DriverAssigned --> Requested : driverCancels [reassignmentAllowed]
    DriverAssigned --> Cancelled : cancel [withinFreeCancelWindow]
    InProgress --> Completed : completeTrip [atDropoff]
    Completed --> [*]
    Cancelled --> [*]

    note right of Completed
        Entry Action: fare = PricingStrategy.calculateFare(trip)
        WHICH strategy is chosen by city/product/promo config,
        not by the State machine.
    end note
```

*When* the fare is calculated is a State question: only the `InProgress --> Completed` Transition fires that Action, and only that Transition. *How* it is calculated is a Strategy question: flat-rate, distance-and-time, surge-multiplied, subscription-capped, airport-tariff. The state diagram is unchanged by adding a sixth pricing algorithm — and that invariance is the proof that pricing is not a State concern.

The inverse error is instructive. Teams sometimes model surge as a State (`InProgressSurge`, `InProgressNormal`), which doubles the node count, requires duplicate Transitions out of each, and still fails when a trip crosses a surge boundary mid-ride. Surge is a parameter to a computation, not a condition that governs which Triggers are legal.

### The three Strategy slots in a state machine

Strategy shows up in exactly three places in a lifecycle system, and naming them prevents the pattern from being sprinkled arbitrarily.

```mermaid
flowchart LR
    T[Trigger arrives] --> G["Guard evaluation<br/>(GuardStrategy: policy-varying preconditions)"]
    G --> D["Transition decision<br/>(State pattern - NOT Strategy)"]
    D --> A["Action execution<br/>(ActionStrategy: pricing, notification channel, payout)"]
    A --> P["Persistence<br/>(PersistenceStrategy: snapshot vs event-sourced)"]
```

1. **Guard Strategy** — the precondition itself is policy-dependent. Whether cancellation is free depends on a per-city cancellation policy, not on the State. The State machine asks "is cancellation permitted?"; the Strategy answers according to configuration. When Guards get compositional rather than merely pluggable, [Specification Pattern](../10-specification-pattern/README.md) is the generalization.
2. **Action Strategy** — the side effect's algorithm varies. `PricingStrategy`, `RefundStrategy`, `DenominationPlanStrategy` in the ATM (greedy versus exact-change dynamic programming), `SignalTimingStrategy` in the traffic light (fixed-cycle versus sensor-adaptive).
3. **Persistence Strategy** — how the Transition is recorded. Snapshot-only, snapshot-plus-log, or fully event-sourced, per [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md).

### The traffic light case: Strategy replaces a State explosion

The traffic light seed problem is fixed-cycle: each State declares its own duration and its successor. Making the cycle adaptive to live sensor data is the classic follow-up, and the tempting-but-wrong answer is more States (`GreenShort`, `GreenLong`, `GreenExtended`).

```mermaid
stateDiagram-v2
    [*] --> Red
    Red --> Green : timerExpired [opposingDirectionIsRed]
    Green --> Yellow : timerExpired
    Yellow --> Red : timerExpired
    Red --> Green : emergencyPreempt [approachHasEmergencyVehicle]
    Green --> Yellow : emergencyPreempt [conflictingApproachPreempted]

    note left of Green
        Duration comes from PhaseTimingStrategy:
        FixedCycle | SensorAdaptive | GreenWaveCoordinated
        The State set is identical for all three.
    end note
```

Three States, three Transitions, and an injected `PhaseTimingStrategy` that answers `Duration durationFor(Phase phase, IntersectionSnapshot snapshot)`. Swapping fixed-cycle for sensor-adaptive changes zero States and zero Transitions. That is the test from the first section, applied: the state diagram is invariant under the change, therefore the varying thing is a Strategy.

## Model / Design

A Strategy interface in a lifecycle system should obey three constraints that generic treatments of the pattern omit.

**It receives an immutable snapshot, not the mutable Context.** Passing the live `Trip` to `PricingStrategy` invites a Strategy to mutate the Context, and the Context is mid-Transition at that moment. Pass a record.

**It returns a value, it does not perform effects.** `calculateFare` returns a `Fare`; it does not write to the database or call the payment service. Effects belong to the Action pipeline, which owns transactionality. A Strategy that performs I/O cannot be composed, retried, or unit-tested cheaply, and breaks the idempotency reasoning of [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md).

**It is selectable by a declared key, not by `instanceof` chains.** The selection rule — which Strategy for which city, product, tenant — is data. Spring's ability to inject `Map<String, PricingStrategy>` keyed by bean name is the natural mechanism.

```mermaid
classDiagram
    class PricingStrategy {
        <<interface>>
        +Fare calculateFare(TripSnapshot)
        +String key()
    }
    class TripSnapshot {
        <<record, immutable>>
        +double distanceKm
        +Duration duration
        +Instant startedAt
        +String cityCode
        +String productCode
        +BigDecimal surgeMultiplier
    }
    class PricingStrategyResolver {
        -Map~String,PricingStrategy~ byKey
        -PricingPolicyRepository policies
        +PricingStrategy resolve(TripSnapshot)
    }
    PricingStrategy <|.. FlatRatePricing
    PricingStrategy <|.. DistanceTimePricing
    PricingStrategy <|.. SurgePricing
    PricingStrategy <|.. AirportTariffPricing
    PricingStrategyResolver --> PricingStrategy : selects one
    PricingStrategy ..> TripSnapshot : reads
```

`SurgePricing` is deliberately a decorator over another Strategy rather than a sibling — surge is a multiplier applied to a base computation, not an independent algorithm. Modelling it as a sibling forces every base algorithm to be duplicated in a surge variant.

## Code

```java
package com.handbook.statemachine.trip.pricing;

public interface PricingStrategy {
    Fare calculateFare(TripSnapshot trip);
    /** Configuration key used by the resolver; must match the pricing_policies table. */
    String key();
}

public record TripSnapshot(
        TripId tripId, String cityCode, String productCode,
        double distanceKm, Duration duration,
        Instant startedAt, Instant endedAt,
        BigDecimal surgeMultiplier, boolean airportPickup) { }

public record Fare(Money base, Money distanceComponent, Money timeComponent,
                   Money surcharge, Money total, String strategyKey) { }
```

Two concrete Strategies. Neither touches a repository, a clock, or a message broker.

```java
@Component
class DistanceTimePricing implements PricingStrategy {

    private final FareTable fareTable;   // injected reference data, read-only

    DistanceTimePricing(FareTable fareTable) { this.fareTable = fareTable; }

    @Override public String key() { return "DISTANCE_TIME"; }

    @Override public Fare calculateFare(TripSnapshot trip) {
        var rates = fareTable.ratesFor(trip.cityCode(), trip.productCode());
        Money base = rates.baseFare();
        Money distance = rates.perKm().times(trip.distanceKm());
        Money time = rates.perMinute().times(trip.duration().toMinutes());
        Money total = base.plus(distance).plus(time).atLeast(rates.minimumFare());
        return new Fare(base, distance, time, Money.ZERO, total, key());
    }
}

@Component
class FlatRatePricing implements PricingStrategy {

    private final FareTable fareTable;

    FlatRatePricing(FareTable fareTable) { this.fareTable = fareTable; }

    @Override public String key() { return "FLAT_RATE"; }

    @Override public Fare calculateFare(TripSnapshot trip) {
        Money flat = fareTable.flatFare(trip.cityCode(), trip.productCode());
        return new Fare(flat, Money.ZERO, Money.ZERO, Money.ZERO, flat, key());
    }
}
```

Surge as a decorator, not a sibling:

```java
@Component
class SurgeDecorator implements PricingStrategy {

    private final PricingStrategy delegate;

    SurgeDecorator(@Qualifier("distanceTimePricing") PricingStrategy delegate) {
        this.delegate = delegate;
    }

    @Override public String key() { return "SURGE_" + delegate.key(); }

    @Override public Fare calculateFare(TripSnapshot trip) {
        Fare base = delegate.calculateFare(trip);
        BigDecimal m = trip.surgeMultiplier();
        if (m.compareTo(BigDecimal.ONE) <= 0) return base;
        Money surcharge = base.total().times(m.subtract(BigDecimal.ONE));
        return new Fare(base.base(), base.distanceComponent(), base.timeComponent(),
                surcharge, base.total().plus(surcharge), key());
    }
}
```

Selection is data-driven. The resolver reads a policy row; it never uses `instanceof` or a `switch` on city.

```java
@Component
public class PricingStrategyResolver {

    private final Map<String, PricingStrategy> byKey;
    private final PricingPolicyRepository policies;

    public PricingStrategyResolver(List<PricingStrategy> strategies,
                                   PricingPolicyRepository policies) {
        this.byKey = strategies.stream()
                .collect(toUnmodifiableMap(PricingStrategy::key, identity()));
        this.policies = policies;
    }

    public PricingStrategy resolve(TripSnapshot trip) {
        String key = policies.findActiveKey(trip.cityCode(), trip.productCode(), trip.startedAt())
                .orElse("DISTANCE_TIME");
        PricingStrategy s = byKey.get(key);
        if (s == null) {
            throw new PricingConfigurationException("no strategy registered for key " + key);
        }
        return s;
    }
}
```

The connection point to the State machine is a single line inside the Action that runs on entry to `Completed`. This is the only place in the trip lifecycle that knows pricing exists.

```java
@Component
class CompleteTripAction implements TransitionAction<Trip> {

    private final PricingStrategyResolver resolver;

    CompleteTripAction(PricingStrategyResolver resolver) { this.resolver = resolver; }

    @Override public void execute(TransitionContext<Trip> ctx) {
        Trip trip = ctx.context();
        TripSnapshot snapshot = TripSnapshot.from(trip);
        Fare fare = resolver.resolve(snapshot).calculateFare(snapshot);
        trip.recordFare(fare);          // mutation happens here, in the Action, not in the Strategy
    }
}
```

The Trigger that produced this Transition and the ordering of this Action relative to persistence and logging are the concern of [Template Method Pattern](../03-template-method-pattern/README.md); the Strategy is oblivious to both.

### Strategy for the ATM denomination plan

The ATM seed problem's greedy `computeBreakdown` returns `null` when exact change is impossible, and the stated follow-up asks for the optimal breakdown. That is a Strategy boundary, not a State one: the State machine's `Authenticated --> Dispensing : withdraw [cashPlanExists]` edge is identical whichever algorithm computes the plan.

```java
public interface DenominationPlanStrategy {
    Optional<DenominationPlan> planFor(Money amount, CashInventorySnapshot inventory);
}

/** Fast, allocation-free, fails on cases like 30 from {20, 20, 50}. */
@Component class GreedyDenominationPlan implements DenominationPlanStrategy { /* ... */ }

/** Coin-change DP: always finds a plan if one exists, and minimizes note count. */
@Component class OptimalDenominationPlan implements DenominationPlanStrategy { /* ... */ }

/** Production choice: greedy first, DP only when greedy fails — cost of DP paid rarely. */
@Component
@Primary
class TieredDenominationPlan implements DenominationPlanStrategy {
    private final DenominationPlanStrategy fast, exact;
    TieredDenominationPlan(GreedyDenominationPlan fast, OptimalDenominationPlan exact) {
        this.fast = fast; this.exact = exact;
    }
    @Override public Optional<DenominationPlan> planFor(Money a, CashInventorySnapshot inv) {
        return fast.planFor(a, inv).or(() -> exact.planFor(a, inv));
    }
}
```

`TieredDenominationPlan` shows the composability that only value-returning, effect-free Strategies allow. A Strategy that had already dispensed cash could not be chained this way.

## Database

The Strategy selection rule is configuration, and configuration belongs in a table with an effective-dated key so a pricing change is auditable and reversible.

```sql
CREATE TABLE pricing_policies (
    id             UUID        PRIMARY KEY,
    city_code      VARCHAR(8)  NOT NULL,
    product_code   VARCHAR(16) NOT NULL,
    strategy_key   VARCHAR(32) NOT NULL,
    effective_from TIMESTAMPTZ NOT NULL,
    effective_to   TIMESTAMPTZ,
    version        BIGINT      NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pricing_policies_window_chk CHECK (effective_to IS NULL OR effective_to > effective_from)
);

CREATE UNIQUE INDEX idx_pricing_policies_active
    ON pricing_policies (city_code, product_code, effective_from);

-- Which strategy applies to a trip that started at :startedAt
SELECT strategy_key
FROM pricing_policies
WHERE city_code = :city AND product_code = :product
  AND effective_from <= :startedAt
  AND (effective_to IS NULL OR effective_to > :startedAt)
ORDER BY effective_from DESC
LIMIT 1;
```

The computed result records which Strategy produced it. Without `pricing_strategy_key` on the trip row, a fare dispute six months later is unanswerable, because the active policy has since changed.

```sql
ALTER TABLE trips
    ADD COLUMN fare_total          NUMERIC(12,2),
    ADD COLUMN pricing_strategy_key VARCHAR(32),
    ADD COLUMN fare_breakdown      JSONB;

-- A Fare exists exactly when the trip reached the COMPLETED Status.
ALTER TABLE trips ADD CONSTRAINT trips_fare_chk CHECK (
    (status = 'COMPLETED' AND fare_total IS NOT NULL AND pricing_strategy_key IS NOT NULL)
 OR (status <> 'COMPLETED' AND fare_total IS NULL)
);
```

That constraint is the State/Strategy boundary expressed in SQL: the State machine decides *when* a fare may exist, the Strategy key records *how* it was computed.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Vary behavior by lifecycle condition | State pattern | Strategy | State — Transitions own the selection |
| Vary behavior by configuration | Extra States | Strategy | Strategy — adding an algorithm must not change the state diagram |
| Strategy input | The live Context object | An immutable snapshot record | Snapshot — the Context is mid-Transition and must not be mutated by a Strategy |
| Strategy output | Performs the effect itself | Returns a value | Return a value; the Action pipeline owns effects and transactionality |
| Strategy selection | `switch` on city/tenant in code | Effective-dated config table + `Map` injection | Config table — pricing changes must not require deployment |
| Variant combination (e.g. surge) | A sibling Strategy per combination | Decorator over a base Strategy | Decorator — siblings multiply combinatorially |
| Recording which Strategy ran | Infer from config history | Persist `strategy_key` on the result | Persist it; config is mutable, the result must be explainable |

### Where not to use it

- **One implementation, ever.** A `PricingStrategy` interface with a single `StandardPricing` implementation and no realistic second one is speculative indirection. Extract the interface when the second implementation arrives.
- **The variation is really a Transition.** If the "strategies" have to know which one runs next, they are States wearing the wrong name.
- **The variation is a single value, not an algorithm.** Surge multipliers, timeout lengths, and retry counts are parameters. A Strategy whose only body is `return config.getValue()` should be a configuration lookup.
- **Guards that need combining, not swapping.** Once preconditions must be ANDed and ORed at runtime, Strategy's one-implementation-wins model is the wrong shape; go to [Specification Pattern](../10-specification-pattern/README.md).

## Interview Angle

- "What's the difference between State and Strategy?" is a top-five LLD question. The winning answer is one sentence about *who selects the implementation*, followed by the observation that adding a Strategy leaves the state diagram unchanged while adding a State does not. Reciting the UML similarity without the selection distinction reads as memorization.
- When the interviewer introduces surge pricing into a trip lifecycle, adding States is the trap. Say explicitly that surge does not change which Triggers are legal, therefore it is not a State.
- Volunteer that the Strategy takes an immutable snapshot and returns a value. Interviewers probing for seniority follow up with "what if the pricing service is down?" — and a value-returning Strategy makes the answer clean: the Transition's Action either resolves a fare or the Transition is rejected, with no half-mutated Context.
- Persisting `pricing_strategy_key` alongside the fare is a strong, cheap signal: it shows the candidate thinks about explaining production results months later, not just computing them.
- The ATM denomination question is a Strategy question disguised as an algorithms question. Answering greedy-versus-DP without noticing that both live behind one interface at one Transition edge misses the design half of the question.

## Key Takeaways

- State and Strategy share a shape and differ in who chooses the implementation: the Context's own Transitions choose a State, external configuration chooses a Strategy.
- The invariance test is decisive: if adding an implementation leaves the state diagram unchanged, the variation is a Strategy.
- In a lifecycle system, Strategy has exactly three legitimate slots — policy-varying Guards, Action algorithms, and persistence approach.
- Strategies take immutable snapshots and return values; they never mutate the Context or perform I/O, which is what makes them composable (greedy-then-DP, base-then-surge).
- Select Strategies from an effective-dated configuration table and inject them as a keyed `Map`; never `switch` on tenant or city in code.
- Persist the Strategy key with its result — configuration changes, and past results must remain explainable.
