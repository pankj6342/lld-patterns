# Design Checklist

The list to work through before and during the design of any state-machine or lifecycle system, ordered so that each answer constrains the next.

This is the operational form of the ten-question decision framework in [Part I, Chapter 9](../part-1-foundations/09-glossary-and-decision-framework/README.md). That chapter explains *why* each question matters and what defect follows from skipping it; this list is what to actually tick off in a design review. Each item names the artifact it produces, and every item links to the chapter that owns it.

Work top to bottom. Items in **Section 0** decide whether the rest of the list applies at all.

---

## Section 0 — Is this a state machine?

Over-applying the apparatus is a real design failure, not a safe default. Run the three-signal test from [I.8](../part-1-foundations/08-domain-boundaries/README.md) before building anything.

- [ ] **Restricted reachability.** Some pairs of `status` values are illegal in sequence. If any value may legitimately follow any other, this is a labeled CRUD entity — validate the enum and stop. → [I.8](../part-1-foundations/08-domain-boundaries/README.md)
- [ ] **Conditional legality.** Whether a change is permitted depends on the current value *plus* other Context data, in a rule someone can state out loud. "The caller is authorized to edit this record" is authorization, not a Guard. → [II.5](../part-2-domain-model/05-guard/README.md)
- [ ] **Consequential change.** Something happens *because* the value changed — money moves, a notification fires, a resource is released, a timer starts. If the change only alters how a row looks in a list view, there are no Actions and two-thirds of the machinery has nothing to do. → [I.7](../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md)
- [ ] **Apparatus level chosen deliberately**, from the four outcomes in [I.8](../part-1-foundations/08-domain-boundaries/README.md): validated enum → ordered enum with an advance check → transition table with Actions and a Log → full apparatus with outbox and idempotency. Uniform application in either direction is the failure.
- [ ] **One lifecycle, one Context.** The lifecycle is not distributed across several entities each holding a fragment of it (an `Order`, a `Shipment`, and a `Payment` each with a partial view of the same progression). → [I.8](../part-1-foundations/08-domain-boundaries/README.md), [II.1](../part-2-domain-model/01-entities-aggregates-relationships/README.md)
- [ ] **Not an adjacent problem class.** Scarce-capacity mediation is a booking problem; fact propagation to unknown parties is a pub/sub problem. Both have lifecycles, but the lifecycle is not the hard part. → [I.8](../part-1-foundations/08-domain-boundaries/README.md)

If Section 0 says "labeled enum", stop here. The rest of this list costs more than it returns.

---

## Section 1 — The State set (framework question 1)

**Artifact:** the State list, each marked terminal or not, terminal ones marked with a kind.

- [ ] Every State **named for a condition, not an activity** — `DISPENSING` is a condition the machine is in, `dispense` is a Trigger. → [I.4](../part-1-foundations/04-state-models/README.md)
- [ ] The set is **genuinely finite**: no quantity (balance, counter, retry count, remaining duration) has been promoted to a State. Quantities are Context data that participate in Guards. → [I.3](../part-1-foundations/03-classification-framework/README.md)
- [ ] **No boolean flag beside `status` appears in any Guard.** Such a flag is an undiscovered State multiplying the space invisibly. Derived or generated flags are fine. → [II.3](../part-2-domain-model/03-state/README.md), [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md)
- [ ] Every State is **reachable from the initial State** — assert it as a graph test over the transition table. → [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)
- [ ] Some **Terminal State is reachable from every State** — the check that catches stuck States. → [I.2](../part-1-foundations/02-universal-lifecycle-pattern/README.md)
- [ ] Each Terminal State carries a **terminal kind** (success / cancelled / failed) as an enum, not an `is_closed` boolean, because billing, compensation, and metrics branch on the kind. → [II.8](../part-2-domain-model/08-terminal-state/README.md)
- [ ] The **initial State is chosen deliberately**, and creating a Context in it runs that State's entry Actions (including arming its timers). → [I.2](../part-1-foundations/02-universal-lifecycle-pattern/README.md)
- [ ] **Terminal is not conflated with inactive, archived, or soft-deleted.** A soft-deleted `IN_PROGRESS` Trip is still `IN_PROGRESS`. → [II.8](../part-2-domain-model/08-terminal-state/README.md)
- [ ] If "reopening" a Terminal Context is a requirement, it is modelled as a **new Context or a non-terminal State**, not as an outgoing edge from a Terminal State. → [II.8](../part-2-domain-model/08-terminal-state/README.md)
- [ ] The **State-versus-Status mapping is written down** if they differ: which internal States project to which customer-visible Status. → [I.4](../part-1-foundations/04-state-models/README.md)

