# Explicit vs Implicit Modeling

> When a lifecycle is spread across boolean flags and timestamps, what has actually been lost — and what is the safe migration path to a named State set on a live system?

**Depends on:** [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Part I — State Models](../../part-1-foundations/04-state-models/README.md), [Part II — State](../../part-2-domain-model/03-state/README.md), [Part II — Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [State Pattern vs Transition Table vs Framework](../02-state-pattern-vs-transition-table-vs-framework/README.md)
**Used by:** [Event-Driven State Transitions](../04-event-driven-state-transitions/README.md), [Persistence Strategies](../07-persistence-strategies/README.md), [Part VI — Order Lifecycle (E-Commerce)](../../part-6-case-studies/05-order-lifecycle-ecommerce/README.md)

## Core Idea

An **implicit** state machine is one where the State is a derived function of several independent columns — `is_paid`, `is_shipped`, `cancelled_at IS NOT NULL` — and the Transition rules live wherever someone happened to write an `if`. An **explicit** one names its State set, names its Transitions, and enforces them in one place. The implicit form is not merely less tidy: it makes illegal States *representable*, which means the database can hold combinations no business rule allows and no code path knows how to interpret.

## Concept

### The flag-space explosion

Six independent boolean-ish columns on an order — paid, shipped, delivered, cancelled, refunded, returned — describe 2⁶ = 64 persistable combinations. The business recognizes perhaps eight. The other 56 are not "unlikely"; they are *unspecified*, and every read path has to guess.

```mermaid
flowchart TD
    subgraph IMP["Implicit: 6 flags = 64 combinations"]
        I1["is_paid=t, is_shipped=t, cancelled_at=set<br/>-> shipped AND cancelled. Now what?"]
        I2["is_paid=f, is_shipped=t<br/>-> shipped without payment"]
        I3["is_refunded=t, is_paid=f<br/>-> refunded a payment that never happened"]
    end
    subgraph EXP["Explicit: 8 named States"]
        E1["PLACED, PAID, PACKED, SHIPPED,<br/>DELIVERED, CANCELLED, RETURNED, REFUNDED"]
        E2["Any other value rejected by<br/>CHECK constraint at write time"]
    end
    IMP -->|"migration"| EXP
```

The damage is concrete and shows up in five predictable places.

**Read paths disagree.** The order-list endpoint computes the display Status one way, the warehouse feed another, the analytics job a third. Three definitions of "shipped" exist, and a customer support ticket about a mismatch is not a bug in one of them but the absence of an owner.

**Transition rules become unenforceable.** "Do not refund an unshipped order" must be checked wherever a refund can be initiated. With flags, there is no single write path to guard, because any code can set `is_refunded = true`. With an explicit State, the only way into `REFUNDED` is through a Transition whose Guard is evaluated in the transition-evaluation layer ([Chapter 1](../01-layered-architecture-for-stateful-systems/README.md)).

**Concurrency protection has nothing to lock against.** Two concurrent writers each setting a different flag both succeed and neither conflicts — but the resulting combination is illegal. A single `status` column plus a `version` gives concurrency control a target ([Concurrency Control for Transitions](../06-concurrency-control-for-transitions/README.md)); six independent flags do not.

**History is unreconstructible.** Timestamp columns (`paid_at`, `shipped_at`) look like a Transition Log, but they record only the *last* occurrence of each event and cannot represent a cycle (shipped → returned → reshipped) or record *who* caused the move or *why* a move was rejected.

**Nobody can draw the diagram.** The lifecycle exists only as an emergent property of scattered writes, so the state diagram cannot be produced, reviewed, or tested.

### When implicit is genuinely fine

Implicit modeling is not always wrong, and treating it as always wrong produces the opposite failure: a five-class State pattern to represent a to-do item's `done` checkbox.

Implicit is fine when the flags are **truly orthogonal** — independent facts whose combinations are all meaningful and none is illegal. `email_verified`, `two_factor_enabled`, `marketing_opt_in` on a user account are orthogonal: all eight combinations are valid, no ordering is enforced, and there is no lifecycle. That is not an implicit state machine at all; it is just attributes. The test is precise: **if some combinations of the flags are illegal, or if the order in which they are set matters, there is a hidden state machine.** Orthogonal attributes have neither property.

```mermaid
flowchart TD
    Q1{"Are some combinations<br/>of the flags illegal?"}
    Q1 -->|no| Q2{"Does the order in which<br/>they are set matter?"}
    Q1 -->|yes| SM["Hidden state machine.<br/>Model explicitly."]
    Q2 -->|yes| SM
    Q2 -->|no| ATTR["Orthogonal attributes.<br/>Flags are correct."]
```

### The three levels of explicitness

Explicit is not binary. There are three levels, and choosing the wrong one costs either correctness or velocity.

**Level 1 — a `status` enum with guarded setters.** One column, a `CHECK` constraint, and domain methods on the Context that assert the origin State before assigning. This is the seed material's `Trip` design: `assignDriver()` throws `InvalidTransition` unless `status == REQUESTED`. It is sufficient when the machine has roughly ≤ 6 States, one Trigger source, no per-State data, and no need to enumerate legal moves at runtime.

**Level 2 — an explicit transition table.** The topology becomes a value; Guards become named predicates; the machine becomes inspectable and graph-testable. Warranted the moment a second Trigger source appears (a queue consumer, a timer), because that is when the "guarded setter" logic starts getting duplicated.

**Level 3 — the State pattern or hybrid.** Warranted when States carry distinct data or entry/exit Actions differ meaningfully per State ([Chapter 2](../02-state-pattern-vs-transition-table-vs-framework/README.md)).

The failure mode of level 1 is subtle and worth naming: guarded setters put the Transition rules in *methods on the entity*, which is correct and cheap, but they leave the rules **non-enumerable**. `trip.assignDriver()` knows it requires `REQUESTED`; nothing can ask "what can a `REQUESTED` trip do?" without reading every method. That is exactly the capability the API layer needs, and its absence is the usual trigger for promoting level 1 to level 2.

### The migration path from implicit to explicit

This is the part most treatments skip, and it is the part that matters, because nobody gets to design an order lifecycle on a greenfield. The migration is a six-phase expand/contract with no big-bang cutover and a rollback at every phase.

```mermaid
flowchart TD
    P1["1. Derive: write the flag->Status function<br/>as a pure, tested function. No schema change."]
    P2["2. Add shadow column: status NULL-able,<br/>no constraint yet. No behavior change."]
    P3["3. Backfill + reconcile job:<br/>compute status from flags for all rows,<br/>report combinations the function cannot classify."]
    P4["4. Dual-write: every existing write path<br/>sets flags AND status. Alert on divergence."]
    P5["5. Flip reads to status; introduce the<br/>transition-evaluation layer as the only writer."]
    P6["6. Contract: add CHECK + NOT NULL,<br/>drop the flag columns."]
    P1 --> P2 --> P3 --> P4 --> P5 --> P6
```

Phase 3 is the one that pays for the whole exercise before any code has changed behavior. The reconciliation job's output is a census of illegal combinations that already exist in production data — and there are always some. Those rows must be triaged by the business, not silently mapped: an order that is both `is_shipped` and `cancelled_at IS NOT NULL` is either a shipped order someone cancelled in the admin UI (real money left the building) or a cancelled order the warehouse shipped anyway. Only the business can say which State it should land in.

Phase 4's divergence alert is the safety net. If `derive(flags) != status` for any row after a write, a write path was missed. Run this for at least one full business cycle — long enough for the monthly batch job nobody remembered to appear in the logs.

Phase 5 is the only phase that changes behavior, and it changes it in the safest possible order: reads first (which are reversible by a feature flag), then writes funnelled through the evaluation layer. Once the evaluation layer is the sole writer, previously-impossible-to-enforce Guards become enforceable, and the Transition Log starts accumulating real history.

Phase 6 is deferred deliberately. Dropping the flags is irreversible and buys nothing but tidiness; do it after a full cycle of confidence, and never in the same release as phase 5.

### Backfilling the Transition Log

A newly explicit machine has a `status` but no history. Timestamp columns can seed a partial Transition Log — `paid_at`, `shipped_at`, `delivered_at` become log rows with `trigger = 'BACKFILL'` and a metadata marker. This is worth doing, with one discipline: backfilled rows must be *marked* as derived, never presented as observed. A support engineer looking at an order's history must be able to tell "we recorded this happening" from "we inferred this happened."

## Model / Design

The same order lifecycle, both ways. Implicitly, as columns:

| paid | shipped | delivered | cancelled_at | refunded | Meaning |
|---|---|---|---|---|---|
| f | f | f | NULL | f | placed |
| t | f | f | NULL | f | paid |
| t | t | f | NULL | f | shipped |
| t | t | t | NULL | f | delivered |
| f | f | f | set | f | cancelled before payment |
| t | f | f | set | t | cancelled after payment, refunded |
| t | t | f | set | f | **illegal** — cancelled after shipping, no refund |
| f | t | ? | ? | ? | **illegal** — shipped without payment |

Explicitly, as a machine:

```mermaid
stateDiagram-v2
    [*] --> Placed : placeOrder
    Placed --> Paid : paymentCaptured [amountMatchesTotal]
    Placed --> Cancelled : cancel [actor == customer]
    Paid --> Packed : pack [allItemsPicked]
    Paid --> Refunded : cancel [not yet shipped]
    Packed --> Shipped : ship [carrierAccepted]
    Shipped --> Delivered : deliveryConfirmed
    Shipped --> Returned : returnInitiated [withinReturnWindow]
    Delivered --> Returned : returnInitiated [withinReturnWindow]
    Returned --> Refunded : refundIssued [itemInspected]
    Delivered --> [*]
    Cancelled --> [*]
    Refunded --> [*]
```

The explicit form makes three things visible that the flag table cannot express at all: that `cancel` is only reachable before shipping (after that it is a *return*, a different Transition with a different Guard and a different Action), that `Returned` is reachable from two origin States, and that `Refunded` is a Terminal State reachable by two distinct routes.

### Choosing the level

| Signal | Level 1: enum + guarded setters | Level 2: transition table | Level 3: State pattern / hybrid |
|---|---|---|---|
| State count | ≤ 6 | any | ≤ 12 practical |
| Trigger sources | one (a single service's API) | two or more | any |
| Per-State data | none | none or on Context | substantial and distinct |
| Need to enumerate legal moves at runtime | no | yes | via added method |
| Guards | inline `if` in the setter | named, reusable predicates | inside the State object |
| Typical domain | internal tool, simple booking | Trip, Order, Subscription | ATM, vending machine, game character |

## Code

**Phase 1 — the derivation function.** Pure, exhaustive, and the single owner of the flag→Status mapping. `UNCLASSIFIED` is a first-class outcome, not an exception, because phase 3 needs a census of what it cannot classify.

```java
package com.handbook.statemachine.migration;

record OrderFlags(boolean paid, boolean shipped, boolean delivered,
                  Instant cancelledAt, boolean refunded) {}

final class OrderStatusDeriver {

    static DerivedStatus derive(OrderFlags f) {
        boolean cancelled = f.cancelledAt() != null;
        if (f.refunded())                          return ok(REFUNDED);
        if (cancelled && !f.shipped())             return ok(CANCELLED);
        if (cancelled && f.shipped())              return unclassified("cancelled after shipping, not refunded");
        if (f.shipped() && !f.paid())              return unclassified("shipped without payment");
        if (f.delivered())                         return ok(DELIVERED);
        if (f.shipped())                           return ok(SHIPPED);
        if (f.paid())                              return ok(PAID);
        return ok(PLACED);
    }

    sealed interface DerivedStatus {
        record Classified(OrderStatus status) implements DerivedStatus {}
        record Unclassified(String reason) implements DerivedStatus {}
    }
}
```

**Phase 4 — dual write with divergence detection.** The assertion runs in production and alerts; it does not throw, because a missed write path should page an engineer, not fail a customer's checkout.

```java
@Component
class DualWriteReconciler {

    private final MeterRegistry meters;

    /** Called after every order write while phase 4 is active. */
    void verify(Order order) {
        var derived = OrderStatusDeriver.derive(order.flags());
        if (derived instanceof Classified c && c.status() != order.status()) {
            meters.counter("order.status.divergence",
                    "derived", c.status().name(), "explicit", order.status().name()).increment();
            log.warn("Divergence on order {}: flags imply {}, status column says {}",
                    order.id(), c.status(), order.status());
        }
    }
}
```

**Level 1 done properly.** Guarded setters are legitimate at small scale, but the Guard must reject rather than skip, and the Transition must be recorded.

```java
@Entity
public class Order {

    @Enumerated(EnumType.STRING) private OrderStatus status;
    @Version private long version;

    /** Level 1: rules live in methods. Correct, cheap, and not enumerable. */
    public void pack(Trigger trigger, PickResult pick) {
        require(status == PAID, trigger);                  // Guard
        require(pick.allItemsPicked(), trigger, "items missing");
        transitionTo(PACKED, trigger);
    }

    private void require(boolean condition, Trigger t) {
        if (!condition) throw new InvalidTransitionException(status, t.type());
    }

    private void transitionTo(OrderStatus to, Trigger t) {
        log.add(TransitionLogEntry.of(id, nextSequence(), status, to, t));
        this.status = to;
        this.statusChangedAt = Instant.now();
    }
}
```

The `transitionTo` helper is the smallest possible version of the persistence-layer contract from [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md): never assign `status` directly, always through one method that also appends the log. A codebase where `this.status =` appears in more than one place has already lost the ability to trust its own history.

## Database

The expand/contract schema changes, in order. Nothing here is irreversible until the final step.

```sql
-- Phase 2: shadow column, no constraint, no NOT NULL. Fully reversible.
ALTER TABLE orders ADD COLUMN status VARCHAR(32);
ALTER TABLE orders ADD COLUMN status_changed_at TIMESTAMPTZ;
ALTER TABLE orders ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

-- Phase 3: census of what the deriver cannot classify. Run before writing anything.
SELECT is_paid, is_shipped, is_delivered, (cancelled_at IS NOT NULL) AS cancelled,
       is_refunded, count(*)
  FROM orders
 GROUP BY 1,2,3,4,5
 ORDER BY count(*) DESC;

-- Phase 3: backfill the classifiable rows.
UPDATE orders SET status = CASE
    WHEN is_refunded                             THEN 'REFUNDED'
    WHEN cancelled_at IS NOT NULL AND NOT is_shipped THEN 'CANCELLED'
    WHEN is_delivered                            THEN 'DELIVERED'
    WHEN is_shipped  AND is_paid                 THEN 'SHIPPED'
    WHEN is_paid                                 THEN 'PAID'
    WHEN NOT is_paid AND NOT is_shipped AND cancelled_at IS NULL THEN 'PLACED'
    ELSE NULL                                    -- illegal combos stay NULL for triage
END
WHERE status IS NULL;

-- Phase 3: seed a marked, partial Transition Log from the timestamp columns.
INSERT INTO transition_log (id, context_id, sequence_no, from_status, to_status, trigger, metadata, occurred_at)
SELECT gen_random_uuid(), o.id, 1, NULL, 'PAID', 'BACKFILL',
       '{"derived": true, "source": "orders.paid_at"}'::jsonb, o.paid_at
  FROM orders o WHERE o.paid_at IS NOT NULL;

-- Phase 6: contract. Do this a full business cycle after phase 5, never in the same release.
UPDATE orders SET status = 'PLACED' WHERE status IS NULL AND /* triaged as such */ true;
ALTER TABLE orders ALTER COLUMN status SET NOT NULL;
ALTER TABLE orders ADD CONSTRAINT orders_status_valid CHECK (status IN
    ('PLACED','PAID','PACKED','SHIPPED','DELIVERED','CANCELLED','RETURNED','REFUNDED'));
ALTER TABLE orders DROP COLUMN is_paid, DROP COLUMN is_shipped,
                   DROP COLUMN is_delivered, DROP COLUMN is_refunded;
```

One index earns its place immediately after the migration — the operational query "which Contexts are stuck?", which was impossible to write against flags:

```sql
CREATE INDEX idx_orders_status_stuck ON orders (status, status_changed_at)
    WHERE status NOT IN ('DELIVERED','CANCELLED','REFUNDED');

-- "Orders sitting in a non-Terminal State longer than their SLA."
SELECT status, count(*), min(status_changed_at)
  FROM orders
 WHERE status NOT IN ('DELIVERED','CANCELLED','REFUNDED')
   AND status_changed_at < now() - INTERVAL '48 hours'
 GROUP BY status;
```

## Tradeoffs

| Decision | Implicit (flags) | Explicit (`status`) | Position |
|---|---|---|---|
| Illegal combinations | Representable and present in real data | Rejected by `CHECK` | Explicit — unrepresentable beats validated |
| Adding a lifecycle stage | New boolean column, touch every read path | New enum value + rows in the table | Explicit |
| Two genuinely orthogonal facts | Correct — this is what flags are for | Wrong — causes State-set explosion | Implicit. Do not model `email_verified` as a State. |
| Concurrency control | Nothing coherent to version | `status` + `version` | Explicit |
| Query "how many are stuck in X?" | Multi-column predicate, no useful index | One indexed predicate | Explicit |
| Migration cost | zero | 6 phases, one full business cycle | Pay it. The census in phase 3 alone finds real money bugs. |
| Level 1 (guarded setters) vs level 2 (table) | Cheaper, rules on the entity | Rules enumerable and inspectable | Level 1 until a second Trigger source exists; then level 2. |
| Dropping the old flag columns | — | Irreversible | Defer to a separate release long after cutover. |

## Interview Angle

- "Would you add an `is_cancelled` boolean, or a `status` value?" The expected reasoning is about representable illegal combinations, not aesthetics. A candidate who says "flags because it's simpler" without asking whether any combination is illegal has skipped the diagnostic.
- The sharpest test is a migration question: "this order table has five flags and 40 million rows and is written by six services — get me to a `status` column with no downtime." Expand/contract with a shadow column, a dual-write divergence alarm, and a deliberately deferred drop is the answer. A single `UPDATE` plus a deploy is not.
- Watch for candidates who over-model. Proposing a State pattern with entry/exit Actions for a three-State internal admin tool is the mirror-image mistake and reads as inexperience just as loudly as flags do.
- Ask what happens to rows whose flag combination is illegal. "I'd map them to the nearest sensible State" is wrong: those rows represent real business incidents and need triage, not a default branch.
- Ask how they'd reconstruct history after the migration. Strong answers seed a partial Transition Log from timestamps *and* mark those rows as derived rather than observed.

## Key Takeaways

- The diagnostic for a hidden state machine is precise: if some flag combinations are illegal, or if the order of setting them matters, the lifecycle is a state machine being modelled implicitly.
- Truly orthogonal attributes (`email_verified`, `two_factor_enabled`) are not States and must not be promoted into a State set.
- Implicit modeling loses four things: a single owner of the derived Status, an enforceable Guard site, a target for concurrency control, and reconstructible history.
- Explicitness has three levels — guarded setters, transition table, State pattern — and the promotion trigger from level 1 to level 2 is the arrival of a second Trigger source.
- Migrate with expand/contract: derive, shadow column, backfill with a census of illegal combinations, dual-write with divergence alerting, flip reads then writes, and drop the flags last in a separate release.
- Never assign `status` in more than one place in the codebase; route every assignment through one method that also appends the Transition Log.
