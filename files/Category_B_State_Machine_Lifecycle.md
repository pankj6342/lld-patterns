# Category B — State-Machine / Lifecycle Objects (Enriched)

**Analogy:** A traffic light — always in exactly one state, and behavior is delegated entirely to whichever state is current.

**Common skeleton:** see the main Problem Bank doc — a `State` interface (or transition table) driven `Context` object.

---

## 1. Vending Machine / Coffee Machine — Easy

**Problem Statement**
Design a vending machine that accepts coins/notes, lets a user select a product, dispenses it if in stock and payment is sufficient, returns change, and cleanly handles error paths: insufficient funds, out-of-stock selection, selecting before inserting money, and cancel/refund.

**Entities / Classes**
- `Product` — id, price, quantity
- `Inventory` — map of product → quantity
- `VendingMachineState` (interface) — `insertMoney()`, `selectProduct()`, `dispense()`, `cancel()`
- Concrete states: `IdleState`, `HasMoneyState`, `DispensingState`, `OutOfStockState`
- `VendingMachine` (context) — currentState, balance, inventory

**Sample Solution (Pseudocode)**
```
interface VendingMachineState:
    insertMoney(machine, amount)
    selectProduct(machine, productId)
    dispense(machine)
    cancel(machine)

class IdleState implements VendingMachineState:
    insertMoney(machine, amount):
        machine.balance += amount
        machine.setState(HasMoneyState)
    selectProduct(machine, productId): raise InsertMoneyFirst
    dispense(machine): raise InsertMoneyFirst
    cancel(machine): noop

class HasMoneyState implements VendingMachineState:
    selectProduct(machine, productId):
        product = machine.inventory.get(productId)
        if product.quantity == 0: raise OutOfStock
        if machine.balance < product.price: raise InsufficientFunds
        machine.selectedProduct = product
        machine.setState(DispensingState)
    cancel(machine):
        machine.refund(machine.balance); machine.balance = 0; machine.setState(IdleState)

class DispensingState implements VendingMachineState:
    dispense(machine):
        machine.inventory.decrement(machine.selectedProduct)
        change = machine.balance - machine.selectedProduct.price
        machine.dispenseChange(change)
        machine.balance = 0
        machine.setState(IdleState)

class VendingMachine:
    method setState(state): currentState = state
    // insertMoney/selectProduct/dispense/cancel all delegate to currentState
```

**Common Follow-Up Questions**
- How would you support multiple payment methods (card, mobile pay) alongside cash?
- How would you handle the selected product going out of stock mid-transaction (race with another buyer)?
- How would you guarantee a refund/cancel path is always reachable, even mid-dispense failure?
- How would you add fault detection for a stuck dispenser motor?

---

## 2. Traffic Light Controller — Easy

**Problem Statement**
Design a traffic light system for an intersection: each light cycles Red → Green → Yellow → Red on a timer, and the design should support coordinating multiple lights at one intersection (so opposing directions are never both green) and, as an extension, syncing multiple intersections.

**Entities / Classes**
- `TrafficLightState` (interface) — `next()`, `durationSeconds()`
- Concrete states: `RedState`, `GreenState`, `YellowState`
- `TrafficLight` (context) — currentState, direction
- `Intersection` — list of `TrafficLight`s, coordination rule (which directions are green together)

**Sample Solution (Pseudocode)**
```
interface TrafficLightState:
    next() -> TrafficLightState
    durationSeconds() -> int

class RedState implements TrafficLightState:
    next(): return GreenState
    durationSeconds(): return RED_DURATION

class TrafficLight:
    currentState: TrafficLightState = RedState

    method tick():                         // called by a scheduler every second
        timeInState += 1
        if timeInState >= currentState.durationSeconds():
            currentState = currentState.next()
            timeInState = 0

class Intersection:
    lights: List<TrafficLight>             // configured so opposing pairs share a phase
    method tick(): for light in lights: light.tick()
```

