# Specification Pattern

> How does a Guard become a composable expression that can be combined, named, explained, and translated into SQL?

**Depends on:** [Guard](../../part-2-domain-model/05-guard/README.md), [Chain of Responsibility](../08-chain-of-responsibility/README.md), [Strategy Pattern](../02-strategy-pattern/README.md), [Visitor Pattern](../09-visitor-pattern/README.md), [Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md)
**Used by:** end of Part V; applied throughout [Part VI — Case Studies](../../part-6-case-studies/01-vending-machine/README.md)

## Core Idea

A [Chain of Responsibility](../08-chain-of-responsibility/README.md) can only express AND, in a fixed order. Real Guard conditions contain OR and NOT: *cancellation is free if the rider is a subscriber, **or** if fewer than two minutes have elapsed **and** the driver has not started moving*. Specification makes each atomic condition an object with `and`, `or`, and `not` combinators, so a Guard becomes an expression tree that can be built at runtime, composed from named business rules, explained field-by-field when it fails, and — with one extra method — translated into a SQL predicate so the same rule filters a query.

## Concept

### Where the chain runs out

The cancellation rule above, forced into a linear chain, produces one of two bad shapes. Either a single link named `FreeCancellationEligibleLink` that internally contains the whole boolean expression — which is the monolithic Guard reintroduced inside a link — or links with names encoding disjunction (`SubscriberOrWithinGraceLink`), which is a tree flattened badly and cannot be recombined.

Specification represents the boolean structure directly.

```mermaid
flowchart TD
    ROOT["OR"] --> A["isSubscriber"]
    ROOT --> AND1["AND"]
    AND1 --> B["elapsedSince(assignedAt) < 2min"]
    AND1 --> C["NOT"]
    C --> D["driverHasStartedMoving"]
```

Each leaf is a named, independently testable predicate. Each internal node is a combinator. The tree is a value: it can be stored, logged, compared, and constructed from configuration.

### The three things a Specification does that a predicate does not

A raw `Predicate<Trip>` composes with `and`/`or`/`negate` already, so the pattern must justify itself beyond composition. It does, on three counts.

**It explains its failure.** `Predicate.test` returns `false` with no information. A Specification returns a result that names which leaf failed and with what values, which is what turns a `409` response into an actionable message. In a tree, "why" is genuinely hard — an OR fails only if all branches fail, so the explanation is a set of reasons, not one.

**It is nameable and reusable.** `RiderIsSubscriber` is a business rule with an identity, a test, and an owner. It appears in the free-cancellation rule, in the priority-matching rule, and in the fee-waiver rule. A lambda buried in a service method appears once and is re-implemented slightly differently the second time.

**It translates to SQL.** The same rule that guards a single Transition often needs to select the population it applies to: "find all trips eligible for free cancellation" for a batch job or an operations dashboard. A Specification carrying a `toPredicate` method for JPA Criteria (or a SQL fragment) keeps one definition of the rule for both the single-object check and the set query. Re-implementing the rule in a `WHERE` clause is the most reliable way to have a Guard and a report disagree.

### The structure

```mermaid
classDiagram
    class Specification~T~ {
        <<interface>>
        +SpecResult evaluate(T candidate)
        +String name()
        +and(Specification~T~) Specification~T~
        +or(Specification~T~) Specification~T~
        +not() Specification~T~
    }
    class AndSpecification~T~ {
        -List~Specification~T~~ operands
    }
    class OrSpecification~T~ {
        -List~Specification~T~~ operands
    }
    class NotSpecification~T~ {
        -Specification~T~ operand
    }
    class LeafSpecification~T~ {
        <<abstract>>
    }
    Specification <|.. AndSpecification
    Specification <|.. OrSpecification
    Specification <|.. NotSpecification
    Specification <|.. LeafSpecification
    LeafSpecification <|-- RiderIsSubscriber
    LeafSpecification <|-- WithinGracePeriod
    LeafSpecification <|-- DriverHasStartedMoving
    LeafSpecification <|-- StatusIsOneOf
    AndSpecification --> Specification : composite
    OrSpecification --> Specification : composite
```