---

## Section 2 — Triggers (framework question 2)

**Artifact:** the Trigger list with a source per Trigger, and the delivery mode of each.

- [ ] Every Trigger classified as **`COMMAND`, `EVENT`, or `TIMER`** — a per-edge property, and the property that decides API shape, consumer design, and scheduler strategy. → [I.3](../part-1-foundations/03-classification-framework/README.md), [II.6](../part-2-domain-model/06-trigger-and-event/README.md)
- [ ] Trigger names are **imperative and business-meaningful** (`assignDriver`, not `setStatusToAssigned`). → [II.6](../part-2-domain-model/06-trigger-and-event/README.md)
- [ ] Every Trigger carries a **`triggerId` and a `firedAt`**. → [II.6](../part-2-domain-model/06-trigger-and-event/README.md)
- [ ] Trigger payloads carry **facts, not instructions** — "driver is at (lat, lng) as of T", not "please start the trip". → [II.6](../part-2-domain-model/06-trigger-and-event/README.md)
- [ ] **Every non-terminal State whose exit depends on a party the system does not control has a time-driven escape edge.** This single audit is the highest-yield lifecycle review there is. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
- [ ] Each time-driven Transition classified among the five kinds — timeout, phase timer, absolute deadline, self-rearming renewal, dwell alert — because their alerting is different and in two cases opposite. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
- [ ] The **exposed Trigger set is a deliberate subset** of the full set. Timer-driven Triggers are not externally invokable. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] For each event-sourced Trigger, the **sweep that recovers a lost delivery** is named. The machine's correctness never rests on a message or a timer actually arriving. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md), [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md)
- [ ] **Self-transitions and internal transitions distinguished**: does this Trigger re-run entry/exit Actions (and re-arm timers) or not? → [I.5](../part-1-foundations/05-transition-models/README.md)

---

## Section 3 — Guards (framework question 3)

**Artifact:** named Guard clauses per Transition, each marked retryable or not, each traced to the invariant it protects.

- [ ] Every Guard is **named**, and the name appears in the rejection. `false` is not a diagnosis. → [II.5](../part-2-domain-model/05-guard/README.md)
- [ ] Every Guard is **pure**: no I/O, no mutation. Facts it needs arrive on the Trigger payload. → [I.6](../part-1-foundations/06-guards-and-invariants/README.md)
- [ ] Guard facts are **gathered before the transaction opens**. A remote call inside a lock is a lock convoy and then a connection-pool exhaustion. → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)
- [ ] **Guard versus validation versus invariant** separated: validation examines only the payload; a Guard constrains one edge; an invariant must hold in every State. → [I.6](../part-1-foundations/06-guards-and-invariants/README.md)
- [ ] Guards on the same (source State, Trigger) pair are **mutually exclusive**, or declaration priority is explicit. Overlapping Guards make behavior depend on declaration order. → [I.3](../part-1-foundations/03-classification-framework/README.md)
- [ ] Where one Trigger has several possible targets, that is expressed as **several Transitions with disjoint Guards**, never as branching inside an Action. → [I.5](../part-1-foundations/05-transition-models/README.md)
- [ ] **No condition lives inside an Action.** A condition found in an Action is a Guard that ran too late, and the machine has already moved. → [II.7](../part-2-domain-model/07-action/README.md)
- [ ] Each Guard rejection marked **retryable or permanent**, because the client cannot infer which. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] Guards reading data the Context **does not own** are identified — each one is either folded into the aggregate, converted into a remote claim, or accepted as a coordination point. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md), [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)
- [ ] Monolithic multi-reason Guards decomposed into a **chain of single-reason links**, if there are more than about three reasons. → [V.8](../part-5-design-patterns/08-chain-of-responsibility/README.md)
- [ ] Guards needing runtime composition or query translation modelled as **Specifications**. → [V.10](../part-5-design-patterns/10-specification-pattern/README.md)