**Common Follow-Up Questions**
- How would you add pedestrian crossing signals synchronized with vehicle lights?
- How would you make the cycle adaptive based on live traffic sensor data instead of a fixed timer?
- How would you coordinate a "green wave" across a sequence of intersections on one street?
- How would you implement emergency-vehicle preemption (force green on one approach)?

---

## 3. ATM System — Medium

**Problem Statement**
Design an ATM: a user inserts a card, enters a PIN, and can check balance, withdraw cash (in available denominations), or deposit. The machine tracks its own state (idle → card inserted → PIN validated → transaction selected → dispensing) and must handle insufficient account funds and insufficient cash-in-machine scenarios.

**Entities / Classes**
- `Card`, `Account` — balance
- `ATMState` (interface) — `insertCard()`, `enterPin()`, `selectTransaction()`, `ejectCard()`
- Concrete states: `IdleState`, `CardInsertedState`, `AuthenticatedState`, `DispensingState`
- `CashInventory` — count per denomination
- `ATM` (context) — currentState, cashInventory, sessionAccount

**Sample Solution (Pseudocode)**
```
class AuthenticatedState implements ATMState:
    selectTransaction(atm, type, amount):
        if type == WITHDRAW:
            if atm.sessionAccount.balance < amount: raise InsufficientFunds
            denominationPlan = atm.cashInventory.computeBreakdown(amount)
            if denominationPlan is null: raise InsufficientCashInMachine
            atm.setState(DispensingState)
            atm.dispense(denominationPlan)
            atm.sessionAccount.balance -= amount
            atm.cashInventory.deduct(denominationPlan)
            atm.setState(IdleState)

class CashInventory:
    method computeBreakdown(amount) -> Map<denomination, count>:
        // greedy from largest denomination down; return null if amount can't be made exactly
        remaining = amount
        plan = {}
        for denom in sortedDescending(availableDenominations):
            count = min(remaining // denom, this.count[denom])
            if count > 0: plan[denom] = count; remaining -= count * denom
        return plan if remaining == 0 else null
```

**Common Follow-Up Questions**
- How would you compute the optimal denomination breakdown, and what happens when a greedy approach can't make exact change?
- How would you handle the machine running critically low on one denomination?
- How would you guarantee a withdrawal is never double-processed if the ATM crashes mid-dispense (idempotency, similar to the Payment Processor)?
- If this were actually a shared bank-side service behind many physical ATMs, how would you make account balance updates thread-safe?

---

## 4. Ride/Trip Status Lifecycle — Medium

**Problem Statement**
Design the state machine governing a single ride-hailing trip: Requested → Driver Assigned → In Progress → Completed, with Cancelled reachable from most non-terminal states. Fare is calculated only once the trip completes, using a pluggable pricing strategy.

**Entities / Classes**
- `Trip` — id, rider, driver, pickupLocation, dropoffLocation, state, fare
- `TripState` (enum or State pattern) — REQUESTED, DRIVER_ASSIGNED, IN_PROGRESS, COMPLETED, CANCELLED
- `PricingStrategy` (interface) — `calculateFare(trip)`

**Sample Solution (Pseudocode)**
```
class Trip:
    state: TripState = REQUESTED

    method assignDriver(driver):
        if state != REQUESTED: raise InvalidTransition
        this.driver = driver
        state = DRIVER_ASSIGNED

    method start():
        if state != DRIVER_ASSIGNED: raise InvalidTransition
        state = IN_PROGRESS

    method complete(pricingStrategy):
        if state != IN_PROGRESS: raise InvalidTransition
        fare = pricingStrategy.calculateFare(this)
        state = COMPLETED

    method cancel():
        if state == COMPLETED: raise CannotCancelCompletedTrip
        state = CANCELLED
```

**Common Follow-Up Questions**
- How would you handle a driver cancelling after being assigned — does the trip go back to REQUESTED for reassignment?
- How would you recalculate fare if the actual route deviates from the estimate mid-trip?
- How would you guard against invalid transitions being triggered by out-of-order or duplicate events (e.g., a "complete" event arriving twice)?
- How would you connect this to a driver-matching/allocation system (tying into Category A)?
