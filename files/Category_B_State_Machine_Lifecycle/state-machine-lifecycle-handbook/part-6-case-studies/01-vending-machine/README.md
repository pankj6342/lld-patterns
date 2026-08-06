# Vending Machine

> The smallest machine that still needs every concept in the book: four States, five Triggers, and a race condition that ships in production if the Guard is evaluated in the application instead of the database.

**Depends on:** [Part II — Context](../../part-2-domain-model/02-context/README.md), [State](../../part-2-domain-model/03-state/README.md), [Transition](../../part-2-domain-model/04-transition/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [State Machines Consolidated](../../part-2-domain-model/12-state-machines-consolidated/README.md), [Part III — Layered Architecture for Stateful Systems](../../part-3-architecture/01-layered-architecture-for-stateful-systems/README.md), [Part V — State Pattern](../../part-5-design-patterns/01-state-pattern/README.md)
**Used by:** [Traffic Light Controller](../02-traffic-light-controller/README.md), [ATM System](../03-atm-system/README.md)

## Core Idea

A vending machine is the canonical State pattern exercise because its behavior is *entirely* determined by its current State: `selectProduct` is meaningless in `Idle`, legal in `HasMoney`, and rejected in `Dispensing`. It is also the smallest machine where the interesting failures are real — money is held outside any transaction, a physical motor can jam mid-Action, and the last unit of a product can be claimed twice. This chapter builds it completely, and then breaks it in the three ways it actually breaks.

## Concept

### Requirements, restated as machine vocabulary

The seed requirements are a shopping list: accept coins and notes, allow a selection, dispense if in stock and paid for, return change, and handle insufficient funds, out-of-stock, selecting before paying, and cancel. Restating them in Part I–II vocabulary is the first design act, because it converts prose into a machine that can be checked for completeness.

| Requirement | Machine vocabulary |
|---|---|
| Accepts coins/notes | `insertMoney` Trigger, legal in `Idle` and `HasMoney` |
| User selects a product | `selectProduct` Trigger, legal only in `HasMoney` |
| Dispenses if in stock and paid | Transition `HasMoney → Dispensing`, Guard `[inStock && balance >= price]` |
| Returns change | Action `dispenseChange` on entering `Idle` from `Dispensing` |
| Insufficient funds | Guard failure → [Invalid Transition](../../part-1-foundations/06-guards-and-invariants/README.md), balance retained |
| Out-of-stock selection | Guard failure, *not* a State — see below |
| Selecting before paying | No `selectProduct` edge from `Idle` → Invalid Transition |
| Cancel / refund | `cancel` Trigger, must be reachable from every non-Terminal State |
| Stuck dispenser motor | Composite fault State, entered on Action failure |

Two decisions in that table are the ones an interviewer probes, and both are about *what is not a State*.

**Out-of-stock is a Guard, not a State — until it is the whole machine.** The seed pseudocode names an `OutOfStockState`. That is wrong for a multi-product machine: product A being empty says nothing about product B, so "out of stock" is a property of a `Slot`, evaluated by a Guard on `selectProduct`. A machine-level `OutOfService` State is legitimate for the case where *every* slot is empty or the coin mechanism has failed, because then no Trigger can succeed and the machine's behavior genuinely differs. The test from [State](../../part-2-domain-model/03-state/README.md) applies mechanically: a condition earns a State only when it changes which Triggers are legal, not merely which ones succeed.

**Balance is Context data, not a State.** `HasMoney(250)` and `HasMoney(50)` accept the same Triggers. The amount is a field on the Context (or, in the data-carrying formulation, on the State record); it is not a State axis. Modelling `HasMoney25`, `HasMoney50`, … is the State explosion [Part I — State Models](../../part-1-foundations/04-state-models/README.md) warns about.

### The lifecycle

```mermaid
stateDiagram-v2
    [*] --> Idle : commission [slotsConfigured]

    Idle --> HasMoney : insertMoney [amountMinor > 0 && acceptorHealthy] / creditBalance
    HasMoney --> HasMoney : insertMoney [amountMinor > 0 && balance + amount <= maxBalance] / creditBalance
    HasMoney --> Dispensing : selectProduct [slotStocked && balance >= price && changeMakeable] / reserveUnit, computeChange

    HasMoney --> Idle : cancel / refundBalance
    HasMoney --> Idle : idleTimeout [balance > 0] / refundBalance
    Idle --> Idle : cancel

    Dispensing --> Idle : dispenseConfirmed [unitDelivered] / commitUnit, dispenseChange, clearBalance
    Dispensing --> Faulted : dispenseFailed [motorStalled] / releaseUnit, refundBalance
    Dispensing --> Faulted : dispenseTimeout [noSensorEventWithin 8s] / releaseUnit, refundBalance

    Idle --> Faulted : reportFault
    HasMoney --> Faulted : reportFault / refundBalance

    Faulted --> Idle : serviceComplete [diagnosticsPass && acceptorHealthy]
    Faulted --> Decommissioned : retire [assetWrittenOff]

    Decommissioned --> [*]
```

Five things in this diagram are worth reading deliberately.

`Idle → Idle : cancel` exists on purpose. Cancel in `Idle` is a legal no-op, not an Invalid Transition, because the physical coin-return lever cannot be disabled and a user pressing it must never see an error. This is the distinction [Transition](../../part-2-domain-model/04-transition/README.md) draws between a *rejected* Trigger and an *absorbed* one, and it is a deliberate modelling choice, declared rather than emergent.

`HasMoney → Idle : idleTimeout [balance > 0]` is the Timer-driven safety net from [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md). A user who walks away after inserting a note must get their money back; a machine that holds credit indefinitely is a machine that loses money to disputes. The timer is armed on entry to `HasMoney` and re-armed on every self-Transition, because inserting a second coin is evidence the user is still present.

`changeMakeable` is a Guard people forget. A machine with ₹100 credit against a ₹70 product cannot vend if it holds no ₹10 or ₹20 coins, and discovering that *after* the product has dropped means either shorting the customer or eating the loss. Change feasibility belongs in the Guard, evaluated before the Transition — the same structural point as the ATM's denomination plan in [ATM System](../03-atm-system/README.md).

`Dispensing` is the only State with a physical Action that can fail after the point of no return, so it has two failure edges: one driven by an explicit hardware error and one driven by *absence of evidence* (`dispenseTimeout`). The second matters more. A stalled motor that reports nothing at all is the common failure; without a timeout the machine sits in `Dispensing` forever, holding the customer's money and refusing all Triggers.

`Faulted` is not a [Terminal State](../../part-2-domain-model/08-terminal-state/README.md) — a technician resets it. `Decommissioned` is. Conflating "broken" with "finished" is the most common Terminal-State error in device lifecycles, and the consequence is a machine that cannot be returned to service without a database edit.

### Refund reachability as a machine invariant

"Refund must always be reachable" is not a feature; it is a reachability property of the graph, and it can be *tested*. From every State in which the Context holds customer money, there must be a path to a State where it does not, using only Triggers the machine can generate without external help.

```mermaid
flowchart TD
    HM["HasMoney — holds money"] -->|cancel| I1["Idle — holds none"]
    HM -->|idleTimeout, self-generated| I1
    HM -->|reportFault| F["Faulted — refund on entry"]
    D["Dispensing — holds money"] -->|dispenseConfirmed| I1
    D -->|dispenseFailed| F
    D -->|dispenseTimeout, self-generated| F
    F -->|refundBalance ran on entry| Z["No money held"]
    I1 --> Z
```

Every money-holding State has at least one *self-generated* escape — a timer, not a user action and not an operator visit. That is the property worth asserting in a test, because it is what makes the invariant hold when the user has already walked away.

```java
@Test
void everyMoneyHoldingStateHasASelfGeneratedRefundPath() {
    for (var s : machine.statesWhere(VendingMachineState::holdsCustomerMoney)) {
        assertThat(machine.outgoingTriggers(s))
            .as("State %s must have a machine-generated escape", s.status())
            .anyMatch(Trigger::selfGenerated);
    }
}
```

### The stuck motor: a Composite fault State

A single flat `Faulted` State is enough to keep the machine safe but not enough to operate a fleet. Field technicians need to know *what* failed, dispatch differs by fault class, and some faults are self-clearing. That is four States sharing one entry obligation (refund, take offline, raise a telemetry alarm) and one shared exit edge (`serviceComplete`) — exactly the threshold [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md) sets for nesting.

```mermaid
stateDiagram-v2
    [*] --> Operational
    Operational --> MotorStalled : dispenseFailed [motorStalled] / refundBalance
    Operational --> CoinAcceptorJammed : reportFault [fault == ACCEPTOR_JAM] / refundBalance
    Operational --> ChangeExhausted : reportFault [fault == CHANGE_LOW] / refundBalance

    state Faulted {
        [*] --> MotorStalled
        MotorStalled --> MotorStalled : retryDispense [retries < 2 && !unitDelivered]
        MotorStalled --> AwaitingTechnician : retryDispense [retries >= 2]
        CoinAcceptorJammed --> Draining : selfTestPassed [jamCleared]
        CoinAcceptorJammed --> AwaitingTechnician : selfTestFailed [jamPersists]
        ChangeExhausted --> AwaitingTechnician : cashboxLow [coinCount < 10]
        Draining --> AwaitingTechnician : drainComplete [cashboxEmptied]
    }

    Faulted --> Operational : serviceComplete [diagnosticsPass]
    Faulted --> Decommissioned : retire [assetWrittenOff]
    Decommissioned --> [*]
```

The composite declares once, on entry: refund any held balance, set the vend-inhibit relay, and emit a `MachineFaulted` telemetry event. On exit it clears the inhibit and re-arms the acceptor. Adding a fifth fault class — a failed refrigeration compressor — inherits all of it, which is the whole reason to nest rather than repeat.

`MotorStalled → MotorStalled : retryDispense [retries < 2]` deserves attention because it is where a bounded retry belongs: inside the fault State, guarded by an attempt count, rather than as a loop in the Action code. Modelling the retry as a Transition makes each attempt appear in the [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md), which is how a fleet operator discovers that slot 14 stalls on the first attempt 30% of the time and is about to fail permanently.

Persistence follows the two-column recommendation: `status = 'FAULTED'`, `substatus = 'MOTOR_STALLED'`, with a `CHECK` constraint pairing them so a composite can never be occupied without a leaf.

### Payment methods: Strategy, not more States

The follow-up "how would you support card and mobile pay alongside cash" is a trap that invites `HasCardAuthorization` and `HasMobileCredit` States. It should not, because the machine's *behavior* is identical regardless of how credit arrived: the same Triggers are legal, the same Guards apply, only the refund mechanics differ (return coins versus void an authorization).

That is a [Strategy](../../part-5-design-patterns/02-strategy-pattern/README.md), selected by the tender type held on the Context:

```java
sealed interface Tender permits Tender.Cash, Tender.Card, Tender.Wallet {
    record Cash(int amountMinor) implements Tender { }
    record Card(String authorizationId, int heldMinor) implements Tender { }
    record Wallet(String walletTxnId, int heldMinor) implements Tender { }
}
```

`refundBalance` becomes a Strategy dispatch over the tender, and the machine graph is unchanged. One genuine consequence: card tender introduces a *pre-authorization* whose capture happens on `dispenseConfirmed`, so the Action list on that edge grows a remote call — which is where the idempotency machinery from [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) becomes mandatory rather than optional. Cash needs no idempotency key because the coin mechanism is local and synchronous; card capture does, and it is keyed by `(machineId, vendId)`.

## Model / Design

### Architecture

A physical machine is not one process. There is firmware on the machine, a cloud service that owns inventory and telemetry for a fleet, and — increasingly — a mobile app that can start a purchase before the user reaches the machine. Where the authoritative State lives is therefore a real decision, not a formality.

```mermaid
flowchart TD
    subgraph MACHINE["Machine (edge)"]
        FW["Controller firmware<br/>owns: coin acceptor, motor,<br/>local State machine"]
        LDB["Local durable log<br/>(flash, append-only)"]
        FW --> LDB
    end
    subgraph CLOUD["Fleet service (Spring Boot 3)"]
        API["VendingMachineController<br/>REST + telemetry ingest"]
        SVC["VendingMachineService<br/>transition executor"]
        REPO["Repositories"]
        API --> SVC --> REPO
    end
    subgraph DB["PostgreSQL"]
        T1["vending_machines (status, version)"]
        T2["slots (quantity, version)"]
        T3["vends"]
        T4["transition_log"]
    end
    FW -->|telemetry: transitions applied| API
    API -->|config: prices, planogram| FW
    REPO --> DB
    APP["Mobile app"] -->|prepay / remote vend| API
```

The device owns its own State because it must keep vending when the network is down — this is the "authority follows physical control" rule from [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md). The cloud holds a *replica* of machine State for dashboards and a *master* of the planogram and prices. Inventory is the awkward one: the machine knows what it actually dropped, the cloud needs to know for restocking routes, and the mobile app needs it to prevent selling a product that is gone. The resolution used here is that the machine is authoritative for its own slot counts and publishes decrements; the cloud's copy is eventually consistent and is treated as advisory for the app, which means an app pre-purchase can fail at the machine and must be refundable. Pretending otherwise — making the cloud authoritative for physical inventory — produces a machine that refuses to vend a product it is physically holding, whenever the network blips.

### Domain model

```mermaid
classDiagram
    class VendingMachine {
        +UUID id
        +String locationCode
        +Status status
        +String substatus
        +long version
        +int balanceMinor
        +Tender tender
        +apply(Trigger) TransitionResult
    }
    class Slot {
        +UUID id
        +String code
        +UUID productId
        +int priceMinor
        +int quantity
        +int reservedQuantity
        +long version
        +boolean available()
    }
    class Product {
        +UUID id
        +String name
        +String category
    }
    class Vend {
        +UUID id
        +UUID machineId
        +String slotCode
        +int priceMinor
        +int changeMinor
        +Status status
        +String idempotencyKey
    }
    class CashBox {
        +Map~int,int~ coinCounts
        +boolean canMakeChange(int)
        +ChangePlan plan(int)
    }
    class TransitionLogEntry {
        +UUID id
        +UUID contextId
        +String fromStatus
        +String toStatus
        +String trigger
        +long sequenceNo
    }
    VendingMachine "1" --> "*" Slot
    Slot "*" --> "1" Product
    VendingMachine "1" --> "1" CashBox
    VendingMachine "1" --> "*" Vend
    VendingMachine "1" --> "*" TransitionLogEntry
```

`Vend` is the entity most designs omit, and omitting it is what makes the machine impossible to reconcile. A `Vend` is the record of one purchase attempt: which slot, what price, what change, and whether the unit was actually delivered. It has its own small lifecycle (`RESERVED → DELIVERED` or `RESERVED → FAILED`) and it carries the idempotency key. Without it, "did this customer get their drink" is answerable only by inference from the Transition Log, and a card capture cannot be tied to a physical outcome.

### Happy path

```mermaid
sequenceDiagram
    autonumber
    participant U as User
    participant FW as Controller firmware
    participant SM as State machine
    participant SLOT as Slot / CashBox
    participant LOG as Transition Log

    U->>FW: inserts ₹50 note
    FW->>SM: insertMoney(5000)
    SM->>SM: Guard [amount > 0 && acceptorHealthy] -> pass
    SM->>LOG: IDLE -> HAS_MONEY, trigger=insertMoney
    Note over SM: entry Action: arm idleTimeout(45s)

    U->>FW: presses A4
    FW->>SM: selectProduct("A4")
    SM->>SLOT: quantity("A4") = 1, price = 3500
    SM->>SLOT: canMakeChange(1500) -> true
    SM->>SM: Guard [stocked && balance >= price && changeMakeable] -> pass
    SM->>SLOT: reserveUnit("A4")  (quantity 1 -> 0, reserved 0 -> 1)
    SM->>LOG: HAS_MONEY -> DISPENSING, trigger=selectProduct
    Note over SM: entry Action: cancel idleTimeout,<br/>arm dispenseTimeout(8s), start motor A4

    FW->>SM: dispenseConfirmed (optical sensor)
    SM->>SLOT: commitUnit("A4")  (reserved 1 -> 0)
    SM->>SLOT: dispenseChange(1500)
    SM->>LOG: DISPENSING -> IDLE, trigger=dispenseConfirmed
    Note over SM: exit Action: cancel dispenseTimeout;<br/>entry Action: clearBalance
    SM-->>U: product + ₹15 change
```

The reserve-then-commit split on the slot is the important structural detail. The unit is decremented from `quantity` and parked in `reserved_quantity` when `Dispensing` is entered, and only removed from `reserved_quantity` on confirmation. A crash between those two points leaves a reserved unit that a sweeper can identify and release, which is precisely the pattern [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) prescribes: never let the durable record be ambiguous about whether a physical Action ran.

### The race: two buyers, one unit

The physical machine has one keypad, so this looks impossible — and that intuition is exactly why the bug ships. It becomes possible the moment there are two paths to a vend: the machine's keypad and an app-initiated remote vend, or the machine's keypad and an operator's restock/audit adjustment. Both write to the same `slots` row.

```mermaid
sequenceDiagram
    autonumber
    participant A as App request (buyer 1)
    participant K as Keypad (buyer 2)
    participant S as VendingMachineService
    participant DB as PostgreSQL slots row

    A->>S: selectProduct(A4)
    K->>S: selectProduct(A4)
    S->>DB: SELECT quantity FROM slots WHERE code='A4'  (buyer 1) -> 1
    S->>DB: SELECT quantity FROM slots WHERE code='A4'  (buyer 2) -> 1
    Note over S: both Guards evaluate<br/>[slotStocked] on the value 1 -> both pass
    S->>DB: UPDATE slots SET quantity = 0 WHERE id=... (buyer 1)
    S->>DB: UPDATE slots SET quantity = -1 WHERE id=... (buyer 2)
    Note over DB: two vends, one unit.<br/>Guard was correct; its evaluation was not atomic.
```

The Guard is not wrong. The Guard was evaluated against a value that another transaction changed before the write. This is the read-then-write race from [Race Conditions on Concurrent Transitions](../../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md), and the fix is to re-assert the Guard *in the write predicate* so the database evaluates it atomically:

```sql
-- The Guard becomes part of the UPDATE. Zero rows updated == Guard failed.
UPDATE slots
   SET quantity = quantity - 1,
       reserved_quantity = reserved_quantity + 1,
       version = version + 1
 WHERE id = $1
   AND quantity > 0
   AND version = $2;
```

Zero affected rows means one of two distinguishable things: `quantity` hit zero (sold out — reject with a domain error and refund) or `version` moved (concurrent modification — retry once, then reject). Distinguishing them requires a follow-up read, and it is worth doing because the two produce different customer messages. Combined with the `version` column on the machine row itself, this gives the two-level guarantee [Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) describes: the machine's own Transition is serialized by its `version`, and the shared inventory is serialized by the slot's.

For the firmware, none of this applies — a single-threaded controller with exclusive physical control needs no locking, and adding it would be cargo cult. The lock exists because the *cloud* service has concurrent writers. Recognizing which component actually has contention is the difference between a design and a checklist.

## Code

The State set as a sealed interface with data-carrying records, per [State Pattern](../../part-5-design-patterns/01-state-pattern/README.md). Note that `Idle` cannot hold a balance and `Dispensing` cannot exist without a reserved vend — illegal configurations are unrepresentable rather than merely unlikely.

```java
package com.handbook.statemachine.vending;

public sealed interface VendingMachineState
        permits VendingMachineState.Idle, VendingMachineState.HasMoney,
                VendingMachineState.Dispensing, VendingMachineState.Faulted,
                VendingMachineState.Decommissioned {

    record Idle() implements VendingMachineState { }
    record HasMoney(int balanceMinor, Tender tender, Instant creditedAt) implements VendingMachineState { }
    record Dispensing(UUID vendId, String slotCode, int priceMinor,
                      ChangePlan change, int retries) implements VendingMachineState { }
    record Faulted(FaultClass fault, int retries, String diagnosticCode) implements VendingMachineState { }
    record Decommissioned(Instant retiredAt) implements VendingMachineState { }

    default Status status() {
        return switch (this) {
            case Idle i            -> Status.IDLE;
            case HasMoney h        -> Status.HAS_MONEY;
            case Dispensing d      -> Status.DISPENSING;
            case Faulted f         -> Status.FAULTED;
            case Decommissioned x  -> Status.DECOMMISSIONED;
        };
    }

    /** Drives the refund-reachability invariant test. */
    default boolean holdsCustomerMoney() {
        return switch (this) {
            case HasMoney h        -> h.balanceMinor() > 0;
            case Dispensing d      -> true;
            case Idle i            -> false;
            case Faulted f         -> false;
            case Decommissioned x  -> false;
        };
    }

    default boolean terminal() { return this instanceof Decommissioned; }
}
```

Triggers as a sealed interface too, so the transition function is an exhaustive switch over the *pair* and the compiler enumerates the machine's matrix:

```java
public sealed interface VendingTrigger {
    record InsertMoney(int amountMinor, Tender tender) implements VendingTrigger { }
    record SelectProduct(String slotCode, String idempotencyKey) implements VendingTrigger { }
    record Cancel() implements VendingTrigger { }
    record DispenseConfirmed(UUID vendId) implements VendingTrigger { }
    record DispenseFailed(UUID vendId, FaultClass fault) implements VendingTrigger { }
    record IdleTimeout() implements VendingTrigger { }
    record DispenseTimeout(UUID vendId) implements VendingTrigger { }
    record ReportFault(FaultClass fault, String diagnosticCode) implements VendingTrigger { }
    record ServiceComplete(boolean diagnosticsPass) implements VendingTrigger { }

    default boolean selfGenerated() {
        return this instanceof IdleTimeout || this instanceof DispenseTimeout;
    }
}
```

The transition function is pure: it takes the current State, the Trigger, and a read-only view of the world the Guards need, and it *returns* the next State plus the Actions to run. It performs no side effects, which is the return shape [State Pattern](../../part-5-design-patterns/01-state-pattern/README.md) argues for whenever the machine is persisted.

```java
public sealed interface TransitionResult {
    record Applied(VendingMachineState next, List<ActionSpec> actions) implements TransitionResult { }
    record Absorbed(VendingMachineState same) implements TransitionResult { }
    record Rejected(String code, String message) implements TransitionResult { }
}

@Component
public class VendingTransitionFunction {

    public TransitionResult apply(VendingMachineState current, VendingTrigger trigger, MachineView view) {
        return switch (current) {
            case Idle idle           -> fromIdle(idle, trigger, view);
            case HasMoney has        -> fromHasMoney(has, trigger, view);
            case Dispensing disp     -> fromDispensing(disp, trigger, view);
            case Faulted fault       -> fromFaulted(fault, trigger, view);
            case Decommissioned d    -> new TransitionResult.Rejected(
                    "MACHINE_DECOMMISSIONED", "Machine is retired");
        };
    }

    private TransitionResult fromHasMoney(HasMoney s, VendingTrigger t, MachineView view) {
        return switch (t) {
            case InsertMoney im when im.amountMinor() <= 0 ->
                    new TransitionResult.Rejected("INVALID_AMOUNT", "Amount must be positive");
            case InsertMoney im when s.balanceMinor() + im.amountMinor() > view.maxBalanceMinor() ->
                    new TransitionResult.Rejected("BALANCE_LIMIT", "Maximum credit reached");
            case InsertMoney im -> new TransitionResult.Applied(
                    new HasMoney(s.balanceMinor() + im.amountMinor(), s.tender(), Instant.now()),
                    List.of(ActionSpec.of("creditBalance", im.amountMinor()),
                            ActionSpec.of("rearmTimer", "idleTimeout")));

            case SelectProduct sp -> selectProduct(s, sp, view);

            case Cancel c -> new TransitionResult.Applied(
                    new Idle(), List.of(ActionSpec.of("refundBalance", s.balanceMinor())));
            case IdleTimeout it -> new TransitionResult.Applied(
                    new Idle(), List.of(ActionSpec.of("refundBalance", s.balanceMinor()),
                                        ActionSpec.of("emitTelemetry", "ABANDONED_CREDIT")));
            case ReportFault rf -> new TransitionResult.Applied(
                    new Faulted(rf.fault(), 0, rf.diagnosticCode()),
                    List.of(ActionSpec.of("refundBalance", s.balanceMinor())));

            // Dispense- and service-scoped Triggers are not legal here.
            default -> new TransitionResult.Rejected("INVALID_TRANSITION",
                            "Trigger not legal in HAS_MONEY");
        };
    }

    /** All three Guards, in the order that produces the most useful error. */
    private TransitionResult selectProduct(HasMoney s, SelectProduct sp, MachineView view) {
        var slot = view.slot(sp.slotCode());
        if (slot == null)                       return reject("UNKNOWN_SLOT", "No such selection");
        if (slot.quantity() <= 0)               return reject("OUT_OF_STOCK", "Sold out");
        if (s.balanceMinor() < slot.priceMinor())
            return reject("INSUFFICIENT_FUNDS",
                    "Need %d more".formatted(slot.priceMinor() - s.balanceMinor()));
        int changeDue = s.balanceMinor() - slot.priceMinor();
        var plan = view.cashBox().plan(changeDue);
        if (plan == null)                       return reject("CANNOT_MAKE_CHANGE", "Exact change required");

        return new TransitionResult.Applied(
                new Dispensing(UUID.randomUUID(), slot.code(), slot.priceMinor(), plan, 0),
                List.of(ActionSpec.of("reserveUnit", slot.code()),
                        ActionSpec.of("cancelTimer", "idleTimeout"),
                        ActionSpec.of("armTimer", "dispenseTimeout", Duration.ofSeconds(8)),
                        ActionSpec.of("startMotor", slot.code())));
    }
}
```

Guard ordering is a deliberate UX decision, not an implementation detail. Checking stock before funds means a user who is short on a sold-out product is told "sold out" rather than "insert ₹15 more" — which is the message that avoids a second coin being inserted for a product that will never drop.

The service wraps the pure function with persistence, logging, and concurrency control. This is the single place effects happen, which is what makes the machine auditable.

```java
@Service
public class VendingMachineService {

    private final VendingMachineRepository machines;
    private final SlotRepository slots;
    private final TransitionLogRepository log;
    private final VendingTransitionFunction fn;
    private final ActionDispatcher dispatcher;

    // constructor injection elided

    @Transactional
    public MachineView fire(UUID machineId, VendingTrigger trigger) {
        var machine = machines.findById(machineId).orElseThrow(MachineNotFoundException::new);
        var current = StateCodec.decode(machine.getStatus(), machine.getSubstatus(), machine.getStateData());
        var view = MachineView.of(machine, slots.findByMachineId(machineId));

        var result = fn.apply(current, trigger, view);
        return switch (result) {
            case TransitionResult.Rejected r ->
                    throw new InvalidTransitionException(r.code(), r.message(), current.status());
            case TransitionResult.Absorbed a -> view;
            case TransitionResult.Applied applied -> commit(machine, current, applied, trigger);
        };
    }

    private MachineView commit(VendingMachineEntity machine, VendingMachineState from,
                               TransitionResult.Applied applied, VendingTrigger trigger) {
        // Inventory Guards are re-asserted inside the write; see the Database section.
        dispatcher.runTransactional(applied.actions(), machine);

        int updated = machines.updateStatus(machine.getId(), StateCodec.encode(applied.next()),
                                            machine.getVersion());
        if (updated == 0) throw new ConcurrentTransitionException(machine.getId());

        log.append(machine.getId(), from.status(), applied.next().status(),
                   trigger.getClass().getSimpleName(), payloadOf(trigger));

        dispatcher.runAfterCommit(applied.actions(), machine);   // motor, telemetry, card capture
        return MachineView.of(machine, slots.findByMachineId(machine.getId()));
    }
}
```

The split between `runTransactional` and `runAfterCommit` is the Action classification from [Action](../../part-2-domain-model/07-action/README.md): reserving a unit and debiting the cash box are database writes that must be atomic with the Transition; starting the motor and capturing a card authorization are external effects that must not run inside the transaction, because a rollback cannot un-drop a can.

### REST surface

The cloud service exposes the machine as a stateful resource per [API Design for Stateful Resources](../../part-3-architecture/05-api-design-for-stateful-resources/README.md): Triggers are named sub-resource actions, never a `PATCH` of `status`.

| Method | Path | Trigger | Success | Failure |
|---|---|---|---|---|
| `POST` | `/machines/{id}/credits` | `insertMoney` | `200` + machine view | `409` acceptor faulted |
| `POST` | `/machines/{id}/vends` | `selectProduct` | `202` + `vendId` | `409 OUT_OF_STOCK`, `409 INSUFFICIENT_FUNDS`, `409 CANNOT_MAKE_CHANGE` |
| `POST` | `/machines/{id}/vends/{vendId}/confirm` | `dispenseConfirmed` | `200` | `422` if vend not `RESERVED` |
| `POST` | `/machines/{id}/refunds` | `cancel` | `200` | — (absorbed in `IDLE`) |
| `POST` | `/machines/{id}/service-completions` | `serviceComplete` | `200` | `409` diagnostics failed |
| `GET` | `/machines/{id}` | — | `200` + `status`, `version` | `404` |
| `GET` | `/machines/{id}/transitions?page=&size=` | — | `200` paged log | `404` |

`POST /vends` requires an `Idempotency-Key` header, and the key is stored on the `vends` row. A repeated request with the same key returns the original `vendId` and its current status rather than reserving a second unit — the retry-versus-replay distinction from [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md). Note that `insertMoney` deliberately does *not* dedup on `(machineId, INSERT_MONEY)`: two coins are two events, and collapsing them steals money.

`409` versus `422` follows one rule: `409` means the Guard failed against current State and the caller could succeed later or with different input; `422` means the Trigger is not legal from this State at all.

## Database

```sql
CREATE TABLE vending_machines (
    id                UUID PRIMARY KEY,
    location_code     VARCHAR(32)  NOT NULL,
    status            VARCHAR(24)  NOT NULL DEFAULT 'IDLE',
    substatus         VARCHAR(32),
    version           BIGINT       NOT NULL DEFAULT 0,
    balance_minor     INTEGER      NOT NULL DEFAULT 0,
    tender_type       VARCHAR(16),
    max_balance_minor INTEGER      NOT NULL DEFAULT 20000,
    state_data        JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    status_changed_at TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT vm_status_valid CHECK (status IN
        ('IDLE','HAS_MONEY','DISPENSING','FAULTED','DECOMMISSIONED')),

    -- Composite State: FAULTED is never occupied without a leaf.
    CONSTRAINT vm_substatus_pairing CHECK ((status = 'FAULTED') = (substatus IS NOT NULL)),
    CONSTRAINT vm_substatus_valid CHECK (substatus IS NULL OR substatus IN
        ('MOTOR_STALLED','COIN_ACCEPTOR_JAMMED','CHANGE_EXHAUSTED','DRAINING','AWAITING_TECHNICIAN')),

    -- Money invariant, enforced by the schema rather than by review.
    CONSTRAINT vm_balance_matches_status CHECK (
        (status = 'HAS_MONEY' AND balance_minor > 0) OR
        (status <> 'HAS_MONEY' AND balance_minor >= 0)),
    CONSTRAINT vm_idle_holds_no_money CHECK (status <> 'IDLE' OR balance_minor = 0),
    CONSTRAINT vm_tender_present_with_balance CHECK (balance_minor = 0 OR tender_type IS NOT NULL)
);

CREATE TABLE slots (
    id                 UUID PRIMARY KEY,
    machine_id         UUID NOT NULL REFERENCES vending_machines(id) ON DELETE CASCADE,
    code               VARCHAR(8)  NOT NULL,
    product_id         UUID        NOT NULL REFERENCES products(id),
    price_minor        INTEGER     NOT NULL CHECK (price_minor > 0),
    capacity           INTEGER     NOT NULL CHECK (capacity > 0),
    quantity           INTEGER     NOT NULL CHECK (quantity >= 0),
    reserved_quantity  INTEGER     NOT NULL DEFAULT 0 CHECK (reserved_quantity >= 0),
    version            BIGINT      NOT NULL DEFAULT 0,

    CONSTRAINT slot_unique_per_machine UNIQUE (machine_id, code),
    -- quantity is already decremented at reservation, so this is a sanity bound
    CONSTRAINT slot_within_capacity CHECK (quantity + reserved_quantity <= capacity)
);

CREATE TABLE vends (
    id               UUID PRIMARY KEY,
    machine_id       UUID NOT NULL REFERENCES vending_machines(id),
    slot_code        VARCHAR(8)  NOT NULL,
    price_minor      INTEGER     NOT NULL,
    change_minor     INTEGER     NOT NULL DEFAULT 0,
    tender_type      VARCHAR(16) NOT NULL,
    status           VARCHAR(16) NOT NULL DEFAULT 'RESERVED',
    idempotency_key  VARCHAR(80) NOT NULL,
    reserved_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    settled_at       TIMESTAMPTZ,

    CONSTRAINT vend_status_valid CHECK (status IN ('RESERVED','DELIVERED','FAILED','REFUNDED')),
    CONSTRAINT vend_idempotent UNIQUE (machine_id, idempotency_key)
);

CREATE TABLE transition_log (
    id            BIGSERIAL PRIMARY KEY,
    context_type  VARCHAR(32) NOT NULL,
    context_id    UUID        NOT NULL,
    sequence_no   BIGINT      NOT NULL,
    from_status   VARCHAR(56) NOT NULL,
    to_status     VARCHAR(56) NOT NULL,
    trigger       VARCHAR(40) NOT NULL,
    payload       JSONB       NOT NULL DEFAULT '{}'::jsonb,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT tl_sequence_unique UNIQUE (context_type, context_id, sequence_no)
) PARTITION BY RANGE (occurred_at);

CREATE INDEX idx_slots_low_stock  ON slots (machine_id, quantity) WHERE quantity <= 2;
CREATE INDEX idx_vm_stuck         ON vending_machines (status_changed_at)
    WHERE status = 'DISPENSING';
CREATE INDEX idx_vends_unsettled  ON vends (machine_id, reserved_at) WHERE status = 'RESERVED';
CREATE INDEX idx_tl_context       ON transition_log (context_type, context_id, sequence_no DESC);
```

The `vm_idle_holds_no_money` constraint is the one that earns its place. Every money-loss bug in a machine like this ends with a row in `IDLE` holding a non-zero balance — a refund Action that did not run, or ran and was rolled back. A `CHECK` turns that from a slow revenue leak discovered in reconciliation into a failed transaction at the moment of the mistake.

Operational queries the design exists to serve:

```sql
-- Machines wedged mid-dispense: the sweeper's input for crash recovery.
SELECT id, location_code, substatus, status_changed_at, balance_minor
  FROM vending_machines
 WHERE status = 'DISPENSING'
   AND status_changed_at < now() - INTERVAL '30 seconds';

-- Orphaned reservations: units removed from quantity that never became a vend.
UPDATE slots s
   SET reserved_quantity = s.reserved_quantity - 1,
       quantity = s.quantity + 1,
       version = s.version + 1
 WHERE s.id IN (
    SELECT sl.id FROM vends v
      JOIN slots sl ON sl.machine_id = v.machine_id AND sl.code = v.slot_code
     WHERE v.status = 'RESERVED' AND v.reserved_at < now() - INTERVAL '5 minutes');

-- Slot reliability, straight from the Transition Log: which slots stall?
SELECT payload->>'slotCode' AS slot,
       count(*) FILTER (WHERE trigger = 'DispenseFailed')  AS failures,
       count(*) FILTER (WHERE trigger = 'DispenseConfirmed') AS successes,
       round(100.0 * count(*) FILTER (WHERE trigger = 'DispenseFailed') / count(*), 1) AS failure_pct
  FROM transition_log
 WHERE context_type = 'VENDING_MACHINE'
   AND context_id = $1
   AND trigger IN ('DispenseFailed','DispenseConfirmed')
   AND occurred_at > now() - INTERVAL '30 days'
 GROUP BY 1
HAVING count(*) > 20
 ORDER BY failure_pct DESC;

-- Abandoned credit, by location. Directly attributable revenue leakage.
SELECT vm.location_code,
       count(*) AS abandonments,
       sum((tl.payload->>'balanceMinor')::int) / 100.0 AS refunded_amount
  FROM transition_log tl
  JOIN vending_machines vm ON vm.id = tl.context_id
 WHERE tl.trigger = 'IdleTimeout' AND tl.occurred_at > now() - INTERVAL '7 days'
 GROUP BY 1 ORDER BY 2 DESC;
```

The third and fourth queries are the argument for the Transition Log as a first-class table rather than a debugging afterthought. Predictive maintenance and revenue-leak analysis both fall out of it for free, and neither is answerable from the `status` column alone.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Out-of-stock representation | an `OutOfStock` State | a Guard on `selectProduct` | Guard. Per-slot stock does not change which Triggers are legal. Reserve `OutOfService` for machine-wide failure. |
| Balance representation | a State per credit tier | Context/State data | Data. A State axis per numeric value is State explosion. |
| Fault modelling | flat `Faulted` | Composite `Faulted` with leaves | Composite once there are three or more fault classes sharing entry obligations; flat below that. |
| Motor retry | loop inside the Action | self-Transition with an attempt Guard | Self-Transition. Each attempt lands in the Transition Log, which is what makes predictive maintenance possible. |
| Dispense failure detection | wait for a hardware error | error *plus* a timeout | Both. Silence is the common failure; without a timeout the machine wedges holding money. |
| Payment methods | new States per tender | Strategy over a `Tender` value | Strategy. Behavior is identical; only refund mechanics differ. |
| Inventory authority | cloud is authoritative | machine is authoritative, cloud is a replica | Machine. Authority follows physical control, or a network blip stops a working machine from vending. |
| Guard evaluation for inventory | read, check, write | Guard re-asserted in the `UPDATE` predicate | In the predicate. An application-level check is not atomic and oversells the last unit. |
| Cancel in `Idle` | Invalid Transition | absorbed no-op | Absorbed. The physical coin-return lever cannot be disabled. |
| `Faulted` terminality | Terminal | non-Terminal with a service edge | Non-Terminal. A repairable device that cannot return to service requires a DBA to fix. |
| Change feasibility | check after vending | Guard before the Transition | Before. Discovering it after the product drops means shorting the customer. |
| Vend record | infer from the Transition Log | explicit `vends` row | Explicit. Reconciliation and card capture both need a row to point at. |
| Action execution | all inside the transaction | split transactional vs. after-commit | Split. A rollback cannot un-drop a can, and a motor call inside a transaction holds locks across hardware latency. |

## Interview Angle

- The fastest signal is how the candidate handles out-of-stock. Reaching for `OutOfStockState` because the problem statement named it shows pattern-matching on the prompt; explaining that stock is per-slot and therefore a Guard shows they are modelling. Follow up by asking when a machine-level State *would* be right.
- Ask what happens if the motor spins and nothing drops, and *nothing is reported*. Candidates who only have a `dispenseFailed` edge have designed a machine that hangs holding customer money. The timeout edge is the answer, and it is the same shape as every other "absence of evidence" problem in the book.
- Ask how two buyers can take the last unit on a machine with one keypad. The valuable answer is not "they can't" — it is identifying that a second write path (app prepay, operator restock, a second controller board) makes it possible, then moving the Guard into the `UPDATE` predicate. Candidates who add a `synchronized` block have solved it for one JVM and not at all for two.
- Ask where the authoritative State lives. Anyone who says the cloud has not thought about a machine on a flaky 4G link in a basement. The rule — authority follows physical control — generalizes to every edge-device design.
- Ask how they would add card payment. Adding States is the wrong answer; a Strategy over tender plus an idempotency key on the capture is the right one. This also surfaces whether they know that a *local, synchronous* Action needs no idempotency key while a remote one does.
- A strong candidate will volunteer the refund-reachability invariant unprompted and will notice that it must hold via a *self-generated* Trigger, because the user has already walked away.

## Key Takeaways

- Convert requirements into machine vocabulary before drawing anything; the conversion itself decides what is a State (changes which Triggers are legal), what is a Guard (changes whether one succeeds), and what is Context data.
- Out-of-stock and insufficient funds are Guards, not States. Balance is data, not a State axis. Getting these wrong is what produces a fifteen-State vending machine.
- Every State that holds customer money needs a self-generated escape — a timer — because the user cannot be relied on to press cancel. Assert this as a graph reachability test, not a code review habit.
- Physical Actions fail silently, so every State whose entry starts hardware needs both an error edge and a timeout edge.
- The last-unit race is a read-then-write race, and it is only solvable by re-asserting the inventory Guard inside the `UPDATE` predicate, with `version` handling the machine's own concurrent Transitions.
- Nest fault States into a Composite when three or more fault classes share the same refund/inhibit/alarm entry obligation; model bounded motor retries as self-Transitions so each attempt is logged.
- Split Actions into transactional (reserve, debit) and after-commit (motor, card capture, telemetry) — a database rollback cannot retract a physically dispensed product.
- Next: [Traffic Light Controller](../02-traffic-light-controller/README.md) takes the same machinery to a purely cyclic, Timer-driven lifecycle where correctness is a cross-Context invariant rather than a single object's Guard.

## Further Reading

- NAMA/EVA-DTS and MDB (Multi-Drop Bus) vending protocol specifications — the real Trigger vocabulary a controller board exchanges with a coin mechanism, and a useful reality check on how much of this machine is standardized hardware messaging.