This is Composite plus a `Visitor`-shaped traversal: the tree is walked once to evaluate, and can be walked again by a different visitor to render it as text or as SQL. That second traversal is why [Visitor Pattern](../09-visitor-pattern/README.md) is a prerequisite for this chapter and not a coincidence.

### Short-circuit semantics and why explanation complicates them

`AND` short-circuits on the first failure when *executing* a Transition — the cheapest correct behavior, and the same reasoning as the chain's ordering. But when *explaining*, all operands must be evaluated to list every reason. And `OR` inverts the asymmetry: it short-circuits on the first *success*, and when it fails it must report all branches, because "you are not eligible" is only actionable if the user learns both that they are not a subscriber and that the grace period has passed.

The practical resolution is the same two-mode design as the chain: `evaluate` short-circuits, `explain` does not. The cost of `explain` is bounded by the tree size and it is only called on the rejection path or from an inspection endpoint, so its expense is acceptable.

### Guards as Specifications on the state diagram

```mermaid
stateDiagram-v2
    [*] --> Requested
    Requested --> DriverAssigned : assignDriver [DriverAvailable AND NOT DriverSuspended AND VehicleInspectionValid]
    Requested --> Cancelled : cancelTrip [StatusIsOneOf(REQUESTED)]
    DriverAssigned --> InProgress : startTrip [ActorIsDriver AND WithinPickupRadius]
    DriverAssigned --> Cancelled : cancelTrip [FreeCancellationEligible OR FeeAccepted]
    InProgress --> Completed : completeTrip [ActorIsDriver AND AtDropoff]
    Completed --> [*]
    Cancelled --> [*]

    note right of DriverAssigned
        FreeCancellationEligible =
          RiderIsSubscriber
          OR (WithinGracePeriod(2min)
              AND NOT DriverHasStartedMoving)
    end note
```

The `DriverAssigned --> Cancelled` Guard is now a named composite that appears verbatim on the diagram, in the code, and in the configuration table. That correspondence is the practical payoff: a product manager's sentence, an edge label, and a class name are the same thing.

### Runtime-composable rules

Because a Specification is a value, a rule can be assembled from configuration rather than compiled. This is what makes per-market policy differences tractable without a conditional forest.

```json
{
  "rule": "FREE_CANCELLATION",
  "market": "IN",
  "expression": {
    "or": [
      { "leaf": "RiderIsSubscriber" },
      { "and": [
          { "leaf": "WithinGracePeriod", "args": { "seconds": 300 } },
          { "not": { "leaf": "DriverHasStartedMoving" } }
      ]}
    ]
  }
}
```

The same rule in another market might use 120 seconds and add `NOT RiderHasExcessiveCancellations`. Both are data. The restraint required here is real: a fully general rule DSL is a programming language with no type checker, no tests, and no debugger. The defensible boundary is that **leaves are code and structure is data** — operators may be configured, predicates may not be invented at runtime.

## Model / Design

```java
public sealed interface SpecResult {
    record Satisfied(String specName) implements SpecResult { }
    record Unsatisfied(String specName, String code, String message,
                       Map<String, Object> detail, List<SpecResult> causes) implements SpecResult { }
}
```

`causes` is what makes a tree's failure explainable: an unsatisfied `OR` carries the unsatisfied results of all its branches, so the rejection response can list every reason the user is ineligible rather than one arbitrary one.

## Code

The interface, with combinators as `default` methods:

```java
package com.handbook.statemachine.spec;

public interface Specification<T> {

    String name();

    SpecResult evaluate(T candidate);

    default boolean isSatisfiedBy(T candidate) {
        return evaluate(candidate) instanceof SpecResult.Satisfied;
    }

    default Specification<T> and(Specification<T> other) { return new AndSpecification<>(List.of(this, other)); }
    default Specification<T> or(Specification<T> other)  { return new OrSpecification<>(List.of(this, other)); }
    default Specification<T> not()                       { return new NotSpecification<>(this); }

    /** Traversal hook: lets one tree be rendered as text, as SQL, or as a JSON rule. */
    <R> R accept(SpecificationVisitor<T, R> visitor);
}
```

The combinators. `And` short-circuits; `Or` collects failures because a failed `Or` needs every branch's reason.

```java
public record AndSpecification<T>(List<Specification<T>> operands) implements Specification<T> {

    @Override public String name() {
        return operands.stream().map(Specification::name).collect(joining(" AND ", "(", ")"));
    }

    @Override public SpecResult evaluate(T candidate) {
        for (Specification<T> op : operands) {
            SpecResult r = op.evaluate(candidate);
            if (r instanceof SpecResult.Unsatisfied u) {
                // Short-circuit: the first failing conjunct is a sufficient explanation.
                return new SpecResult.Unsatisfied(name(), u.code(), u.message(), u.detail(), List.of(u));
            }
        }
        return new SpecResult.Satisfied(name());
    }

    @Override public <R> R accept(SpecificationVisitor<T, R> v) { return v.visitAnd(this); }
}

public record OrSpecification<T>(List<Specification<T>> operands) implements Specification<T> {

    @Override public String name() {
        return operands.stream().map(Specification::name).collect(joining(" OR ", "(", ")"));
    }

    @Override public SpecResult evaluate(T candidate) {
        List<SpecResult> failures = new ArrayList<>();
        for (Specification<T> op : operands) {
            SpecResult r = op.evaluate(candidate);
            if (r instanceof SpecResult.Satisfied) return new SpecResult.Satisfied(name());
            failures.add(r);
        }
        // An OR fails only when every branch fails, so every branch is part of the reason.
        return new SpecResult.Unsatisfied(name(), "NO_BRANCH_SATISFIED",
                "none of " + operands.size() + " eligibility conditions were met",
                Map.of(), failures);
    }

    @Override public <R> R accept(SpecificationVisitor<T, R> v) { return v.visitOr(this); }
}

public record NotSpecification<T>(Specification<T> operand) implements Specification<T> {

    @Override public String name() { return "NOT " + operand.name(); }

    @Override public SpecResult evaluate(T candidate) {
        return operand.evaluate(candidate) instanceof SpecResult.Satisfied
                ? new SpecResult.Unsatisfied(name(), "NEGATED_CONDITION_HELD",
                        operand.name() + " held but must not", Map.of(), List.of())
                : new SpecResult.Satisfied(name());
    }

    @Override public <R> R accept(SpecificationVisitor<T, R> v) { return v.visitNot(this); }
}
```

Leaves. Each is one business rule, named, injectable, and testable with two assertions.

```java
@Component
public class RiderIsSubscriber implements Specification<Trip> {

    private final SubscriptionQuery subscriptions;

    RiderIsSubscriber(SubscriptionQuery subscriptions) { this.subscriptions = subscriptions; }

    @Override public String name() { return "RiderIsSubscriber"; }

    @Override public SpecResult evaluate(Trip trip) {
        return subscriptions.hasActiveSubscription(trip.riderId())
                ? new SpecResult.Satisfied(name())
                : new SpecResult.Unsatisfied(name(), "NOT_SUBSCRIBER",
                        "rider has no active subscription", Map.of("riderId", trip.riderId()), List.of());
    }

    @Override public <R> R accept(SpecificationVisitor<Trip, R> v) { return v.visitLeaf(this); }
}

public record WithinGracePeriod(Duration grace, Clock clock) implements Specification<Trip> {

    @Override public String name() { return "WithinGracePeriod(" + grace.toSeconds() + "s)"; }

    @Override public SpecResult evaluate(Trip trip) {
        Duration elapsed = Duration.between(trip.assignedAt(), clock.instant());
        return elapsed.compareTo(grace) <= 0
                ? new SpecResult.Satisfied(name())
                : new SpecResult.Unsatisfied(name(), "GRACE_PERIOD_EXPIRED",
                        "grace period of %ds elapsed %ds ago".formatted(
                                grace.toSeconds(), elapsed.minus(grace).toSeconds()),
                        Map.of("graceSeconds", grace.toSeconds(),
                               "elapsedSeconds", elapsed.toSeconds()), List.of());
    }

    @Override public <R> R accept(SpecificationVisitor<Trip, R> v) { return v.visitLeaf(this); }
}
```

