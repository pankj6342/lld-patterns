# State Pattern

> How does behavior become a property of the current State instead of a branch in every method?

**Depends on:** [State](../../part-2-domain-model/03-state/README.md), [Transition](../../part-2-domain-model/04-transition/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Action](../../part-2-domain-model/07-action/README.md), [State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)
**Used by:** [Strategy Pattern](../02-strategy-pattern/README.md), [Template Method Pattern](../03-template-method-pattern/README.md), [Factory Pattern](../07-factory-pattern/README.md), [Visitor Pattern](../09-visitor-pattern/README.md)

## Core Idea

The State pattern moves the question "what is allowed right now?" out of conditional logic scattered across the Context's methods and into a set of objects, one per State, each of which answers that question only for itself. The Context stops deciding and starts delegating. The payoff is not elegance — it is that adding a State becomes a new class rather than an edit to every existing method, and that the compiler, rather than a code reviewer, notices when a Trigger has no defined handling in some State.

## Concept

### The problem: the status ladder

Every stateful system starts the same way. A `status` enum, and a method per Trigger that begins by asking what the status is.

```java
public void selectProduct(String productId) {
    if (status == Status.IDLE) {
        throw new IllegalStateException("insert money first");
    } else if (status == Status.HAS_MONEY) {
        // ... the actual logic
    } else if (status == Status.DISPENSING) {
        throw new IllegalStateException("busy");
    } else if (status == Status.OUT_OF_SERVICE) {
        throw new IllegalStateException("out of service");
    }
    // and if a new status is added tomorrow, this silently falls through
}
```

This works, and for a three-State machine with two Triggers it is the correct amount of engineering. It degrades in a specific, predictable way. The machine's behavior is a matrix of *States × Triggers*, and the status ladder stores that matrix **column-major**: each method contains one column (all States for one Trigger). But the unit of change in a real system is almost always a **row** — "we are adding a `MAINTENANCE` State", "the `AWAITING_REFUND` State behaves differently for everything." A row-shaped change against a column-major layout means touching every method, and the failure mode when a case is missed is not a compile error but a silent fall-through that leaves the Context in a State that is now reachable but unhandled.

Three secondary symptoms follow. Guard logic for one State leaks into methods that also serve four other States, so no single place describes what `HAS_MONEY` means. Entry and exit Actions ([Action](../../part-2-domain-model/07-action/README.md)) get duplicated at every assignment site of `status`. And the set of legal Transitions exists only implicitly, distributed across `if` branches, so nobody can answer "can this go from `DISPENSING` to `CANCELLED`?" without reading the whole class.

### The pattern: one class per State, behavior by delegation

The State pattern transposes the matrix. Each State becomes an object implementing a common interface whose methods are the Triggers. The Context holds a reference to exactly one such object and forwards every Trigger to it. A Transition is an assignment of a new State object into the Context, performed by the State that decided the move.

```mermaid
classDiagram
    class VendingMachine {
        -VendingMachineState currentState
        -Money balance
        -Inventory inventory
        +insertMoney(Money)
        +selectProduct(String)
        +dispense()
        +cancel()
        ~transitionTo(VendingMachineState)
    }
    class VendingMachineState {
        <<sealed interface>>
        +insertMoney(VendingMachine, Money)
        +selectProduct(VendingMachine, String)
        +dispense(VendingMachine)
        +cancel(VendingMachine)
        +status() Status
    }
    VendingMachine --> VendingMachineState : delegates every Trigger
    VendingMachineState <|.. Idle
    VendingMachineState <|.. HasMoney
    VendingMachineState <|.. Dispensing
    VendingMachineState <|.. OutOfService
```

The structural claim is narrow and worth stating precisely: **the Context knows the interface, never the implementations.** `VendingMachine.selectProduct` contains no conditional on the current State. It cannot, because it has no way to ask which State it holds beyond calling a method on it. That constraint is the whole pattern; everything else is consequence.

### The lifecycle the pattern encodes

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> HasMoney : insertMoney [amount > 0]
    HasMoney --> HasMoney : insertMoney [amount > 0]
    HasMoney --> Dispensing : selectProduct [inStock and balance >= price]
    HasMoney --> Idle : cancel
    Dispensing --> Idle : dispense [dispenserHealthy]
    Dispensing --> OutOfService : dispense [dispenserJammed]
    Idle --> OutOfService : reportFault
    OutOfService --> Idle : serviceComplete [restocked]
