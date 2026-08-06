# Generic State Machine Engine

> The capstone: one engine, eleven configurations. Every case study in this book executes the same nine-stage pipeline with different values in the same fixed set of slots.

**Depends on:** every preceding chapter, and in particular [Universal Lifecycle Pattern](../../part-1-foundations/02-universal-lifecycle-pattern/README.md), [Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md), [State Machines Consolidated](../../part-2-domain-model/12-state-machines-consolidated/README.md), [State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md), [Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md), [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md), [Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md), [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md), [Template Method Pattern](../../part-5-design-patterns/03-template-method-pattern/README.md), [Strategy Pattern](../../part-5-design-patterns/02-strategy-pattern/README.md), [Specification Pattern](../../part-5-design-patterns/10-specification-pattern/README.md), [Command Pattern](../../part-5-design-patterns/06-command-pattern/README.md)

## Core Idea

[ARCHITECTURE.md](../../ARCHITECTURE.md) claimed that the chain *State → Transition → Guard → Trigger/Event → Action → Invalid Transition Handling → Persistence and Recovery* is invariant, and that only the configuration of each link changes across domains. This chapter cashes that claim. It defines one engine with a fixed pipeline and an explicit configuration surface, then expresses all eleven preceding case studies as coordinates in that surface — including the two that look least alike, a traffic light whose every Trigger is a clock and a game character whose Triggers arrive sixty times a second and are never persisted.

The claim being made is deliberately bounded. The engine owns the pipeline and the plumbing: Trigger admission, deduplication, Transition resolution, Guard evaluation, atomic State application, Action dispatch, timer arming, Transition Log append, and Invalid Transition handling. It delegates the domain-specific hard part — a dispatch scoring function, a denomination algorithm, a proration calculation, a deterministic tick simulator — to injected strategies. An engine claiming to configure those away would be lying, and the sibling capstones in this series make the same bounded claim about their own domains: [Generic Booking Engine](../../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-6-case-studies/14-generic-booking-engine/README.md) and [Generic Notification Engine](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-6-case-studies/12-generic-notification-engine/README.md).

## Concept

### The invariant pipeline

Nine stages. Every machine in Part VI executes all nine; several collapse a stage to the identity function, none skips one.

```mermaid
flowchart TD
    A["1. Admit<br/>accept Trigger, dedupe by trigger id"] --> B["2. Load<br/>Context: status, substatus, version, data"]
    B --> C["3. Resolve<br/>find candidate Transition, innermost-first"]
    C --> D["4. Guard<br/>evaluate precondition"]
    D -->|fails| R["9. Reject<br/>Invalid Transition handling"]
    C -->|no candidate| R
    D -->|holds| E["5. Apply<br/>CAS status + version in one statement"]
    E -->|0 rows| CF["Concurrent Transition:<br/>reload and retry, or surface 409"]
    E --> F["6. Act<br/>exit, transition, entry Actions"]
    F --> G["7. Schedule<br/>cancel old timers, arm new ones"]
    G --> H["8. Record<br/>append Transition Log entry"]
    H --> Z["Committed"]
```

The collapsed stages are informative. A game character's Admit stage is a frame-local input sample with no deduplication, its Apply stage is a field assignment with no CAS, and its Record stage writes into a twelve-entry ring buffer. A traffic light's Guard stage is nearly always `true` — its Triggers are timers and its interesting condition lives in a supervisory Context rather than in any one light's Guards. An ATM's Act stage contains a physically irreversible operation, which is why its Apply stage must commit first. Recognising a collapsed stage as a deliberate configuration rather than a missing feature is what makes this one engine rather than eleven.

Two ordering decisions inside the pipeline are non-negotiable, and both were argued earlier in the book. **Apply precedes Act**, because an Action that cannot be rolled back must not fire against a State change that might not commit — the ATM's cash dispense and the vending machine's motor pulse are the cases that force this. And **Record is inside the same transaction as Apply**, because a Transition Log that can disagree with the `status` column is worse than no log at all.

### The configuration surface

Seventeen slots. Each is a decision the reader has now seen argued in a dedicated chapter, which is why this table doubles as the book's index.