Composing the named business rule, which is now one readable expression:

```java
@Component
public class CancellationSpecifications {

    private final RiderIsSubscriber riderIsSubscriber;
    private final DriverHasStartedMoving driverMoving;
    private final CancellationPolicyConfig config;
    private final Clock clock;

    /** The product rule, expressed once, in the language product uses. */
    public Specification<Trip> freeCancellationEligible(String marketCode) {
        Duration grace = config.gracePeriod(marketCode);
        return riderIsSubscriber
                .or(new WithinGracePeriod(grace, clock).and(driverMoving.not()));
    }
}
```

Wiring it into a Guard, replacing a chain link:

```java
@Component
public class CancelTripTransition extends TransitionTemplate<Trip, CancelTripTrigger> {

    private final CancellationSpecifications specs;

    @Override protected Set<Status> permittedFrom() {
        return Set.of(Status.REQUESTED, Status.DRIVER_ASSIGNED);
    }
    @Override protected Status targetState(Trip trip, CancelTripTrigger t) { return Status.CANCELLED; }

    @Override protected GuardResult checkGuard(Trip trip, CancelTripTrigger t) {
        if (trip.status() == Status.REQUESTED) return GuardResult.pass();   // nothing to charge for

        SpecResult free = specs.freeCancellationEligible(trip.marketCode()).evaluate(trip);
        if (free instanceof SpecResult.Satisfied) return GuardResult.pass();
        if (t.feeAccepted()) return GuardResult.pass();

        SpecResult.Unsatisfied u = (SpecResult.Unsatisfied) free;
        return GuardResult.fail("FEE_REQUIRED",
                "free cancellation not available; fee must be accepted",
                Map.of("reasons", flatten(u)));      // every branch's reason reaches the client
    }
}
```

The SQL translation, which is the capability a plain predicate cannot offer:

```java
public interface SpecificationVisitor<T, R> {
    R visitAnd(AndSpecification<T> spec);
    R visitOr(OrSpecification<T> spec);
    R visitNot(NotSpecification<T> spec);
    R visitLeaf(Specification<T> leaf);
}

/** Renders the same tree as a JPA Criteria predicate for set-based queries. */
public class CriteriaTranslator implements SpecificationVisitor<Trip, Predicate> {

    private final CriteriaBuilder cb;
    private final Root<TripEntity> root;
    private final Map<String, SqlTranslatableLeaf> leafTranslators;

    @Override public Predicate visitAnd(AndSpecification<Trip> spec) {
        return cb.and(spec.operands().stream().map(o -> o.accept(this)).toArray(Predicate[]::new));
    }

    @Override public Predicate visitOr(OrSpecification<Trip> spec) {
        return cb.or(spec.operands().stream().map(o -> o.accept(this)).toArray(Predicate[]::new));
    }

    @Override public Predicate visitNot(NotSpecification<Trip> spec) {
        return cb.not(spec.operand().accept(this));
    }

    @Override public Predicate visitLeaf(Specification<Trip> leaf) {
        SqlTranslatableLeaf t = leafTranslators.get(leaf.name());
        if (t == null) {
            // Honest failure: some leaves (a remote subscription lookup) have no SQL form.
            throw new UntranslatableSpecificationException(leaf.name());
        }
        return t.toPredicate(cb, root);
    }
}
```