```

Read this diagram against the class diagram above and the correspondence is exact: every node is a class, every labelled edge is a `transitionTo` call inside that class, every bracketed Guard is a condition evaluated inside the method named by the Trigger. This one-to-one correspondence between the diagram and the code is the practical reason the pattern earns its keep — a reviewer can check the implementation against the specification node by node, which is impossible with a status ladder.

### Where the State object's data lives

Two variants, and the choice matters more than most treatments admit.

**Stateless State objects.** The State carries no data; all mutable data (`balance`, `selectedProduct`, `sessionAccount`) lives on the Context, and States are singletons. This is the classic formulation, it costs no allocation, and it works when every State needs the same fields.

**Data-carrying State objects.** The State is a record holding exactly the data that is meaningful *in* that State. `Idle` has no fields. `HasMoney` has a `balance`. `Dispensing` has a `selectedProduct` and a `changeDue`. This is strictly better modelling, because it makes illegal data configurations unrepresentable: with stateless States, a `VendingMachine` in `Idle` still has a `selectedProduct` field that some code path may read, and nothing prevents a non-null value from surviving a Transition. With data-carrying States, `Idle` simply has no such field.

Data-carrying States are the reason Java 21's sealed interfaces plus records changed the ergonomics of this pattern. The classic objection — "one class per State is a lot of ceremony" — evaporates when a State is a one-line record.

### Two shapes of the pattern: pushing versus returning

Who performs the Transition? Two options.

In the **push** shape, the State mutates the Context: `machine.transitionTo(new HasMoney(newBalance))`. This is the GoF formulation. It is convenient, and it is why the pattern is often criticized as giving States too much authority over the Context.

In the **return** shape, a Trigger handler is a pure function returning the next State (or a rejection), and the Context — or, better, a single transition executor — applies it. This shape is what makes the safety pipeline of [Template Method Pattern](../03-template-method-pattern/README.md) possible: if States mutate the Context directly, there is no single place to persist, log, and publish. If States merely *compute* the next State, exactly one code path performs the effects.

For anything persisted, the return shape wins. The push shape is acceptable for in-memory machines — a game character, an embedded controller — where there is no persistence or [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md) to coordinate.

## Model / Design

The ATM seed problem exercises the pattern harder than the vending machine because its States carry genuinely different data: `CardInserted` knows a card but no account; `Authenticated` knows an account and a remaining-attempts count is no longer relevant; `Dispensing` knows a denomination plan.

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> CardInserted : insertCard [cardReadable and not blocked]
    CardInserted --> Authenticated : enterPin [pinCorrect]
    CardInserted --> CardInserted : enterPin [not pinCorrect and attempts < 3]
    CardInserted --> CardRetained : enterPin [not pinCorrect and attempts == 3]
    CardInserted --> Idle : ejectCard
    Authenticated --> Dispensing : withdraw [sufficientBalance and cashPlanExists]
    Authenticated --> Authenticated : checkBalance
    Authenticated --> Idle : ejectCard
    Dispensing --> Authenticated : cashTaken
    Dispensing --> OutOfService : dispenseFailed
    CardRetained --> [*]
    OutOfService --> Idle : serviceComplete
```

`CardRetained` is a [Terminal State](../../part-2-domain-model/08-terminal-state/README.md) for the *session* Context, not for the ATM device — a distinction the pattern makes visible because the session and the device are two Contexts with two State sets, a point developed in [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md).

Note the self-Transitions `CardInserted --> CardInserted : enterPin [not pinCorrect and attempts < 3]`. In the data-carrying formulation this is not a no-op: it produces a *new* `CardInserted` record with an incremented attempt count. Self-Transitions that mutate State data are the case where stateless State singletons force the data back onto the Context and lose the modelling benefit.

## Code

The sealed interface declares the closed set of States. `permits` is the machine-readable version of the state diagram's node list.

