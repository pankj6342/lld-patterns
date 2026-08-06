# Elevator Control System

> The case study where the hardest question is not "what are the States" but "whose States are they" — a car's lifecycle and the dispatcher's decision are two different machines, and merging them is the classic design failure.

**Depends on:** [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md), [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Context](../../part-2-domain-model/02-context/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md), [Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md), [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md), [Strategy Pattern](../../part-5-design-patterns/02-strategy-pattern/README.md)
**Used by:** [Generic State Machine Engine](../12-generic-state-machine-engine/README.md)

## Core Idea

An elevator bank is two state machines that people habitually draw as one. Each car has a genuine, small, hardware-coupled lifecycle: it is idle, moving in a direction, or has its doors in one of three door States. The *dispatcher* — the thing that decides which of six cars answers a call from floor 9 — has no States of its own; it is a scoring function over the current States of all cars. Modelling dispatch as part of a car's machine produces a machine whose Transitions depend on the state of five other Contexts, which is the definition of a broken aggregate boundary.

The third entity is the one candidates almost never name: the **hall call** itself is a Context with its own short lifecycle, and it is the only place where "two cars must not race to the same floor call" can be correctly enforced.

## Concept

### Where the boundaries fall

Applying the three-signal test from [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md) to each candidate entity settles the decomposition.

| Candidate | Restricted reachability? | Conditional legality? | Consequential change? | Verdict |
|---|---|---|---|---|
| `ElevatorCar` | Yes — cannot go `MOVING_UP → DOORS_OPEN` without stopping | Yes — cannot move with doors open | Yes — motor engages, brake releases, doors actuate | Full state machine |
| `HallCall` | Yes — a served call never returns to pending | Yes — assignment requires an eligible car | Yes — a car is committed, a lamp lights | Small state machine |
| `Dispatcher` | No States at all | — | — | Stateless [Strategy](../../part-5-design-patterns/02-strategy-pattern/README.md) |
| `CarCall` (in-car destination button) | Barely — pressed, then served | No | Lights a lamp, adds a stop | Set membership, not a machine |

The dispatcher row is the important one. It has inputs (all car snapshots, the pending call), an output (a car id), and no memory that survives the decision. Anything it appears to remember — "car 3 was assigned this call" — belongs on the `HallCall`, not in the dispatcher. Once that is accepted, the dispatcher becomes trivially testable, hot-swappable per building, and replayable against recorded traffic, which is exactly what a scheduling algorithm needs.

The in-car destination buttons are worth a second look because they *feel* like calls. They differ in one decisive way: they are addressed to a specific car by construction, so there is no assignment decision and no contention. They are a set of pending floors carried in the car's own `state_data` — a field of the Context, not a Context. `CarCall` as a table with a lifecycle is over-modelling.

### The car's machine

Five States that a building manager would name, with the door phases nested because they share obligations.

```mermaid
stateDiagram-v2
    [*] --> Idle : commission [selfTestPassed]

    Idle --> MovingUp : dispatch [hasStopAbove && doorsClosed]
    Idle --> MovingDown : dispatch [hasStopBelow && doorsClosed]
    Idle --> DoorCycle : dispatch [nextStop == currentFloor]

    MovingUp --> MovingUp : passFloor [!isNextStop(floor)]
    MovingUp --> DoorCycle : arriveAtFloor [isNextStop(floor)] / cancelMotionWatchdog
    MovingDown --> MovingDown : passFloor [!isNextStop(floor)]
    MovingDown --> DoorCycle : arriveAtFloor [isNextStop(floor)] / cancelMotionWatchdog

    state DoorCycle {
        [*] --> DoorsOpening
        DoorsOpening --> DoorsOpen : doorsFullyOpen / armDwellTimer(5s)
        DoorsOpen --> DoorsClosing : dwellTimeout [!obstructionPresent]
        DoorsOpen --> DoorsOpen : pressOpenButton / armDwellTimer(5s)
        DoorsClosing --> DoorsOpening : obstructionDetected [obstructionCount < 3]
        DoorsClosing --> DoorsClosing : pressCloseButton [!obstructionPresent]
    }

    DoorCycle --> MovingUp : doorsFullyClosed [hasStopAbove]
    DoorCycle --> MovingDown : doorsFullyClosed [hasStopBelow]
    DoorCycle --> Idle : doorsFullyClosed [noPendingStops]
    DoorCycle --> OutOfService : obstructionDetected [obstructionCount >= 3]

    Idle --> OutOfService : faultDetected
    MovingUp --> OutOfService : faultDetected
    MovingDown --> OutOfService : faultDetected
    MovingUp --> OutOfService : motionWatchdog [status unchanged]
    MovingDown --> OutOfService : motionWatchdog [status unchanged]
    DoorCycle --> OutOfService : faultDetected

    OutOfService --> Idle : returnToService [selfTestPassed && atFloorLevel]
```