`UntranslatableSpecificationException` is deliberate rather than a shortcoming. A leaf that calls a remote service has no `WHERE`-clause equivalent, and pretending otherwise (by caching subscription status into the trips table, say) is a data-duplication decision that must be made explicitly, not smuggled in by a translator that guesses.

## Database

Rule structure as data, with the leaf catalogue constrained so only known predicates can be referenced.

```sql
-- The leaves that exist in code. A rule may only reference these.
CREATE TABLE specification_leaves (
    leaf_name       VARCHAR(64) PRIMARY KEY,
    description     TEXT        NOT NULL,
    arg_schema      JSONB       NOT NULL DEFAULT '{}'::jsonb,
    sql_translatable BOOLEAN    NOT NULL DEFAULT FALSE
);

-- Composed rules, per market, as an expression tree.
CREATE TABLE specification_rules (
    id           UUID        PRIMARY KEY,
    rule_key     VARCHAR(64) NOT NULL,       -- e.g. FREE_CANCELLATION
    market_code  VARCHAR(8)  NOT NULL DEFAULT 'GLOBAL',
    expression   JSONB       NOT NULL,       -- {or:[{leaf:...},{and:[...]}]}
    effective_from TIMESTAMPTZ NOT NULL,
    effective_to   TIMESTAMPTZ,
    version      BIGINT      NOT NULL DEFAULT 0,
    created_by   VARCHAR(64) NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT specification_rules_window_chk
        CHECK (effective_to IS NULL OR effective_to > effective_from)
);

CREATE UNIQUE INDEX idx_spec_rules_active
    ON specification_rules (rule_key, market_code, effective_from);

-- Which rule tree produced which decision: required to explain a past rejection
-- after the rule has been changed.
CREATE TABLE specification_evaluations (
    id            UUID        PRIMARY KEY,
    context_id    UUID        NOT NULL,
    rule_key      VARCHAR(64) NOT NULL,
    rule_id       UUID        NOT NULL REFERENCES specification_rules(id),
    satisfied     BOOLEAN     NOT NULL,
    failure_tree  JSONB       NOT NULL DEFAULT '{}'::jsonb,
    evaluated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
) PARTITION BY RANGE (evaluated_at);

CREATE INDEX idx_spec_eval_context ON specification_evaluations (context_id, evaluated_at DESC);
CREATE INDEX idx_spec_eval_rule ON specification_evaluations (rule_key, satisfied, evaluated_at DESC);
```

`rule_id` on the evaluation row is the detail that makes disputes answerable. Rules are effective-dated and change; without recording *which version* of the rule evaluated a given trip, "why was I charged a cancellation fee in March?" cannot be answered after an April policy change. This is the same argument as persisting `pricing_strategy_key` in [Strategy Pattern](../02-strategy-pattern/README.md).

Using a translated Specification for a set query — the capability that motivated `toPredicate`:

```sql
-- "How many trips currently in DRIVER_ASSIGNED are still inside the free-cancellation
-- window?" Generated from the same tree that guards individual Transitions, so the
-- dashboard and the Guard cannot disagree.
SELECT count(*)
FROM trips t
WHERE t.status = 'DRIVER_ASSIGNED'
  AND (
        t.rider_is_subscriber                                    -- cached leaf, sql_translatable
     OR (t.assigned_at > now() - INTERVAL '2 minutes'
         AND NOT t.driver_has_started_moving)
      );
```

