# Glossary

The complete vocabulary of this handbook — every canonical term plus every supporting term introduced anywhere in Parts I–V — alphabetically, each with a link to the chapter that owns its full treatment.

This extends the Part I glossary in [Glossary and Decision Framework](../part-1-foundations/09-glossary-and-decision-framework/README.md), which covers only the Part I subset. The canonical definitions in [BOOK_STYLE_GUIDE.md](../BOOK_STYLE_GUIDE.md) section 3 are reproduced here with the same meaning; where a term carries a "not to be confused with" pairing, that pairing *is* the content — collapsing the distinction produces a specific class of defect, named in the row.

**Reference labels:** `I.6` = Part I, Chapter 6. `II.9` = Part II, Chapter 9. `IV.4` = Part IV, Chapter 4. And so on.

## The vocabulary in one map

Every noun in this glossary attaches to one link of the causal chain from [ARCHITECTURE.md](../ARCHITECTURE.md). The chain is the reason the vocabulary is closed: a term that does not attach to a link is not part of this book's subject.

```mermaid
flowchart TD
    CTX["Context<br/>(holds exactly one State,<br/>carries version)"] --> ST[State]
    ST -->|"one leaf at a time"| SUB["Substatus<br/>(leaf of a Composite State)"]
    ST --> TR["Transition<br/>(source, Trigger, Guard,<br/>target, Action)"]
    TRIG["Trigger / Event<br/>(command | event | timer)"] --> TR
    TR --> GD["Guard<br/>(pure boolean precondition)"]
    GD -->|false| INV["Invalid Transition<br/>(typed rejection: 409 / 422)"]
    GD -->|true| CLAIM["Claim<br/>(conditional UPDATE on<br/>status + version)"]
    CLAIM -->|"zero rows"| CONF["Concurrent Transition<br/>(optimistic lock conflict)"]
    CLAIM -->|"one row"| ACT["Action<br/>(entry | exit | transition)"]
    ACT --> OB["Outbox<br/>(durable external side effect)"]
    CLAIM --> LOG["Transition Log<br/>(append-only, sequence_no)"]
    LOG --> TERM["Terminal State<br/>(+ terminal kind)"]
    OB --> REAP["Reaper<br/>(finds stalled Transitions)"]
```

Read the map as the runtime path of a single Trigger. Every term below is either a node on that path, a mechanism protecting one edge of it, or a named failure of one edge.

---

## A

| Term | Definition | Defined in |
|---|---|---|
| **ABA problem** | A Context that leaves a State and returns to it between a Guard's read and its write, so a `WHERE status = ?` predicate passes while a different lifecycle actually happened. The reason the claim predicate must include `version`, not just `status`. | [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) |
| **Absolute deadline** | A time-driven Transition anchored to a calendar instant (`deadline_at` plus a timezone) rather than a duration from State entry. Stored as intent so DST and calendar changes are re-derivable. | [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) |
| **Action** | A side effect executed because a Transition succeeded — on exit from the source State, on the Transition edge, or on entry to the target State. Cannot veto; by the time it runs the State has already changed. Not to be confused with a **Guard**: a condition found inside an Action is a Guard that ran too late. | [I.7](../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md), [II.7](../part-2-domain-model/07-action/README.md) |
| **Actor** | The identity that fired a Trigger (rider, driver, support agent, matching service, scheduler). Recorded on every Transition Log row; the basis of endpoint-level authorization. | [II.9](../part-2-domain-model/09-transition-log-and-history/README.md), [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md) |
| **Aggregate root** | The single entity through which all external writes to a cluster of related objects must flow. In this book the Context is the root; `TransitionLogEntry` and `PendingTimer` are not. | [II.1](../part-2-domain-model/01-entities-aggregates-relationships/README.md) |
| **allowedTransitions** | The response field listing Triggers currently legal for this actor on this Context, including blocked ones with a `blockedBy` reason. Derived from the machine definition so no client re-implements the lifecycle. Advisory — the server still evaluates every Guard on the actual attempt. | [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md) |
| **Append-only** | The Transition Log's write discipline: rows are inserted, never updated or deleted. Enforced in PostgreSQL by `RULE ... DO INSTEAD NOTHING`, not by code review. | [II.9](../part-2-domain-model/09-transition-log-and-history/README.md) |
| **Archival** | Moving Contexts in a Terminal State out of the live table into a partitioned archive. Safe precisely because a Terminal State has no outgoing Transitions. | [II.8](../part-2-domain-model/08-terminal-state/README.md), [III.7](../part-3-architecture/07-persistence-strategies/README.md) |
| **At-least-once Trigger delivery** | The normal guarantee for event- and timer-sourced Triggers: the same Trigger may arrive more than once. Makes idempotency a design obligation rather than a refinement. | [III.4](../part-3-architecture/04-event-driven-state-transitions/README.md), [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md) |
| **Authoritative State** | The single copy of a Context's State that is allowed to be written, against which every Guard is evaluated. Exactly one named writer per Context; every reader either reads the owner or accepts staleness explicitly. | [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md) |

## B

| Term | Definition | Defined in |
|---|---|---|
| **Backfilling the Transition Log** | Reconstructing partial history for Contexts that predate explicit modelling, from `updated_at`, audit rows, or application logs — always marked as inferred so it is never mistaken for recorded history. | [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md), [III.7](../part-3-architecture/07-persistence-strategies/README.md) |
| **Boolean flag soup** | Several independent boolean columns (`is_paid`, `is_shipped`, `is_cancelled`) standing in for one State. A defect, not a tradeoff: it destroys the one-State invariant, the legal edge set, consistent reads, and optimistic locking simultaneously. | [II.3](../part-2-domain-model/03-state/README.md), [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md) |
| **Bounded retry loop** | The mandatory shape of an optimistic-locking retry: fixed attempt cap, jittered backoff, full re-read and re-evaluation each attempt, and never retrying an `InvalidTransitionException`. | [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) |