Four things in that diagram are the whole chapter.

**`DoorCycle` is a Composite State earning its keep.** Three children share an entry obligation (the door motor is energised, the car is mechanically prevented from moving) and share the outgoing `faultDetected` edge. Per [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), the test is whether the parent declares something — here it declares the door-motor bracket, the fault edge, and the three `doorsFullyClosed` exits, so it exists. Entry semantics are `initial substate`, never history: re-entering the door cycle after a fault must reopen from the top, not resume mid-close.

**`passFloor` as an internal self-transition.** A car moving from floor 2 to floor 9 emits a floor-sensor Trigger eight times. Seven of them do not change State. Declaring them as an INTERNAL self-transition — updating `current_floor` in `state_data` without re-running entry Actions — is what keeps the machine from re-arming its motion watchdog and re-logging a Transition on every floor. Getting this wrong is the most common source of a Transition Log with 400 entries for one trip.

**`motionWatchdog` is a liveness timer, not a business timeout.** Armed on entry to either moving State, expected never to fire, and its Guard is the fence pattern from [Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md): fire only if the car is still in the same State at the same `version`. If a car has been `MOVING_UP` for twelve seconds without a floor sensor Trigger, the sensor or the hoist has failed, and the safe move is `OUT_OF_SERVICE`.

**The obstruction counter turns an unbounded loop into a bounded one.** `DoorsClosing → DoorsOpening → DoorsOpen → DoorsClosing` is a legitimate cycle — someone is holding the door. Without a bound, a stuck sensor loops forever and the car serves nobody while reporting itself healthy. Three attempts and it goes out of service. This is the same bounded-attempt shape as payment retry in [Subscription and Billing Lifecycle](../09-subscription-and-billing-lifecycle/README.md); the counter lives in `state_data` and resets on exit from `DoorCycle`.

### The hall call's machine

```mermaid
stateDiagram-v2
    [*] --> Pending : pressHallButton [no live call for floor+direction]
    Pending --> Assigned : assign [carEligible && call.version matches] / lightHallLamp
    Assigned --> Serving : carArrived [car.currentFloor == call.floor && directionMatches]
    Serving --> Served : doorsOpened / extinguishHallLamp
    Assigned --> Pending : reassign [assignedCar out of service] / clearAssignment
    Assigned --> Pending : assignmentWatchdog [eta exceeded by 2x]
    Pending --> Cancelled : cancelCall [operatorOverride]
    Served --> [*]
    Cancelled --> [*]
```

This machine is where multi-car coordination happens, and it is small on purpose. The Guard `call.version matches` is not decoration — it *is* the coordination mechanism. Two dispatcher instances evaluating the same pending call concurrently will both compute a best car; both then attempt the `Pending → Assigned` Transition; exactly one `UPDATE ... WHERE version = ?` succeeds and the loser gets a `ConcurrentTransitionException` and re-reads. Per [Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md), the winner is arbitrary and that is fine — both answers were defensible; what matters is that only one car is committed.

Note what this replaces. The naive formulation is "lock the car so two calls cannot be assigned to it," which is wrong twice: a car *should* accept many calls (that is what makes elevators efficient), and locking the car serialises unrelated assignments across the whole bank. The scarce, contended thing is the call, not the car.

`Pending` on a repeated button press is the idempotency requirement. A passenger presses "up" four times. Four `HallCall` rows would commit four cars. The partial unique index in the Database section makes at most one live call per `(bank, floor, direction)` a schema guarantee, and the API treats a press against an existing live call as a success returning the existing call — the [Idempotent Transition](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) shape, with the natural business key doing the work instead of a client-supplied token.

`assignmentWatchdog` deserves a note because it is the difference between a demo and a system that survives a Tuesday morning. A call assigned to a car that then gets held at a floor by a delivery cart must eventually be reassigned. The timer is armed on entry to `Assigned` for twice the predicted arrival time, and its firing returns the call to `Pending` so the next dispatch cycle reconsiders it.

### The dispatcher is a Guard-and-score function

```mermaid
flowchart TD
    A["Pending HallCall (floor 9, UP)"] --> B["Load snapshot of every car in the bank"]
    B --> C{"Eligibility Guards<br/>per car"}
    C -->|"status = OUT_OF_SERVICE"| X1["excluded"]
    C -->|"load >= capacity"| X2["excluded"]
    C -->|"floor 9 not in car's served set"| X3["excluded"]
    C -->|"car in independent-service mode"| X4["excluded"]
    C -->|eligible| D["Score each eligible car"]
    D --> E["ETA from current floor + direction<br/>+ committed stops + door dwell"]
    E --> F["Penalty: reversal of travel direction"]
    F --> G["Penalty: predicted crowding"]
    G --> H["Bonus: already stopping at floor 9 going UP"]
    H --> I["Pick minimum score"]
    I --> J["Attempt Pending to Assigned<br/>with version compare-and-set"]
    J -->|version stale| A
    J -->|committed| K["Add floor 9 to car's stop set"]
```