| Slot | Values | Owning chapter |
|---|---|---|
| `stateSet` | flat enum \| sealed interface with per-State data \| two-level composite | [State Models](../../part-1-foundations/04-state-models/README.md) |
| `hierarchy` | none \| composite, initial-substate entry \| composite, shallow/deep history | [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md) |
| `triggerMix` | command-dominant \| event-dominant \| timer-dominant \| input-sampled | [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md) |
| `triggerRate` | per-day \| per-minute \| per-second \| per-frame | [Classification Framework](../../part-1-foundations/03-classification-framework/README.md) |
| `guardSource` | State-local field \| Context data \| database predicate \| external service call | [Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md) |
| `guardComposition` | single predicate \| composed Specification \| Chain of Responsibility | [Specification Pattern](../../part-5-design-patterns/10-specification-pattern/README.md) |
| `actionKind` | in-memory \| database write \| published event \| physically irreversible | [Action](../../part-2-domain-model/07-action/README.md) |
| `actionDelivery` | inline in the transaction \| outbox + publisher \| fire-and-forget | [Event-Driven State Transitions](../../part-3-architecture/04-event-driven-state-transitions/README.md) |
| `timerModel` | none \| timeout (expected not to fire) \| scheduled phase change (expected to fire) \| frame counter | [Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md) |
| `concurrency` | single owner thread \| optimistic `version` CAS \| pessimistic row lock \| unique-index claim | [Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md) |
| `ownership` | in-process \| single database row \| hardware-authoritative follower \| node-owned with epoch fencing | [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md) |
| `persistence` | none \| snapshot (`status` column) \| snapshot + Transition Log \| event-sourced | [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md) |
| `logRetention` | none \| bounded in-memory ring \| months \| regulator-defined | [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md) |
| `idempotency` | none \| natural business key \| client-supplied token \| upstream sequence number | [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) |
| `invalidHandling` | silent no-op \| typed exception + HTTP 409 \| dead-letter for inspection | [Transition Models](../../part-1-foundations/05-transition-models/README.md) |
| `statusProjection` | 1:1 with State \| many States → one Status \| State + Context data → many Statuses | [State](../../part-2-domain-model/03-state/README.md) |
| `recovery` | rebuild from inputs \| resume from snapshot \| replay the log \| reconciliation against an external system | [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |

A system's identity is a point in this seventeen-dimensional space. That is a stronger statement than "these systems are similar": it means a new requirement is a change of coordinates rather than a new architecture, and it means the eleven case studies are a coverage test for the engine rather than eleven separate designs.

### Patterns are how the slots are wired

The engine is a [Template Method](../../part-5-design-patterns/03-template-method-pattern/README.md): the nine stages are fixed and final, and each stage delegates to a slot filled from configuration. Guards are [Specifications](../../part-5-design-patterns/10-specification-pattern/README.md) so they compose with `and`/`or`/`not` and report *which* clause failed. Actions are [Commands](../../part-5-design-patterns/06-command-pattern/README.md), which is what makes them retryable from an outbox and replayable in a rollback. State representation is either the [State pattern](../../part-5-design-patterns/01-state-pattern/README.md) proper or a transition table, and the engine supports both because [Part III Ch2](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) showed the choice is a real tradeoff rather than a preference. Guard-and-score decisions that are not part of any machine — the elevator dispatcher, the ATM's denomination algorithm — are [Strategies](../../part-5-design-patterns/02-strategy-pattern/README.md) injected beside the engine, not inside it.

The pattern-to-stage mapping is not decoration. It is the reason the slots are independently substitutable: swapping `actionDelivery` from inline to outbox does not touch Guard code, because Actions were already Commands.

### Expressing the eleven case studies as configuration

| Case study | Trigger mix / rate | Hierarchy | Concurrency | Timers | Persistence | Idempotency | Distinctive slot |
|---|---|---|---|---|---|---|---|
| [1. Vending Machine](../01-vending-machine/README.md) | command, per-minute | none | database predicate in the CAS | coin-return timeout | snapshot + log | vend id as natural key | `actionKind = physically irreversible` (motor) |
| [2. Traffic Light Controller](../02-traffic-light-controller/README.md) | timer-dominant, per-second | none per light; a supervisory intersection Context above | single owner per intersection | scheduled phase change | snapshot + log | none — timers are not retried | cross-Context invariant enforced by a conflict matrix |
| [3. ATM System](../03-atm-system/README.md) | command + hardware event, per-minute | two-level `SessionActive` composite | `version` CAS on two Contexts | session and PIN-entry timeouts | snapshot + log, regulator-defined | withdrawal id, dispense-once ledger | `recovery = reconciliation` against cash inventory |
| [4. Ride and Trip Status Lifecycle](../04-ride-and-trip-status-lifecycle/README.md) | command + event, per-minute | none | `version` CAS | no-driver and pickup timeouts | snapshot + log | client request token | `actionDelivery = outbox` for driver and rider notifications |
| [5. Order Lifecycle (E-Commerce)](../05-order-lifecycle-ecommerce/README.md) | event-dominant, per-minute | composite for fulfilment sub-phases | `version` CAS | payment-authorisation expiry | snapshot + log, months | order id + step key | Saga coordination across payment, inventory, shipping |
| [6. Document and Approval Workflow](../06-document-and-approval-workflow/README.md) | command-dominant, per-day | composite per approval stage | `version` CAS | SLA escalation timeouts | snapshot + log | approval action id | `stateSet` is **runtime configuration**, not code |
| [7. Elevator Control System](../07-elevator-control-system/README.md) | hardware event, per-second | `DoorCycle` composite | `version` CAS on `HallCall`, single owner per car | door dwell, motion watchdog | snapshot + log, regulator-defined | hardware sequence number | `ownership = hardware-authoritative follower` |
| [8. Media Player Session](../08-media-player-session/README.md) | event (heartbeat), per-10s server / per-second client | `Playing` shallow history, `AdBreak` deep history | unique-index slot claim | stall and idle timeouts | snapshot in Redis, Transitions in Postgres | session id + monotonic position | split durability: Transitions durable, positions best-effort |
| [9. Subscription and Billing Lifecycle](../09-subscription-and-billing-lifecycle/README.md) | timer-dominant, per-month | none | `version` CAS | scheduled phase changes that **must** fire | snapshot + log, years | `inv:{id}:attempt:{n}` derived key | `statusProjection` = State + `dunning_attempt` → many Statuses |
| [10. Connection and Session State Machine](../10-connection-and-session-state-machine/README.md) | event + timer, per-30s | `Established` composite with `Active`/`Idle` | epoch CAS for ownership | keepalive, drain, zombie reaper | Redis liveness + Postgres claims | session token + epoch | `ownership = node-owned with epoch fencing` |
| [11. Game Character State Machine](../11-game-character-state-machine/README.md) | input-sampled, per-frame (60Hz) | three composites, initial-substate entry | single owner thread, no locks | frame counters | **none** | none | `logRetention = bounded in-memory ring`; `recovery = rebuild from inputs` |

Six of these mappings reveal something the individual chapters could not.

**The vending machine and the ATM are the same machine with different stakes.** Both are: a physical device Context, a transaction Context, a Guard that must be evaluated in the database rather than the application, and an Action that cannot be undone. The vending machine's irreversible Action costs a can of soda; the ATM's costs cash and a regulatory record. Every structural decision is identical, and the difference is entirely in `logRetention` and how much reconciliation machinery the irreversibility justifies. This is why Chapter 1 is the right precursor to Chapter 3 rather than a toy version of it.

**The traffic light and the elevator both need a Context above the machine, for the same reason.** A single light cannot evaluate "opposing approaches are never both green"; a single car cannot evaluate "two cars must not race to the same hall call." In both cases the answer is a second Context — the intersection, the `HallCall` — that owns the cross-machine invariant. Generalised: **an invariant spanning several machines cannot be a Guard on any of them, and the engine cannot configure it away.** It needs a supervisory Context with its own row and its own lock, which is a modelling act, not a slot value.

**Billing and the traffic light are both timer-dominant and could not be more different operationally.** Both have `timerModel = scheduled phase change`, where firing is the normal path and not firing is the outage. The traffic light's non-firing is instantly visible — an intersection sits green — while billing's non-firing is invisible for a month and then shows up as missing revenue. Same slot value, opposite observability, which is why the engine exposes per-timer-type liveness rather than a single "timers are running" health check.

**Three separate case studies converge on the same concurrency answer, and none of them uses a distributed lock.** The elevator's `HallCall` version CAS, the media player's numbered stream slot, and the session registry's ownership epoch are one mechanism: *a count-based Guard is advisory, a uniquely-constrained claim is authoritative.* The engine therefore offers `concurrency = unique-index claim` as a first-class slot rather than treating it as a special case, because it turns out to be the answer whenever the contended thing can be given an identity.

**The media player and the game character are the same two-machine structure at different scales.** Both pair a high-frequency machine (client-side, ephemeral, owns rendering reality) with a low-frequency durable one (server-side, owns entitlement and outcomes). The media player's fast machine transitions hundreds of times per session; the character's transitions thousands of times per minute. The design rule that falls out of both: **when one Context's Trigger rate is two or more orders of magnitude above another's, they are two machines with a summary contract between them**, and the contract is a heartbeat or a snapshot, never shared State.

**The approval workflow is the case that forces the engine to be data-driven.** Every other case study has a State set fixed at compile time. An approval workflow's States, stages, and approver rules are configured per tenant at runtime — a procurement flow with four stages and a legal flow with two are the same code with different rows. That single requirement is what moves the transition table from a Java constant into a database table, and it is why the engine below stores definitions rather than hard-coding them.

### What configuration alone cannot express

Honesty about the limits is what keeps a generic engine useful rather than a fantasy. Five things in Part VI are *pluggable components or modelling acts*, not slot values.

1. **Cross-machine invariants.** The traffic light's conflict matrix and the elevator's hall-call arbitration. These require a supervisory Context, and deciding that it exists is a domain-model decision the engine cannot make.
2. **The deterministic fixed-tick simulator with rollback.** `triggerRate = per-frame` selects it; it does not produce it. Reproducible simulation, a snapshot ring buffer, and one shared evaluation path for live and replay are a runtime, and someone has to build it.
3. **Hardware-authoritative followership.** `ownership = hardware-authoritative follower` names the elevator's arrangement; it does not implement the gateway protocol, the heartbeat semantics, or — critically — the rule that safety interlocks are never Guards in software.
4. **Irreversible-Action reconciliation.** The ATM's cash ledger and billing's provider-charge reconciliation are domain-specific comparisons against an external system of record. The engine can guarantee Apply-before-Act and at-most-once Action dispatch; it cannot guarantee that a motor turned.
5. **Domain arithmetic.** Proration to the second, denomination selection, dispatch scoring, combo scaling. All injected Strategies with their own tests.

The right conclusion is that the engine owns the pipeline and the plumbing and delegates one or two hard strategies per system. That division is the actual reusability claim, and it is a modest one on purpose.

### The engine's own contract, as a state machine

The most useful way to specify the engine is to draw the lifecycle of a single Trigger passing through it. This diagram is the engine's contract, and every configured system uses a subset of it.

```mermaid
stateDiagram-v2
    [*] --> Received : applyTrigger(contextId, trigger, triggerId)
    Received --> Suppressed : dedupeCheck [triggerId already applied] / return prior outcome
    Received --> Resolving : dedupeCheck [triggerId unseen]
    Resolving --> Rejected : resolve [no candidate Transition at any level]
    Resolving --> Guarding : resolve [candidate found]
    Guarding --> Resolving : evaluate [guard failed && parent level exists] / climb one level
    Guarding --> Rejected : evaluate [guard failed && at root] / record guard violation
    Guarding --> Applying : evaluate [guard holds]
    Applying --> Conflicted : casStatus [0 rows updated]
    Conflicted --> Received : retry [attempt < maxRetries] / reload Context
    Conflicted --> Rejected : retry [attempt >= maxRetries]
    Applying --> Acting : casStatus [1 row updated]
    Acting --> Compensating : runActions [action failed && compensatable]
    Acting --> Scheduling : runActions [all actions dispatched]
    Compensating --> Rejected : compensate [compensation succeeded]
    Compensating --> Stuck : compensate [compensation failed] / alert, require operator
    Scheduling --> Recording : armTimers [timer store committed]
    Recording --> Committed : appendLog
    Committed --> [*]
    Rejected --> [*]
    Suppressed --> [*]
    Stuck --> [*]
```

Four edges in that diagram are the whole engine.

`Guarding → Resolving` on a failed Guard is the upward climb from [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md): a child's failed Guard continues the search at the parent, because the parent's edge is the group default. Systems with `hierarchy = none` never take it.

`Applying → Conflicted → Received` is bounded optimistic retry. The bound matters: an unbounded retry loop under contention is a livelock, and the elevator dispatcher's correct behaviour on repeated conflict is to *stop* and let the next dispatch cycle reconsider, not to spin.

`Acting → Compensating → Stuck` is the honest treatment of an Action that fails after the State has been applied. Compensation is attempted where the Action declares itself compensatable; where it does not — cash has left the machine, an email has been sent, a motor has turned — the engine records the failure and escalates rather than pretending a rollback happened. `Stuck` exists because pretending otherwise is how systems silently lose money.

`Received → Suppressed` returning the *prior outcome* rather than a generic acknowledgement is what makes a retried Trigger genuinely idempotent per [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md). A duplicate must produce the same response, not merely avoid a second Action.

### Happy path through the engine

```mermaid
sequenceDiagram
    participant CL as Caller (API, consumer, timer sweeper)
    participant EN as StateMachineEngine
    participant DEF as MachineDefinition (loaded from DB, cached)
    participant CTX as ContextRepository
    participant GU as GuardRegistry (Specifications)
    participant AC as ActionRegistry (Commands)
    participant TM as TimerService
    participant LG as TransitionLogger
    participant OB as Outbox

    CL->>EN: applyTrigger(machine=SUBSCRIPTION, id=88, trigger=RENEWAL_TIMER, triggerId=t-4417)
    EN->>LG: has triggerId t-4417 been applied to Context 88?
    LG-->>EN: no
    EN->>CTX: load(88) -> status ACTIVE, substatus null, version 12, data{...}
    EN->>DEF: resolve(ACTIVE, RENEWAL_TIMER)
    DEF-->>EN: Transition{ACTIVE -> ACTIVE, guard=chargeSucceeded, actions=[issueInvoice, rollPeriod], timers=[+RENEWAL]}
    EN->>GU: evaluate(chargeSucceeded, Context snapshot, trigger)
    GU-->>EN: permitted
    EN->>CTX: UPDATE ... SET status='ACTIVE', version=13 WHERE id=88 AND version=12
    CTX-->>EN: 1 row
    EN->>AC: exit(ACTIVE) -> transition actions -> entry(ACTIVE)
    AC->>OB: SubscriptionRenewed (outbox row, same transaction)
    EN->>TM: cancel timers armed in version 12; arm RENEWAL at new period end, fence (ACTIVE, 13)
    EN->>LG: append{seq 7, ACTIVE -> ACTIVE, RENEWAL_TIMER, t-4417, guard=chargeSucceeded}
    EN-->>CL: TransitionOutcome{APPLIED, from ACTIVE, to ACTIVE, version 13}
```

Every system in Part VI is this sequence with some participants degenerate. In the game character, `CTX` is a field, `TM` is a frame counter, `LG` is a ring buffer, and `OB` does not exist. In the traffic light, `GU` returns `true` and the interesting check happens in a supervisory Context before the call. In the vending machine, `AC` contains the irreversible motor pulse and therefore runs strictly after the `CTX` update commits. Same sequence.

### Failure path through the engine

```mermaid
sequenceDiagram
    participant W1 as Worker A
    participant W2 as Worker B
    participant EN as Engine
    participant DB as PostgreSQL
    participant AC as ActionRegistry
    participant OP as Operator queue

    W1->>EN: applyTrigger(ctx 88, CANCEL_NOW, t-9001)
    W2->>EN: applyTrigger(ctx 88, RENEWAL_TIMER, t-4417)
    EN->>DB: both load version 12
    EN->>DB: A: CAS version 12 -> 13 (CANCELLED)
    DB-->>EN: 1 row
    EN->>DB: B: CAS version 12 -> 13
    DB-->>EN: 0 rows -> Conflicted
    EN->>DB: B reloads: status CANCELLED, version 13
    EN->>EN: B re-resolves RENEWAL_TIMER from CANCELLED -> no candidate
    EN-->>W2: Rejected{INVALID_TRANSITION, from CANCELLED} — and the timer is marked SUPERSEDED
    Note over EN: the retry is what turns a lost race into correct behaviour,<br/>not into a duplicate charge
    EN->>AC: (separately) Action sendFinalNotice fails permanently
    AC-->>EN: failed, not compensatable
    EN->>DB: record action_failure; State remains CANCELLED
    EN->>OP: escalate — Stuck, requires an operator
    Note over EN: the Transition is not rolled back;<br/>an applied State change with a failed Action is a real outcome
```

The second half of that diagram is the part most engine designs get wrong. A failed non-compensatable Action does not un-apply the Transition. The subscription *is* cancelled; the final notice *was not* sent; both facts are true and both must be recorded. Designing for "roll back the State if the Action fails" produces a system that occasionally revokes a cancellation because an email server was down.

## Model / Design

```mermaid
classDiagram
    class MachineDefinition {
        String machineKey
        int definitionVersion
        String initialState
        Map~String_StateDefinition~ states
        List~TransitionDefinition~ transitions
        EngineConfig config
    }
    class StateDefinition {
        String name
        String parent
        boolean terminal
        HistoryKind history
        String initialChild
        List~ActionSpec~ entryActions
        List~ActionSpec~ exitActions
        List~TimerSpec~ timers
    }
    class TransitionDefinition {
        String fromState
        String trigger
        String toState
        String guardKey
        List~ActionSpec~ actions
        TransitionKind kind
    }
    class EngineConfig {
        ConcurrencyMode concurrency
        PersistenceMode persistence
        IdempotencyMode idempotency
        InvalidHandling invalidHandling
        int maxConflictRetries
        Duration logRetention
    }
    class StateMachineEngine {
        applyTrigger(machineKey, contextId, trigger, triggerId, payload) TransitionOutcome
    }
    class Guard {
        <<interface>>
        test(ContextSnapshot, TriggerEnvelope) GuardResult
    }
    class Action {
        <<interface>>
        execute(TransitionContext) ActionResult
        compensatable() boolean
    }
    class ContextSnapshot {
        UUID id
        String machineKey
        String status
        String substatus
        long version
        JsonNode data
    }
    MachineDefinition "1" --> "1..*" StateDefinition
    MachineDefinition "1" --> "1..*" TransitionDefinition
    MachineDefinition "1" --> "1" EngineConfig
    StateMachineEngine ..> MachineDefinition : reads
    StateMachineEngine ..> Guard : resolves by key
    StateMachineEngine ..> Action : resolves by key
    StateMachineEngine ..> ContextSnapshot : loads and applies
```

The one structural decision worth defending: `MachineDefinition` is versioned. A machine whose definition changes while Contexts are mid-lifecycle must be able to evaluate an in-flight Context against the definition it started under, because a Transition that was legal yesterday and is illegal today would otherwise strand every Context sitting in the removed State. Contexts therefore carry `definition_version`, and definitions are immutable once any Context references them. This is the single most commonly omitted requirement in workflow engines, and the approval workflow of Chapter 6 is where it bites first.

## Code

Definitions as data. Note that nothing here is domain-specific:

```java
package com.handbook.statemachine.engine;

public record TransitionDefinition(
        String fromState,
        String trigger,
        String toState,
        String guardKey,                 // resolved against GuardRegistry; null means always permitted
        List<ActionSpec> actions,
        TransitionKind kind              // EXTERNAL | INTERNAL | LOCAL
) { }

public record StateDefinition(
        String name,
        String parent,                   // null at the root
        boolean terminal,
        HistoryKind history,             // NONE | SHALLOW | DEEP — never defaulted
        String initialChild,
        List<ActionSpec> entryActions,
        List<ActionSpec> exitActions,
        List<TimerSpec> timers
) { }

public record EngineConfig(
        ConcurrencyMode concurrency,     // SINGLE_OWNER | OPTIMISTIC_VERSION | ROW_LOCK | UNIQUE_CLAIM
        PersistenceMode persistence,     // NONE | SNAPSHOT | SNAPSHOT_AND_LOG | EVENT_SOURCED
        IdempotencyMode idempotency,     // NONE | NATURAL_KEY | CLIENT_TOKEN | UPSTREAM_SEQUENCE
        InvalidHandling invalidHandling, // SILENT | TYPED_ERROR | DEAD_LETTER
        int maxConflictRetries,
        Duration logRetention
) {
    public static EngineConfig gameCharacter() {
        return new EngineConfig(ConcurrencyMode.SINGLE_OWNER, PersistenceMode.NONE,
                IdempotencyMode.NONE, InvalidHandling.SILENT, 0, Duration.ZERO);
    }
    public static EngineConfig billing() {
        return new EngineConfig(ConcurrencyMode.OPTIMISTIC_VERSION, PersistenceMode.SNAPSHOT_AND_LOG,
                IdempotencyMode.NATURAL_KEY, InvalidHandling.TYPED_ERROR, 3, Duration.ofDays(2555));
    }
    public static EngineConfig elevatorCar() {
        return new EngineConfig(ConcurrencyMode.SINGLE_OWNER, PersistenceMode.SNAPSHOT_AND_LOG,
                IdempotencyMode.UPSTREAM_SEQUENCE, InvalidHandling.DEAD_LETTER, 0, Duration.ofDays(3650));
    }
}
```

Guards as Specifications that report which clause failed:

```java
public interface Guard {
    GuardResult test(ContextSnapshot ctx, TriggerEnvelope trigger);

    default Guard and(Guard other) {
        return (c, t) -> {
            GuardResult first = test(c, t);
            return first.permitted() ? other.test(c, t) : first;   // short-circuit, keep the reason
        };
    }
    default Guard negate() {
        return (c, t) -> test(c, t).permitted()
                ? GuardResult.denied(getClass().getSimpleName() + "_NEGATED")
                : GuardResult.permitted();
    }
}

public record GuardResult(boolean permitted, String failedClause) {
    public static GuardResult permitted() { return new GuardResult(true, null); }
    public static GuardResult denied(String clause) { return new GuardResult(false, clause); }
}
```

`failedClause` is not a convenience. It is what makes the rejection path debuggable across every configured system: the log entry records *which* Guard clause denied the Transition, so "why was this rejected" is answerable without reproducing the Context.

Actions as Commands that declare their own compensatability:

```java
public interface Action {
    ActionResult execute(TransitionContext tx);

    /** False for anything physical or externally visible: cash, motors, sent messages. */
    default boolean compensatable() { return false; }
    default void compensate(TransitionContext tx) {
        throw new UnsupportedOperationException("not compensatable");
    }
    /** In-transaction Actions must be idempotent; outbox Actions get at-most-once dispatch. */
    default ActionPhase phase() { return ActionPhase.AFTER_COMMIT; }
}
```

The engine core — the Template Method, with every slot delegated:

```java
@Service
@RequiredArgsConstructor
public class StateMachineEngine {

    private final DefinitionRegistry definitions;
    private final ContextRepository contexts;
    private final GuardRegistry guards;
    private final ActionRegistry actions;
    private final TimerService timers;
    private final TransitionLogger log;

    public TransitionOutcome applyTrigger(String machineKey, UUID contextId,
                                          String trigger, String triggerId, JsonNode payload) {
        MachineDefinition def = definitions.get(machineKey);
        for (int attempt = 0; attempt <= def.config().maxConflictRetries(); attempt++) {
            try {
                return attemptTransition(def, contextId, trigger, triggerId, payload);
            } catch (ConcurrentTransitionException e) {
                if (attempt == def.config().maxConflictRetries()) {
                    return TransitionOutcome.conflicted(contextId, e.expectedVersion());
                }
                // Reload and re-resolve. The re-resolve is the point: the Trigger may now be
                // invalid from the new State, which is correct behaviour rather than a failure.
            }
        }
        throw new IllegalStateException("unreachable");
    }

    @Transactional
    TransitionOutcome attemptTransition(MachineDefinition def, UUID contextId,
                                        String trigger, String triggerId, JsonNode payload) {

        // 1. Admit
        if (def.config().idempotency() != IdempotencyMode.NONE && triggerId != null) {
            Optional<TransitionOutcome> prior = log.findOutcome(contextId, triggerId);
            if (prior.isPresent()) return prior.get();          // same response, not just no Action
        }

        // 2. Load
        ContextSnapshot ctx = contexts.load(contextId, def.config().concurrency());
        var envelope = new TriggerEnvelope(trigger, triggerId, payload, Instant.now());

        // 3 + 4. Resolve and Guard, climbing on a failed Guard
        Optional<TransitionDefinition> chosen = resolve(def, ctx, envelope);
        if (chosen.isEmpty()) return reject(def, ctx, envelope);

        TransitionDefinition t = chosen.get();

        // 5. Apply — one statement, and the CAS is the concurrency guarantee
        int rows = contexts.applyTransition(contextId, ctx.status(), ctx.substatus(),
                def.leafOf(t.toState()), def.parentOf(t.toState()), ctx.version());
        if (rows == 0) throw new ConcurrentTransitionException(contextId, ctx.version());

        // 6. Act — ordered exit(innermost-first), transition, entry(outermost-first)
        var txCtx = new TransitionContext(ctx, t, envelope, ctx.version() + 1);
        ActionOutcome acted = actions.runOrdered(def.orderedActions(ctx.leaf(), t.toState()), txCtx);
        if (acted.failedNonCompensatable()) {
            log.appendActionFailure(txCtx, acted);              // State stays applied; escalate
            operators.escalate(txCtx, acted);
        }

        // 7. Schedule — timers are armed in this transaction, fenced on (status, version)
        timers.cancelFor(contextId, ctx.status());
        timers.armAll(contextId, def.timersOf(t.toState()), t.toState(), ctx.version() + 1);

        // 8. Record
        log.append(def.machineKey(), contextId, ctx.status(), t.toState(), trigger,
                   triggerId, def.triggerModeOf(trigger), t.guardKey(), ctx.version() + 1);

        return TransitionOutcome.applied(contextId, ctx.status(), t.toState(), ctx.version() + 1);
    }

    /** Innermost-first, climbing past a failed Guard to the parent's default edge. */
    private Optional<TransitionDefinition> resolve(MachineDefinition def, ContextSnapshot ctx,
                                                   TriggerEnvelope env) {
        String level = ctx.leaf();
        while (level != null) {
            for (TransitionDefinition t : def.transitionsFrom(level, env.trigger())) {
                Guard g = t.guardKey() == null ? Guards.alwaysPermitted() : guards.get(t.guardKey());
                if (g.test(ctx, env).permitted()) return Optional.of(t);
            }
            level = def.parentOf(level);
        }
        return Optional.empty();
    }

    /** 9. Reject — the only stage whose behaviour is fully determined by configuration. */
    private TransitionOutcome reject(MachineDefinition def, ContextSnapshot ctx, TriggerEnvelope env) {
        return switch (def.config().invalidHandling()) {
            case SILENT -> TransitionOutcome.rejectedSilently(ctx.id(), ctx.status());
            case TYPED_ERROR -> throw new InvalidTransitionException(ctx.status(), env.trigger());
            case DEAD_LETTER -> {
                deadLetters.record(def.machineKey(), ctx, env);
                yield TransitionOutcome.deadLettered(ctx.id(), ctx.status());
            }
        };
    }
}
```

Two configurations of the same engine, to make the claim concrete:

```java
@Configuration
public class MachineDefinitions {

    /** Chapter 9: timer-dominant, money-moving, long-retention. */
    @Bean
    MachineDefinition subscriptionMachine() {
        return MachineDefinition.builder("SUBSCRIPTION", 3)
            .initial("TRIALING")
            .state(StateDefinition.leaf("TRIALING")
                   .timer(TimerSpec.scheduled("TRIAL_END_TIMER", "trialEnd")))
            .state(StateDefinition.leaf("ACTIVE")
                   .timer(TimerSpec.scheduled("RENEWAL_TIMER", "currentPeriodEnd")))
            .state(StateDefinition.leaf("PAST_DUE")
                   .timer(TimerSpec.scheduled("DUNNING_RETRY_TIMER", "nextRetryAt")))
            .state(StateDefinition.terminal("CANCELLED"))
            .transition("ACTIVE", "RENEWAL_TIMER", "ACTIVE", "chargeSucceeded",
                        List.of(ActionSpec.of("issueInvoice"), ActionSpec.of("rollPeriod")))
            .transition("ACTIVE", "RENEWAL_TIMER", "PAST_DUE", "chargeFailed",
                        List.of(ActionSpec.of("startGracePeriod"), ActionSpec.of("emitPaymentFailed")))
            .transition("PAST_DUE", "DUNNING_RETRY_TIMER", "PAST_DUE", "chargeFailedAndAttemptsRemain",
                        List.of(ActionSpec.of("incrementAttempt"), ActionSpec.of("emitDunning")))
            .transition("PAST_DUE", "DUNNING_RETRY_TIMER", "CANCELLED", "dunningExhausted",
                        List.of(ActionSpec.of("revokeEntitlement")))
            .config(EngineConfig.billing())
            .build();
    }

    /** Chapter 7: hardware-driven, hierarchical, single-owner, dead-letter on invalid. */
    @Bean
    MachineDefinition elevatorCarMachine() {
        return MachineDefinition.builder("ELEVATOR_CAR", 1)
            .initial("IDLE")
            .state(StateDefinition.leaf("IDLE"))
            .state(StateDefinition.composite("DOOR_CYCLE", "DOORS_OPENING", HistoryKind.NONE)
                   .entryAction(ActionSpec.of("energiseDoorMotor"))
                   .exitAction(ActionSpec.of("deenergiseDoorMotor")))
            .state(StateDefinition.leaf("DOORS_OPEN").parent("DOOR_CYCLE")
                   .timer(TimerSpec.timeout("DWELL_TIMEOUT", Duration.ofSeconds(5))))
            .transition("DOOR_CYCLE", "FAULT_DETECTED", "OUT_OF_SERVICE", null,
                        List.of(ActionSpec.of("raiseServiceTicket")))
            .transition("DOORS_CLOSING", "OBSTRUCTION_DETECTED", "DOORS_OPENING",
                        "obstructionsUnderLimit", List.of(ActionSpec.of("incrementObstruction")))
            .transition("DOORS_CLOSING", "OBSTRUCTION_DETECTED", "OUT_OF_SERVICE",
                        "obstructionsAtLimit", List.of(ActionSpec.of("raiseServiceTicket")))
            .config(EngineConfig.elevatorCar())
            .build();
    }
}
```

The two definitions share no domain code. They differ in states, edges, guard keys, action keys, timer specs, and one `EngineConfig` — which is the entire claim of this chapter, stated as compilable Java.

## Database

Six tables serve every configured machine. Domain tables sit beside them and are never replaced by them: a `subscriptions` table still exists with its own columns and constraints, and the engine's `machine_instances` row points at it. Attempting to store all domain data in a generic JSONB column is the standard failure mode of generic engines, and it destroys every domain-specific `CHECK` constraint this book has argued for.

```sql
-- Immutable, versioned definitions. Chapter 6's runtime-configured workflows need these
-- as data; every other machine can also be seeded here for uniform tooling.
CREATE TABLE machine_definitions (
    machine_key        VARCHAR(48)  NOT NULL,
    definition_version INT          NOT NULL,
    initial_state      VARCHAR(48)  NOT NULL,
    config             JSONB        NOT NULL,
    states             JSONB        NOT NULL,
    transitions        JSONB        NOT NULL,
    published_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    retired_at         TIMESTAMPTZ,
    PRIMARY KEY (machine_key, definition_version)
);
-- Definitions are immutable once referenced; edits publish a new version.
CREATE RULE md_no_update AS ON UPDATE TO machine_definitions DO INSTEAD NOTHING;

-- The generic Context row. Domain tables hold domain columns; this holds machine position.
CREATE TABLE machine_instances (
    id                 UUID PRIMARY KEY,
    machine_key        VARCHAR(48)  NOT NULL,
    definition_version INT          NOT NULL,
    status             VARCHAR(48)  NOT NULL,
    substatus          VARCHAR(48),
    last_substatus     VARCHAR(48),                    -- durable shallow history
    state_data         JSONB        NOT NULL DEFAULT '{}'::jsonb,
    version            BIGINT       NOT NULL DEFAULT 0,
    owner_node         VARCHAR(64),                    -- only for node-owned machines
    epoch              BIGINT       NOT NULL DEFAULT 1,
    entered_status_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    terminal_at        TIMESTAMPTZ,
    FOREIGN KEY (machine_key, definition_version)
        REFERENCES machine_definitions (machine_key, definition_version)
);

-- The hot operational query for every machine: what is stuck in a State?
CREATE INDEX idx_mi_status_dwell ON machine_instances (machine_key, status, entered_status_at)
    WHERE terminal_at IS NULL;
-- Node-owned machines (Chapter 10) sweep by owner.
CREATE INDEX idx_mi_owner ON machine_instances (owner_node) WHERE owner_node IS NOT NULL;

-- The Transition Log, unchanged from Part II Ch9 except for machine_key replacing context_type.
CREATE TABLE transition_log (
    id             UUID         NOT NULL,
    context_id     UUID         NOT NULL,
    machine_key    VARCHAR(48)  NOT NULL,
    sequence_no    BIGINT       NOT NULL,
    from_status    VARCHAR(48),
    to_status      VARCHAR(48)  NOT NULL,
    trigger        VARCHAR(48)  NOT NULL,
    trigger_id     VARCHAR(128),
    trigger_mode   VARCHAR(8)   NOT NULL,
    guard_name     VARCHAR(64),
    guard_result   VARCHAR(64),                        -- the failed clause, when rejected
    outcome        VARCHAR(16)  NOT NULL,              -- APPLIED | REJECTED | SUPPRESSED | STUCK
    actor          VARCHAR(128),
    metadata       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    occurred_at    TIMESTAMPTZ  NOT NULL,
    recorded_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (id, recorded_at),
    CONSTRAINT tl_mode_valid CHECK (trigger_mode IN ('COMMAND','EVENT','TIMER')),
    CONSTRAINT tl_outcome_valid CHECK (outcome IN ('APPLIED','REJECTED','SUPPRESSED','STUCK'))
) PARTITION BY RANGE (recorded_at);

-- Idempotency: the same Trigger id applied to the same Context, once and only once.
CREATE UNIQUE INDEX idx_tl_trigger_id ON transition_log (context_id, trigger_id, recorded_at)
    WHERE trigger_id IS NOT NULL;
CREATE UNIQUE INDEX idx_tl_seq ON transition_log (context_id, sequence_no, recorded_at)
    WHERE outcome = 'APPLIED';

-- Timers, from Part III Ch8, with the machine key added.
CREATE TABLE pending_timer (
    id               UUID PRIMARY KEY,
    context_id       UUID        NOT NULL REFERENCES machine_instances(id),
    machine_key      VARCHAR(48) NOT NULL,
    trigger          VARCHAR(64) NOT NULL,
    expected_status  VARCHAR(48) NOT NULL,
    expected_version BIGINT      NOT NULL,
    fire_at          TIMESTAMPTZ NOT NULL,
    status           VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    kind             VARCHAR(16) NOT NULL,             -- TIMEOUT | SCHEDULED_PHASE
    attempts         INT         NOT NULL DEFAULT 0,
    claimed_by       VARCHAR(64),
    CONSTRAINT pt_status_valid CHECK (status IN
        ('PENDING','CLAIMED','FIRED','CANCELLED','SUPERSEDED','FAILED')),
    CONSTRAINT pt_kind_valid CHECK (kind IN ('TIMEOUT','SCHEDULED_PHASE')),
    CONSTRAINT pt_one_live EXCLUDE (context_id WITH =, trigger WITH =)
        WHERE (status IN ('PENDING','CLAIMED'))
);
CREATE INDEX idx_pt_due ON pending_timer (fire_at) WHERE status = 'PENDING';

-- Actions that must survive the transaction, dispatched at-most-once by a publisher.
CREATE TABLE transition_outbox (
    id            UUID PRIMARY KEY,
    context_id    UUID        NOT NULL,
    machine_key   VARCHAR(48) NOT NULL,
    action_key    VARCHAR(64) NOT NULL,
    payload       JSONB       NOT NULL,
    status        VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts      INT         NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    dispatched_at TIMESTAMPTZ,
    CONSTRAINT ob_status_valid CHECK (status IN ('PENDING','DISPATCHED','FAILED','ABANDONED'))
);
CREATE INDEX idx_ob_pending ON transition_outbox (created_at) WHERE status = 'PENDING';

-- Actions that failed and could not be compensated. The Stuck State, made durable.
CREATE TABLE action_failures (
    id           UUID PRIMARY KEY,
    context_id   UUID        NOT NULL,
    machine_key  VARCHAR(48) NOT NULL,
    action_key   VARCHAR(64) NOT NULL,
    applied_to   VARCHAR(48) NOT NULL,                 -- the State that was successfully applied
    error_code   VARCHAR(64) NOT NULL,
    detail       TEXT,
    status       VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at  TIMESTAMPTZ,
    CONSTRAINT af_status_valid CHECK (status IN ('OPEN','RETRIED','WAIVED','RESOLVED'))
);
CREATE INDEX idx_af_open ON action_failures (machine_key, created_at) WHERE status = 'OPEN';
```

The single Apply statement, generic across every machine:

```sql
UPDATE machine_instances
   SET status            = $4,
       substatus         = $5,
       last_substatus    = CASE WHEN $8 THEN $3 ELSE last_substatus END,  -- $8 = history is SHALLOW/DEEP
       version           = version + 1,
       entered_status_at = CASE WHEN $4 <> status THEN now() ELSE entered_status_at END,
       terminal_at       = CASE WHEN $6 THEN now() ELSE terminal_at END
 WHERE id = $1
   AND status = $2
   AND (substatus IS NOT DISTINCT FROM $3)
   AND version = $7;
```

Including `status` and `substatus` in the predicate alongside `version` is deliberate belt-and-braces: the version alone is sufficient in a single-primary deployment, and the State predicate additionally protects against a stale read from a replica.

Cross-machine operational queries, which are the practical payoff of a uniform log:

```sql
-- One dashboard for every machine: what is stuck, and where?
SELECT machine_key, status, count(*) AS stuck,
       max(now() - entered_status_at) AS worst_dwell
  FROM machine_instances
 WHERE terminal_at IS NULL
   AND entered_status_at < now() - INTERVAL '1 hour'
 GROUP BY 1, 2 ORDER BY worst_dwell DESC;

-- Rejection hotspots: which Guard clause denies the most Transitions, in any machine?
SELECT machine_key, from_status, trigger, guard_result, count(*) AS rejections
  FROM transition_log
 WHERE outcome = 'REJECTED' AND recorded_at >= now() - INTERVAL '7 days'
 GROUP BY 1,2,3,4 ORDER BY rejections DESC LIMIT 25;

-- Timer liveness by kind: SCHEDULED_PHASE timers firing zero times is an outage.
SELECT machine_key, trigger, kind,
       count(*) FILTER (WHERE status = 'FIRED'
                        AND fire_at >= now() - INTERVAL '1 hour') AS fired_last_hour,
       count(*) FILTER (WHERE status = 'PENDING' AND fire_at < now() - INTERVAL '5 minutes') AS overdue
  FROM pending_timer
 GROUP BY 1,2,3
 ORDER BY overdue DESC;

-- Definition version drift: Contexts still running an old definition.
SELECT machine_key, definition_version, count(*), min(entered_status_at) AS oldest
  FROM machine_instances
 WHERE terminal_at IS NULL
 GROUP BY 1,2 ORDER BY 1, 2;
```

The `overdue` column in the timer query is the metric this whole book points at. Across eleven domains, the failure that costs the most and announces itself the least is a timer-driven Transition that never fired — a subscription that never renewed, a hall call that was never reassigned, a session that was never reaped, an intersection stuck green.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Definitions | hard-coded in Java | rows in `machine_definitions` | Both, selected per machine. Chapter 6 needs runtime configuration; Chapter 11 needs zero indirection at 60Hz. |
| Definition changes | mutate in place | immutable versioned publications | Immutable. In-flight Contexts must evaluate against the definition they started under. |
| Domain data | one generic JSONB blob | domain tables beside `machine_instances` | Domain tables. A generic blob discards every `CHECK` constraint this book argued for. |
| Apply and Act ordering | Act then Apply | Apply then Act | Apply first. An irreversible Action must not precede a State change that may not commit. |
| Log placement | separate transaction | same transaction as Apply | Same. A log that can disagree with `status` is worse than no log. |
| Failed non-compensatable Action | roll back the State | keep the State, record and escalate | Keep it. Rolling back cancellations because an email failed is a worse bug. |
| Conflict handling | retry until success | bounded retry, then reject | Bounded. Unbounded retry under contention is livelock; re-resolving after reload is the correctness step. |
| Guard failure at a child level | Invalid Transition | climb to the parent's edge | Climb. The parent's edge is the group default, which is the point of declaring it. |
| Guard result | boolean | boolean plus the failed clause | Plus the clause. It is what makes rejections debuggable across every machine. |
| Idempotent replay | acknowledge silently | return the prior outcome | Prior outcome. Idempotency means the same response, not merely no second Action. |
| Concurrency | one mechanism | four slot values including unique-index claim | Four. Three case studies independently needed the unique claim; it is not a special case. |
| Engine scope | configure everything | own the pipeline, inject the hard strategy | Bounded scope. A dispatch scorer or a tick simulator is a component, not a flag. |
| Cross-machine invariants | a Guard reading other Contexts | a supervisory Context | Supervisory Context. A Guard that reads five Contexts is a broken aggregate boundary. |
| Persistence | uniform | slot value from NONE to EVENT_SOURCED | Slot. Chapter 11 persists nothing and is correct; Chapter 3 persists for a decade and is correct. |
| Invalid Transition handling | always throw | SILENT / TYPED_ERROR / DEAD_LETTER | Slot. At 60Hz rejection is the common case; at an API boundary it is a 409. |
| Framework adoption | build this engine | Spring Statemachine, Temporal, Step Functions | Buy when hierarchy, timers, persistence, and versioning are all needed; build when the machine is small or the hot path is microseconds. |

## Interview Angle

- The capstone question is "design a generic workflow engine," and the trap is enthusiasm. The strong answer states the bounded claim first: the engine owns admission, resolution, Guard evaluation, atomic application, Action dispatch, timers, and the log, and delegates domain arithmetic to injected strategies.
- Apply-before-Act, with the reason (an irreversible Action must not precede an uncommitted State change), is a single sentence that demonstrates the candidate has thought about failure rather than structure.
- Definition versioning is the most reliably omitted requirement. Asking "what happens to a Context sitting in a State you just deleted from the workflow" separates people who have operated a workflow engine from people who have written one.
- Expect a probe on what should *not* be configurable. Cross-machine invariants, hardware followership, and a deterministic tick simulator are the right answers, and naming them shows judgment rather than reluctance.
- The failed-Action question is a good depth test. Keeping the applied State, recording the failure, and escalating is correct; "roll back the Transition" sounds safer and is worse.
- A strong close is the observation that the same seventeen slots express both a 60Hz game character with no persistence and a decade-retention ATM — and that the engine's real value is one operational dashboard across every machine, not saved lines of code.

## Key Takeaways

- The pipeline is invariant: Admit, Load, Resolve, Guard, Apply, Act, Schedule, Record, Reject. Every machine in Part VI runs all nine stages; some collapse a stage to the identity function and none skips one.
- A system's identity is a point in a seventeen-slot configuration surface, so a new requirement is a change of coordinates rather than a new architecture.
- Apply precedes Act and Record shares Apply's transaction; both orderings exist because of specific failures argued earlier in the book, not for symmetry.
- A failed non-compensatable Action leaves the State applied and escalates — the Transition happened, the side effect did not, and both facts are recorded.
- Idempotent replay returns the prior outcome, not a bare acknowledgement, which is the difference between suppressing an Action and being genuinely idempotent.
- Definitions are immutable and versioned, and Contexts carry the version they started under; without this, editing a workflow strands every Context in a removed State.
- The engine owns the plumbing and delegates one or two hard strategies per domain: cross-machine invariants need a supervisory Context, hardware followership needs a protocol, and a deterministic tick simulator needs a runtime. None of the three is a flag value.
- Three independent case studies converged on a uniquely-constrained claim rather than a count Guard for exclusivity, which is why it is a first-class concurrency slot rather than a special case.
- The uniform Transition Log across every machine buys one dashboard for rejection hotspots, State dwell times, and — the metric that matters most across all eleven domains — overdue scheduled timers.
- Next: [Part VII](../../part-7-interview-guide/01-decision-tree/README.md) compresses this entire configuration surface into a decision procedure that can be reconstructed live, under time pressure.