---

## Section 4 — Actions (framework question 4)

**Artifact:** the Action column of the transition table, each Action classified internal or externally visible.

- [ ] Each Action attached to a definite position: **exit** of the source, **on the edge**, or **entry** to the target. Entry is the default for "whenever we are in this State"; the edge for "because of this specific move". → [II.7](../part-2-domain-model/07-action/README.md)
- [ ] Action ordering is understood: **exit Actions innermost-first, entry Actions outermost-first**, neither running for levels common to both paths. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] Every Action classified **internal** (commits and rolls back with the transaction) or **externally visible** (survives rollback and therefore needs an outbox). → [I.7](../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md)
- [ ] Every externally visible Action goes through the **transactional outbox**: enqueued inside the Transition's transaction, dispatched after commit. No dual write. → [II.7](../part-2-domain-model/07-action/README.md)
- [ ] Every Action is **idempotent**, with a derived key (`{triggerId}:{ACTION_TYPE}`), because dispatch is at-least-once and a reaper may re-fire it. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] **No Action transitions its own Context.** Cascading transitions inside Actions produce unbounded, untraceable chains. → [II.7](../part-2-domain-model/07-action/README.md)
- [ ] **Action failure does not roll back the Transition.** The State already committed; the effect retries. Failing the caller after commit misinforms them. → [II.7](../part-2-domain-model/07-action/README.md)
- [ ] Two irreversible effects in one Transition are **split with an intermediate State** between them, so partial completion is recoverable. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md)
- [ ] Reactions by other subsystems are **published facts consumed by Observers**, not direct calls from the state machine into billing or notifications. → [V.4](../part-5-design-patterns/04-observer-pattern/README.md)
- [ ] The **cancel and failure paths have their Actions reviewed as carefully as the happy path.** A topologically correct diagram that charges a fee and forgets to release the reserved resource is the classic defect. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md)
- [ ] Timers armed and cancelled as **entry and exit Actions inside the Transition's transaction** — cancel before the mutation, arm after it with the new `version`. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)

---

## Section 5 — Idempotency and Invalid Transitions (framework questions 5 and 6)

**Artifact:** an idempotency key per Trigger, a fully populated (State × Trigger) matrix, an exception hierarchy, and an HTTP mapping.

- [ ] Idempotency key defined per Trigger as **`(contextId, triggerId)`**, scoped per Context, enforced by a unique index. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] For every (State × Trigger) cell, an explicit decision: **apply, absorb as a replay, or reject**. The matrix is fully populated with no blank cells. → [I.5](../part-1-foundations/05-transition-models/README.md)
- [ ] "Same key" and "same intent" kept distinct: a duplicate key is a replay; a **new** key requesting an already-applied Transition is a fresh Invalid Transition. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] Rejections are **typed exceptions** rooted at `StateMachineException` — `InvalidTransitionException`, `GuardFailedException`, `ConcurrentTransitionException`. → [BOOK_STYLE_GUIDE §5](../BOOK_STYLE_GUIDE.md)
- [ ] **No Invalid Transition is ever a silent no-op returning success.** This is the defect that hides missing revenue for weeks. → [I.5](../part-1-foundations/05-transition-models/README.md)
- [ ] HTTP mapping fixed: **`409`** for no Transition from here, **`422`** for a Guard failure with a retryable flag, **`412`** for a stale `If-Match`, never `400`. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] For event-sourced Triggers, the **rejection destination** is named — dead letter with the source Status recorded, since there is no caller to reject to. → [III.4](../part-3-architecture/04-event-driven-state-transitions/README.md)
- [ ] Rejections are **recorded separately** from the Transition Log (a `guard_violations` table), so a rejection never appears as a Transition and their rate becomes an operational signal. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)