The split is precise: the per-car *eligibility* checks are Guards on the `assign` Transition (boolean, must hold, rejection is meaningful), while *scoring* is a preference ordering with no correctness content. Conflating them produces a dispatcher that silently declines to serve a floor because its score was high — an Invalid Transition dressed up as an optimisation.

Because scoring has no correctness content, it is a [Strategy](../../part-5-design-patterns/02-strategy-pattern/README.md) with several production implementations: nearest-car for a two-car residential building, collective control with directional preference for offices, zoned dispatch for towers, and up-peak sectoring for the 8:50am lobby surge. Swapping strategies per building, or per time of day, changes no State machine. That is the payoff of putting the boundary in the right place.

### Adding a stop is not a Transition

A car in `MOVING_UP` that is given floor 9 as an additional stop does not change State. Its `state_data.pendingStops` set grows. This distinction — mutating Context data versus moving between States — is the one from [Explicit vs Implicit Modeling](../../part-3-architecture/03-explicit-vs-implicit-modeling/README.md), and getting it wrong in either direction is costly. Treating every stop-set change as a Transition floods the Transition Log and burns `version` increments that cause spurious optimistic-lock failures. Treating a genuine State change as a data mutation loses the audit trail on exactly the events a safety inspector asks about.

The rule for this domain: a Transition occurs when the *motor or the door actuator* changes what it is doing. Everything else is data.

## Model / Design

```mermaid
classDiagram
    class ElevatorBank {
        UUID id
        String buildingCode
        int lowestFloor
        int highestFloor
        DispatchStrategy strategy
    }
    class ElevatorCar {
        UUID id
        UUID bankId
        String status
        String substatus
        int currentFloor
        Direction committedDirection
        Set~Integer~ pendingStops
        int obstructionCount
        int loadKg
        long version
    }
    class HallCall {
        UUID id
        UUID bankId
        int floor
        Direction direction
        String status
        UUID assignedCarId
        Instant pressedAt
        long version
    }
    class TransitionLogEntry {
        UUID contextId
        String contextType
        long sequenceNo
        String fromStatus
        String toStatus
        String trigger
    }
    class DispatchStrategy {
        <<interface>>
        score(car, call) OptionalDouble
    }
    ElevatorBank "1" --> "2..*" ElevatorCar
    ElevatorBank "1" --> "0..*" HallCall
    HallCall "0..*" --> "0..1" ElevatorCar : assignedCarId
    ElevatorBank "1" --> "1" DispatchStrategy
    ElevatorCar "1" --> "0..*" TransitionLogEntry
    HallCall "1" --> "0..*" TransitionLogEntry
```

Two aggregates, two `version` columns, two independent locks. A car Transition and a call assignment can proceed concurrently without contending, which matters because at peak a bank of eight cars generates a few hundred Transitions a minute and the assignment path must not queue behind door cycles.

### Deployment and state ownership

Elevator control is the rare backend case study where the authoritative State genuinely lives in hardware. The car controller in the machine room owns physical reality; the backend owns a *replica* used for dispatch, monitoring, and audit. Per [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md) this makes the backend a follower for car State and the leader for call assignment.

```mermaid
sequenceDiagram
    participant HW as Car controller (machine room)
    participant GW as Building gateway
    participant CS as CarStateService
    participant DS as DispatchService
    participant HC as HallCallService

    HW->>GW: floor sensor / door sensor / fault (every 200ms heartbeat)
    GW->>CS: applyTrigger(carId, ARRIVE_AT_FLOOR, seq=8814)
    CS->>CS: dedupe by seq, resolve Transition, append Transition Log
    CS-->>DS: CarStateChanged (snapshot)
    DS->>HC: reconsider Pending calls
    HC->>HC: assign with version CAS
    HC-->>GW: command: add stop 9 to car 2
    GW-->>HW: setpoint
```

The gateway's sequence number is doing idempotency work: a resent heartbeat with `seq = 8814` must not re-apply the arrival. This is the `trigger_id` mechanism of [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) with the hardware's own counter as the token, which is better than a generated one because it survives a gateway restart.

One consequence must be stated plainly: because the backend is a follower, a network partition between gateway and backend must **fail safe toward the hardware**. The car controller keeps running its own local machine and serving in-car calls; the backend marks the car `OUT_OF_SERVICE` *for dispatch purposes only* after a missed-heartbeat timeout. It does not, and must not, be able to command an unsafe move. Safety interlocks are hardware, not Guards in Java.

### Happy path

