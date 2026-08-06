# Domain Boundaries

> A `status` column is not a state machine. Where does this problem class end, and when is reaching for a State machine the wrong move?

**Depends on:** [Transition Models](../05-transition-models/README.md), [Guards and Invariants](../06-guards-and-invariants/README.md), [Triggers vs Actions vs Side Effects](../07-triggers-vs-actions-vs-side-effects/README.md)
**Used by:** [Glossary and Decision Framework](../09-glossary-and-decision-framework/README.md), [Explicit vs Implicit Modeling](../../part-3-architecture/03-explicit-vs-implicit-modeling/README.md)

## Core Idea

The machinery of the previous six chapters — first-class Transitions, named Guards, entry/exit Actions, a Transition Log, an outbox — is worth its cost only when the problem is genuinely state-machine shaped. Plenty of entities have a `status` column and are not state machines: the column is a *label* for filtering and reporting, every value is reachable from every other, and nothing happens as a consequence of changing it.

Applying this book's apparatus to such an entity produces a ceremonial layer that slows every change and prevents nothing. Failing to apply it where it belongs produces the `if/else` ladder from [Chapter 1](../01-understanding-state-machine-systems/README.md). The skill is telling the two apart quickly, and knowing that the answer can change over a system's life.

## Concept

### The three-signal test

A state machine is warranted when all three of these hold. Two out of three is a borderline case; one is a plain labeled entity.

**Signal 1 — Restricted reachability.** Not every value is reachable from every other. A Trip cannot go from `COMPLETED` back to `REQUESTED`. If any value can legitimately follow any other, there is no topology to model, and a transition table would be a fully populated matrix expressing nothing.

**Signal 2 — Conditional legality.** Whether a change is permitted depends on the current value plus other Context data, in a rule someone can state. `startTrip` requires `DRIVER_ASSIGNED` and the driver near the pickup. If the only rule is "the caller is authorized to edit this record", that is authorization, not a Guard.

**Signal 3 — Consequential change.** Something must happen because the value changed: money moves, a notification fires, a resource is released, a timer starts. If changing the value only changes what the record looks like in a list view, there are no Actions, and two-thirds of the machinery has nothing to do.

```mermaid
flowchart TD
    A["Entity has a status column"] --> B{"Is reachability restricted?<br/>Are some value pairs illegal?"}
    B -->|No| CRUD["Labeled CRUD entity —<br/>validate the enum, done"]
    B -->|Yes| C{"Does legality depend on<br/>current value + other data?"}
    C -->|No| ENUMONLY["Ordered enum + a simple<br/>advance check is enough"]
    C -->|Yes| D{"Does anything happen<br/>because it changed?"}
    D -->|No| LIGHT["Transition table only —<br/>no Actions, no outbox"]
    D -->|Yes| E{"Are any consequences<br/>externally visible?"}
    E -->|No| MID["Transition table + Actions +<br/>Transition Log"]
    E -->|Yes| FULL["Full apparatus: Guards, Actions,<br/>Log, outbox, idempotency"]
```

The diagram's value is that it has four outcomes, not two. "Is this a state machine?" is not a yes/no question — it is a question about how much of the apparatus is justified, and the middle answers are the common ones.

### What a labeled CRUD entity looks like

A support ticket's `priority` field is `LOW | MEDIUM | HIGH | URGENT`. It looks like a State: a small closed set, stored in a column, shown in the UI.

It fails all three signals. Any priority can follow any other — an agent may reclassify `URGENT` to `LOW` and back. Legality depends only on the agent's role, not on the current priority. And nothing happens because of the change beyond the record looking different in queues.

The correct treatment is a validated enum column and an `UPDATE`. No transition table, no Guards, no Transition Log — though an ordinary audit trail may still be wanted for accountability, which is a different requirement from a Transition Log and should not be confused with one.

Other genuine examples of labels masquerading as States:

| Field | Why it is not a State |
|---|---|
| `Product.visibility` = `DRAFT/PUBLISHED/ARCHIVED` | Borderline — restricted reachability if archived is one-way, but usually no Guards and no consequences beyond a search index update |
| `User.locale`, `User.timezone` | Closed set, but fully interchangeable and inconsequential |
| `Invoice.currency` | Closed set, immutable after creation — that is an invariant, not a lifecycle |
| `Task.assignee_status` = `ASSIGNED/UNASSIGNED` | Derived from whether `assignee_id` is null; storing it is denormalization, not State |
| `Article.category` | Pure classification |

