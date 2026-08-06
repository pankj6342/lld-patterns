# Traffic Light Controller

> A purely cyclic, Timer-driven lifecycle where the hard part is not one machine's Transitions but an invariant that spans several machines: opposing directions must never both be green.

**Depends on:** [Part II — Context](../../part-2-domain-model/02-context/README.md), [Transition](../../part-2-domain-model/04-transition/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [State Machines Consolidated](../../part-2-domain-model/12-state-machines-consolidated/README.md), [Part III — Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md), [Part IV — Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
**Used by:** [Elevator Control System](../07-elevator-control-system/README.md)

## Core Idea

Every Transition in a traffic light is fired by a clock, which removes Guard complexity entirely and replaces it with two harder problems: the cycle must be self-sustaining (each State's entry Action arms the Trigger that leaves it), and a safety property that no single light can evaluate — *opposing approaches are never simultaneously green* — must be enforced somewhere. That "somewhere" is a second, higher-level Context, and recognizing that is the entire design.

## Concept

### One light is trivial; the interesting Context is the intersection

The seed model is a `TrafficLight` with `Red → Green → Yellow → Red` and a `tick()`. That machine is correct and uninteresting. It also cannot express the requirement that matters, because "north-south must not be green while east-west is green" is not a property of either light — it is a property of the pair. A Guard on the north-south light that reads the east-west light's State is possible, but it is the wrong structure: two Contexts each reading the other's State to decide their own Transitions is mutual dependency with no owner, and under any concurrency it produces exactly the failure it was meant to prevent.

The correct model has two levels of Context. The `SignalGroup` (one approach: a direction, its vehicle heads, its pedestrian head, its detector loops) runs the colour cycle. The `Intersection` owns *phase* — which signal groups have right of way right now — and is the only thing that commands a group to go green.

```mermaid
flowchart TD
    IC["Intersection (Context)<br/>owns: current Phase, phase plan,<br/>the conflict matrix"]
    SG1["SignalGroup NB (Context)<br/>Red / Green / Yellow / AllRed"]
    SG2["SignalGroup SB (Context)"]
    SG3["SignalGroup EB (Context)"]
    SG4["SignalGroup WB (Context)"]
    PED["PedestrianGroup N-S / E-W"]
    IC -->|"grantRightOfWay / revoke"| SG1
    IC -->|"grantRightOfWay / revoke"| SG2
    IC -->|"grantRightOfWay / revoke"| SG3
    IC -->|"grantRightOfWay / revoke"| SG4
    IC -->|"walk / clear"| PED
    SG3 -.->|"detector occupancy, gap-out"| IC
    PED -.->|"pedestrian call"| IC
```

Command flows downward, information flows upward. A signal group never decides to turn green; it decides *when to leave* green, and even that is a recommendation the intersection can override. This is a strict-ownership resolution of the cross-Context invariant, and it is the same structural answer as [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md) gives generally: when an invariant spans N objects, promote it to a single owner rather than distributing its enforcement.

It is worth saying why this is two Contexts rather than one [Composite State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md) with the groups as substates, because the diagram tempts the latter. Nesting requires the parent and children to share one identity, one row, and one lock. Here they share none of those: a group is a physically distinct set of lamp heads with its own fault State, its own timing parameters, and its own maintenance history, and it must be able to fault independently of the intersection. Two Contexts also give each its own `version`, which is what lets four groups report their States concurrently without contending. Composite States are the right tool inside the *phase-and-clearance* structure of the intersection — which is why `Serving` and `Clearing` share the intersection's fail-safe edges — not for the group/intersection relationship.

### The signal group lifecycle

```mermaid
stateDiagram-v2
    [*] --> Dark : powerOn

    Dark --> Flashing : startup [selfTestPassed] / flashRedAt 1Hz
    Flashing --> Red : synchronize [intersectionReady] / armTimer(minRed)

    Red --> Green : grantRightOfWay [phaseAssigned && conflictingGroupsAllRed] / armTimer(minGreen), setHeads(GREEN)
    Green --> Yellow : revokeRightOfWay [minGreenElapsed] / armTimer(yellowClearance), setHeads(YELLOW)
    Green --> Yellow : gapOut [minGreenElapsed && noDetectorOccupancy] / armTimer(yellowClearance), setHeads(YELLOW)
    Green --> Yellow : maxOut [maxGreenElapsed] / armTimer(yellowClearance), setHeads(YELLOW)

    Yellow --> AllRed : timerElapsed [yellowClearanceElapsed] / armTimer(allRedClearance), setHeads(RED)
    AllRed --> Red : timerElapsed [allRedClearanceElapsed] / notifyIntersection(clearanceComplete)

    Red --> Flashing : hardwareFault [conflictMonitorTripped] / setHeads(FLASH_RED)
    Green --> Flashing : hardwareFault [conflictMonitorTripped] / setHeads(FLASH_RED)
    Yellow --> Flashing : hardwareFault [conflictMonitorTripped] / setHeads(FLASH_RED)
    AllRed --> Flashing : hardwareFault [conflictMonitorTripped] / setHeads(FLASH_RED)

    Flashing --> Dark : powerOff
    Dark --> [*]
```

`AllRed` is the State most naive models omit, and its absence is a design that causes collisions. Between one group losing green and the conflicting group gaining it there must be an interval in which *both* are red, long enough for a vehicle that entered on yellow to clear the conflict area. It is a State, not a sleep inside an Action, for three reasons: it has a duration governed by a timer like any other State, the machine must be able to answer "what colour am I showing" while in it, and a crash during it must be recoverable to a known-safe condition. An Action that sleeps is invisible to persistence, to the Transition Log, and to recovery.

Note the three distinct Triggers that all lead `Green → Yellow`. `revokeRightOfWay` is the intersection commanding a phase change. `gapOut` is the group observing that no vehicle has crossed its detector for the configured gap and volunteering to end early. `maxOut` is the ceiling that prevents a busy approach from starving the others forever. Same target State, same Actions, three different reasons — and all three appear in the Transition Log with distinct Trigger names, which is what makes traffic-engineering analysis possible afterward. Collapsing them into one `endGreen` Trigger destroys the ability to answer "how often is this phase gapping out early", which is the primary tuning question.

There is no `Green → Red` edge. Yellow is mandatory, and the machine encodes that as the absence of an edge rather than as a comment. This is the point [Transition](../../part-2-domain-model/04-transition/README.md) makes about an explicit transition model: safety rules that exist only in prose get violated by the next feature; safety rules encoded as missing edges cannot be violated without editing the machine.

`Flashing` is reachable from every State and is the fail-safe. A real intersection has a hardware conflict monitor — an independent circuit that watches the actual voltage on the lamp outputs and drops the whole cabinet to flashing red if it ever sees two conflicting greens energized. That hardware exists precisely because software invariants fail, and it is worth naming in a design discussion: the software enforces the invariant, and a mechanism outside the software verifies it. Every safety-critical state machine should be asked what plays the role of its conflict monitor.

This machine has no [Terminal State](../../part-2-domain-model/08-terminal-state/README.md) in normal operation, and that is the defining property of a cyclic lifecycle. `Dark` is the only State with no outgoing Transition, and it is reached by decommissioning the cabinet rather than by the machine completing anything. Neither `Flashing` nor `Fault` is Terminal — both are repairable, and a design that makes them Terminal requires a database edit to return a working intersection to service. The practical consequence is that nothing in this system is ever archived on completion, so retention policy for the [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md) must be time-based rather than lifecycle-based.

### Idempotent Transitions when the Trigger is a timer

A cyclic, Timer-driven machine has a duplicate-Trigger problem that command-driven machines do not: a durable timer swept by two nodes, or a sweeper that crashes after firing but before recording, delivers `timerElapsed` twice. Applying it twice would advance the cycle two States — turning `Red` into `Yellow` and cutting a green phase to zero, which is both a throughput failure and, at the clearance boundary, a safety failure.

Every Timer-driven Transition here is therefore made an [Idempotent Transition](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) by keying it to the deadline it was armed for rather than to the Trigger name alone:

```java
record TimerElapsed(String timerName, Instant firedForDeadline) implements IntersectionTrigger { }
```

The Guard rejects a `TimerElapsed` whose `firedForDeadline` does not match the Context's current `next_transition_at`, which makes a duplicate delivery a no-op and a stale delivery an explicit rejection. The same effect falls out of the conditional `UPDATE` on `(status, version)`, and both are used: the deadline match gives a clean, attributable rejection, and the `version` check is the backstop. Note that this is the timer analogue of the natural idempotency key — `(contextId, timerName, deadline)` identifies exactly one intended firing.

### The intersection lifecycle

The intersection's States are phases, and its Transitions are phase changes. A phase is a set of non-conflicting signal groups that hold right of way together — northbound and southbound through movements, for example.

```mermaid
stateDiagram-v2
    [*] --> Initializing : powerOn

    Initializing --> Phase_NS : allGroupsRed [selfTestPassed && clockSynced] / grant(NB, SB), grant(PED_NS)
    Phase_NS --> Clearing_NS : phaseComplete [minGreenElapsed && (gapOut or maxOut) && pedWalkComplete] / revoke(NB, SB)
    Clearing_NS --> Phase_EW : clearanceComplete [allConflictingGroupsRed] / grant(EB, WB), grant(PED_EW)
    Phase_EW --> Clearing_EW : phaseComplete [minGreenElapsed && (gapOut or maxOut) && pedWalkComplete] / revoke(EB, WB)
    Clearing_EW --> Phase_NS : clearanceComplete [allConflictingGroupsRed] / grant(NB, SB), grant(PED_NS)

    Phase_NS --> Preempting : emergencyCall [priorityRank > currentRank] / revoke(all), recordInterruptedPhase
    Phase_EW --> Preempting : emergencyCall [priorityRank > currentRank] / revoke(all), recordInterruptedPhase
    Clearing_NS --> Preempting : emergencyCall [priorityRank > currentRank] / recordInterruptedPhase
    Clearing_EW --> Preempting : emergencyCall [priorityRank > currentRank] / recordInterruptedPhase

    Preempting --> Preempted : clearanceComplete [allGroupsRed] / grant(emergencyApproach)
    Preempted --> Clearing_Preempt : preemptCleared [vehiclePassed or maxPreemptElapsed] / revoke(emergencyApproach)
    Clearing_Preempt --> Phase_NS : clearanceComplete [allGroupsRed] / resumeFrom(interruptedPhase)

    Phase_NS --> FlashingAll : conflictDetected / commandAllFlashing
    Phase_EW --> FlashingAll : conflictDetected / commandAllFlashing
    Preempted --> FlashingAll : conflictDetected / commandAllFlashing
    FlashingAll --> Initializing : technicianReset [diagnosticsPass && conflictCleared]
```

The `Clearing_*` States are the intersection-level counterpart of the group-level `AllRed`, and the pairing is the mechanism that makes the safety invariant structural. The intersection cannot enter `Phase_EW` from `Phase_NS` directly: there is no such edge. It must pass through `Clearing_NS`, and the Guard on leaving `Clearing_NS` is `[allConflictingGroupsRed]` — a query over the actual reported State of every group in the conflict set. The invariant "opposing directions are never both green" is therefore enforced twice: once by graph topology (no direct phase-to-phase edge) and once by a Guard that reads reality rather than intent.

That distinction — reading reality rather than intent — is worth dwelling on. It would be easier for `Clearing_NS` to fire `clearanceComplete` on a timer, assuming the groups did as they were told. A group whose lamp driver has failed will report `Red` while showing green, or will not report at all. So the Guard reads confirmed group State, and the absence of confirmation within a bounded time is itself a Trigger to `FlashingAll`, not a reason to proceed. In safety-critical machines, a Guard should depend on acknowledged facts, never on commands issued.

### Timer-driven Transitions and the drift problem

Every ordinary edge in this system is fired by a clock, which makes it the purest instance of the pattern from [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md): the entry Action of each State arms the timer whose expiry is the Trigger that leaves it. The cycle needs no external caller. It also means that a *single missed re-arm anywhere* stops the intersection permanently, which is why the design places the arm in the State's entry Action rather than in the Transition's Action — entry is executed on every path into the State, including recovery paths, whereas a per-edge Action must be remembered on each new edge.

The seed model's `tick()` — a scheduler calling every light every second, each incrementing `timeInState` — is a legitimate implementation and, for an embedded controller, usually the right one. It is worth being precise about why:

| Mechanism | Fit |
|---|---|
| Fixed-rate `tick()` with an elapsed counter | Best for a single-cabinet embedded controller. Deterministic, no timer storm, and a missed tick self-corrects on the next one because the counter is compared to a threshold rather than being an event. |
| One scheduled callback per Transition (`armTimer`) | Best for a cloud service managing many intersections. Scales without a per-Context polling loop, but a lost callback wedges the machine, so it needs a watchdog. |
| Absolute deadline column plus a sweeper query | Best when Transitions must survive process restarts. `next_transition_at` in the row, a sweeper selecting overdue rows. This is the durable-timer pattern from [Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md). |

For an intersection the answer is a hybrid that reflects the ownership split: the cabinet runs a fixed-rate tick because it must be autonomous and hard-real-time, and the central system uses absolute deadlines because it coordinates across intersections and must survive deploys.

The drift problem is real and specific here. Coordinated intersections on an arterial run a "green wave" by holding a common cycle length and an *offset* — intersection 2 turns green N seconds after intersection 1 — so a platoon of vehicles travelling at the design speed meets green at each one. That requires the cabinets' clocks to agree, and a cabinet whose clock drifts by seconds destroys progression on the whole corridor while remaining internally perfectly consistent and safe. The resolution is the one [Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md) prescribes: coordination is expressed against a shared time base (GPS or NTP-derived) and each cabinet corrects its offset gradually rather than jumping, because a discontinuous correction can shorten a clearance interval — which is a safety failure, not a coordination one. Clearance intervals are therefore computed from a *monotonic* local timer and never from wall-clock arithmetic; only the phase offset uses wall-clock. That split is the whole trick.

```mermaid
sequenceDiagram
    autonumber
    participant TB as Time base (GPS/NTP)
    participant C1 as Cabinet 1
    participant C2 as Cabinet 2
    participant C3 as Cabinet 3

    TB->>C1: t = 12:00:00, cycleLength=90s, offset=0
    TB->>C2: t = 12:00:00, cycleLength=90s, offset=14s
    TB->>C3: t = 12:00:00, cycleLength=90s, offset=28s
    Note over C1,C3: All three run the same 90s cycle;<br/>each starts its NS phase at (t mod 90) == offset
    C1->>C1: Phase_NS begins at 12:00:00
    C2->>C2: Phase_NS begins at 12:00:14
    C3->>C3: Phase_NS begins at 12:00:28
    Note over C2: local clock drifts +3s
    C2->>TB: resync
    TB-->>C2: correct by -3s, max 0.5s per cycle
    Note over C2: offset converges over 6 cycles;<br/>clearance intervals unaffected —<br/>they use the monotonic timer
```

### Pedestrian signals: a Context whose phase is subordinate

A pedestrian head is not a colour on the vehicle light; it is its own Context with `DontWalk / Walk / FlashingDontWalk` and its own durations, constrained to be a subset of the parallel vehicle phase. Its `Walk` interval is short (7 seconds), its `FlashingDontWalk` clearance is computed from crossing distance and an assumed walking speed (a legally specified figure, typically 1.2 m/s), and — critically — the vehicle phase cannot end until the pedestrian clearance has finished.

```mermaid
stateDiagram-v2
    [*] --> DontWalk
    DontWalk --> DontWalk : pedestrianCall [phase != parallelPhase] / latchCall
    DontWalk --> Walk : grantWalk [parallelPhaseGreen && callLatched] / armTimer(walkInterval), clearCall
    Walk --> FlashingDontWalk : timerElapsed [walkIntervalElapsed] / armTimer(pedClearance)
    FlashingDontWalk --> DontWalk : timerElapsed [pedClearanceElapsed] / notifyIntersection(pedClearComplete)
    Walk --> FlashingDontWalk : emergencyPreempt / armTimer(pedClearance)
    FlashingDontWalk --> DontWalk : emergencyPreempt [pedClearanceElapsed]
```

Two details carry the design. `latchCall` on the self-Transition is how a button press at the wrong moment is remembered rather than lost — a pedestrian who presses during the vehicle phase must be served on the next cycle, and a call that is dropped produces the universally hated "the button does nothing" experience. And the intersection's `phaseComplete` Guard includes `pedWalkComplete`, which means the vehicle phase's *minimum* duration is effectively `max(minGreen, walkInterval + pedClearance)`. A design that treats pedestrian timing as decoration rather than as a Guard on the vehicle phase will cut off pedestrians mid-crossing.

Emergency preemption is the one case where pedestrian clearance may be truncated — and even then only to the clearance interval, never straight to `DontWalk`, because someone is in the road.

### Adaptive timing: sensors as Triggers, not as configuration

The follow-up "make the cycle adaptive based on live sensor data" is often answered by recomputing durations from a traffic model. That is the harder half of the answer and not the structural one. Structurally, adaptive control means detector occupancy becomes a *Trigger source*:

| Detector observation | Trigger | Effect |
|---|---|---|
| No vehicle crossed the stop-bar loop for `gapTime` | `gapOut` | Ends green early, once `minGreen` has elapsed |
| Continuous occupancy through `maxGreen` | `maxOut` | Forces green to end, protecting other approaches |
| Vehicle waiting on a side street with no call service | `vehicleCall` | Adds that group's phase to the next cycle (skipped otherwise) |
| Queue length above threshold on an approach | `demandUpdate` | Adjusts the *next* cycle's split, not the current one |
| Transit vehicle beacon | `priorityCall` | Extends green or advances the phase, at a lower rank than emergency |

The important discipline is in the last two rows. A demand signal adjusts the *next* cycle's parameters; it does not retune the interval currently running. Changing a clearance interval that is already counting down is how adaptive systems become unsafe, and the rule that falls out of it is general: a Timer-driven Transition's duration is fixed at the moment the timer is armed and is never mutated in flight. If a duration must change, the change takes effect at the next entry to that State.

Emergency preemption is a *priority* Trigger, and priority means a Guard comparing ranks: `[priorityRank > currentRank]`. Without the rank comparison, two simultaneous emergency calls from conflicting approaches produce alternating preemption and no service at all. With it, the higher-ranked call wins and the lower one queues. This is the same structure as any interrupt controller, and stating it as a Guard rather than as ad-hoc code is what makes it testable.

## Model / Design

```mermaid
classDiagram
    class Intersection {
        +UUID id
        +String name
        +Status status
        +long version
        +int cycleLengthSeconds
        +int offsetSeconds
        +UUID phasePlanId
        +String interruptedPhase
        +Instant nextTransitionAt
        +apply(IntersectionTrigger) TransitionResult
    }
    class SignalGroup {
        +UUID id
        +UUID intersectionId
        +String approach
        +Status status
        +long version
        +int minGreenSeconds
        +int maxGreenSeconds
        +int yellowMillis
        +int allRedMillis
        +Instant statusChangedAt
    }
    class PedestrianGroup {
        +UUID id
        +Status status
        +boolean callLatched
        +int walkSeconds
        +int clearanceSeconds
    }
    class PhasePlan {
        +UUID id
        +String timeOfDayPattern
        +List~Phase~ phases
    }
    class Phase {
        +String name
        +Set~String~ groups
        +int splitSeconds
    }
    class ConflictMatrix {
        +boolean conflicts(String a, String b)
        +Set~String~ conflictingWith(String)
    }
    class Detector {
        +UUID id
        +String approach
        +boolean occupied
        +Instant lastVehicleAt
    }
    Intersection "1" --> "*" SignalGroup
    Intersection "1" --> "*" PedestrianGroup
    Intersection "1" --> "1" PhasePlan
    Intersection "1" --> "1" ConflictMatrix
    SignalGroup "1" --> "*" Detector
```

`ConflictMatrix` is configuration, not runtime State, and it is the safety specification in data form: a symmetric boolean matrix over signal groups. Everything about the invariant reduces to a query on it, which means the invariant can be checked continuously and cheaply rather than reasoned about. The phase plan is validated against it at load time, and the runtime asserts it before every grant. A phase plan containing two conflicting groups is rejected at configuration time — the earliest possible moment, and the only one where a human is available to fix it.

### Happy path: one full phase change

```mermaid
sequenceDiagram
    autonumber
    participant CLK as Tick / scheduler
    participant IX as Intersection
    participant NS as SignalGroup NB+SB
    participant PED as PedestrianGroup NS
    participant EW as SignalGroup EB+WB
    participant LOG as Transition Log

    Note over IX: status = PHASE_NS, minGreen 15s, maxGreen 60s
    CLK->>NS: tick — minGreen elapsed at 15s
    NS->>NS: detector gap 4.0s > gapTime 3.0s
    NS->>IX: gapOut(NB), gapOut(SB)
    IX->>PED: pedClearComplete? -> yes
    IX->>IX: Guard [minGreenElapsed && gapOut && pedWalkComplete] -> pass
    IX->>LOG: PHASE_NS -> CLEARING_NS, trigger=phaseComplete
    IX->>NS: revokeRightOfWay
    NS->>LOG: GREEN -> YELLOW (x2), trigger=revokeRightOfWay
    Note over NS: entry Action: armTimer(yellow 3.5s), setHeads(YELLOW)
    CLK->>NS: yellow elapsed
    NS->>LOG: YELLOW -> ALL_RED (x2)
    Note over NS: entry Action: armTimer(allRed 1.5s), setHeads(RED)
    CLK->>NS: allRed elapsed
    NS->>LOG: ALL_RED -> RED (x2)
    NS->>IX: clearanceComplete(NB), clearanceComplete(SB)
    IX->>IX: Guard [allConflictingGroupsRed] — reads confirmed group status
    IX->>LOG: CLEARING_NS -> PHASE_EW, trigger=clearanceComplete
    IX->>EW: grantRightOfWay
    EW->>LOG: RED -> GREEN (x2), trigger=grantRightOfWay
```

The whole phase change is nine Transitions across three Contexts for what a driver perceives as one event. That is not accidental complexity; each of those Transitions is a durable, recoverable point, and the alternative — one big Action that sets lamps and sleeps — has no recoverable points at all.

### The failure path: a group that does not confirm

```mermaid
stateDiagram-v2
    [*] --> Clearing_NS : phaseComplete [gapOut] / revoke(NB, SB)

    Clearing_NS --> Phase_EW : clearanceComplete [allConflictingGroupsRed] / grant(EB, WB)
    Clearing_NS --> Clearing_NS : timerElapsed [clearanceDeadlineNotReached && !allConflictingGroupsRed]
    Clearing_NS --> FlashingAll : clearanceTimeout [!allConflictingGroupsRed && elapsed > 2 * allRedClearance] / commandAllFlashing, alarmMaintenance
    Clearing_NS --> FlashingAll : conflictDetected [monitorSawTwoGreens] / dropToFlashing, alarmMaintenance

    FlashingAll --> Initializing : technicianReset [diagnosticsPass && conflictCleared]
    Initializing --> Phase_NS : allGroupsRed [selfTestPassed] / grant(NB, SB)
```

This is the diagram that separates a design from a diagram. The intersection is waiting for confirmation that the north-south groups are red, and it does not arrive — a lamp driver has failed, or the group's process is wedged, or the message was lost. Three distinct outcomes are modelled: keep waiting while inside the deadline, drop to `FlashingAll` when the deadline passes, and drop to `FlashingAll` immediately if the hardware monitor reports an actual conflict.

The choice of `FlashingAll` over "proceed anyway" is the design's most important single decision, and it is a general principle for safety-critical machines: **when a Guard cannot be evaluated, fail to the safe State, never to the convenient one.** Flashing red is enormously inconvenient — it converts the intersection into an all-way stop and destroys throughput — and it is unambiguously safe. A design that proceeds on timeout has chosen throughput over safety at exactly the moment the system has told it that it does not understand its own State.

## Code

```java
package com.handbook.statemachine.traffic;

public sealed interface SignalState
        permits SignalState.Dark, SignalState.Flashing, SignalState.Red,
                SignalState.Green, SignalState.Yellow, SignalState.AllRed {

    record Dark() implements SignalState { }
    record Flashing(String reason) implements SignalState { }
    record Red(Instant since) implements SignalState { }
    record Green(Instant since, int minGreenSeconds, int maxGreenSeconds) implements SignalState { }
    record Yellow(Instant since, Duration clearance) implements SignalState { }
    record AllRed(Instant since, Duration clearance) implements SignalState { }

    default Status status() {
        return switch (this) {
            case Dark d     -> Status.DARK;
            case Flashing f -> Status.FLASHING;
            case Red r      -> Status.RED;
            case Green g    -> Status.GREEN;
            case Yellow y   -> Status.YELLOW;
            case AllRed a   -> Status.ALL_RED;
        };
    }

    /** The conflict invariant is expressed against this predicate, not against Status strings. */
    default boolean grantsRightOfWay() {
        return this instanceof Green || this instanceof Yellow;
    }
}
```

`grantsRightOfWay()` returning true for `Yellow` is not a subtlety to gloss over — it is the definition of the invariant. Two conflicting groups must not simultaneously grant right of way, and a group showing yellow still does. An implementation that checks only for `Green` permits a green in one direction while the conflicting direction is still yellow, which is a collision.

The invariant, as a single assertion evaluated before any grant:

```java
@Component
public class ConflictInvariant {

    private final ConflictMatrix matrix;

    /** Called before every grant, and asserted continuously by the watchdog. */
    public void assertSafe(Map<String, SignalState> groupStates) {
        var granting = groupStates.entrySet().stream()
                .filter(e -> e.getValue().grantsRightOfWay())
                .map(Map.Entry::getKey)
                .toList();

        for (int i = 0; i < granting.size(); i++) {
            for (int j = i + 1; j < granting.size(); j++) {
                if (matrix.conflicts(granting.get(i), granting.get(j))) {
                    throw new ConflictingRightOfWayException(granting.get(i), granting.get(j));
                }
            }
        }
    }

    public boolean allConflictingGroupsClear(String group, Map<String, SignalState> states) {
        return matrix.conflictingWith(group).stream()
                .noneMatch(g -> states.getOrDefault(g, new SignalState.Dark()).grantsRightOfWay());
    }
}
```

`ConflictingRightOfWayException` is deliberately not an `InvalidTransitionException`. An Invalid Transition is a normal, expected rejection of a request the domain does not allow; a conflict is evidence that the machine's model of the world is broken. Its handler drops the intersection to `FlashingAll` and pages maintenance, which is a categorically different response from returning a `409` — an important distinction the exception hierarchy from [Part III](../../part-3-architecture/01-layered-architecture-for-stateful-systems/README.md) should make visible in its type names.

The intersection's transition function, showing the phase-change path and the preemption Guard:

```java
@Component
public class IntersectionTransitionFunction {

    private final ConflictInvariant invariant;
    private final PhasePlanRegistry plans;

    public TransitionResult apply(IntersectionState current, IntersectionTrigger trigger,
                                 IntersectionView view) {
        return switch (current) {
            case IntersectionState.Serving serving -> fromServing(serving, trigger, view);
            case IntersectionState.Clearing clearing -> fromClearing(clearing, trigger, view);
            case IntersectionState.Preempting p -> fromPreempting(p, trigger, view);
            case IntersectionState.Preempted p -> fromPreempted(p, trigger, view);
            case IntersectionState.FlashingAll f -> switch (trigger) {
                case IntersectionTrigger.TechnicianReset r when r.diagnosticsPass() ->
                        new Applied(new IntersectionState.Initializing(), List.of(
                                ActionSpec.of("commandAllRed")));
                default -> new Rejected("FLASHING", "Intersection is in fail-safe mode");
            };
            case IntersectionState.Initializing init -> fromInitializing(init, trigger, view);
        };
    }

    private TransitionResult fromServing(IntersectionState.Serving s,
                                         IntersectionTrigger t, IntersectionView view) {
        return switch (t) {
            // Preemption outranks everything except a detected conflict.
            case IntersectionTrigger.EmergencyCall ec when ec.rank() > s.currentRank() ->
                    new Applied(new IntersectionState.Preempting(ec.approach(), ec.rank(), s.phase()),
                            List.of(ActionSpec.of("revokeAll"),
                                    ActionSpec.of("recordInterruptedPhase", s.phase())));
            case IntersectionTrigger.EmergencyCall ec ->
                    new Applied(s.withQueuedCall(ec), List.of(ActionSpec.of("queuePriorityCall")));

            case IntersectionTrigger.ConflictDetected cd ->
                    new Applied(new IntersectionState.FlashingAll(cd.detail()),
                            List.of(ActionSpec.of("commandAllFlashing"),
                                    ActionSpec.of("alarmMaintenance", "CONFLICT")));

            case IntersectionTrigger.GapOut g   -> maybeEndPhase(s, view, "gapOut");
            case IntersectionTrigger.MaxOut m   -> maybeEndPhase(s, view, "maxOut");
            case IntersectionTrigger.PedestrianCall pc ->
                    new Applied(s, List.of(ActionSpec.of("latchPedCall", pc.crossing())));

            default -> new Rejected("INVALID_TRANSITION", "Not legal while serving a phase");
        };
    }

    private TransitionResult maybeEndPhase(IntersectionState.Serving s, IntersectionView view,
                                          String reason) {
        if (!view.minGreenElapsed(s.phase()))  return new Absorbed(s);   // too early: ignore, not reject
        if (!view.pedClearanceComplete(s.phase()))
            return new Absorbed(s);            // pedestrians still crossing: wait
        return new Applied(new IntersectionState.Clearing(s.phase(), view.nextPhase(s.phase())),
                List.of(ActionSpec.of("revoke", s.phase()),
                        ActionSpec.of("armTimer", "clearanceDeadline",
                                      view.clearanceDeadline(s.phase()))));
    }

    private TransitionResult fromClearing(IntersectionState.Clearing c,
                                          IntersectionTrigger t, IntersectionView view) {
        return switch (t) {
            case IntersectionTrigger.ClearanceComplete cc -> {
                // Guard reads confirmed group Status, never issued commands.
                boolean clear = view.groupsIn(c.nextPhase()).stream()
                        .allMatch(g -> invariant.allConflictingGroupsClear(g, view.groupStates()));
                yield clear
                    ? new Applied(new IntersectionState.Serving(c.nextPhase(), 0),
                        List.of(ActionSpec.of("assertConflictInvariant"),
                                ActionSpec.of("grant", c.nextPhase())))
                    : new Absorbed(c);
            }
            case IntersectionTrigger.ClearanceTimeout ct ->
                    new Applied(new IntersectionState.FlashingAll("CLEARANCE_TIMEOUT"),
                            List.of(ActionSpec.of("commandAllFlashing"),
                                    ActionSpec.of("alarmMaintenance", "GROUP_NOT_CONFIRMING")));
            case IntersectionTrigger.ConflictDetected cd ->
                    new Applied(new IntersectionState.FlashingAll(cd.detail()),
                            List.of(ActionSpec.of("commandAllFlashing")));
            case IntersectionTrigger.EmergencyCall ec when ec.rank() > c.currentRank() ->
                    new Applied(new IntersectionState.Preempting(ec.approach(), ec.rank(), c.fromPhase()),
                            List.of(ActionSpec.of("recordInterruptedPhase", c.fromPhase())));
            default -> new Absorbed(c);
        };
    }
}
```

Note that premature `gapOut` returns `Absorbed`, not `Rejected`. A detector reporting a gap 4 seconds into a 15-second minimum green is not an error; it is information that is not yet actionable. Rejecting it would fill the logs with meaningless Invalid Transitions and, worse, would train operators to ignore them. The three-way result — applied, absorbed, rejected — is what lets a machine distinguish "no" from "not yet."

Timer service using absolute deadlines, so a restart does not lose the cycle:

```java
@Service
public class IntersectionTimerService {

    private final IntersectionRepository intersections;
    private final IntersectionService service;

    /** Durable timers: the deadline lives in the row, not in a JVM scheduler. */
    @Scheduled(fixedDelay = 100)
    public void sweepDueTransitions() {
        for (var due : intersections.findDue(Instant.now(), 200)) {
            try {
                service.fire(due.getId(), new IntersectionTrigger.TimerElapsed(due.getTimerName()));
            } catch (ConcurrentTransitionException e) {
                // another node won the race; the Transition happened exactly once
            } catch (ConflictingRightOfWayException e) {
                service.fire(due.getId(), new IntersectionTrigger.ConflictDetected(e.getMessage()));
            }
        }
    }
}
```

```sql
-- The sweeper's query. Partial index keeps it cheap at fleet scale.
SELECT id, timer_name FROM intersections
 WHERE next_transition_at <= $1
   AND status NOT IN ('FLASHING_ALL','DARK')
 ORDER BY next_transition_at
 LIMIT $2
 FOR UPDATE SKIP LOCKED;
```

`FOR UPDATE SKIP LOCKED` is what lets several sweeper instances run without coordinating: each grabs a disjoint set of overdue rows. Combined with the `version` check inside `fire`, a Transition is applied exactly once even if two sweepers somehow select the same row.

## Database

```sql
CREATE TABLE intersections (
    id                    UUID PRIMARY KEY,
    name                  VARCHAR(80) NOT NULL,
    status                VARCHAR(24) NOT NULL DEFAULT 'DARK',
    current_phase         VARCHAR(24),
    interrupted_phase     VARCHAR(24),
    version               BIGINT      NOT NULL DEFAULT 0,
    phase_plan_id         UUID        NOT NULL REFERENCES phase_plans(id),
    cycle_length_seconds  INTEGER     NOT NULL CHECK (cycle_length_seconds BETWEEN 30 AND 240),
    offset_seconds        INTEGER     NOT NULL DEFAULT 0,
    coordination_group    VARCHAR(40),
    timer_name            VARCHAR(32),
    next_transition_at    TIMESTAMPTZ,
    status_changed_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT ix_status_valid CHECK (status IN
        ('DARK','INITIALIZING','SERVING','CLEARING','PREEMPTING','PREEMPTED','FLASHING_ALL')),
    CONSTRAINT ix_phase_required_when_serving CHECK (
        (status IN ('SERVING','CLEARING')) = (current_phase IS NOT NULL)),
    CONSTRAINT ix_offset_within_cycle CHECK (offset_seconds < cycle_length_seconds),
    -- A cycling intersection must always have a scheduled next Transition.
    CONSTRAINT ix_timer_armed_when_cycling CHECK (
        status IN ('DARK','FLASHING_ALL') OR next_transition_at IS NOT NULL)
);

CREATE TABLE signal_groups (
    id                 UUID PRIMARY KEY,
    intersection_id    UUID NOT NULL REFERENCES intersections(id) ON DELETE CASCADE,
    approach           VARCHAR(16) NOT NULL,
    status             VARCHAR(16) NOT NULL DEFAULT 'DARK',
    version            BIGINT      NOT NULL DEFAULT 0,
    min_green_seconds  INTEGER     NOT NULL CHECK (min_green_seconds >= 4),
    max_green_seconds  INTEGER     NOT NULL,
    yellow_millis      INTEGER     NOT NULL CHECK (yellow_millis BETWEEN 3000 AND 6000),
    all_red_millis     INTEGER     NOT NULL CHECK (all_red_millis >= 1000),
    status_changed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    confirmed_at       TIMESTAMPTZ,

    CONSTRAINT sg_status_valid CHECK (status IN
        ('DARK','FLASHING','RED','GREEN','YELLOW','ALL_RED')),
    CONSTRAINT sg_unique_approach UNIQUE (intersection_id, approach),
    CONSTRAINT sg_max_ge_min CHECK (max_green_seconds >= min_green_seconds)
);

-- The safety specification, as data. Symmetric; stored once per unordered pair.
CREATE TABLE conflict_matrix (
    intersection_id UUID NOT NULL REFERENCES intersections(id) ON DELETE CASCADE,
    approach_a      VARCHAR(16) NOT NULL,
    approach_b      VARCHAR(16) NOT NULL,
    PRIMARY KEY (intersection_id, approach_a, approach_b),
    CONSTRAINT cm_ordered CHECK (approach_a < approach_b)
);

CREATE TABLE pedestrian_groups (
    id                 UUID PRIMARY KEY,
    intersection_id    UUID NOT NULL REFERENCES intersections(id) ON DELETE CASCADE,
    crossing           VARCHAR(16) NOT NULL,
    status             VARCHAR(24) NOT NULL DEFAULT 'DONT_WALK',
    call_latched       BOOLEAN     NOT NULL DEFAULT false,
    walk_seconds       INTEGER     NOT NULL CHECK (walk_seconds >= 7),
    clearance_seconds  INTEGER     NOT NULL,
    version            BIGINT      NOT NULL DEFAULT 0,
    status_changed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pg_status_valid CHECK (status IN ('DONT_WALK','WALK','FLASHING_DONT_WALK')),
    CONSTRAINT pg_unique_crossing UNIQUE (intersection_id, crossing)
);

CREATE INDEX idx_ix_due ON intersections (next_transition_at)
    WHERE status NOT IN ('DARK','FLASHING_ALL');
CREATE INDEX idx_ix_flashing ON intersections (status_changed_at) WHERE status = 'FLASHING_ALL';
CREATE INDEX idx_sg_unconfirmed ON signal_groups (intersection_id, status_changed_at)
    WHERE confirmed_at IS NULL;
CREATE INDEX idx_ix_coordination ON intersections (coordination_group, offset_seconds)
    WHERE coordination_group IS NOT NULL;
```

The `ix_timer_armed_when_cycling` constraint is the schema-level guarantee that the cycle cannot silently stop. Every bug where an intersection freezes on one colour ends with a row whose `next_transition_at` is null while its status is `SERVING`; the constraint converts that from a 3 a.m. phone call into a failed transaction at the moment the re-arm was forgotten.

`conflict_matrix` with the `approach_a < approach_b` constraint stores each conflicting pair exactly once, which makes the safety specification impossible to make asymmetric. An asymmetric conflict matrix — where NB conflicts with EB but EB does not conflict with NB — is a bug that produces a collision only in one direction of phase change and therefore survives testing.

The continuous safety audit, runnable as a monitoring query independent of the application:

```sql
-- Should always return zero rows. Alert on any result, at any time.
SELECT a.intersection_id, a.approach AS approach_a, b.approach AS approach_b,
       a.status AS status_a, b.status AS status_b
  FROM signal_groups a
  JOIN signal_groups b ON b.intersection_id = a.intersection_id AND b.approach > a.approach
  JOIN conflict_matrix cm ON cm.intersection_id = a.intersection_id
                         AND cm.approach_a = a.approach AND cm.approach_b = b.approach
 WHERE a.status IN ('GREEN','YELLOW') AND b.status IN ('GREEN','YELLOW');

-- Phase efficiency: how often does each phase gap out versus max out?
SELECT payload->>'phase' AS phase,
       count(*) FILTER (WHERE payload->>'reason' = 'gapOut') AS gapped,
       count(*) FILTER (WHERE payload->>'reason' = 'maxOut') AS maxed,
       round(avg((payload->>'greenSeconds')::numeric), 1) AS avg_green
  FROM transition_log
 WHERE context_type = 'INTERSECTION' AND context_id = $1
   AND trigger = 'PhaseComplete' AND occurred_at > now() - INTERVAL '7 days'
 GROUP BY 1;

-- Progression health on a corridor: actual versus configured offset.
SELECT i.name, i.offset_seconds AS configured,
       (EXTRACT(EPOCH FROM tl.occurred_at)::bigint % i.cycle_length_seconds) AS observed
  FROM transition_log tl
  JOIN intersections i ON i.id = tl.context_id
 WHERE i.coordination_group = $1
   AND tl.trigger = 'ClearanceComplete' AND tl.to_status = 'SERVING'
   AND tl.occurred_at > now() - INTERVAL '1 hour'
 ORDER BY i.offset_seconds, tl.occurred_at DESC;
```

The first query is the design's most valuable artifact. It expresses the safety invariant in a language that does not depend on the application being correct, so it catches the case the application's own assertion missed. Any state machine with a genuine safety property should have one of these: an invariant check that runs *outside* the code responsible for maintaining it.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Cross-Context invariant | each group Guards on its neighbours' State | a single `Intersection` Context owns phase | Single owner. Mutual Guarding has no serialization point and fails under concurrency. |
| Terminality | `Fault`/`Flashing` are Terminal | both repairable, only `Dark` has no outgoing edge | Repairable. A Terminal fault State requires a database edit to return a working intersection to service. |
| Duplicate `timerElapsed` | rely on the `version` check alone | also key the Trigger to the deadline it was armed for | Both. The deadline match gives an attributable rejection; `version` is the backstop against a two-State jump. |
| Clearance interval | a sleep inside the Action | an explicit `AllRed` State | Explicit State. A sleep is invisible to persistence, the Transition Log, and crash recovery. |
| Guard input for phase change | commands issued to groups | confirmed group Status | Confirmed Status. A failed lamp driver reports one thing and shows another; trust acknowledgment only. |
| Unconfirmed clearance | proceed after the timer | drop to `FlashingAll` | Fail safe. Throughput is never worth proceeding while the system does not understand its own State. |
| Reasons for ending green | one `endGreen` Trigger | distinct `revokeRightOfWay` / `gapOut` / `maxOut` | Distinct. Same target State, but Trigger identity in the log is the entire basis of signal-timing analysis. |
| Timer mechanism | fixed-rate `tick()` with an elapsed counter | one scheduled callback per Transition | Tick at the cabinet (autonomous, self-correcting), absolute deadlines in the cloud (survives restarts). |
| Clearance timing source | wall clock | monotonic clock | Monotonic. An NTP step correction must never be able to shorten a clearance interval. |
| Coordination timing source | monotonic | wall clock plus offset | Wall clock. Progression is meaningful only against a shared time base. |
| Adaptive retiming | mutate the running interval | apply changes at the next entry to the State | Next entry. A duration is fixed when its timer is armed; in-flight mutation is how adaptive control becomes unsafe. |
| Pedestrian timing | decoration on the vehicle phase | a Guard on `phaseComplete` | Guard. Otherwise the vehicle phase can end mid-crossing. |
| Pedestrian button at the wrong time | ignore | latch the call for the next cycle | Latch. A dropped call is the "the button does nothing" defect. |
| Competing emergency calls | first wins | Guard on `[priorityRank > currentRank]` | Rank comparison. First-wins with two conflicting approaches alternates preemption and serves nobody. |
| Premature `gapOut` | reject as an Invalid Transition | absorb | Absorb. "Not yet" is not "no"; rejecting it floods the log and desensitizes operators. |
| Conflict handling | `InvalidTransitionException` | a distinct exception that fails safe | Distinct type. One is a client error, the other is evidence the model is wrong. |
| Invariant verification | assertion inside the application | plus an external query and a hardware conflict monitor | All three. A safety invariant needs a checker that does not share the code path it checks. |

## Interview Angle

- The single best question is "where does the rule that opposing directions are never both green live?" A candidate who puts it in a Guard on each light has produced a design that fails under concurrency; a candidate who introduces an `Intersection` Context that owns phase and is the only granter of right of way has understood cross-Context invariants. This generalizes far beyond traffic — it is the same answer as "who owns the seat-map invariant" in a booking system.
- Ask what happens between one direction going red and the other going green. If the answer contains no all-red interval, the design has a collision in it. If the interval is a `Thread.sleep`, ask what happens if the process restarts during it.
- Ask whether yellow grants right of way. Candidates who check only for `Green` when validating the invariant have written a bug that is very hard to find by testing and trivial to find by reading the predicate.
- Ask what the intersection does if a group never confirms it went red. "Proceed after a timeout" is the wrong answer and is worth pushing on, because fail-safe versus fail-operational is a real engineering judgment the candidate should be able to articulate rather than guess.
- Ask how a green wave across five intersections works, then ask what happens if one cabinet's clock drifts three seconds. The valuable distinction is that clearance intervals must come from a monotonic clock while coordination offsets must come from wall-clock time, and that clock corrections must be gradual.
- Ask how adaptive timing changes the machine. Strong answers make detector occupancy a Trigger source (`gapOut`, `maxOut`, `vehicleCall`) and are explicit that demand data changes the *next* cycle rather than the interval currently counting down.
- If a candidate volunteers the hardware conflict monitor, or an external SQL invariant check, they have thought about safety-critical systems rather than just state machines.

## Key Takeaways

- When an invariant spans several Contexts, promote it to a single owning Context rather than distributing its enforcement across Guards that read each other. The `Intersection` owns phase; `SignalGroup`s never grant themselves right of way.
- Clearance intervals are States, not sleeps. Any interval with a duration, a visible condition, and a recovery requirement deserves a State.
- Guards in safety-critical machines read acknowledged facts, not issued commands. When a Guard cannot be evaluated, fail to the safe State — `FlashingAll` — not the convenient one.
- Give distinct Triggers to distinct reasons even when they share a target State and Actions: `revokeRightOfWay`, `gapOut`, and `maxOut` all end green, and the ability to tell them apart in the Transition Log is the entire basis for signal-timing analysis.
- Timer-driven cycles must arm the next timer in the *entry* Action of each State, so every path into the State — including recovery — re-arms it. A schema `CHECK` that a cycling Context always has a `next_transition_at` catches the omission at the source.
- Split the clock: monotonic time for safety intervals, wall-clock time for cross-intersection coordination offsets, with gradual correction so a resync can never shorten a clearance.
- Adaptive control means sensors become Trigger sources, and a duration is immutable once its timer is armed; retuning takes effect at the next entry to the State.
- Verify safety invariants from outside the code that maintains them — an external SQL audit and, in the physical world, an independent hardware conflict monitor.
- Next: [ATM System](../03-atm-system/README.md) returns to a command-driven machine, where the Guards are business rules, the Actions move real money, and a crash mid-dispense must not double-debit an account.

## Further Reading

- NEMA TS 2 and the NTCIP 1202 object definitions — the standard controller State model, phase/ring/barrier terminology, and the actual field protocol; the "ring and barrier" formalism is a compact, decades-old solution to the same conflict-matrix problem this chapter derives from first principles.
- FHWA *Traffic Signal Timing Manual* — where minimum green, gap time, yellow change and all-red clearance values come from, and why they are computed rather than chosen.