---

## Section 6 — Structure: flat or hierarchical (framework question 7)

**Artifact:** a flat State list or a nested one, with the persisted representation and history semantics declared.

- [ ] Default is **flat**. Hierarchy is adopted only when three or more States share an outgoing edge or an entry/exit obligation. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] A composite that declares neither a shared edge nor shared entry/exit behavior is **pure indirection** — make it a reporting `Status` grouping instead. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] The current State is **always a leaf**; a composite is never occupied on its own, and the schema enforces the `status`/`substatus` pairing. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] Each composite declares **initial-substate or history entry** explicitly, and history is persisted so it survives a restart. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] Transition resolution is **innermost-first**, continuing upward when a child's Guard fails; the parent's edge is the group default. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] Orthogonal regions used **only** when both dimensions share identity, row, and lock — otherwise they are two Contexts in disguise. Nesting capped at two levels. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
- [ ] A combinatorial state explosion is read as a **signal that orthogonal dimensions were multiplied**, not that state machines fail to scale. → [I.3](../part-1-foundations/03-classification-framework/README.md)

---

## Section 7 — Representation

**Artifact:** the choice among guarded setters, transition table, State pattern, hybrid, or framework.

- [ ] Explicitness level chosen among the three in [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md): guarded setters (≤ ~6 States, one Trigger source, no per-State data), transition table (the moment a second Trigger source appears), State pattern or hybrid (States carry distinct data or per-State entry/exit behavior).
- [ ] If guarded setters were chosen, the **non-enumerability cost is accepted knowingly**: nothing can ask "what can a `REQUESTED` Trip do?" That is exactly what the API layer needs. → [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md)
- [ ] The decision procedure in [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) was walked, in order: runtime editability by non-engineers → hierarchy or parallel regions → per-State data → State count and inspectability.
- [ ] A framework is justified by **runtime editability, hierarchy with parallel regions, or cross-service compensation** — never by State count alone. → [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)
- [ ] Machine-level invariants asserted as **tests over the transition table**: reachability, terminal reachability, no duplicate (source, Trigger) pairs, every Trigger used, every State exited. → [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)
- [ ] States represented as an **enum** when data is uniform, a **sealed interface of records** when States carry different Guard-relevant fields. → [I.4](../part-1-foundations/04-state-models/README.md)
- [ ] A **Factory** reconstitutes State objects from the persisted `status`, and an unknown Status fails loudly rather than defaulting. → [V.7](../part-5-design-patterns/07-factory-pattern/README.md)
- [ ] The Transition pipeline is **one code path** (a Template Method or equivalent) so no caller can skip the Guard, the claim, the log append, or the outbox write. → [V.3](../part-5-design-patterns/03-template-method-pattern/README.md)

---

## Section 8 — Layering

**Artifact:** the four layers and the dependency direction between them.

- [ ] Four layers separated: **API / adapter**, **transition orchestration**, **domain machine**, **persistence**. Dependencies point inward. → [III.1](../part-3-architecture/01-layered-architecture-for-stateful-systems/README.md)
- [ ] The **controller is a translator only** — it builds a Trigger and renders an outcome. No Guard logic, no `status` assignment. → [III.1](../part-3-architecture/01-layered-architecture-for-stateful-systems/README.md)
- [ ] Invalid Transitions are **detected in the domain** and reported at the edge by one exception-mapping advice. → [III.1](../part-3-architecture/01-layered-architecture-for-stateful-systems/README.md)
- [ ] The machine definition is **loaded once, atomically, and versioned** — the one cache worth building first. → [III.9](../part-3-architecture/09-caching-state/README.md)
- [ ] Decision reads and display reads are served by **distinct repository types**, so a Guard can never accidentally read a replica. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md), [III.9](../part-3-architecture/09-caching-state/README.md)