```mermaid
sequenceDiagram
    participant P as Passenger (floor 9)
    participant API as HallCallController
    participant HC as HallCallService
    participant DS as DispatchService
    participant C2 as Car 2 Context
    participant GW as Gateway

    P->>API: POST /banks/{id}/hall-calls {floor:9, direction:UP}
    API->>HC: press(bank, 9, UP)
    HC->>HC: no live call exists -> insert PENDING, log Transition
    HC-->>API: 201 {callId, status: PENDING}
    HC->>DS: dispatch(callId)
    DS->>C2: snapshot: MOVING_UP, floor 4, stops {6}
    DS->>DS: eligible; score 6.2s (best of 6 cars)
    DS->>HC: assign(callId, car2, expectedVersion=0)
    HC->>HC: UPDATE ... WHERE version = 0 -> 1 row; status ASSIGNED
    HC->>C2: addStop(9)
    Note over C2: stop set {6,9} — data change, not a Transition
    GW->>C2: arriveAtFloor(6) [isNextStop]
    C2->>C2: MOVING_UP -> DOOR_CYCLE.DOORS_OPENING
    GW->>C2: doorsFullyOpen
    C2->>C2: DOORS_OPENING -> DOORS_OPEN / arm dwellTimer(5s)
    Note over C2: dwellTimeout -> DOORS_CLOSING -> doorsFullyClosed [hasStopAbove] -> MOVING_UP
    GW->>C2: arriveAtFloor(9) [isNextStop]
    C2->>C2: MOVING_UP -> DOOR_CYCLE.DOORS_OPENING
    C2-->>HC: carArrived(car2, floor 9, UP)
    HC->>HC: ASSIGNED -> SERVING -> SERVED / extinguish lamp
```

### Failure and race paths

The race that matters is two dispatcher replicas assigning the same call:

```mermaid
sequenceDiagram
    participant D1 as Dispatcher replica A
    participant D2 as Dispatcher replica B
    participant DB as hall_calls row (version 0)
    participant C2 as Car 2
    participant C5 as Car 5

    D1->>DB: SELECT call 77 (PENDING, version 0)
    D2->>DB: SELECT call 77 (PENDING, version 0)
    D1->>D1: best car = 2 (score 6.2)
    D2->>D2: best car = 5 (score 6.4, stale snapshot)
    D1->>DB: UPDATE ... SET status='ASSIGNED', assigned_car_id=2, version=1 WHERE version=0
    DB-->>D1: 1 row updated
    D1->>C2: addStop(9)
    D2->>DB: UPDATE ... SET assigned_car_id=5, version=1 WHERE version=0
    DB-->>D2: 0 rows updated
    D2->>D2: ConcurrentTransitionException -> re-read
    D2->>DB: SELECT call 77 -> already ASSIGNED to car 2
    D2->>D2: no-op; nothing to dispatch
```

Without the `version` predicate both cars get the stop, both travel to floor 9, one arrives to an empty landing, and the building's throughput quietly drops by a fraction that nobody can explain from logs. The bug is invisible in testing with one dispatcher instance, which is why single-instance elevator simulators never surface it.

The obstruction interrupt, as a State path rather than a sequence:

```mermaid
stateDiagram-v2
    [*] --> DoorsOpen : doorsFullyOpen / armDwellTimer(5s)
    DoorsOpen --> DoorsClosing : dwellTimeout [!obstructionPresent]
    DoorsClosing --> DoorsOpening : obstructionDetected [obstructionCount < 3] / obstructionCount++
    DoorsOpening --> DoorsOpen : doorsFullyOpen / armDwellTimer(5s)
    DoorsClosing --> OutOfService : obstructionDetected [obstructionCount >= 3] / raiseServiceTicket
    DoorsClosing --> Moving : doorsFullyClosed [hasPendingStops] / obstructionCount = 0
    OutOfService --> [*]
```

Two design decisions are visible. The counter increments as an Action on the interrupting Transition, not in the sensor handler, so it is impossible to increment without a corresponding logged Transition. And the reset happens on the successful close, not on entry to `DoorsOpen` — resetting on entry would make the counter useless, because every obstruction returns through `DoorsOpen`.

## Code

State as a sealed interface, with State-scoped data on the records that need it:

```java
package com.handbook.statemachine.elevator;

public sealed interface CarState {

    String name();
    default String substatus() { return null; }

    record Idle(int floor) implements CarState {
        public String name() { return "IDLE"; }
    }
    record MovingUp(int floor, SortedSet<Integer> stopsAbove) implements CarState {
        public String name() { return "MOVING_UP"; }
    }
    record MovingDown(int floor, SortedSet<Integer> stopsBelow) implements CarState {
        public String name() { return "MOVING_DOWN"; }
    }

    /** The DoorCycle composite's children. Parent is never a current State. */
    sealed interface DoorChild extends CarState {
        int floor();
        default String name() { return "DOOR_CYCLE"; }
    }
    record DoorsOpening(int floor, int obstructionCount) implements DoorChild {
        public String substatus() { return "DOORS_OPENING"; }
    }
    record DoorsOpen(int floor, Instant dwellUntil) implements DoorChild {
        public String substatus() { return "DOORS_OPEN"; }
    }
    record DoorsClosing(int floor, int obstructionCount) implements DoorChild {
        public String substatus() { return "DOORS_CLOSING"; }
    }

    record OutOfService(int floor, String faultCode) implements CarState {
        public String name() { return "OUT_OF_SERVICE"; }
    }
}
```

Triggers, separated by source so the log records `trigger_mode` honestly:

```java
public sealed interface CarTrigger {
    record Dispatch(int floor) implements CarTrigger {}          // COMMAND
    record PassFloor(int floor, long hwSeq) implements CarTrigger {}    // EVENT
    record ArriveAtFloor(int floor, long hwSeq) implements CarTrigger {}// EVENT
    record DoorsFullyOpen(long hwSeq) implements CarTrigger {}   // EVENT
    record DoorsFullyClosed(long hwSeq) implements CarTrigger {} // EVENT
    record ObstructionDetected(long hwSeq) implements CarTrigger {}     // EVENT
    record PressOpenButton() implements CarTrigger {}            // COMMAND
    record DwellTimeout() implements CarTrigger {}               // TIMER
    record MotionWatchdog() implements CarTrigger {}             // TIMER
    record FaultDetected(String code) implements CarTrigger {}   // EVENT
    record ReturnToService() implements CarTrigger {}            // COMMAND
}
```

Transition resolution as an exhaustive switch over the pair. The compiler is the transition table's completeness check:

```java
@Service
public class CarTransitionResolver {

    public CarState next(CarState current, CarTrigger trigger, CarContextData data) {
        // Faults preempt everything except an existing fault — the composite-level edge.
        if (trigger instanceof CarTrigger.FaultDetected f && !(current instanceof CarState.OutOfService)) {
            return new CarState.OutOfService(floorOf(current), f.code());
        }
        return switch (current) {
            case CarState.Idle s -> switch (trigger) {
                case CarTrigger.Dispatch d when d.floor() > s.floor() ->
                        new CarState.MovingUp(s.floor(), data.stopsAbove(s.floor()));
                case CarTrigger.Dispatch d when d.floor() < s.floor() ->
                        new CarState.MovingDown(s.floor(), data.stopsBelow(s.floor()));
                case CarTrigger.Dispatch d -> new CarState.DoorsOpening(s.floor(), 0);
                default -> throw new InvalidTransitionException("IDLE", trigger);
            };
            case CarState.MovingUp s -> switch (trigger) {
                case CarTrigger.PassFloor p -> new CarState.MovingUp(p.floor(), s.stopsAbove());
                case CarTrigger.ArriveAtFloor a when s.stopsAbove().contains(a.floor()) ->
                        new CarState.DoorsOpening(a.floor(), 0);
                case CarTrigger.ArriveAtFloor a -> new CarState.MovingUp(a.floor(), s.stopsAbove());
                case CarTrigger.MotionWatchdog w ->
                        new CarState.OutOfService(s.floor(), "NO_FLOOR_SENSOR");
                default -> throw new InvalidTransitionException("MOVING_UP", trigger);
            };
            case CarState.DoorsOpen s -> switch (trigger) {
                case CarTrigger.DoorsFullyOpen ignored -> s;             // idempotent replay
                case CarTrigger.PressOpenButton ignored ->
                        new CarState.DoorsOpen(s.floor(), Instant.now().plusSeconds(5));
                case CarTrigger.DwellTimeout t when !data.obstructionPresent() ->
                        new CarState.DoorsClosing(s.floor(), data.obstructionCount());
                case CarTrigger.DwellTimeout t -> s;                     // held open, re-arm
                default -> throw new InvalidTransitionException("DOORS_OPEN", trigger);
            };
            case CarState.DoorsClosing s -> switch (trigger) {
                case CarTrigger.ObstructionDetected o when s.obstructionCount() < 3 ->
                        new CarState.DoorsOpening(s.floor(), s.obstructionCount() + 1);
                case CarTrigger.ObstructionDetected o ->
                        new CarState.OutOfService(s.floor(), "DOOR_OBSTRUCTION_REPEATED");
                case CarTrigger.DoorsFullyClosed c -> data.nextStopFrom(s.floor())
                        .map(stop -> stop > s.floor()
                                ? (CarState) new CarState.MovingUp(s.floor(), data.stopsAbove(s.floor()))
                                : (CarState) new CarState.MovingDown(s.floor(), data.stopsBelow(s.floor())))
                        .orElseGet(() -> new CarState.Idle(s.floor()));
                default -> throw new InvalidTransitionException("DOORS_CLOSING", trigger);
            };
            case CarState.DoorsOpening s -> switch (trigger) {
                case CarTrigger.DoorsFullyOpen o ->
                        new CarState.DoorsOpen(s.floor(), Instant.now().plusSeconds(5));
                default -> throw new InvalidTransitionException("DOORS_OPENING", trigger);
            };
            case CarState.MovingDown s -> movingDown(s, trigger, data);   // symmetric with MovingUp
            case CarState.OutOfService s -> switch (trigger) {
                case CarTrigger.ReturnToService r when data.selfTestPassed() ->
                        new CarState.Idle(s.floor());
                default -> throw new InvalidTransitionException("OUT_OF_SERVICE", trigger);
            };
        };
    }
}
```