```java
package com.handbook.statemachine.atm;

public sealed interface AtmState
        permits AtmState.Idle, AtmState.CardInserted, AtmState.Authenticated,
                AtmState.Dispensing, AtmState.CardRetained, AtmState.OutOfService {

    record Idle() implements AtmState { }
    record CardInserted(CardId cardId, int failedAttempts) implements AtmState { }
    record Authenticated(CardId cardId, AccountId accountId) implements AtmState { }
    record Dispensing(AccountId accountId, Money amount, DenominationPlan plan) implements AtmState { }
    record CardRetained(CardId cardId, String reason) implements AtmState { }
    record OutOfService(String faultCode) implements AtmState { }

    /** The persisted Status label for this State — see the Database section. */
    default Status status() {
        return switch (this) {
            case Idle i -> Status.IDLE;
            case CardInserted c -> Status.CARD_INSERTED;
            case Authenticated a -> Status.AUTHENTICATED;
            case Dispensing d -> Status.DISPENSING;
            case CardRetained r -> Status.CARD_RETAINED;
            case OutOfService o -> Status.OUT_OF_SERVICE;
        };
    }
}
```

The `switch` is exhaustive with no `default`. Adding a seventh State to `permits` makes this method fail to compile — which is precisely the guarantee the status ladder could not give.

Triggers are modelled as their own sealed set, so a Transition is a total function `(AtmState, AtmTrigger) -> TransitionOutcome`.

```java
public sealed interface AtmTrigger {
    record InsertCard(CardId cardId) implements AtmTrigger { }
    record EnterPin(String pin) implements AtmTrigger { }
    record Withdraw(Money amount) implements AtmTrigger { }
    record CheckBalance() implements AtmTrigger { }
    record EjectCard() implements AtmTrigger { }
    record CashTaken() implements AtmTrigger { }
}

public sealed interface TransitionOutcome {
    /** Guard passed: here is the next State and the Actions to run. */
    record Accepted(AtmState next, List<Action> actions) implements TransitionOutcome { }
    /** Guard failed or Trigger not legal in this State — an Invalid Transition. */
    record Rejected(String code, String message) implements TransitionOutcome { }
}
```

The decision logic — the pattern's core — is a nested exhaustive switch. Java 21 record patterns let the outer switch bind the State's data and the inner switch bind the Trigger's, so each arm reads as one row of the state diagram.

```java
@Component
public class AtmTransitionRules {

    private final PinVerifier pinVerifier;
    private final CashInventory cashInventory;
    private final AccountQuery accounts;

    public AtmTransitionRules(PinVerifier pinVerifier, CashInventory cashInventory,
                              AccountQuery accounts) {
        this.pinVerifier = pinVerifier;
        this.cashInventory = cashInventory;
        this.accounts = accounts;
    }

    public TransitionOutcome apply(AtmState current, AtmTrigger trigger) {
        return switch (current) {
            case AtmState.Idle ignored -> switch (trigger) {
                case AtmTrigger.InsertCard(CardId id) ->
                        new Accepted(new AtmState.CardInserted(id, 0), List.of(Action.log("card read")));
                default -> reject("TRIGGER_NOT_ALLOWED_IN_IDLE", trigger);
            };

            case AtmState.CardInserted(CardId id, int attempts) -> switch (trigger) {
                case AtmTrigger.EnterPin(String pin) -> {
                    if (pinVerifier.matches(id, pin)) {
                        yield new Accepted(
                                new AtmState.Authenticated(id, accounts.accountFor(id)),
                                List.of(Action.log("authenticated")));
                    }
                    yield attempts + 1 >= 3
                            ? new Accepted(new AtmState.CardRetained(id, "PIN_RETRY_EXCEEDED"),
                                           List.of(Action.retainCard(id), Action.notifyFraudOps(id)))
                            : new Accepted(new AtmState.CardInserted(id, attempts + 1),
                                           List.of(Action.log("pin retry " + (attempts + 1))));
                }
                case AtmTrigger.EjectCard ignored ->
                        new Accepted(new AtmState.Idle(), List.of(Action.ejectCard(id)));
                default -> reject("PIN_REQUIRED", trigger);
            };

            case AtmState.Authenticated(CardId id, AccountId acct) -> switch (trigger) {
                case AtmTrigger.Withdraw(Money amount) -> {
                    if (accounts.availableBalance(acct).isLessThan(amount)) {
                        yield new Rejected("INSUFFICIENT_FUNDS", "account balance too low");
                    }
                    yield cashInventory.planFor(amount)
                            .<TransitionOutcome>map(plan -> new Accepted(
                                    new AtmState.Dispensing(acct, amount, plan),
                                    List.of(Action.holdFunds(acct, amount))))
                            .orElseGet(() -> new Rejected("NO_CASH_PLAN",
                                    "cannot compose amount from available denominations"));
                }
                case AtmTrigger.CheckBalance ignored ->
                        new Accepted(current, List.of(Action.printBalance(acct)));
                case AtmTrigger.EjectCard ignored ->
                        new Accepted(new AtmState.Idle(), List.of(Action.ejectCard(id)));
                default -> reject("TRIGGER_NOT_ALLOWED_WHEN_AUTHENTICATED", trigger);
            };

            case AtmState.Dispensing(AccountId acct, Money amount, DenominationPlan plan) -> switch (trigger) {
                case AtmTrigger.CashTaken ignored -> new Accepted(
                        new AtmState.Authenticated(null, acct),
                        List.of(Action.debit(acct, amount), Action.deductCash(plan)));
                default -> reject("DISPENSE_IN_PROGRESS", trigger);
            };

            // Terminal and fault States accept nothing except explicit service recovery.
            case AtmState.CardRetained ignored -> reject("SESSION_ENDED", trigger);
            case AtmState.OutOfService ignored -> reject("OUT_OF_SERVICE", trigger);
        };
    }

    private static TransitionOutcome reject(String code, AtmTrigger trigger) {
        return new Rejected(code, "trigger " + trigger.getClass().getSimpleName() + " not permitted");
    }
}
```