```sql
-- Which leaf most often blocks free cancellation: the product question this schema answers.
SELECT leaf ->> 'specName' AS leaf_name, count(*) AS blocks
FROM specification_evaluations,
     jsonb_array_elements(failure_tree -> 'causes') AS leaf
WHERE rule_key = 'FREE_CANCELLATION'
  AND satisfied = FALSE
  AND evaluated_at > now() - INTERVAL '7 days'
GROUP BY 1
ORDER BY blocks DESC;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Guard with AND-only, ordered logic | Chain of Responsibility | Specification tree | Chain — simpler, and ordering is explicit |
| Guard containing OR or NOT | Longer chain with compound links | Specification tree | Specification; a flattened tree cannot be recombined |
| Atomic condition representation | `Predicate<T>` lambda | Named Specification class | Named class — reusable, testable, and it can explain its own failure |
| Failure reporting | First failure only | Full failure tree with all OR branches | Full tree on the rejection path; short-circuit on the execution path |
| Rule composition | Compiled in code | Expression tree in a config table | Leaves in code, structure in config — a full runtime DSL is a language without a type checker |
| Set queries | Re-implement the rule in SQL | Translate the tree via a visitor | Translate; two implementations of one rule drift within a quarter |
| Untranslatable leaves | Approximate them in SQL | Throw `UntranslatableSpecificationException` | Throw; approximating makes the Guard and the report silently disagree |
| Decision auditability | Recompute from the current rule | Persist `rule_id` plus the failure tree | Persist; rules are effective-dated and past decisions must stay explainable |

### Where not to use it

- **Simple Guards.** `status == IN_PROGRESS` needs no Specification. The pattern earns its cost when a condition has three or more leaves and at least one non-AND operator.
- **AND-only chains.** If every condition must hold and order matters, [Chain of Responsibility](../08-chain-of-responsibility/README.md) is simpler and its explicit ordering is a feature Specification lacks.
- **Performance-critical evaluation.** Tree walking with allocated result objects per node is fine at API rates and wasteful in a per-tick controller loop. A traffic light's phase Guard should be a field comparison.
- **Untyped runtime rule DSLs.** A configuration format that can express arbitrary new predicates is a programming language, and it will need a debugger, a test framework, and a rollback story that no one budgeted for. Keep leaves in code.
- **Conditions with side effects.** A Specification that reserves capacity while evaluating is an Action. This is the same purity rule as Guard links, and it matters more here because OR branches may be evaluated and then discarded.

## Interview Angle

- The natural entry point is an interviewer adding an OR to a Guard: "cancellation is free for subscribers, or within two minutes." Answering with a chain link named after the disjunction is the weak path; naming Specification and its combinators is the strong one.
- The highest-value point is SQL translation. Most candidates stop at composability; explaining that the same rule must both guard one Transition and select the eligible population — and that two implementations of one rule always drift — reads as production experience.
- Explaining the asymmetry between AND and OR failure reporting (a failed AND has one sufficient reason, a failed OR has as many reasons as branches) shows the candidate has actually built the explanation path, not just the boolean.
- Persisting which rule version produced a decision pre-answers the dispute-resolution follow-up, and pairs with the same argument for pricing strategies.
- A common wrong answer is proposing a fully dynamic rule engine where operators *and* predicates are configurable. State the boundary — leaves in code, structure in data — and the reason: a configurable predicate language has no type checker and no tests.

## Key Takeaways

- Specification is the generalization of Guard once conditions stop being pure conjunctions: each atomic condition is a named object, and `and`/`or`/`not` build a tree.
- It beats a raw `Predicate` on three counts a lambda cannot offer: it explains its own failure, it is a named reusable business rule, and it can be translated into SQL.
- Short-circuit when executing a Transition, evaluate the whole tree when explaining a rejection — and remember a failed OR needs every branch's reason, not one.
- Keep leaves in code and structure in configuration. Effective-date the rule rows and persist `rule_id` with each decision so past outcomes stay explainable after a policy change.
- Translate the tree to a SQL/Criteria predicate rather than re-implementing rules in `WHERE` clauses; fail loudly on leaves that have no SQL form instead of approximating them.
- Use [Chain of Responsibility](../08-chain-of-responsibility/README.md) while the logic is AND-only and ordered; graduate to Specification the moment a genuine OR or NOT appears.
- Specifications, like Guard links, are pure: they decide, they never reserve, charge, or mutate.