The dispatcher, as a Strategy over car snapshots with eligibility separated from scoring:

```java
public interface DispatchStrategy {
    /** Empty means ineligible (a failed Guard); a value is a preference score, lower is better. */
    OptionalDouble score(CarSnapshot car, HallCall call);
}

@Component
public class CollectiveControlStrategy implements DispatchStrategy {

    @Override
    public OptionalDouble score(CarSnapshot car, HallCall call) {
        if (car.status().equals("OUT_OF_SERVICE")) return OptionalDouble.empty();
        if (car.loadKg() >= car.capacityKg() * 0.8) return OptionalDouble.empty();
        if (!car.servedFloors().contains(call.floor())) return OptionalDouble.empty();
        if (car.independentService()) return OptionalDouble.empty();

        double eta = etaSeconds(car, call.floor());
        double reversalPenalty = wouldReverse(car, call) ? 25.0 : 0.0;
        double crowdPenalty = 8.0 * car.pendingStops().size();
        double sameDirectionBonus = alreadyStoppingHere(car, call) ? -15.0 : 0.0;
        return OptionalDouble.of(eta + reversalPenalty + crowdPenalty + sameDirectionBonus);
    }
}
```

Assignment, where the race is resolved:

```java
@Service
@RequiredArgsConstructor
public class DispatchService {

    private final HallCallRepository calls;
    private final CarSnapshotRepository cars;
    private final DispatchStrategy strategy;
    private final TransitionLogger log;

    @Transactional
    public Optional<UUID> dispatch(UUID callId) {
        HallCall call = calls.findById(callId).orElseThrow();
        if (!"PENDING".equals(call.getStatus())) return Optional.empty();  // idempotent

        Optional<CarSnapshot> best = cars.findByBank(call.getBankId()).stream()
                .map(car -> Map.entry(car, strategy.score(car, call)))
                .filter(e -> e.getValue().isPresent())
                .min(Comparator.comparingDouble(e -> e.getValue().getAsDouble()))
                .map(Map.Entry::getKey);

        if (best.isEmpty()) return Optional.empty();   // no eligible car; watchdog will retry

        int rows = calls.assign(callId, best.get().carId(), call.getVersion());
        if (rows == 0) throw new ConcurrentTransitionException(callId, call.getVersion());

        log.append("HALL_CALL", callId, "PENDING", "ASSIGNED", "ASSIGN", TriggerMode.COMMAND);
        cars.addStop(best.get().carId(), call.getFloor());
        return Optional.of(best.get().carId());
    }
}
```

The `rows == 0` branch is the entire multi-car coordination guarantee. Everything else is scheduling quality.

## Database