---

## Section 9 — Ownership and persistence (framework questions 8 and 9)

Detailed schema items live in [Database Checklist](database-checklist.md); the design-level decisions are here.

- [ ] **Exactly one named writer per Context.** Every other service reads, and each reader either reads the owner or accepts staleness explicitly. → [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md)
- [ ] The **coordination group** identified — the smallest set of Contexts that must be decided together — because it is the sharding key and the lock scope. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)
- [ ] Persistence strategy chosen among **snapshot-only, log-only, or both**; the default is both, with the log authoritative and `status` a projection written in the same transaction. → [III.7](../part-3-architecture/07-persistence-strategies/README.md)
- [ ] Full event sourcing adopted only when **exact history is a requirement** or several materially different read models must be derived. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)
- [ ] **Append-only Transition Log from day one.** History not captured cannot be reconstructed later. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] Any value derived from mutable external data (a fare, a tax rate, a distance) is **recorded in the log entry's metadata at write time**, not recomputed at read time. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)
- [ ] **Log growth bounded** — time-partition cyclic machines, archive Terminal Contexts. An unbounded log is usually the symptom of a missing Context (the session, not the device, has the lifecycle). → [III.7](../part-3-architecture/07-persistence-strategies/README.md)
- [ ] The **linearizable zone is drawn**: Context row read, Guard inputs, claim, log append, dedup write. Everything else may be eventual. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] **Partition posture chosen per domain**: refuse when Actions are irreversible, degrade within a bounded loss envelope when offline value is real, fail safe when physics is involved. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] Cache policy follows immutability: **Terminal Contexts and log rows cacheable indefinitely, non-Terminal Status barely at all**, Guard facts never beyond the request. → [III.9](../part-3-architecture/09-caching-state/README.md)

---

## Section 10 — Concurrency and recovery (framework question 10)

Detailed items in [Concurrency Checklist](concurrency-checklist.md); the design-level decisions are here.

- [ ] Every State with outgoing Transitions from **two different Trigger sources** is marked as a race site. That set is the concurrency test plan. → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)
- [ ] Concurrency mechanism chosen per Context type: **conditional `UPDATE`**, **optimistic locking on `version`**, or **pessimistic `FOR UPDATE`**. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] Commit order fixed as **State first, Action from the outbox**, so the missing half of a crashed Transition is discoverable from the database alone. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] Every Transition whose Action can outlive the process has its own **explicit in-flight State with a stored deadline**. An unnamed in-flight step cannot be alerted on. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] A **reaper** exists, writes through the ordinary transition service, claims work with `SKIP LOCKED`, bounds its attempts, and escalates to `MANUAL_REVIEW`. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] **Unknown is never treated as failed.** Recovery probes the participant by idempotency key; unprobeable plus uncompensable means escalate to a human. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] Out-of-order defences separated from duplicate defences: **State-checking Guards** for late Triggers, **per-field sequence numbers** for two Triggers both legal from the same State. → [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)
- [ ] Elapsed-time and due-time separated: **monotonic clock for durations, wall clock for deadlines**, with the "is it due" comparison centralized on one authoritative clock. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
- [ ] If the lifecycle spans services, it is an **orchestrated saga with the coordinator as a real Context**, with its steps ordered around the pivot. → [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md)

---

## Section 11 — API surface

Detailed items in [API Checklist](api-checklist.md).

- [ ] Lifecycle exposed as **`POST /resource/{id}/{trigger}`**; `status` is read-only in every patch schema. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **`Idempotency-Key` required** on every Trigger whose Action moves money or hardware. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **`allowedTransitions` returned** from the machine definition so no client re-implements the lifecycle. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] The **Transition Log is a read resource** with keyset pagination — the endpoint support engineers live in. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)