Two things this shape buys. First, `apply` is a pure function of `(State, Trigger)` plus injected query collaborators — it computes but does not persist, publish, or mutate, which makes it directly unit-testable with no Spring context and makes it composable with the transition pipeline of [Template Method Pattern](../03-template-method-pattern/README.md). Second, an [Invalid Transition](../../part-2-domain-model/04-transition/README.md) is a returned value, not a thrown exception, so the caller decides whether a rejected Transition is a `409 Conflict`, a metric, or an ignored duplicate — the distinction that matters for [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md).

The Context is then almost empty, which is the point.

```java
public final class Atm {
    private AtmState currentState = new AtmState.Idle();
    private long version;

    public AtmState currentState() { return currentState; }

    void applyAccepted(AtmState next) {   // package-private: only the executor calls this
        this.currentState = next;
        this.version++;
    }
}
```

Where the pure-function decomposition is overkill — an in-memory vending machine with no persistence — the classic push shape remains readable and correct:

```java
public sealed interface VendingMachineState permits Idle, HasMoney, Dispensing, OutOfService {
    default void insertMoney(VendingMachine m, Money amount) { throw new InvalidTransitionException("insertMoney", m.status()); }
    default void selectProduct(VendingMachine m, String productId) { throw new InvalidTransitionException("selectProduct", m.status()); }
    default void dispense(VendingMachine m) { throw new InvalidTransitionException("dispense", m.status()); }
    default void cancel(VendingMachine m) { /* cancel is a no-op in most States, by design */ }
}

record Idle() implements VendingMachineState {
    @Override public void insertMoney(VendingMachine m, Money amount) {
        m.addBalance(amount);
        m.transitionTo(new HasMoney());
    }
}
```

Note the deliberate use of interface `default` methods that throw. This is the idiom that makes "every unhandled Trigger in every State is an explicit rejection" a one-line guarantee — but it is also the idiom that *removes* exhaustiveness checking, because a new State inherits the defaults and compiles fine. The tradeoff is direct: `default`-throwing methods trade compile-time completeness for brevity. Use them for machines with many States and few interesting Trigger/State combinations; use exhaustive switches when completeness matters more than line count.

## Database

The in-memory State object is richer than its persisted label, so the schema stores the `status` plus the fields that State's data requires. Per the naming convention the column is `status`, never `state`.

```sql
CREATE TABLE atm_sessions (
    id              UUID        PRIMARY KEY,
    atm_id          UUID        NOT NULL REFERENCES atms(id),
    status          VARCHAR(32) NOT NULL,
    card_id         VARCHAR(64),
    account_id      UUID,
    failed_attempts SMALLINT    NOT NULL DEFAULT 0,
    dispense_amount NUMERIC(12,2),
    fault_code      VARCHAR(32),
    version         BIGINT      NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT atm_sessions_status_chk CHECK (status IN
        ('IDLE','CARD_INSERTED','AUTHENTICATED','DISPENSING','CARD_RETAINED','OUT_OF_SERVICE')),

    -- The State object's shape, enforced in the database: data that is meaningless
    -- in a Status must be NULL there.
    CONSTRAINT atm_sessions_shape_chk CHECK (
        (status = 'IDLE'          AND card_id IS NULL AND account_id IS NULL AND dispense_amount IS NULL)
     OR (status = 'CARD_INSERTED' AND card_id IS NOT NULL AND account_id IS NULL)
     OR (status = 'AUTHENTICATED' AND account_id IS NOT NULL AND dispense_amount IS NULL)
     OR (status = 'DISPENSING'    AND account_id IS NOT NULL AND dispense_amount IS NOT NULL)
     OR (status = 'CARD_RETAINED' AND card_id IS NOT NULL)
     OR (status = 'OUT_OF_SERVICE' AND fault_code IS NOT NULL)
    )
);

CREATE INDEX idx_atm_sessions_active ON atm_sessions (atm_id, status)
    WHERE status NOT IN ('CARD_RETAINED');
```