```sql
CREATE TABLE elevator_banks (
    id             UUID PRIMARY KEY,
    building_code  VARCHAR(32)  NOT NULL,
    lowest_floor   INT          NOT NULL,
    highest_floor  INT          NOT NULL,
    strategy_key   VARCHAR(48)  NOT NULL DEFAULT 'COLLECTIVE_CONTROL',
    CONSTRAINT bank_floors_ordered CHECK (highest_floor > lowest_floor)
);

CREATE TABLE elevator_cars (
    id                  UUID PRIMARY KEY,
    bank_id             UUID         NOT NULL REFERENCES elevator_banks(id),
    car_label           VARCHAR(8)   NOT NULL,
    status              VARCHAR(32)  NOT NULL DEFAULT 'IDLE',
    substatus           VARCHAR(32),
    current_floor       INT          NOT NULL,
    committed_direction VARCHAR(8)   NOT NULL DEFAULT 'NONE',
    state_data          JSONB        NOT NULL DEFAULT '{}'::jsonb,  -- pendingStops, obstructionCount, loadKg
    last_heartbeat_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_hw_seq         BIGINT       NOT NULL DEFAULT 0,
    version             BIGINT       NOT NULL DEFAULT 0,
    status_changed_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT car_status_valid CHECK (status IN
        ('IDLE','MOVING_UP','MOVING_DOWN','DOOR_CYCLE','OUT_OF_SERVICE')),
    -- Only the composite carries a substatus; the leaf invariant, enforced.
    CONSTRAINT car_substatus_pairing CHECK ((status = 'DOOR_CYCLE') = (substatus IS NOT NULL)),
    CONSTRAINT car_substatus_valid CHECK (substatus IS NULL OR substatus IN
        ('DOORS_OPENING','DOORS_OPEN','DOORS_CLOSING')),
    CONSTRAINT car_direction_valid CHECK (committed_direction IN ('UP','DOWN','NONE')),
    UNIQUE (bank_id, car_label)
);

CREATE TABLE hall_calls (
    id              UUID PRIMARY KEY,
    bank_id         UUID         NOT NULL REFERENCES elevator_banks(id),
    floor           INT          NOT NULL,
    direction       VARCHAR(8)   NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    assigned_car_id UUID         REFERENCES elevator_cars(id),
    pressed_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    assigned_at     TIMESTAMPTZ,
    served_at       TIMESTAMPTZ,
    predicted_eta_s NUMERIC(6,2),
    version         BIGINT       NOT NULL DEFAULT 0,

    CONSTRAINT call_status_valid CHECK (status IN
        ('PENDING','ASSIGNED','SERVING','SERVED','CANCELLED')),
    CONSTRAINT call_direction_valid CHECK (direction IN ('UP','DOWN')),
    -- An assigned call must name a car; a pending one must not.
    CONSTRAINT call_assignment_pairing CHECK (
        (status IN ('ASSIGNED','SERVING')) = (assigned_car_id IS NOT NULL))
);

-- Repeated button presses cannot create a second live call. The idempotency guarantee
-- is a schema guarantee, keyed on the natural business tuple.
CREATE UNIQUE INDEX idx_hall_call_live
    ON hall_calls (bank_id, floor, direction)
    WHERE status IN ('PENDING','ASSIGNED','SERVING');

-- The dispatcher's hot query: what still needs a car?
CREATE INDEX idx_hall_call_pending ON hall_calls (bank_id, pressed_at)
    WHERE status = 'PENDING';

-- The reassignment watchdog's query.
CREATE INDEX idx_hall_call_assigned ON hall_calls (assigned_at)
    WHERE status = 'ASSIGNED';

-- Stale-car detection for dispatch eligibility.
CREATE INDEX idx_car_heartbeat ON elevator_cars (bank_id, last_heartbeat_at);
```

The assignment statement, with the compare-and-set written out because it is the point:

```sql
UPDATE hall_calls
   SET status          = 'ASSIGNED',
       assigned_car_id = $2,
       assigned_at     = now(),
       predicted_eta_s = $3,
       version         = version + 1
 WHERE id = $1
   AND status = 'PENDING'
   AND version = $4;
```

Both `status = 'PENDING'` and `version = $4` are present deliberately. The version predicate catches a concurrent assignment; the status predicate catches a concurrent cancellation that happened to leave the version untouched in a replicated read path. Belt and braces on the one statement in the system that must not be wrong twice.

Hardware event deduplication, applied before Transition resolution:

```sql
UPDATE elevator_cars
   SET last_hw_seq = $2
 WHERE id = $1 AND last_hw_seq < $2;
-- 0 rows means this is a replayed or out-of-order hardware Trigger: drop it.
```

Operational queries the schema exists to answer:

```sql
-- Average wait time by floor and hour: the metric building managers are judged on.
SELECT floor, date_trunc('hour', pressed_at) AS hour,
       avg(EXTRACT(EPOCH FROM (served_at - pressed_at))) AS avg_wait_s,
       percentile_cont(0.95) WITHIN GROUP (
           ORDER BY EXTRACT(EPOCH FROM (served_at - pressed_at))) AS p95_wait_s
  FROM hall_calls
 WHERE status = 'SERVED' AND pressed_at >= now() - INTERVAL '7 days'
 GROUP BY floor, hour
 ORDER BY hour DESC, floor;

-- Reassignment rate: high values mean the ETA model is wrong.
SELECT count(*) FILTER (WHERE trigger = 'REASSIGN')::NUMERIC
     / NULLIF(count(*) FILTER (WHERE trigger = 'ASSIGN'), 0) AS reassign_ratio
  FROM transition_log
 WHERE context_type = 'HALL_CALL' AND recorded_at >= now() - INTERVAL '1 day';

-- Door-obstruction hotspots: a maintenance signal, straight from the Transition Log.
SELECT context_id AS car_id, count(*) AS obstructions
  FROM transition_log
 WHERE context_type = 'ELEVATOR_CAR'
   AND trigger = 'OBSTRUCTION_DETECTED'
   AND recorded_at >= now() - INTERVAL '30 days'
 GROUP BY context_id
 ORDER BY obstructions DESC;
```