The `Product.visibility` row is instructive because it is a real judgment call. If archiving is irreversible and triggers de-indexing, cache purging, and a notification to sellers, then it has restricted reachability and consequences, and it *is* a small state machine. If it is a reversible display toggle, it is a label. The same field name, different systems, different answers — which is why the test is about properties, not vocabulary.

### The impostor: an ordered enum with no Guards

The most common borderline case is an entity whose status only moves forward, with no other conditions and no consequences. An internal document with `DRAFT → IN_REVIEW → FINAL`, where any editor can advance it and nothing happens on advance.

This passes signal 1 and fails 2 and 3. The proportionate design is a single ordering check:

```java
public enum DocumentStatus {
    DRAFT, IN_REVIEW, FINAL;

    boolean canAdvanceTo(DocumentStatus target) {
        return target.ordinal() == this.ordinal() + 1;
    }
}
```

Six lines, and it captures everything the requirement contains. Building a `TransitionRegistry` with three definitions, three no-op Guards, and a `transition_log` table for this is not caution — it is cost with no matching benefit, and it makes the next engineer believe there are rules to be careful about when there are none.

The honest position: if the entire lifecycle rule fits in `canAdvanceTo`, use `canAdvanceTo`. Escalate when a Guard appears that is not about ordering, or when the first Action appears.

### The other failure: distributing one lifecycle across several entities

The opposite boundary error is subtler. A single lifecycle gets split across multiple tables, each with its own status column, and the true State becomes a join.

```mermaid
flowchart LR
    O["orders.status<br/>PLACED"] --- P["payments.status<br/>CAPTURED"]
    P --- S["shipments.status<br/>PENDING"]
    S --- R["refunds.status<br/>NONE"]
    R -.->|"'Is this order shippable?'<br/>requires all four"| Q["Answer lives in no single place"]
```

Now "can this order ship?" reads four tables, the combination `(PLACED, CAPTURED, PENDING, NONE)` has no name, and there is no transaction boundary that keeps the four consistent. The implicit-state problem from [Chapter 3](../03-classification-framework/README.md) has reappeared at table granularity rather than field granularity, which makes it harder to see and harder to fix.

The resolution is to identify which entity *owns* the lifecycle and make the others either sub-lifecycles it consults or independent Contexts with their own machines. An `Order` owning `PLACED → PAID → PACKED → SHIPPED → DELIVERED` while a `Payment` runs its own `AUTHORIZED → CAPTURED → SETTLED` is correct, provided the Order's Guards read the Payment's *current* Status and the Order's own status is never derived on the fly from it. Two coupled machines with clear ownership beat one machine whose State is a join.

The test for whether something deserves its own Context: does it have a lifecycle that continues independently after the parent reaches a Terminal State? A Payment does — a refund can happen after the Order is `DELIVERED`. A shipment's tracking updates do not; they are events against the Order. This is also the right answer to the temptation from [Chapter 5](../05-transition-models/README.md) to add `COMPLETED --> REFUNDED` to a Trip: the refund is a separate Context with its own lifecycle, correlated by `trip_id`, and adding that edge would instead destroy `COMPLETED`'s terminality.

### When not to reach for the State pattern specifically

Even when the problem *is* a state machine, the Gang of Four State pattern — one class per State — is often not the right implementation. Four situations where it is the wrong tool:

**Legality differs but behavior does not.** A Trip's five States all support the same operations with different permissions. One class per State yields five classes that differ only in which methods throw. A transition table says the same thing in ten rows and is reviewable at a glance.

**The State set is configuration.** A customer-defined approval workflow cannot have a class per State, because the States are not known at compile time. This needs the data-driven engine from [Chapter 3](../03-classification-framework/README.md).

**Triggers change more often than States.** Adding a Trigger means editing every State class. If the operation set is volatile and the State set is stable, the pattern's cost lands on the axis that moves.

**The Context is persisted and reconstituted per request.** Classic State-pattern examples are long-lived in-memory objects, which fits an embedded vending machine controller. A stateless web service loads a row, applies one Transition, and writes it back — instantiating a State object graph per request to hold no data is indirection that buys nothing. The table lookup matches the actual execution shape.

The pattern genuinely earns its place where per-State behavior is rich and divergent and the object is long-lived: a physical vending machine controller, a media player session, an ATM's session handling, a game character. [Part III's comparison](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) makes the choice systematically and [Part V](../../part-5-design-patterns/01-state-pattern/README.md) implements it properly.

### Adjacent problem classes it is easy to conflate

Four things resemble state machines and are governed by different mechanics. Knowing the difference prevents importing the wrong apparatus.