---

## Section 12 — Operability

The items that are never in the requirements document and always in the incident review.

- [ ] A **stuck-Context query** exists for every transient State, backed by a partial index. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] **Alerts wired on day one**: Contexts overdue past their deadline, Contexts entering `MANUAL_REVIEW`, outbox backlog age, dedup rows in flight past their lease, Guard-rejection rate by Guard name.
- [ ] **Timeouts and phase timers alerted in opposite directions** — a timeout firing often is a problem; a phase timer *not* firing is a problem. → [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md)
- [ ] Actual **clock drift measured in production**, not assumed, before any tolerance window is trusted. → [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
- [ ] **Conflict rate measured per Context type**, so the optimistic-versus-pessimistic choice can be revisited with data. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] `definition_version` stamped on every log row, and machine changes kept **additive** so a rolling deploy can run two definitions at once. A State is retired only after `GROUP BY status` shows it empty. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)
- [ ] A **dwell-time-per-State dashboard** exists; it is the funnel, the SLA report, and the first place to look when something is slow. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)

---

## The checklist as a diagram

The design questions in the order they must be answered, expressed as the machine the design process itself follows. Each Trigger is a completed section; each Guard is the condition for proceeding.

```mermaid
stateDiagram-v2
    [*] --> ScopeAssessed : runThreeSignalTest [reachability AND legality AND consequence]
    ScopeAssessed --> LabeledEnum : downgrade [fewer than 2 signals present]
    ScopeAssessed --> StatesEnumerated : enumerateStates [set finite AND no quantity promoted]
    StatesEnumerated --> TriggersClassified : classifyTriggers [every State has an escape edge]
    TriggersClassified --> GuardsNamed : nameGuards [all pure AND mutually exclusive]
    GuardsNamed --> ActionsPlaced : placeActions [each classified internal or external]
    ActionsPlaced --> MatrixComplete : populateMatrix [no blank State x Trigger cell]
    MatrixComplete --> StructureChosen : chooseStructure [flat unless 3+ States share an edge]
    StructureChosen --> RepresentationChosen : chooseRepresentation [decision procedure walked]
    RepresentationChosen --> PersistenceChosen : choosePersistence [single writer named]
    PersistenceChosen --> ConcurrencyChosen : chooseConcurrency [race sites listed]
    ConcurrencyChosen --> RecoveryDesigned : designRecovery [in-flight States named AND reaper defined]
    RecoveryDesigned --> ApiDesigned : designApi [triggers exposed AND error taxonomy fixed]
    ApiDesigned --> Operable : wireObservability [stuck query AND alerts exist]
    Operable --> [*]
    LabeledEnum --> [*]
```

Two properties of this diagram are the point. `ScopeAssessed` has a real exit to `LabeledEnum` — "this is not a state machine" is a legitimate design outcome, and reaching it early is a success. And there is no edge that skips `MatrixComplete`: a design that has not populated every (State × Trigger) cell has not decided what happens on the requests it will actually receive.

## The one-minute version

When there is time for six questions rather than sixty:

1. What are the States, and can every one of them reach a Terminal State? → [I.2](../part-1-foundations/02-universal-lifecycle-pattern/README.md)
2. Which States wait on a party we do not control, and what timer rescues them? → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
3. What is the Guard on each edge, and what happens when it fails — `409` or `422`? → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
4. Which Actions leave the process, and are they behind an outbox with a derived idempotency key? → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
5. Who is the single writer, and what does the claim's `WHERE` clause contain? → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
6. If the process dies right now, which query finds this Context, and who resolves it? → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

## Related lists

- Terminology: [Glossary](glossary.md)
- Schema review: [Database Checklist](database-checklist.md)
- Endpoint review: [API Checklist](api-checklist.md)
- Correctness under concurrency: [Concurrency Checklist](concurrency-checklist.md)
- The branching choices: [Decision Trees](decision-trees.md)