The Transition Log — the shared table from [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), with `context_type` in `('ELEVATOR_CAR','HALL_CALL')` — is not optional here. Lift safety is regulated, and "why did car 3 go out of service at 14:22" must be answerable from durable records with the Trigger, the Guard that decided, and the fault code in `metadata`. This is one of the few domains where a regulator, not an engineer, sets the retention period.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Dispatch placement | inside the car's machine | separate stateless Strategy | Separate. A Transition whose Guard reads five other Contexts is a broken aggregate boundary. |
| Coordination unit | lock the car | version the `HallCall` | Version the call. The call is the contended resource; locking cars serialises unrelated assignments. |
| `HallCall` modelling | a set of floor+direction flags | a Context with a lifecycle | A Context. Flags cannot express assignment, reassignment, or wait-time measurement. |
| `CarCall` modelling | its own Context | a set in `state_data` | A set. No assignment decision means no contention means no lifecycle. |
| Door phases | three top-level States | `DoorCycle` composite | Composite. Three children share the door-motor bracket and the fault edge. |
| Floor sensor pulses | a Transition per floor | INTERNAL self-transition | Internal. Otherwise one trip writes dozens of log rows and burns `version`. |
| Adding a stop | a Transition | a data mutation | Data. A Transition happens when the motor or door actuator changes behaviour. |
| Obstruction handling | unbounded reopen loop | bounded at 3, then `OUT_OF_SERVICE` | Bounded. A stuck sensor must degrade visibly, not silently. |
| Authoritative car State | backend | hardware controller | Hardware. The backend is a follower; safety interlocks are never Guards in Java. |
| Partition behaviour | backend commands blind | mark stale after missed heartbeats, exclude from dispatch | Exclude from dispatch. Availability of the bank comes from the cars' own local machines. |
| Press idempotency | client-supplied token | partial unique index on `(bank, floor, direction)` where live | Natural key. It survives client restarts and mechanical button bounce. |
| Assignment timing | assign at press time only | reconsider `Pending` calls each cycle plus a watchdog | Reconsider. An assignment is a prediction, and predictions go stale. |
| ETA computation | published as an authoritative promise | internal scoring input plus advisory display | Advisory. Turning a score into a contract creates a State the machine cannot honour. |

## Interview Angle

- The elevator question is a boundary test disguised as a state-machine question. Candidates who begin with a single machine containing `WAITING_FOR_ASSIGNMENT` have merged the dispatcher into the car and will spend the rest of the interview adding Guards that read other cars.
- Naming `HallCall` as a Context with its own `version` is the strongest available signal. It answers "how do you stop two cars racing to the same call" in one sentence, and the answer is a compare-and-set rather than a distributed lock.
- Expect a follow-up on the door-obstruction sensor. The good answer identifies it as an interrupting Trigger that creates a legitimate cycle, then bounds the cycle. Candidates who say "reopen the doors" and stop have not considered a stuck sensor.
- Ask what happens on 200ms floor-sensor pulses. Recognising that most of them must not be Transitions — and explaining why in terms of the Transition Log and `version` churn — separates people who have run a state machine in production from people who have drawn one.
- Ask who owns the authoritative State. "The hardware; the backend is a replica for dispatch and audit" is correct and rarely volunteered; it also makes the partition question easy instead of hopeless.
- A good probe is whether adding a floor to a moving car's stop set is a Transition. It is not, and articulating the rule — Transitions correspond to actuator behaviour changes — shows the candidate has a principle rather than a habit.

## Key Takeaways

- An elevator bank is three entities: `ElevatorCar` (a real state machine), `HallCall` (a small state machine), and a stateless dispatcher. Merging any two of them is the standard design failure in this problem.
- Multi-car coordination is enforced on the call, not the car: `Pending → Assigned` is guarded by a `version` compare-and-set, so concurrent dispatchers commit exactly one car.
- Eligibility is a Guard; scoring is a preference. Keeping them separate lets the dispatch algorithm be swapped per building without touching any lifecycle.
- The door phases are a Composite State that earns its keep through a shared actuator bracket and a shared fault edge; entry is always at the initial substate, never history.
- Floor-sensor pulses are INTERNAL self-transitions and stop-set changes are data mutations — a Transition is reserved for a change in what the motor or door actuator is doing.
- Every legitimate cycle needs a bound: three obstructions take the car out of service, and a motion watchdog with a status-and-version fence catches a hoist that stops reporting.
- The hardware owns authoritative car State; the backend is a follower that may exclude a stale car from dispatch but may never command an unsafe move.
- Next: [Media Player Session](../08-media-player-session/README.md) takes the composite-with-history example from Part II and grows it into a full session lifecycle spanning devices.