## C

| Term | Definition | Defined in |
|---|---|---|
| **CAP theorem** | Under a network partition a system must choose consistency or availability. For a lifecycle system the choice is made *per zone*: the Guard's read must be linearizable, everything that merely displays Status need not be. | [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md) |
| **Cardinality (state-space)** | Classification axis 1: how many States the machine has, from 2–3 (traffic light) to dozens (workflow engine). Quantities such as balances and counters are Context data, never States — which is what keeps the set finite. | [I.3](../part-1-foundations/03-classification-framework/README.md) |
| **Chain of Responsibility** | Pattern that decomposes a monolithic Guard into an ordered chain of single-reason links, each able to reject with its own name. Ordering is a design decision (cheap and stable checks first). | [V.8](../part-5-design-patterns/08-chain-of-responsibility/README.md) |
| **CHECK constraint** | The database's enforcement of the legal `status` value set, and of `status`/`substatus` pairing for Composite States. The last line of defence against a State the code never intended to write. | [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [III.7](../part-3-architecture/07-persistence-strategies/README.md) |
| **Choreographed saga** | A distributed lifecycle with no coordinator: each service reacts to the previous one's events. The State exists nowhere, which is this book's central anti-pattern applied to a process. Defensible only for two-step, compensation-free flows. | [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md) |
| **Claim** | The conditional write that both re-checks the Guard and takes the Transition: `UPDATE ... SET status = :to, version = version + 1 WHERE id = :id AND status = :from AND version = :v`. Zero rows affected is the conflict signal. The claim, not the Guard evaluation, is what authorizes the Action. | [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md), [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) |
| **Clock drift** | Divergence between wall clocks on different nodes, which makes a cross-node timestamp comparison an invalid basis for deciding whether a timer is due. Measured in production, not assumed. | [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md) |
| **Command pattern** | Reifying a Trigger as a persistable object so it can be queued, scheduled, audited, retried, and (with a Memento) undone. How deferred timer Triggers are implemented. | [V.6](../part-5-design-patterns/06-command-pattern/README.md) |
| **Command Trigger** | A Trigger arriving as a synchronous request from a caller who is waiting for an answer — the only Trigger mode with somewhere to return a rejection. | [II.6](../part-2-domain-model/06-trigger-and-event/README.md) |
| **Compensating Action** | The semantic inverse of an already-committed Action — refund a charge, release a reservation, credit a debit. Not a rollback: the original effect still happened and both appear in the Transition Log. | [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Composite State** | A State containing a nested machine, adopted to eliminate a duplicated outgoing edge or duplicated entry/exit obligation across three or more substates. A composite is never occupied on its own — the current State is always a leaf. Not to be confused with a reporting grouping of Statuses. | [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md) |
| **Conditional target** | One Trigger from one source State leading to different targets, expressed as several Transitions with mutually exclusive Guards — never as branching inside an Action, which hides topology from the diagram and the transition table. | [I.5](../part-1-foundations/05-transition-models/README.md), [II.4](../part-2-domain-model/04-transition/README.md) |
| **Contention** | The rate at which concurrent Triggers target the same Context row. Per-aggregate, not per-system: an ATM session is uncontended while the account it debits is not. Determines whether optimistic locking is the right bet. | [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md), [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) |
| **Context** | The object whose lifecycle is being modelled; it holds exactly one current State, carries a `version`, and delegates state-dependent behavior to its State. Named after the domain noun — `VendingMachine`, `Trip`, `Order`, `ATM`. Not to be confused with **State**: the Context is the thing, the State is its current condition. | [II.2](../part-2-domain-model/02-context/README.md) |
| **Coordination group** | The smallest set of Contexts that must be decided together because a Guard on one reads another — the intersection for traffic lights, the bank for elevators, the Context itself for Trips and Orders. The correct sharding key. | [III.10](../part-3-architecture/10-scaling-stateful-services/README.md) |
| **Correlation id** | An identifier propagated across every hop of a flow and stamped on each Transition Log row, so one lifecycle can be traced across services. | [II.9](../part-2-domain-model/09-transition-log-and-history/README.md) |
| **CRDT** | A data type whose concurrent replicas merge deterministically. Rarely applicable to state machines, because two competing Terminal States (`COMPLETED` versus `CANCELLED`) have no natural join. | [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md) |
| **Cyclic lifecycle** | A machine that revisits States indefinitely and may have no Terminal State — a traffic light, a media player, a device. Drives time-partitioning of the Transition Log and makes version fencing of timers mandatory. | [I.2](../part-1-foundations/02-universal-lifecycle-pattern/README.md), [II.12](../part-2-domain-model/12-state-machines-consolidated/README.md) |

## D

| Term | Definition | Defined in |
|---|---|---|
| **Dedup key** | See **Idempotency key**. | [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md) |
| **Dedup window** | The retention period of idempotency records. Must exceed the longest realistic delay between two arrivals of the same Trigger — the broker's redelivery horizon, not the client's timeout. | [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md) |
| **Deep history** | A composite's re-entry policy that restores the exact leaf substate occupied at exit, at every nesting level. Contrast **shallow history**, which restores only the immediate child. Must be persisted to survive a restart. | [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md) |
| **Definition version** | The identifier of the machine definition in force when a Transition was applied, stamped on the Transition Log row so a rolling deploy running two definitions at once remains interpretable. | [III.10](../part-3-architecture/10-scaling-stateful-services/README.md) |
| **Deterministic machine** | A machine where a (source State, Trigger) pair with satisfied Guards has exactly one target. Non-determinism in practice means overlapping Guards, which makes behavior depend on declaration order. | [I.3](../part-1-foundations/03-classification-framework/README.md) |
| **Divergent Transition race** | Two mutually exclusive Triggers (rider cancel, driver start) both passing their Guards against the same source State and both committing. Distinct from a duplicate-Transition race and requiring the same fix: fold the Guard into the claim. | [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md) |
| **Dotted path** | The Transition Log's representation of a nested current State — `SESSION_ACTIVE.DISPENSING` — chosen because log queries filter by prefix while the Context's own row needs two indexable columns. | [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md) |
| **Dual write** | Committing a State change and performing an external side effect as two independent operations. Not a pattern but a bug: either can succeed alone. The transactional outbox exists to eliminate it. | [II.7](../part-2-domain-model/07-action/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Duplicate Transition race** | The same Trigger arriving twice concurrently and both attempts passing their Guards — the race that fires an Action (a charge, a dispense) twice. | [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md) |
| **Dwell alert** | A time-driven Trigger that fires a notification but changes no State — "this Trip has been in `REQUESTED` for 90 seconds." One of the five kinds of time-driven Transition. | [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) |
| **Dwell time** | How long a Context spent in a State, computed from consecutive Transition Log rows. The funnel and SLA metric that a `status` column alone can never produce. | [II.9](../part-2-domain-model/09-transition-log-and-history/README.md) |

## E

| Term | Definition | Defined in |
|---|---|---|
| **Entry Action** | An Action attached to a State, executed on every arrival into it regardless of which Transition brought the Context there. Runs outermost-first across nesting levels. The natural home for arming a timer. | [I.7](../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md), [II.7](../part-2-domain-model/07-action/README.md) |
| **Epoch** | A monotonically increasing ownership generation number. Combined with a lease it forms the fence that makes a stale owner's writes fail rather than diverge. See **fencing token**. | [III.10](../part-3-architecture/10-scaling-stateful-services/README.md), [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md) |
| **ETag** | The HTTP entity tag for a Context, derived directly from `version`, enabling conditional `GET` (`If-None-Match`) and conditional write (`If-Match` → `412`). Terminal Contexts may be served `immutable`. | [III.9](../part-3-architecture/09-caching-state/README.md) |
| **Event sourcing** | The persistence model in which the ordered Transition Log is the only authority and the current State is a fold over it; the `status` column becomes a rebuildable projection. Stores Transitions that happened, never commands that were requested. | [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md) |
| **Event Trigger** | A Trigger derived from an asynchronous message from another system. Has no caller to reject to, arrives at-least-once, and may arrive out of order — the three properties that distinguish it from a command. | [II.6](../part-2-domain-model/06-trigger-and-event/README.md), [III.4](../part-3-architecture/04-event-driven-state-transitions/README.md) |
| **Eventual zone** | The part of a system that only displays, aggregates, or analyzes Status and may therefore read replicas and caches. Its boundary with the linearizable zone is the Guard. | [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md) |
| **Exit Action** | An Action attached to a State, executed on every departure from it. Runs innermost-first across nesting levels. The natural home for cancelling a timer. | [II.7](../part-2-domain-model/07-action/README.md), [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md) |
| **Explicit state modelling** | Representing the lifecycle as a declared State set plus a declared edge set, rather than inferring it from data. Comes in three levels: guarded setters, a transition table, and the State pattern. | [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md) |

## F

| Term | Definition | Defined in |
|---|---|---|
| **Factory** | The component that reconstitutes a State object from a persisted `status` value, and the place where an unknown Status must fail loudly rather than default to something plausible. | [V.7](../part-5-design-patterns/07-factory-pattern/README.md) |
| **Fence (timer)** | The `(expectedStatus, expectedVersion)` pair recorded when a timer is armed and re-checked when it fires, so a timer that fires into a State the Context has already left is harmless rather than wrong. Cancellation is tidiness; the fence is correctness. | [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md) |
| **Fencing token** | A monotonically increasing number minted on each ownership acquisition and carried on every write by the owner; the store rejects writes bearing a token lower than the highest seen. The only correct defence against a paused-then-resumed old owner. | [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md) |
| **Flat State** | A State set with no nesting — the correct default. Hierarchy earns its cost only when three or more States share an outgoing edge or an entry/exit obligation. | [I.3](../part-1-foundations/03-classification-framework/README.md), [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md) |
| **Fold** | The pure function that reconstructs current State by applying every Transition Log entry in `sequence_no` order. Validates each `(from, trigger, to)` triple against the machine definition and never re-fires Actions. | [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md) |
| **`FOR UPDATE SKIP LOCKED`** | The PostgreSQL claim idiom that lets N pollers or reapers partition a due-work set without contending, and returns a crashed worker's rows to the pool when its transaction aborts. | [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Framework (state machine)** | A third representation in which the machine is configuration interpreted at runtime (Spring Statemachine, a workflow engine, a DB-backed definition). Justified by runtime editability, hierarchy with parallel regions, or cross-service compensation — not by State count. | [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) |

## G

| Term | Definition | Defined in |
|---|---|---|
| **Guard** | A pure boolean precondition over (current State, Context data, Trigger payload), evaluated before any mutation. A false Guard *rejects* the Transition with a typed, named result — it never silently skips it. Not to be confused with validation, which examines only the payload, or with an invariant, which must hold in every State. | [I.6](../part-1-foundations/06-guards-and-invariants/README.md), [II.5](../part-2-domain-model/05-guard/README.md) |
| **Guard facts** | The external inputs a Guard needs (driver location, account balance, till contents). Gathered *before* the transaction opens and passed in on the Trigger payload, so the Guard stays pure and no remote call happens inside a lock. Memoizable within a request, never across requests. | [II.5](../part-2-domain-model/05-guard/README.md), [III.9](../part-3-architecture/09-caching-state/README.md) |
| **Guard purity** | The rule that a Guard performs no I/O and mutates nothing, which is what makes it unit-testable, replayable, and safe to evaluate speculatively for `allowedTransitions`. | [I.6](../part-1-foundations/06-guards-and-invariants/README.md) |
| **`guard_violations`** | The table recording rejected Triggers, deliberately separate from the Transition Log (which records only Transitions that happened) and from the dedup table (so a rejection never masquerades as a completed Transition). | [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md) |

## H

| Term | Definition | Defined in |
|---|---|---|
| **Hierarchical State** | See **Composite State**. | [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md) |
| **Hybrid representation** | The shape most mature backend systems land on: the topology is data (a transition table) and the behavior is polymorphic (sealed State variants). Neither duplicates the other. | [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) |

## I

| Term | Definition | Defined in |
|---|---|---|
| **Idempotency key** | The client- or sender-supplied identifier of one *attempt*, scoped per Context, stored as `trigger_id` and unique-indexed. It identifies the attempt, not the desired outcome — a new key requesting an already-applied Transition is a fresh Invalid Transition, not a replay. | [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md) |
| **Idempotent Transition** | A Transition that, requested more than once with the same Trigger identity, yields the same resulting State and fires its Action at most once. Not to be confused with **retryable**, which means "trying again later may give a different answer." | [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md) |
| **Implicit state** | A lifecycle inferable only from data — timestamp nullability, boolean combinations, the existence of related rows. Its state space is a product nobody has enumerated. | [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md) |
| **In-flight limbo** | A dedup row claimed in its own committed transaction whose Transition never committed, permanently blocking retries of that key. Resolved by a reaper that deletes claims with no corresponding Transition Log row after a bounded lease. | [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **In-flight State** | An explicit intermediate State (`DISPENSING`, `SETTLING`, `SUBMITTING`, `RECONCILING`) named so that a crash between the State commit and the Action's confirmation is findable with a `WHERE` clause. Every Transition whose Action can outlive the process gets one. | [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Initial State** | The State a Context is created in. Chosen deliberately: creating a Context directly in a State whose entry Action was never run is a common source of missing timers. | [I.2](../part-1-foundations/02-universal-lifecycle-pattern/README.md) |
| **Internal transition** | A Trigger that is legal, does work, and leaves the State unchanged *without* re-running entry/exit Actions. Distinct from a **self-transition**, which does re-bracket the State. | [I.5](../part-1-foundations/05-transition-models/README.md) |
| **Invalid Transition** | An attempted Transition with no definition for the (source State, Trigger) pair, or whose Guard failed. Must be rejected with a typed error and never silently ignored. Mapped to `409` for the former and `422` for the latter. Not to be confused with an illegal *State*: the State is legal, the requested move is not. | [I.5](../part-1-foundations/05-transition-models/README.md), [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md) |
| **Invariant** | A predicate that must hold in *every* State of a Context, checked after every Transition. A Guard constrains one edge; an invariant constrains the whole machine. | [I.6](../part-1-foundations/06-guards-and-invariants/README.md) |

## K

| Term | Definition | Defined in |
|---|---|---|
| **Keyset pagination** | Paginating the Transition Log by `sequence_no > :last` rather than `OFFSET`, which is both cheaper and immune to shifting pages. Valid because the log is monotonic and append-only. | [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md) |

## L

| Term | Definition | Defined in |
|---|---|---|
| **Lease** | A time-bounded grant of ownership over a Context or a work item, renewed early and generously so realistic clock drift cannot expire it mid-operation. A lease alone is insufficient — it must be paired with a fence. | [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md), [III.10](../part-3-architecture/10-scaling-stateful-services/README.md) |
| **Linearizable zone** | The small part of the system that must be strongly consistent: the Context row read, the Guard's inputs, the claim, the Transition Log append, and the dedup write. Everything else may be eventual. | [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md) |
| **Lock ordering** | The globally fixed order in which pessimistic locks must be acquired when a Guard spans several rows, without which two Transitions deadlock. | [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) |
| **Lost update** | Two writers reading the same `version` and both writing, so one Transition silently disappears. The base failure that optimistic locking detects. | [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md) |

## M

| Term | Definition | Defined in |
|---|---|---|
| **`MANUAL_REVIEW`** | A Terminal State *for the automation* — reached when recovery cannot establish facts or has exhausted bounded attempts. Stopping loudly beats retrying an unknowable, uncompensable Action forever. | [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Mealy machine** | Classification axis 6: Actions attached to Transition edges, so the effect depends on both the State and the Trigger. Contrast **Moore**. | [I.3](../part-1-foundations/03-classification-framework/README.md) |
| **Memento** | An opaque snapshot of a Context's State captured for later restoration. Restoring it is a Transition in its own right — with a Guard, a Log entry, and a new `version` — never a field assignment. | [V.5](../part-5-design-patterns/05-memento-pattern/README.md) |
| **Monotonic clock** | A clock that only moves forward and measures elapsed duration ("how long has this taken"). Never persisted and never compared across processes. Confusing it with wall-clock time is the most common timer defect. | [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md) |
| **Moore machine** | Classification axis 6: Actions attached to States as entry/exit behavior, so the effect depends only on which State was entered. Contrast **Mealy**. Most lifecycle systems mix both. | [I.3](../part-1-foundations/03-classification-framework/README.md) |

## N

| Term | Definition | Defined in |
|---|---|---|
| **Non-deterministic machine** | A machine in which one (State, Trigger) pair has several satisfiable targets. In practice this means overlapping Guards: make them mutually exclusive or declare priority explicitly. | [I.3](../part-1-foundations/03-classification-framework/README.md) |

## O

| Term | Definition | Defined in |
|---|---|---|
| **Observer** | The pattern that lets interested parties react to a Transition without the state machine knowing about them. The Transition publishes a fact; it does not call billing. In-process for cheap reactions, durable outbox for anything that must not be lost. | [V.4](../part-5-design-patterns/04-observer-pattern/README.md) |
| **Optimistic locking** | Concurrency control that *detects* rather than prevents conflict: read `version`, echo it in the `WHERE` clause, increment on write, and treat zero rows affected as a `ConcurrentTransitionException`. The default for request-driven lifecycles. | [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) |
| **Orchestrated saga** | A distributed lifecycle whose coordinator is an ordinary Context with a `status`, a `version`, and a Transition Log — so all of Part II and Part IV applies unchanged. The default choice past two steps. | [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md) |
| **Ordered-enum impostor** | An entity whose `status` values have an obvious order but no Guards and no Actions. Needs a validated enum column and an advance check — not the state-machine apparatus. | [I.8](../part-1-foundations/08-domain-boundaries/README.md) |
| **Orthogonal regions** | Two concurrently active State dimensions within one Context (playback State and network State). Usually two Contexts in disguise; legitimate only when both dimensions share identity, row, and lock. Nesting capped at two levels. | [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [I.3](../part-1-foundations/03-classification-framework/README.md) |
| **Outbox** | A `transition_outbox` row written inside the Transition's transaction, dispatched to the outside world by a separate loop after commit. Turns the dual-write problem into a local write plus a retryable dispatch, and makes the missing half of a crashed Transition discoverable from the database alone. | [II.7](../part-2-domain-model/07-action/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Ownership** | Which node is currently entitled to transition a given Context. Itself a state machine (`UNOWNED → ACQUIRING → OWNED → RELEASING`), and the answer to decision-framework question 8. | [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md) |

## P

| Term | Definition | Defined in |
|---|---|---|
| **PACELC** | CAP's practical extension: *if* Partitioned, choose Availability or Consistency; *else*, choose Latency or Consistency. Most consistency decisions in a lifecycle system are really latency decisions. | [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md) |
| **Partial index** | An index with a `WHERE` clause covering only the rows a hot query touches — non-Terminal Contexts, `PENDING` timers, transient Statuses past their deadline. Keeps the reaper's and poller's indexes small even when the table is overwhelmingly Terminal. | [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Pessimistic locking** | `SELECT ... FOR UPDATE` held for the duration of the Transition. Correct when the Guard spans several rows, when conflict rates are high, or when expensive computation sits between read and write. Requires fixed lock ordering and must never wrap a network call. | [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md), [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md) |
| **Phase timer** | A time-driven Transition that is *expected* to fire (a traffic light's green interval). Needs the opposite alerting from a timeout: alert when it does **not** fire. | [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md) |
| **Pivot (saga)** | The first step in a saga that cannot be compensated. Everything before it must be compensable; everything after it must be forward-recoverable by retry. Ordering the steps around the pivot is the saga's central design act. | [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md) |
| **Poison Trigger** | An event-sourced Trigger that fails identically on every attempt because of its own content. Detected by the pattern, not the error code; diverted to a dead-letter destination so it stops blocking the partition. | [III.4](../part-3-architecture/04-event-driven-state-transitions/README.md) |
| **Poller** | The loop that finds due timers (`fire_at < now()` and `status = 'PENDING'`), claims them with `FOR UPDATE SKIP LOCKED`, and submits each as an ordinary Trigger. Compares against the database's clock, not its own. | [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md) |
| **Projection** | A read model derived from the Transition Log — the `status` column itself, a dashboard table, a search index. Projected inline in the same transaction for the Context's own Status; asynchronously and idempotently by `last_sequence_no` for everything else. | [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md) |

## Q

| Term | Definition | Defined in |
|---|---|---|
| **Quorum read** | Reading from a majority of replicas to obtain a linearizable value. The mechanism behind a Guard's read when the store is not a single primary. | [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md) |

## R

| Term | Definition | Defined in |
|---|---|---|
| **Reachability** | Whether a State can be arrived at from the initial State, and whether some Terminal State can be arrived at from it. Both directions are checkable properties of the transition table and both should be asserted in a test. | [I.5](../part-1-foundations/05-transition-models/README.md), [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) |
| **Read-your-own-writes** | The consistency guarantee a client needs after firing a Trigger, delivered by returning the new `version` in the response and accepting it as a freshness hint on subsequent reads. Its absence manufactures duplicate Triggers. | [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md) |
| **Reaper** | The scheduled sweep that finds Contexts stalled in a transient State past `transition_deadline_at`, establishes facts, and drives each one deliberately forward, backward, or into `MANUAL_REVIEW`. Claims work with `SKIP LOCKED`, uses one short transaction per Context, bounds its attempts, and writes **through the ordinary transition service** — never with a direct `UPDATE`. | [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Rehydration** | Rebuilding a Context's State after a restart from the authority — the `status` column, or a fold of the Transition Log — never from anything held in memory, and never before re-acquiring ownership with a fresh fencing token. | [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Renewal timer** | A self-rearming time-driven Transition (a subscription renewal, a lease heartbeat) whose firing schedules its own successor. | [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) |
| **Replay** | Re-deriving current State by folding the Transition Log. Ordered by `sequence_no`, never by `occurred_at`; validates each triple against the machine definition; never re-fires Actions. | [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md), [III.7](../part-3-architecture/07-persistence-strategies/README.md) |
| **Retention** | The policy governing how long Transition Log rows, dedup records, and Terminal Contexts are kept in live tables. Log retention is driven by audit obligation; dedup retention by the redelivery horizon. | [III.7](../part-3-architecture/07-persistence-strategies/README.md), [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md) |
| **Retryable** | A property of a *rejection*: whether the same Trigger might later succeed because the Guard's facts can change. Orthogonal to idempotency, and the flag a `422` body must carry. | [I.6](../part-1-foundations/06-guards-and-invariants/README.md), [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md) |
| **Rollback (backward Transition)** | Returning a Context to an earlier State as a *recorded* Transition with its own Log entry and compensating Action — never a quiet overwrite of `status`, which destroys the only evidence of the incident. | [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |

## S

| Term | Definition | Defined in |
|---|---|---|
| **Saga** | A lifecycle spanning several services, expressed as a state machine whose Actions are remote calls and whose backward Transitions are semantic compensations. There is no distributed rollback, so walking backwards must be designed. | [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md) |
| **Sealed interface State** | The Java 21 representation used when States carry different data: a `sealed interface` with a record per State, giving exhaustive `switch` and making impossible states unrepresentable. | [I.4](../part-1-foundations/04-state-models/README.md), [II.3](../part-2-domain-model/03-state/README.md) |
| **Self-transition** | A Transition whose source and target are the same State, which *does* re-run exit and entry Actions (and therefore re-arms timers). Distinct from an **internal transition**. | [I.5](../part-1-foundations/05-transition-models/README.md), [II.4](../part-2-domain-model/04-transition/README.md) |
| **Semantic lock** | An intermediate State (`RESERVED`, `SETTLING`) that makes an in-flight saga visible to the rest of the system, compensating for the fact that sagas have no isolation. | [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md) |
| **Sequence number (per-field)** | A sender-assigned counter scoped to one specific field or concern (`last_fare_update_seq`), compared on write to reject a stale update. Never global per Context — a global counter reintroduces the coordination problem it was meant to remove. | [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md) |
| **Sequence number (`transition_log.sequence_no`)** | The gapless per-Context counter of *applied Transitions*, defining replay order and enforced by `UNIQUE (context_id, sequence_no)`. Distinct from **version**, which counts writes. | [II.9](../part-2-domain-model/09-transition-log-and-history/README.md), [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) |
| **Shallow history** | A composite's re-entry policy that restores the immediate child substate occupied at exit (persisted as `last_substatus`), leaving deeper levels to their own initial substates. Contrast **deep history**. | [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md) |
| **Sharding** | Partitioning Contexts across nodes by the coordination group's identity. Hash-partition the Context table on `id`; range-partition the Transition Log on time. | [III.10](../part-3-architecture/10-scaling-stateful-services/README.md) |
| **Side effect** | An Action whose consequence is visible outside the process and therefore survives a transaction rollback — cash dispensed, card charged, SMS sent, event published. The class of Action that requires an outbox and an idempotency key. | [I.7](../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md) |
| **Snapshot (event-sourcing)** | A periodic materialization of the fold result, written every N Transitions purely to bound replay cost. Strictly a cache: reconstructible from zero, versioned by fold logic, safe to delete. | [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md) |
| **Snapshot (persistence)** | Storing only the current State — the `status` column — with no history. Cheapest and the default for level-0 entities; discards the answers to every audit, dwell-time, and "who did this" question. | [III.7](../part-3-architecture/07-persistence-strategies/README.md) |
| **Specification** | A composable, reusable, explaining Guard object — combinable with `and`/`or`/`not`, translatable to a query predicate, and able to say *why* it failed. The pattern a Guard becomes when rules must be composed at runtime. | [V.10](../part-5-design-patterns/10-specification-pattern/README.md) |
| **Split-brain** | Two nodes each believing they own the same Context, each transitioning it. Worse than no owner: it produces two divergent histories. Prevented by fencing, not by better failure detection. | [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md) |
| **State** | One discrete, named condition a Context can occupy, which fully determines its allowed behavior at that moment. Not to be confused with **Status**: State is the in-memory concept and may carry its own data; Status is the persisted, projected label. | [I.4](../part-1-foundations/04-state-models/README.md), [II.3](../part-2-domain-model/03-state/README.md) |
| **State Pattern** | One class per State implementing a common interface, with the Context delegating behavior rather than branching on a `status` field. The answer to the `if/else` status ladder; wrong when States differ only in name. | [V.1](../part-5-design-patterns/01-state-pattern/README.md), [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) |
| **`state_data`** | The `JSONB` column holding the fields that only some States carry, kept beside an indexable `status` discriminator and constrained by `CHECK`s. | [I.4](../part-1-foundations/04-state-models/README.md) |
| **Status** | The persisted, user-facing projection of the State — the `status` column, never a `state` column. Two internal States may share one customer-visible Status. | [I.4](../part-1-foundations/04-state-models/README.md), [BOOK_STYLE_GUIDE §4](../BOOK_STYLE_GUIDE.md) |
| **Stuck State** | A non-terminal State with no reachable outgoing Transition in practice — the most common lifecycle bug, usually a missing timeout edge. A Terminal State is designed; a stuck State is an accident. | [I.2](../part-1-foundations/02-universal-lifecycle-pattern/README.md), [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) |
| **Substatus** | The Context column recording the leaf child of a Composite State, paired with `status` by a `CHECK` constraint so a composite is never recorded as occupied on its own. | [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md) |
| **Sweep** | A periodic scan that recomputes what should have happened — the safety net beneath timers, whose delivery cannot be assumed. See **reaper**. | [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |

## T

| Term | Definition | Defined in |
|---|---|---|
| **Template Method** | The pattern fixing the invariant Transition pipeline — resolve, Guard, claim, mutate, log, Actions — while leaving named hooks for the parts that vary per Transition. Prevents a step being skipped in one code path. | [V.3](../part-5-design-patterns/03-template-method-pattern/README.md) |
| **Terminal kind** | The classification of a Terminal State as success, cancelled, or failed, stored as an enum rather than an `is_closed` boolean, because billing, compensation, and metrics all branch on the kind. | [II.8](../part-2-domain-model/08-terminal-state/README.md) |
| **Terminal State** | A State with no outgoing Transitions; the Context's lifecycle ends there. "Final" is avoided as a term because `final` is a Java keyword. Not the same as inactive, archived, or soft-deleted. | [II.8](../part-2-domain-model/08-terminal-state/README.md) |
| **Three-signal test** | The check for whether the state-machine apparatus is warranted: restricted reachability, conditional legality, and consequential change. All three means the full apparatus; fewer means one of four progressively lighter designs. | [I.8](../part-1-foundations/08-domain-boundaries/README.md) |
| **Timeout** | A time-driven Transition that is *expected not to fire* — the escape edge for a State whose exit depends on a party the system does not control. Alert when it fires often. | [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) |
| **Transition** | A named move from one source State to one target State, requested by a Trigger and permitted only if its Guard holds. Five parts: source, Trigger, Guard, target, Action. Named for the business event (`trip.cancel-after-assignment`), not derived from `FROM_TO`. Not to be confused with a **Trigger**: the Trigger is the request, the Transition is the move. | [I.5](../part-1-foundations/05-transition-models/README.md), [II.4](../part-2-domain-model/04-transition/README.md) |
| **Transition Log** | The durable, append-only, per-Context ordered record of every applied Transition, with source and target Status, Trigger identity, actor, Guard name, and timestamps. Distinct from the Context's current Status, and distinct from a generic "audit log" — this book's log has a gapless `sequence_no` and a uniqueness constraint that doubles as a concurrency check. | [II.9](../part-2-domain-model/09-transition-log-and-history/README.md) |
| **Transition table** | The machine's topology as data: a map from `(Status, TriggerType)` to a `TransitionDefinition`. Makes the machine inspectable, graph-testable, and able to answer "what can this Context do next" — the capability guarded setters cannot provide. | [I.5](../part-1-foundations/05-transition-models/README.md), [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) |
| **`transition_deadline_at`** | The per-Transition deadline stored on the Context row (not derived from a global constant), making the reaper's due-work query a single indexed range scan and making each Transition's tolerance visible in data. | [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| **Trigger** | The stimulus requesting a Transition — a command, an external event, or a timer firing. Imperatively named, carrying `triggerId` and `firedAt`. A Trigger may be refused; a Transition, once applied, happened. | [I.7](../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md), [II.6](../part-2-domain-model/06-trigger-and-event/README.md) |
| **Trigger mode / source** | Whether a Trigger arrives as a `COMMAND`, an `EVENT`, or a `TIMER`. A per-edge property, recorded on the Log row, and each mode has a distinct failure mode: commands need error semantics, events need dedup and ordering defences, timers need drift and catch-up handling. | [I.3](../part-1-foundations/03-classification-framework/README.md), [II.6](../part-2-domain-model/06-trigger-and-event/README.md) |
| **`trigger_id`** | The Trigger's identity, persisted on the Transition Log row under a partial unique index, giving permanent deduplication that outlives any dedup-table retention window. For timers it is derived deterministically as `{contextId}:{timerName}:{fireAt}`. | [II.9](../part-2-domain-model/09-transition-log-and-history/README.md), [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) |

## U

| Term | Definition | Defined in |
|---|---|---|
| **Universal lifecycle pattern** | The invariant shape every lifecycle instantiates: creation into an initial State, a corridor of non-terminal States, and termination into one of several Terminal States of differing kinds — arranged as a linear, cyclic, or branching topology. | [I.2](../part-1-foundations/02-universal-lifecycle-pattern/README.md) |

## V

| Term | Definition | Defined in |
|---|---|---|
| **Vector clock** | A per-sender causality tracking structure. Named and set aside for lifecycle systems: a per-field sequence number solves the practical reordering problem at a fraction of the complexity. | [IV.9](../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md) |
| **Version** | A monotonically increasing counter on the Context row (`BIGINT`, starts at 0) used to detect concurrent modification. Echoed in the claim's `WHERE`, incremented on every write, returned to clients as a freshness token and `ETag`. Not to be confused with `transition_log.sequence_no`, which counts Transitions rather than writes. | [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) |
| **Visitor** | The pattern for adding operations *over* the State set (rendering, pricing, export) without swelling the State interface. In Java 21, pattern matching over a sealed State hierarchy is usually the better form. | [V.9](../part-5-design-patterns/09-visitor-pattern/README.md) |

## W

| Term | Definition | Defined in |
|---|---|---|
| **Wall-clock time** | Time as a calendar instant ("when should this fire"). Persisted, comparable across processes, and subject to drift and adjustment — the opposite properties of a **monotonic clock**. The "is it due" comparison belongs on one authoritative clock, normally the database server's. | [IV.10](../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md) |
| **Watchdog** | A supervising loop that detects a lost owner or a missed phase timer and forces a safe Transition — the fail-safe path for physical machines (traffic light to flashing red, dispenser to `OUT_OF_SERVICE`). | [IV.3](../part-4-distributed-systems/03-distributed-state-ownership/README.md), [III.8](../part-3-architecture/08-timers-and-scheduled-transitions/README.md) |

---

## The vocabulary on a real lifecycle

Every term above located on one machine. The Trip lifecycle labelled with Triggers and Guards, annotated with which glossary entries govern each edge.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip [noActiveTripForRider]
    Requested --> DriverAssigned : assignDriver [driverAvailable AND acceptedWithinSla]
    Requested --> Expired : noDriverTimeout [elapsed >= 120s AND fence matches]
    Requested --> Cancelled : cancel [actor == rider]
    DriverAssigned --> InProgress : startTrip [driverWithin100mOfPickup]
    DriverAssigned --> Requested : driverCancel [reassignAttempts < 3]
    DriverAssigned --> Cancelled : cancel [feeAcknowledged]
    InProgress --> Settling : completeTrip [vehicleWithin200mOfDropoff]
    Settling --> Completed : fareCaptured [gateway confirmed]
    Settling --> ManualReview : reaperTimeout [outcome unknowable OR attempts >= 3]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
    ManualReview --> [*]
```

| Element on the diagram | Glossary terms it instantiates |
|---|---|
| `Trip` (the object being drawn) | **Context**, **version**, **authoritative State** |
| `Requested`, `InProgress` | **State**, projected to a **Status** column |
| `Settling` | **In-flight State**, **semantic lock**, carries `transition_deadline_at` |
| `Completed`, `Cancelled`, `Expired` | **Terminal State**, each with a **terminal kind** |
| `ManualReview` | **Terminal State** for the automation, reached by the **reaper** |
| `startTrip`, `cancel` | **Command Trigger** |
| `assignDriver`, `fareCaptured` | **Event Trigger**, arriving **at-least-once**, needing an **idempotency key** |
| `noDriverTimeout`, `reaperTimeout` | **Timer**, **timeout**, protected by a **timer fence** |
| `[driverWithin100mOfPickup]` | **Guard** over **Guard facts** supplied on the Trigger payload |
| `cancel` absent from `InProgress` | **Invalid Transition** → `409` |
| Guard false on `startTrip` | **Invalid Transition** → `422` with a **retryable** flag |
| Every edge, once applied | one **Transition Log** row with a **sequence_no** |
| Fare capture on `Settling` | **Action**, a **side effect**, dispatched via the **outbox** |
| `DriverAssigned → Requested` | a real backward **Transition**, not a **rollback** overwrite |

## Terms this book deliberately does not use

| Avoided term | Use instead | Why |
|---|---|---|
| "Final state" | **Terminal State** | `final` is a Java keyword and collides in code samples |
| "State column" | **`status` column** | Reserved-word risk, and the column is the projected Status |
| "Audit log" (for the lifecycle record) | **Transition Log** | The Transition Log is a specific artifact with `sequence_no` and uniqueness guarantees; "audit log" is the generic industry term |
| "Status change" (as a verb phrase for the mechanism) | **Transition** | A status change is the observable outcome; the Transition is the guarded, logged, action-bearing move |
| "Illegal state" | **Invalid Transition** | The State is legal; the requested move from it is not |
| "Exactly-once Trigger delivery" | **at-least-once + Idempotent Transition** | The former does not exist across a network boundary |

## Sibling-handbook vocabulary

Three terms in this glossary also appear in the sibling handbooks with a related but not identical meaning. The distinction matters when reading across books.

| Term | In this handbook | In the sibling |
|---|---|---|
| **Idempotency** | "the same Trigger applied twice leaves the same State and fires its Action once" | Delivery-level: "the same Message processed twice has one effect" — see [Category E, IV.7](../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| **Event** | a Trigger that arrived asynchronously; it requests a Transition and may be refused | a first-class immutable fact addressed to no one — see [Category E, II.2](../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-2-domain-model/02-event/README.md) |
| **Optimistic locking** | protects one Context row's `status` + `version` so one Trigger wins | protects inventory counts against double-booking — see [Category A, IV.2](../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-4-distributed-systems/02-locking-strategies/README.md) |

The lifecycle chapters of both sibling handbooks ([Category A, II.12](../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-2-domain-model/12-state-machines/README.md) and [Category E, II.12](../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-2-domain-model/12-state-machines/README.md)) are downstream consumers of the vocabulary defined here: a Reservation's lifecycle and a Delivery Attempt's lifecycle are both small state machines, and both use State, Transition, Guard, Action, and Terminal State exactly as this glossary defines them.

## Where to go next

- The ten-question procedure that turns these nouns into a design: [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md), expanded into a working list in [Design Checklist](design-checklist.md).
- The branching decisions among these options: [Decision Trees](decision-trees.md).
- Schema, API, and concurrency review lists: [Database Checklist](database-checklist.md), [API Checklist](api-checklist.md), [Concurrency Checklist](concurrency-checklist.md).