| Adjacent class | Resemblance | Actual difference |
|---|---|---|
| **Workflow / orchestration engine** | Both have steps and transitions | A workflow coordinates *multiple* participants over long durations with compensation; a state machine governs *one* object's internal condition. A Saga is the bridge — [Part IV](../../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md) |
| **Business rules engine** | Both evaluate conditions | Rules produce decisions from data with no notion of a current position; state machines are positional and the position persists |
| **Event sourcing** | Both keep an ordered history | Event sourcing is a *persistence* technique that can store a state machine's Transition Log; it is orthogonal, and using it does not make an entity a state machine |
| **Reservation / booking lifecycle** | A Reservation has States | Its core complexity is contention for scarce capacity, not conditional behavior. Its lifecycle is a small state machine *inside* a larger allocation problem — see the sibling Resource Booking handbook |

The last row states the boundary between this book and its siblings. A `Reservation` moving `HELD → CONFIRMED → FULFILLED` is a state machine and this book's vocabulary applies. But the hard part of that system is deciding *who gets the last seat*, which is an allocation and concurrency problem this book does not address. Conversely, a `Trip` also involves matching a driver, but the hard part is the lifecycle. Same shapes, different centers of gravity — pick the book by where the difficulty is.

### Boundaries move

A design that was correctly a labeled enum can become a state machine, and this is the normal direction of travel. The `DRAFT → IN_REVIEW → FINAL` document above becomes a state machine the moment any of these lands:

- "Only a document with all sections complete may enter review." (First real Guard.)
- "Publishing notifies all subscribers." (First external side effect.)
- "A document in review for 14 days returns to draft automatically." (First timer-driven Transition, and the first stuck-State risk.)
- "We need to know who moved it to FINAL and when." (First Transition Log requirement.)

The migration path matters because it is walked constantly. Introduce the transition table first — it is additive and immediately replaces scattered checks. Add the Transition Log second, because history that was not captured cannot be recovered later, so every day without it loses data permanently. Add the outbox only when the first external side effect appears. Refactoring toward one class per State is last and often unnecessary.

The reverse direction — a state machine simplifying into a label — is rare but real, usually when a feature is retired and its Guards and Actions are deleted, leaving ceremonial Transitions. Deleting the machinery then is legitimate, and the transition table makes that safe to verify because the Guards and Actions are visible in one place.

## Model / Design

The proportionate design at each level, stated as a table so the escalation is explicit:

| Level | Justified by | Design | Cost |
|---|---|---|---|
| 0 — Label | Closed set, free reachability | Enum column + `CHECK` constraint | One migration |
| 1 — Ordered | Restricted reachability only | Enum with `canAdvanceTo` | ~10 lines |
| 2 — Guarded | Conditional legality | Transition table + named Guards + typed rejections | A registry and a Guard package |
| 3 — Consequential | Internal Actions on Transitions | Level 2 + entry/exit Actions + Transition Log | An append-only table |
| 4 — Externally consequential | Externally visible side effects | Level 3 + outbox + idempotency keys + dispatcher | An outbox table, a dispatcher, retry and DLQ handling |

Most business entities sit at level 0 or 1 and should stay there. The systems in this book's case studies sit at 3 or 4. Choosing level 4 for a level-1 problem is the failure this chapter exists to prevent, and it is at least as common as the `if/else` ladder — it just gets criticized less because it looks like rigor.

The level is also not global to a system. An e-commerce platform's `Order` is level 4, its `Product.visibility` is level 1, and its `Article.category` is level 0. Applying one level uniformly across every entity is a smell in either direction.

## Code

The level-1 design in full — deliberately small, to make the contrast concrete:

```java
public enum DocumentStatus {
    DRAFT, IN_REVIEW, FINAL;

    public boolean canAdvanceTo(DocumentStatus target) {
        return target.ordinal() == this.ordinal() + 1;
    }
}

@Transactional
public void advance(UUID documentId, DocumentStatus target) {
    Document doc = repository.findById(documentId).orElseThrow();
    if (!doc.status().canAdvanceTo(target)) {
        throw new InvalidTransitionException(doc.status(), target);
    }
    doc.setStatus(target);
}
```

Even at level 1, one thing from the full apparatus is kept: the rejection is a typed `InvalidTransitionException` naming both the source and the requested target, not a silent return. That principle from [Chapter 6](../06-guards-and-invariants/README.md) costs nothing and is never wrong at any level.

The same lifecycle promoted to level 3, once a Guard and an Action arrive:

```java
@Bean
TransitionRegistry<Document, DocumentStatus> documentRegistry(DocumentGuards g, DocumentActions a) {
    return TransitionRegistry.<Document, DocumentStatus>builder()
        .add("document.submit-for-review", DRAFT, SubmitForReview.class,
             g.allSectionsComplete(), IN_REVIEW, a.notifyReviewersAndStart14DayTimer())
        .add("document.review-timeout", IN_REVIEW, ReviewTimeout.class,
             g.elapsedAtLeast(Duration.ofDays(14)), DRAFT, a.notifyAuthorOfLapse())
        .add("document.finalize", IN_REVIEW, Finalize.class,
             g.hasRequiredApprovals(2), FINAL, a.lockAndPublish())
        .build();
}
```

```mermaid
stateDiagram-v2
    [*] --> Draft : create
    Draft --> InReview : submitForReview [allSectionsComplete]
    InReview --> Draft : reviewTimeout [elapsed >= 14 days]
    InReview --> Final : finalize [approvals >= 2]
    Final --> [*]
```

Three requirements changed and the design escalated two levels. The `InReview --> Draft` timeout edge is what makes `IN_REVIEW` non-stuck, and it is exactly the kind of edge that the level-1 `canAdvanceTo` model could not express at all — `ordinal() + 1` forbids going backwards, so the requirement itself forced the escalation.

## Database

Level 0 and 1 need one column and one constraint:

```sql
ALTER TABLE documents
    ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    ADD CONSTRAINT documents_status_valid
        CHECK (status IN ('DRAFT','IN_REVIEW','FINAL'));
```

Level 3 adds the Transition Log, which is where the cost step is real:

```sql
-- Reuses the shared transition_log from Chapter 5; nothing document-specific is needed.
-- context_type = 'Document' distinguishes rows.
SELECT sequence_no, transition_name, from_status, to_status, actor, occurred_at
FROM transition_log
WHERE context_type = 'Document' AND context_id = $1
ORDER BY sequence_no;
```

That a level-3 promotion needs no new table — only a new `context_type` value in a shared log — is an argument for building the shared `transition_log` once per service rather than per entity. It makes escalation cheap, which in turn makes it more likely that teams escalate when they should instead of bolting a boolean onto the Context.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Status field with free reachability | Model as a state machine | Validated enum column | Enum column; a fully populated transition matrix expresses nothing |
| Forward-only status, no Guards | Transition registry | Enum `canAdvanceTo` | `canAdvanceTo`; escalate when the first non-ordering Guard appears |
| Lifecycle spanning several tables | Derive State by joining | One owning Context; others are their own machines | Own it explicitly; a joined State has no transaction boundary and no name |
| Sub-entity with its own lifecycle | Extra States on the parent | Separate Context correlated by id | Separate Context if it outlives the parent's Terminal State |
| State pattern vs table | One class per State always | Table when only legality differs | Table; classes are for divergent *behavior*, not divergent permissions |
| Transition Log timing | Add when history is requested | Add at level 3, before it is requested | Add early; unrecorded history is unrecoverable |
| Apparatus level | Uniform across all entities | Per entity | Per entity; uniformity in either direction is a smell |

## Interview Angle

- Being asked to "design an order management system" and immediately building a state machine for every entity is over-application. Naming which entities have real lifecycles and which merely have labels is a scoping signal interviewers reward.
- "Does this need a state machine?" is sometimes a genuine question rather than a prompt. The three signals — restricted reachability, conditional legality, consequential change — give a defensible answer in one sentence.
- The strongest answer to "isn't the State pattern overkill here?" is agreement plus a reason: when only legality differs and behavior does not, a transition table says the same thing in less code and is easier to review as a whole.
- Expect a probe about a field like `priority` or `category` mixed in with real States. Treating them all uniformly is the trap.
- Mentioning that the boundary moves — and naming the specific triggers for escalation (first real Guard, first external side effect, first timeout, first history requirement) — shows experience with systems over time rather than at a single design moment.

## Key Takeaways

- Three signals justify the full apparatus: restricted reachability, conditional legality, and consequential change. All three, or scale the design down.
- Escalation has five levels from validated enum to full outbox-and-idempotency; most entities belong at level 0 or 1 and applying level 4 uniformly is as much a design failure as an `if/else` ladder.
- A `status` column whose values are freely interchangeable and inconsequential is a label; model it as a validated enum and stop there.
- A lifecycle whose true State is a join across several tables has the implicit-state problem at table granularity; pick one owning Context and let genuinely independent sub-lifecycles be their own Contexts.
- The State pattern is for divergent per-State *behavior* on long-lived objects, not for divergent permissions on rows loaded per request.
- Typed rejections naming source and requested target are worth keeping at every level, including level 1.
- Next: [Glossary and Decision Framework](../09-glossary-and-decision-framework/README.md) consolidates Part I's vocabulary and the repeatable ten-question procedure.