The `atm_sessions_shape_chk` constraint is the database projection of the sealed interface: a data-carrying State makes illegal field combinations unrepresentable in memory, and this constraint extends the same guarantee to rows written by migrations, scripts, and other services. Reconstructing the `AtmState` object from this row is the subject of [Factory Pattern](../07-factory-pattern/README.md).

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Behavior dispatch | `switch`/`if` on a status enum | One class per State | Ladder up to ~3 States and ~2 Triggers; State pattern beyond that |
| State data | All fields on the Context | Data-carrying State records | Data-carrying — it makes illegal field combinations unrepresentable |
| Who mutates | State pushes into the Context | State returns next State, executor applies | Return shape for anything persisted; push shape for in-memory machines |
| Unhandled Trigger | Interface `default` that throws | Exhaustive `switch` with no `default` | Exhaustive switch when the State set will grow; defaults when it is stable and wide |
| Invalid Transition signalling | Throw `InvalidTransitionException` | Return a `Rejected` outcome | Return a value at the domain layer, translate to an exception or HTTP status at the boundary |
| State object lifetime | Singleton per State | New instance per Transition | Records are cheap; per-Transition instances, and singletons only for genuinely field-less States |

### Where not to use it

- **Two States and one Trigger.** `boolean active` with an `if` is the right design. The State pattern's overhead is real and buys nothing here.
- **State that is not behavioral.** If `status` is only a reporting label and no code branches on it, there is no behavior to encapsulate. This is the Status-not-State case from the terminology table, and wrapping it in classes produces ceremony with no dispatch.
- **Transition tables that are configured, not coded.** When the legal Transition set must be editable by non-engineers at runtime (a configurable workflow engine), a data-driven transition table beats compiled State classes. The comparison is made in full in [State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md).
- **Highly dynamic State sets.** If States are created per tenant, `permits` cannot enumerate them, and the sealed-interface advantage disappears.

## Interview Angle

- The signal being tested is whether the candidate reaches for one class per State without prompting when the interviewer says "the behavior depends on which state it's in." Writing the status ladder first and refactoring later is acceptable; never noticing the ladder is not.
- The strongest available answer to "why not just an enum?" is the matrix-transposition argument: the enum ladder stores *States × Triggers* column-major while changes arrive row-shaped. That framing is more convincing than "it's cleaner."
- Volunteering that a State object can carry State-specific data — `Dispensing` holding the denomination plan — separates candidates who have used the pattern from candidates who have read about it.
- A common wrong answer is letting each State object hold a reference to the Context as a field. That makes State objects non-shareable, non-serializable, and impossible to test in isolation. Pass the Context as a method parameter, or better, return the next State.
- Expect the follow-up "where do you put the persistence and the audit write?" The answer must not be "in each State class" — it is the single transition executor of [Template Method Pattern](../03-template-method-pattern/README.md).

## Key Takeaways

- The status ladder stores the *States × Triggers* matrix column-major; the State pattern transposes it so that adding a State is a new class rather than an edit to every method.
- The defining constraint is that the Context knows only the State interface and contains zero conditionals on the current State.
- Data-carrying State records (Java 21 sealed interface + records) are the superior formulation: fields that are meaningless in a State simply do not exist there.
- An exhaustive `switch` over a sealed State set converts "we forgot to handle the new State" from a production incident into a compile error.
- Prefer States that *return* the next State over States that mutate the Context — it is what allows one pipeline to own persistence, logging, and Action dispatch.
- Enforce the State object's shape in the database too, with a `CHECK` constraint tying each `status` value to the fields that may be non-null.
