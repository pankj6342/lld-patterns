# ATM System

> Two Contexts, one hierarchy, and a physical Action that cannot be rolled back: what it takes for a withdrawal to be applied exactly once when the machine can lose power between the debit and the cash.

**Depends on:** [Part II — Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Part III — Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md), [Part IV — Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md), [Part V — State Pattern](../../part-5-design-patterns/01-state-pattern/README.md)
**Used by:** [Order Lifecycle (E-Commerce)](../05-order-lifecycle-ecommerce/README.md)

## Core Idea

The ATM's hierarchical State model is already built: [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md) derived the `SessionActive` composite, its entry and exit obligations, its resolution order, and its `status`/`substatus` persistence, and that chapter is the reference for all of it. This chapter takes that machine as given and does what a case study must: separates the device Context from the withdrawal Context, works the PIN-retry Guard and the denomination algorithm properly, and confronts the one problem that makes ATMs genuinely hard — cash leaving the machine is an Action with no compensating Action.

## Concept

### The device and the withdrawal are two Contexts

[Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md) ends by noting that the ATM case study models `Withdrawal` as a separate aggregate rather than as a third level of nesting. That decision is the backbone of this chapter, so it is worth stating the reasons rather than inheriting them silently.

A withdrawal has an identity a customer, an auditor, and a regulator would each name — a transaction reference that appears on a statement. It outlives the session: the session ends when the card is ejected, but the withdrawal may still be unreconciled hours later. It has a different owner: the session is owned by the machine, and the money movement is owned by the bank's core ledger. And it needs its own `version` and its own [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md), because "what happened to transaction 8841" must be answerable without reconstructing which physical machine session it belonged to.

```mermaid
flowchart TD
    subgraph EDGE["ATM (device Context)"]
        D1["status/substatus:<br/>IDLE, SESSION_ACTIVE.*,<br/>CARD_RETAINED, OUT_OF_SERVICE"]
        D2["CashInventory:<br/>count per denomination"]
    end
    subgraph TXN["Withdrawal (transaction Context)"]
        W1["status: INITIATED, AUTHORIZED,<br/>DISPENSING, COMPLETED,<br/>REVERSED, DISPUTED"]
    end
    subgraph CORE["Bank core (account Context)"]
        A1["Account: balance,<br/>available balance, holds"]
    end
    D1 -->|"creates one per withdrawal Trigger"| W1
    W1 -->|"authorization hold, then debit"| A1
    W1 -->|"denomination plan, then deduct"| D2
    A1 -.->|"balance, limits — Guard input"| W1
```

Three Contexts, three lifecycles, three owners. The device owns whether it can physically dispense. The withdrawal owns whether this particular money movement happened. The account owns the balance. Merging any two of them is the source of the classic ATM bugs: merging withdrawal into the session makes crash recovery impossible, and merging the account into the withdrawal makes concurrent withdrawals from the same account unserializable.

### The withdrawal lifecycle

```mermaid
stateDiagram-v2
    [*] --> Initiated : requestWithdrawal [sessionAuthenticated && amountWithinPerTxnLimit]

    Initiated --> Authorized : authorize [sufficientAvailableBalance && withinDailyLimit && !cardBlocked] / placeHold
    Initiated --> Declined : authorize [insufficientFunds or dailyLimitExceeded or cardBlocked] / recordDecline
    Initiated --> Declined : authorizeTimeout [noCoreResponseWithin 15s] / recordDecline

    Authorized --> Dispensing : beginDispense [denominationPlanExists && shutterHealthy] / reserveNotes, armTimer(dispenseTimeout 45s)
    Authorized --> Reversed : cancelBeforeDispense / releaseHold
    Authorized --> Reversed : planUnavailable [!denominationPlanExists] / releaseHold, recordCashOut

    Dispensing --> Completed : notesPresented [countMatchesPlan] / debitAccount, consumeNotes, printReceipt
    Dispensing --> PartiallyDispensed : notesPresented [countLessThanPlan] / debitActualAmount, flagForBalancing
    Dispensing --> Unknown : dispenseTimeout [noPresentEvent] / retainHold, flagForBalancing
    Dispensing --> Reversed : dispenseFailed [shutterJammedBeforePresent] / releaseHold, returnNotesToPurgeBin

    Unknown --> Completed : balancingConfirmed [cashCountShort] / debitAccount
    Unknown --> Reversed : balancingConfirmed [cashCountFull] / releaseHold
    Unknown --> Disputed : balancingInconclusive [countAmbiguous] / openDisputeCase

    PartiallyDispensed --> Completed : balancingConfirmed [actualAmountVerified]
    Disputed --> Completed : disputeResolved [inFavourOfBank]
    Disputed --> Reversed : disputeResolved [inFavourOfCustomer] / creditCustomer

    Completed --> [*]
    Reversed --> [*]
    Declined --> [*]
```

`Unknown` is the State that separates a real ATM design from a textbook one. When the machine is told to dispense ₹5,000 and then loses power, nobody — not the machine, not the host, not the customer — knows whether cash left the slot. There is no Guard that can determine it, because the fact is physical and the evidence was in volatile memory. `Unknown` is the honest representation of that, and it is exited not by a Trigger from the machine but by the *end-of-day cash balancing process*: the cassette is counted, and the count settles whether the money left. That is a Transition whose Trigger arrives hours later from a different system entirely.

Designs that lack `Unknown` are forced to guess. Guessing "completed" debits customers who got nothing. Guessing "reversed" gives away money. Both are wrong, and the wrongness is unbounded because it happens on every power event across a fleet.

`PartiallyDispensed` is its milder cousin: the note counter says 8 notes were presented when the plan called for 10, because two jammed and went to the purge bin. The customer must be debited for 8 notes' worth, which means `debitActualAmount` rather than `debitAccount`, and the discrepancy is flagged for balancing. Any design in which the debit amount is fixed before dispensing and cannot be revised down has this bug.

`Declined` is a [Terminal State](../../part-2-domain-model/08-terminal-state/README.md) and a normal outcome, not an error. It has a row, a Transition Log, and a reason code, because "why was I declined" is a support question that gets asked constantly and cannot be answered from a discarded exception.

### PIN retry: an attempt counter as State data, and where it must live

The seed model increments an attempt count and retains the card at three. The machine shape is a self-Transition carrying data, exactly as [State Pattern](../../part-5-design-patterns/01-state-pattern/README.md) describes:

```mermaid
stateDiagram-v2
    state SessionActive {
        [*] --> CardInserted
        CardInserted --> CardInserted : enterPin [!pinValid && attempts + 1 < maxAttempts] / incrementAttempts, promptRetry
        CardInserted --> Authenticated : enterPin [pinValid] / resetAttempts, loadAccounts
    }
    SessionActive --> CardRetained : enterPin [!pinValid && attempts + 1 >= maxAttempts] / blockCard, retainCard, notifyFraudSystem
    CardRetained --> [*]
```

Two design points hide behind that simple shape, and both are about *where the counter lives*.

**The counter belongs to the card, not to the session.** If `attempts` lives only in the session's State data, a fraudster gets three attempts, ejects the card, reinserts it, and gets three more — indefinitely, and at any machine in the country. The authoritative counter is `failed_pin_attempts` on the card record in the bank's core, and the session's copy is a display convenience. This is an ownership question, and it is the same one [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md) answers generally: the counter belongs wherever the invariant it protects is enforced, which is the card, globally.

**The Guard is `attempts + 1 >= maxAttempts`, not `attempts >= maxAttempts`.** The increment logically happens as part of the failed attempt, so the Guard must reason about the count *after* this attempt. Writing it the other way gives four attempts instead of three — an off-by-one that is trivially wrong and depressingly common, and it is visible in the diagram only because the Guard is written out.

There is a third element real systems have and textbook ones omit: the counter is reset by a successful PIN entry, and it is *also* reset by a time-based unlock policy so a customer who mistyped twice yesterday is not one mistake from a retained card today. That is a decay rule, and it is expressed as part of the Guard's input (`attemptsWithinWindow`) rather than as a separate State.

### The denomination breakdown: greedy is wrong, and knowing why matters

The seed pseudocode is greedy from the largest denomination down, returning null if the amount cannot be made exactly. Greedy is fast, simple, and produces a wrong answer for realistic cassette configurations.

Concretely: the machine holds one ₹500 note and five ₹100 notes, and the customer asks for ₹700. Greedy takes the ₹500, needs ₹200, takes two ₹100s, and succeeds — fine. Now the machine holds one ₹500 and one ₹100, and the customer asks for ₹600: greedy succeeds. But with denominations of ₹500 and ₹200 and a request for ₹600, greedy takes the ₹500, cannot make ₹100 from ₹200 notes, and reports failure — while 3 × ₹200 is a perfectly good plan. Greedy fails whenever the denomination set is not canonical, and Indian and European cassette configurations routinely are not.

The correct formulation is a bounded coin-change problem: minimize the note count subject to per-denomination availability. The amounts are small and the denomination set has at most five or six members, so dynamic programming over the amount in units of the smallest denomination is trivially fast.

```java
package com.handbook.statemachine.atm;

/** Bounded coin change: fewest notes, respecting per-cassette availability. */
public final class DenominationPlanner {

    public Optional<DenominationPlan> plan(int amountMinor, Map<Integer, Integer> available) {
        int unit = available.keySet().stream().reduce(DenominationPlanner::gcd).orElseThrow();
        if (amountMinor % unit != 0) return Optional.empty();       // not expressible at all

        int n = amountMinor / unit;
        int[] best = new int[n + 1];                                 // fewest notes for each subtotal
        int[] pick = new int[n + 1];                                 // denomination chosen at each step
        Arrays.fill(best, Integer.MAX_VALUE);
        best[0] = 0;

        // Bounded knapsack: iterate denominations outermost so per-cassette limits hold.
        for (var entry : available.entrySet()) {
            int denomUnits = entry.getKey() / unit;
            int count = entry.getValue();
            int[] next = best.clone();
            int[] nextPick = pick.clone();
            for (int used = 1; used <= count; used++) {
                for (int subtotal = n; subtotal >= denomUnits; subtotal--) {
                    if (best[subtotal - denomUnits] == Integer.MAX_VALUE) continue;
                    int candidate = best[subtotal - denomUnits] + 1;
                    if (candidate < next[subtotal]) {
                        next[subtotal] = candidate;
                        nextPick[subtotal] = entry.getKey();
                    }
                }
                best = next.clone();
                pick = nextPick.clone();
            }
        }
        if (best[n] == Integer.MAX_VALUE) return Optional.empty();
        return Optional.of(reconstruct(n, unit, pick));
    }

    private static int gcd(int a, int b) { return b == 0 ? a : gcd(b, a % b); }
}
```

Minimizing note count is the default objective, and it is not the only sensible one. Real ATMs also want to *preserve small denominations*, because a machine that has spent all its ₹100 notes on early customers cannot serve ₹1,300 later even while holding plenty of ₹500s. That is an objective function change — minimize notes, then prefer to consume the denomination with the highest ratio of holdings to expected demand — and it is exactly the kind of policy that belongs behind a [Strategy](../../part-5-design-patterns/02-strategy-pattern/README.md) interface rather than inlined:

```java
public interface DenominationStrategy {
    Optional<DenominationPlan> plan(int amountMinor, CashInventory inventory);
}
// FewestNotesStrategy — default, minimizes customer note count
// PreserveSmallNotesStrategy — protects low denominations for later customers
// EvenWearStrategy — balances cassette depletion so refill visits are predictable
```

The result of planning is a Guard input, not an Action output. `beginDispense` carries the Guard `[denominationPlanExists]`, and if no plan exists the withdrawal goes to `Reversed` with a `recordCashOut` Action that tells the fleet system this machine can no longer serve that amount class. Discovering the shortfall after the account is debited is the failure mode; planning before the Transition is what prevents it.

### Insufficient cash in the machine: three distinct conditions

"Not enough cash" is three separate conditions with three responses, and collapsing them produces a machine that either refuses valid withdrawals or accepts impossible ones.

| Condition | Guard | Response |
|---|---|---|
| Total cash below the requested amount | `totalAvailable < amount` | Decline with `CASH_UNAVAILABLE`; suggest a lower amount |
| Total is sufficient but no exact plan exists | `plan.isEmpty()` | Decline with `AMOUNT_NOT_DISPENSABLE`; suggest the nearest dispensable amount |
| A denomination is critically low | `count(denom) < threshold` | Still serve, but emit a replenishment Trigger to the fleet system |
| Cash below the operational floor | `totalAvailable < floor` | Take the machine out of service for withdrawals; deposits and balance enquiries continue |

The last row is the one that shows fleet thinking. A machine with ₹400 left should stop offering withdrawals — every attempt fails, generating support calls — while continuing to serve the transactions it can. That is not `OUT_OF_SERVICE`; it is a capability restriction, and the cleanest expression is a Guard on `requestWithdrawal` reading the machine's cash State, not a new State on the device. The device's State set stays small; its *capabilities* are computed.

Suggesting the nearest dispensable amount is a small feature with a large effect on abandonment, and it comes free from the planner: search downward from the requested amount in units of the smallest denomination until a plan exists.

### Idempotent withdrawal: the key, and what it protects

A withdrawal request travels from the machine to the host over a link that can time out. The machine retries. Without an idempotency key, the retry authorizes and debits a second time. The mechanism is exactly the one in [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md), and the ATM has a genuinely good natural key available: the machine's own sequential transaction number, which is durable in the machine's flash and monotonic per machine.

```
idempotencyKey = (atmId, machineSequenceNumber)
```

That key is generated by the machine — the owner of the intent — before the first attempt, and every retry reuses it. This satisfies the rule that the key must be created upstream of the retry boundary; a key generated by the host on receipt would change on each retry and dedup nothing.

```mermaid
sequenceDiagram
    autonumber
    participant ATM as ATM (device)
    participant H as Withdrawal service
    participant DB as PostgreSQL
    participant CORE as Core ledger

    ATM->>H: withdraw(amount=5000, key=ATM07:000841)
    H->>DB: BEGIN
    H->>DB: INSERT withdrawal_idempotency (atm_id, seq) — UNIQUE claim
    H->>DB: INSERT withdrawals (status='INITIATED', idempotency_key)
    H->>DB: COMMIT
    H->>CORE: placeHold(account, 5000, ref=withdrawalId)
    CORE-->>H: hold placed
    H->>DB: status INITIATED -> AUTHORIZED, version 0 -> 1
    H--xATM: response lost (link timeout)

    ATM->>H: withdraw(amount=5000, key=ATM07:000841)  [retry]
    H->>DB: INSERT idempotency -> unique violation
    H->>DB: SELECT withdrawal WHERE key = 'ATM07:000841'
    H-->>ATM: 200 {withdrawalId, status: AUTHORIZED, plan}
    Note over CORE: placeHold NOT called again.<br/>One hold, one withdrawal.
```

The authorization *hold* rather than an immediate debit is what makes the whole thing tractable. A hold reduces available balance without moving money, so the customer cannot overdraw by racing two machines, and releasing a hold is a clean compensating Action. The debit happens only on `notesPresented`, when the cash has physically left. Placing the debit before the dispense would mean a jam requires a *refund*, which is a second money movement subject to its own failures; holding first means a jam requires only a release, which is local to the ledger and cannot fail in a way that costs the customer money.

### Recovery after a crash mid-dispense

This is the case [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) exists for, and the ATM is its sharpest instance because the uncertain Action is physical.

```mermaid
sequenceDiagram
    autonumber
    participant ATM as ATM device
    participant FLASH as Local flash journal
    participant H as Withdrawal service
    participant CORE as Core ledger
    participant BAL as End-of-day balancing

    H->>ATM: dispense(plan=[5x1000])
    ATM->>FLASH: journal: DISPENSE_STARTED wid=8841
    ATM->>ATM: shutter opens, notes moving
    Note over ATM: POWER LOSS
    Note over H: withdrawal row is DISPENSING,<br/>hold placed, no debit

    H->>H: dispenseTimeout fires (45s, durable timer)
    H->>H: DISPENSING -> UNKNOWN / retainHold, flagForBalancing

    ATM->>FLASH: power restored — read journal
    FLASH-->>ATM: DISPENSE_STARTED wid=8841, no completion record
    ATM->>H: reportIndeterminate(wid=8841, noteCounterAtBoot=?)
    Note over ATM: device goes to OUT_OF_SERVICE —<br/>it cannot trust its own cash count

    BAL->>ATM: cassette removed and counted
    BAL->>H: balancingConfirmed(wid=8841, cashShortBy=5000)
    H->>CORE: debitAccount(5000)
    H->>H: UNKNOWN -> COMPLETED
```

Four properties make this recovery correct, and each is a general rule.

The withdrawal row is written to `DISPENSING` *before* the physical Action begins, so a crash leaves durable evidence that the Action may have run. A row still in `AUTHORIZED` after a crash is unambiguously safe to reverse; a row in `DISPENSING` is not. The State is the boundary marker.

The timer that moves `DISPENSING → Unknown` is a durable timer in the host, not a JVM timer in the machine, because the machine is the thing that died. This is the general principle: **the watchdog must not live in the component it watches.**

The device takes itself out of service after an indeterminate dispense, because its cash count is now untrustworthy, and a machine dispensing from a cash inventory it has miscounted will start reporting plan-available for plans it cannot fulfil. Taking a machine offline is cheap; dispensing wrong amounts is not.

Resolution comes from physical reconciliation, and the machine does not attempt to infer it. The temptation to read the note counter at boot and decide is strong and wrong: the counter may have incremented for notes that reached the purge bin rather than the customer.

### Thread safety for a shared account balance

The seed's final follow-up asks how balance updates stay safe when many machines sit behind one bank-side service. The answer is not `synchronized`, and it is worth being explicit about why: two service instances behind a load balancer share no monitor, so a JVM lock protects nothing. The contention is on a database row, and it must be resolved there.

Three mechanisms, and they solve different problems:

```sql
-- 1. Conditional UPDATE: the Guard is the WHERE clause. Atomic, no lock held across a round trip.
UPDATE accounts
   SET hold_total_minor = hold_total_minor + $2,
       version = version + 1
 WHERE id = $1
   AND balance_minor - hold_total_minor >= $2      -- the sufficient-funds Guard
   AND version = $3;
-- 0 rows: either insufficient available balance, or a concurrent modification.

-- 2. Row lock for a read-decide-write that cannot be expressed as one predicate
--    (e.g. daily-limit aggregation across today's withdrawals).
BEGIN;
SELECT balance_minor, hold_total_minor FROM accounts WHERE id = $1 FOR UPDATE;
SELECT coalesce(sum(amount_minor), 0) FROM withdrawals
 WHERE account_id = $1 AND status IN ('AUTHORIZED','DISPENSING','COMPLETED')
   AND created_at >= date_trunc('day', now());
-- decide, then write
COMMIT;

-- 3. Ledger-append instead of balance-mutate: no contention on a balance at all.
INSERT INTO ledger_entries (account_id, amount_minor, entry_type, reference_id)
VALUES ($1, -$2, 'ATM_WITHDRAWAL', $3);
-- balance becomes a materialized aggregate, refreshed or maintained by trigger.
```

The conditional `UPDATE` is the default and handles the overwhelming majority of cases: it makes the Guard atomic with the write, which is the single most important idea in [Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md). `FOR UPDATE` is needed only when the decision requires an aggregate that cannot be squeezed into a predicate — the daily-limit check being the real example, since it sums other rows. The append-only ledger is how banks actually do it, and it converts a write-contention problem into a read-aggregation problem, which is the right trade at scale but a much larger design commitment.

Lock ordering deserves one sentence because it is where deadlocks come from: a withdrawal touches the account row and the ATM's cash inventory row, and every code path must acquire them in the same order (account, then inventory). A single transfer path that locks inventory first will deadlock against the withdrawal path under load, intermittently, in production only.

## Model / Design

```mermaid
classDiagram
    class Atm {
        +UUID id
        +String locationCode
        +Status status
        +String substatus
        +long version
        +UUID currentSessionId
        +boolean withdrawalsEnabled
        +apply(AtmTrigger) TransitionResult
    }
    class Session {
        +UUID id
        +UUID atmId
        +String cardToken
        +int pinAttempts
        +UUID accountId
        +Instant expiresAt
    }
    class Withdrawal {
        +UUID id
        +UUID atmId
        +UUID sessionId
        +UUID accountId
        +int amountMinor
        +int actualDispensedMinor
        +Status status
        +long version
        +String idempotencyKey
        +JSONB denominationPlan
    }
    class CashInventory {
        +UUID atmId
        +int denomination
        +int noteCount
        +int reservedCount
        +long version
    }
    class Account {
        +UUID id
        +long balanceMinor
        +long holdTotalMinor
        +long version
        +long availableMinor()
    }
    class Card {
        +String token
        +UUID accountId
        +int failedPinAttempts
        +boolean blocked
        +Instant lastFailedAt
    }
    Atm "1" --> "0..1" Session
    Atm "1" --> "*" CashInventory
    Session "1" --> "*" Withdrawal
    Withdrawal "*" --> "1" Account
    Card "*" --> "1" Account
```

`CashInventory` is one row per denomination per machine with its own `version`, not a JSONB blob on the ATM row. The reason is contention granularity: reserving ₹1,000 notes should not conflict with a concurrent replenishment of the ₹100 cassette. This is the same reasoning that puts `slots` in their own table in [Vending Machine](../01-vending-machine/README.md) — the unit of concurrent modification determines the unit of storage.

### Happy path

```mermaid
sequenceDiagram
    autonumber
    participant U as Customer
    participant A as ATM device
    participant S as SessionService
    participant W as WithdrawalService
    participant CORE as Core ledger
    participant LOG as Transition Log

    U->>A: insert card
    A->>S: insertCard(cardToken)
    S->>LOG: IDLE -> SESSION_ACTIVE.CARD_INSERTED
    Note over S: composite entry Action: captureCard,<br/>arm sessionTimeout(30s)

    U->>A: PIN
    A->>S: enterPin(pinBlock)
    S->>CORE: verifyPin(cardToken, pinBlock)
    CORE-->>S: valid; failedAttempts reset to 0
    S->>LOG: CARD_INSERTED -> AUTHENTICATED
    Note over S: intra-group move: parent timer keeps running,<br/>card NOT ejected

    U->>A: withdraw ₹5,000
    A->>W: requestWithdrawal(5000, key=ATM07:000841)
    W->>W: Guard [amount <= perTxnLimit] -> pass
    W->>LOG: (Withdrawal) -> INITIATED
    W->>CORE: authorize: available >= 5000, dailyLimit ok
    CORE-->>W: hold placed (conditional UPDATE, 1 row)
    W->>LOG: INITIATED -> AUTHORIZED

    W->>W: DenominationPlanner.plan(5000, inventory) -> [5 x 1000]
    W->>W: Guard [denominationPlanExists && shutterHealthy] -> pass
    W->>LOG: AUTHORIZED -> DISPENSING
    Note over W: reserveNotes (conditional UPDATE on cash_inventory),<br/>arm durable dispenseTimeout(45s)
    W->>A: dispense([5 x 1000])
    A->>A: shutter presents notes
    A->>W: notesPresented(count=5)
    W->>CORE: debitAccount(5000), releaseHold
    W->>W: consumeNotes, cancel dispenseTimeout
    W->>LOG: DISPENSING -> COMPLETED
    W->>S: transactionComplete
    S->>LOG: AUTHENTICATED -> IDLE (composite exit: ejectCard)
```

The three logs come from three Contexts, and reading them together is how an incident is reconstructed. Note that `AUTHENTICATED → DISPENSING` on the device side and `AUTHORIZED → DISPENSING` on the withdrawal side are different Transitions of different Contexts that happen to share a name — which is precisely why the Transition Log carries `context_type`.

## Code

The withdrawal transition function, showing the Guard cluster and the exhaustive switch:

```java
package com.handbook.statemachine.atm;

public sealed interface WithdrawalState
        permits WithdrawalState.Initiated, WithdrawalState.Authorized, WithdrawalState.Dispensing,
                WithdrawalState.Completed, WithdrawalState.PartiallyDispensed,
                WithdrawalState.Unknown, WithdrawalState.Reversed,
                WithdrawalState.Declined, WithdrawalState.Disputed {

    record Initiated(UUID accountId, int amountMinor) implements WithdrawalState { }
    record Authorized(UUID accountId, int amountMinor, String holdRef) implements WithdrawalState { }
    record Dispensing(UUID accountId, int amountMinor, DenominationPlan plan,
                      String holdRef, Instant startedAt) implements WithdrawalState { }
    record Completed(int debitedMinor, Instant settledAt) implements WithdrawalState { }
    record PartiallyDispensed(int presentedMinor, int plannedMinor) implements WithdrawalState { }
    record Unknown(int amountMinor, String holdRef, Instant lastKnownAt) implements WithdrawalState { }
    record Reversed(String reason) implements WithdrawalState { }
    record Declined(String reasonCode) implements WithdrawalState { }
    record Disputed(UUID caseId, int amountMinor) implements WithdrawalState { }

    default boolean terminal() {
        return this instanceof Completed || this instanceof Reversed || this instanceof Declined;
    }

    /** Money is at risk: these States must never be abandoned by the sweeper. */
    default boolean requiresSettlement() {
        return this instanceof Dispensing || this instanceof Unknown
            || this instanceof PartiallyDispensed || this instanceof Disputed;
    }
}
```

```java
@Component
public class WithdrawalTransitionFunction {

    private final DenominationStrategy denominations;

    public TransitionResult apply(WithdrawalState current, WithdrawalTrigger trigger,
                                  WithdrawalView view) {
        return switch (current) {
            case WithdrawalState.Initiated s   -> fromInitiated(s, trigger, view);
            case WithdrawalState.Authorized s  -> fromAuthorized(s, trigger, view);
            case WithdrawalState.Dispensing s  -> fromDispensing(s, trigger, view);
            case WithdrawalState.Unknown s     -> fromUnknown(s, trigger, view);
            case WithdrawalState.PartiallyDispensed s -> fromPartial(s, trigger, view);
            case WithdrawalState.Disputed s    -> fromDisputed(s, trigger, view);
            // Terminal States reject everything; a replayed Trigger is discarded upstream
            // by the idempotency layer, never handled here.
            case WithdrawalState.Completed s  -> new Rejected("TERMINAL", "Withdrawal already settled");
            case WithdrawalState.Reversed s   -> new Rejected("TERMINAL", "Withdrawal already reversed");
            case WithdrawalState.Declined s   -> new Rejected("TERMINAL", "Withdrawal was declined");
        };
    }

    private TransitionResult fromAuthorized(WithdrawalState.Authorized s,
                                            WithdrawalTrigger t, WithdrawalView view) {
        return switch (t) {
            case WithdrawalTrigger.BeginDispense bd -> {
                var plan = denominations.plan(s.amountMinor(), view.cashInventory());
                if (plan.isEmpty()) {
                    yield new Applied(new WithdrawalState.Reversed("AMOUNT_NOT_DISPENSABLE"),
                            List.of(ActionSpec.of("releaseHold", s.holdRef()),
                                    ActionSpec.of("recordCashOut", s.amountMinor()),
                                    ActionSpec.of("suggestNearestDispensable",
                                                  view.nearestDispensable(s.amountMinor()))));
                }
                if (!view.shutterHealthy()) {
                    yield new Applied(new WithdrawalState.Reversed("DEVICE_UNHEALTHY"),
                            List.of(ActionSpec.of("releaseHold", s.holdRef()),
                                    ActionSpec.of("takeOutOfService", "SHUTTER")));
                }
                yield new Applied(
                        new WithdrawalState.Dispensing(s.accountId(), s.amountMinor(),
                                                       plan.get(), s.holdRef(), Instant.now()),
                        List.of(ActionSpec.of("reserveNotes", plan.get()),
                                ActionSpec.of("armDurableTimer", "dispenseTimeout",
                                              Duration.ofSeconds(45)),
                                ActionSpec.of("commandDispense", plan.get())));
            }
            case WithdrawalTrigger.CancelBeforeDispense c -> new Applied(
                    new WithdrawalState.Reversed("CUSTOMER_CANCELLED"),
                    List.of(ActionSpec.of("releaseHold", s.holdRef())));
            default -> new Rejected("INVALID_TRANSITION", "Not legal in AUTHORIZED");
        };
    }

    private TransitionResult fromDispensing(WithdrawalState.Dispensing s,
                                            WithdrawalTrigger t, WithdrawalView view) {
        return switch (t) {
            case WithdrawalTrigger.NotesPresented np when np.count() == s.plan().totalNotes() ->
                    new Applied(new WithdrawalState.Completed(s.amountMinor(), Instant.now()),
                            List.of(ActionSpec.of("debitAccount", s.amountMinor()),
                                    ActionSpec.of("releaseHold", s.holdRef()),
                                    ActionSpec.of("consumeNotes", s.plan()),
                                    ActionSpec.of("cancelTimer", "dispenseTimeout"),
                                    ActionSpec.of("printReceipt")));

            case WithdrawalTrigger.NotesPresented np -> {
                int actual = s.plan().valueOfFirstNotes(np.count());
                yield new Applied(new WithdrawalState.PartiallyDispensed(actual, s.amountMinor()),
                        List.of(ActionSpec.of("debitAccount", actual),
                                ActionSpec.of("releaseHold", s.holdRef()),
                                ActionSpec.of("flagForBalancing", "PARTIAL_DISPENSE"),
                                ActionSpec.of("takeOutOfService", "NOTE_JAM")));
            }

            // Absence of evidence, not evidence of absence: hold the money, wait for balancing.
            case WithdrawalTrigger.DispenseTimeout dt -> new Applied(
                    new WithdrawalState.Unknown(s.amountMinor(), s.holdRef(), s.startedAt()),
                    List.of(ActionSpec.of("retainHold", s.holdRef()),
                            ActionSpec.of("flagForBalancing", "INDETERMINATE_DISPENSE"),
                            ActionSpec.of("takeOutOfService", "CASH_COUNT_UNTRUSTED")));

            case WithdrawalTrigger.DispenseFailed df when df.beforePresent() -> new Applied(
                    new WithdrawalState.Reversed("JAM_BEFORE_PRESENT"),
                    List.of(ActionSpec.of("releaseHold", s.holdRef()),
                            ActionSpec.of("returnNotesToPurgeBin", s.plan()),
                            ActionSpec.of("takeOutOfService", "NOTE_JAM")));

            default -> new Rejected("INVALID_TRANSITION", "Not legal while dispensing");
        };
    }
}
```

The distinction between `DispenseFailed(beforePresent=true)` and `DispenseTimeout` is the whole design in miniature. A jam detected *before* the shutter presented notes is positive evidence the customer received nothing, so reversal is safe. Silence is not evidence of anything, so the money stays held and a human process settles it. Treating the two identically is how ATMs give away money.

Note reservation, with the Guard in the predicate so two concurrent withdrawals cannot both reserve the last ₹1,000 notes:

```java
public interface CashInventoryRepository extends Repository<CashInventoryEntity, UUID> {

    @Modifying
    @Query(value = """
        UPDATE cash_inventory
           SET note_count = note_count - :count,
               reserved_count = reserved_count + :count,
               version = version + 1
         WHERE atm_id = :atmId
           AND denomination = :denom
           AND note_count >= :count
        """, nativeQuery = true)
    int reserve(UUID atmId, int denom, int count);
}
```

```java
@Transactional
void reserveNotes(UUID atmId, DenominationPlan plan) {
    // Ascending denomination order, always — consistent lock ordering prevents deadlock
    // between a withdrawal and a replenishment touching the same cassettes.
    for (var line : plan.linesSortedByDenomination()) {
        if (inventory.reserve(atmId, line.denomination(), line.count()) == 0) {
            throw new GuardFailedException("CASH_UNAVAILABLE",
                    "Cassette %d depleted concurrently".formatted(line.denomination()));
        }
    }
}
```

## Database

```sql
CREATE TABLE atms (
    id                  UUID PRIMARY KEY,
    location_code       VARCHAR(32) NOT NULL,
    status              VARCHAR(24) NOT NULL DEFAULT 'IDLE',
    substatus           VARCHAR(24),
    version             BIGINT      NOT NULL DEFAULT 0,
    current_session_id  UUID,
    withdrawals_enabled BOOLEAN     NOT NULL DEFAULT true,
    out_of_service_code VARCHAR(32),
    status_changed_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT atm_status_valid CHECK (status IN
        ('IDLE','SESSION_ACTIVE','CARD_RETAINED','OUT_OF_SERVICE')),
    -- Composite invariant, as derived in Part II Ch 11.
    CONSTRAINT atm_substatus_pairing CHECK ((status = 'SESSION_ACTIVE') = (substatus IS NOT NULL)),
    CONSTRAINT atm_substatus_valid CHECK (substatus IS NULL OR substatus IN
        ('CARD_INSERTED','AUTHENTICATED','SELECTING_ACCOUNT','DISPENSING')),
    CONSTRAINT atm_session_pairing CHECK ((status = 'SESSION_ACTIVE') = (current_session_id IS NOT NULL)),
    CONSTRAINT atm_oos_has_code CHECK ((status = 'OUT_OF_SERVICE') = (out_of_service_code IS NOT NULL))
);

CREATE TABLE withdrawals (
    id                     UUID PRIMARY KEY,
    atm_id                 UUID NOT NULL REFERENCES atms(id),
    session_id             UUID NOT NULL,
    account_id             UUID NOT NULL REFERENCES accounts(id),
    card_token             VARCHAR(64) NOT NULL,
    amount_minor           BIGINT      NOT NULL CHECK (amount_minor > 0),
    dispensed_minor        BIGINT,
    status                 VARCHAR(24) NOT NULL DEFAULT 'INITIATED',
    version                BIGINT      NOT NULL DEFAULT 0,
    idempotency_key        VARCHAR(64) NOT NULL,
    hold_ref               VARCHAR(64),
    denomination_plan      JSONB,
    decline_reason         VARCHAR(40),
    requires_balancing     BOOLEAN     NOT NULL DEFAULT false,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    settled_at             TIMESTAMPTZ,

    CONSTRAINT w_status_valid CHECK (status IN
        ('INITIATED','AUTHORIZED','DISPENSING','COMPLETED','PARTIALLY_DISPENSED',
         'UNKNOWN','REVERSED','DECLINED','DISPUTED')),
    -- The natural idempotency key: one machine, one sequence number, one withdrawal.
    CONSTRAINT w_idempotent UNIQUE (atm_id, idempotency_key),
    CONSTRAINT w_hold_required CHECK (
        status NOT IN ('AUTHORIZED','DISPENSING','UNKNOWN') OR hold_ref IS NOT NULL),
    CONSTRAINT w_plan_required CHECK (status <> 'DISPENSING' OR denomination_plan IS NOT NULL),
    CONSTRAINT w_decline_has_reason CHECK ((status = 'DECLINED') = (decline_reason IS NOT NULL)),
    CONSTRAINT w_dispensed_le_amount CHECK (dispensed_minor IS NULL OR dispensed_minor <= amount_minor),
    -- Indeterminate outcomes must be flagged; a silent UNKNOWN is lost money.
    CONSTRAINT w_unknown_is_flagged CHECK (
        status NOT IN ('UNKNOWN','PARTIALLY_DISPENSED') OR requires_balancing)
);

CREATE TABLE cash_inventory (
    atm_id         UUID    NOT NULL REFERENCES atms(id) ON DELETE CASCADE,
    denomination   INTEGER NOT NULL CHECK (denomination > 0),
    note_count     INTEGER NOT NULL CHECK (note_count >= 0),
    reserved_count INTEGER NOT NULL DEFAULT 0 CHECK (reserved_count >= 0),
    capacity       INTEGER NOT NULL,
    version        BIGINT  NOT NULL DEFAULT 0,
    PRIMARY KEY (atm_id, denomination),
    CONSTRAINT ci_within_capacity CHECK (note_count + reserved_count <= capacity)
);

CREATE TABLE accounts (
    id                UUID   PRIMARY KEY,
    balance_minor     BIGINT NOT NULL,
    hold_total_minor  BIGINT NOT NULL DEFAULT 0 CHECK (hold_total_minor >= 0),
    daily_limit_minor BIGINT NOT NULL,
    version           BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT acct_holds_within_balance CHECK (hold_total_minor <= balance_minor)
);

CREATE TABLE cards (
    token               VARCHAR(64) PRIMARY KEY,
    account_id          UUID    NOT NULL REFERENCES accounts(id),
    -- Authoritative attempt counter: card-scoped and global, not session-scoped.
    failed_pin_attempts INTEGER NOT NULL DEFAULT 0 CHECK (failed_pin_attempts >= 0),
    last_failed_at      TIMESTAMPTZ,
    blocked             BOOLEAN NOT NULL DEFAULT false,
    version             BIGINT  NOT NULL DEFAULT 0,
    CONSTRAINT card_blocked_when_exhausted CHECK (failed_pin_attempts < 3 OR blocked)
);

CREATE INDEX idx_w_needs_balancing ON withdrawals (atm_id, status_changed_at)
    WHERE requires_balancing AND settled_at IS NULL;
CREATE INDEX idx_w_stuck_dispensing ON withdrawals (status_changed_at) WHERE status = 'DISPENSING';
CREATE INDEX idx_w_by_account ON withdrawals (account_id, created_at DESC);
CREATE INDEX idx_ci_low ON cash_inventory (atm_id, note_count) WHERE note_count < 40;
```

`card_blocked_when_exhausted` is the constraint that makes the PIN policy unbypassable. Any code path that increments `failed_pin_attempts` to 3 without setting `blocked` fails at the database, which means the retain-card rule cannot be forgotten by a new caller.

`w_unknown_is_flagged` protects the money. An `UNKNOWN` withdrawal that is not flagged for balancing is a customer's ₹5,000 sitting in a hold that nobody will ever resolve — the constraint makes that row unwritable.

```sql
-- Daily-limit Guard input. Includes in-flight and indeterminate withdrawals on purpose:
-- money that might have left counts against the limit until settled.
SELECT coalesce(sum(amount_minor), 0) AS used_today
  FROM withdrawals
 WHERE account_id = $1
   AND status IN ('AUTHORIZED','DISPENSING','UNKNOWN','PARTIALLY_DISPENSED','COMPLETED')
   AND created_at >= date_trunc('day', now() AT TIME ZONE 'Asia/Kolkata');

-- The balancing worklist: every unresolved money-at-risk withdrawal, oldest first.
SELECT w.id, a.location_code, w.amount_minor, w.status, w.status_changed_at,
       now() - w.status_changed_at AS age
  FROM withdrawals w JOIN atms a ON a.id = w.atm_id
 WHERE w.requires_balancing AND w.settled_at IS NULL
 ORDER BY w.status_changed_at;

-- Cash forecast: which cassette will deplete first, from actual consumption.
SELECT ci.denomination, ci.note_count,
       sum((line.value->>'count')::int) AS consumed_7d,
       ci.note_count / nullif(sum((line.value->>'count')::int) / 7.0, 0) AS days_remaining
  FROM cash_inventory ci
  LEFT JOIN withdrawals w ON w.atm_id = ci.atm_id AND w.status = 'COMPLETED'
                         AND w.created_at > now() - INTERVAL '7 days'
  LEFT JOIN LATERAL jsonb_each(w.denomination_plan) AS line ON
       (line.key)::int = ci.denomination
 WHERE ci.atm_id = $1
 GROUP BY ci.denomination, ci.note_count
 ORDER BY days_remaining NULLS LAST;

-- Machines whose PIN failures spike: a fraud signal, straight from the Transition Log.
SELECT context_id AS atm_id, count(*) AS pin_failures, count(DISTINCT payload->>'cardToken') AS cards
  FROM transition_log
 WHERE context_type = 'ATM' AND trigger = 'EnterPin'
   AND to_status = 'SESSION_ACTIVE.CARD_INSERTED'      -- self-Transition: a failed attempt
   AND occurred_at > now() - INTERVAL '1 hour'
 GROUP BY 1 HAVING count(*) > 20 ORDER BY 2 DESC;
```

The last query is a case where the self-Transition being logged pays off directly. A failed PIN attempt is `CARD_INSERTED → CARD_INSERTED`, and because the machine records self-Transitions rather than treating them as no-ops, card-testing attacks are visible without any additional instrumentation.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Withdrawal representation | a third nesting level under `SessionActive` | a separate `Withdrawal` Context | Separate Context. It has its own identity, outlives the session, and needs its own `version` and log. |
| Money movement order | debit, then dispense | hold, then dispense, then debit | Hold first. Releasing a hold is local and cannot fail; refunding a debit is a second money movement with its own failure modes. |
| Indeterminate dispense | guess completed or reversed | an explicit `Unknown` State settled by cash balancing | `Unknown`. Guessing either way is unbounded loss, on every power event, fleet-wide. |
| Jam handling | one failure edge | distinguish jam-before-present from silence | Distinguish. Before-present is positive evidence of non-delivery; silence is evidence of nothing. |
| Partial dispense | debit the planned amount | debit the actual presented amount and flag | Actual amount. A fixed pre-dispense debit amount cannot be corrected downward. |
| PIN attempt counter | session State data | authoritative on the card, globally | On the card. Session-scoped counters are defeated by reinserting the card. |
| Retry Guard | `attempts >= max` | `attempts + 1 >= max` | The increment is part of this attempt; the other form grants one extra try. |
| Denomination algorithm | greedy largest-first | bounded coin change (DP) | DP. Greedy fails on non-canonical denomination sets, which are common in practice. |
| Planner objective | fewest notes, fixed | Strategy interface | Strategy. Preserving small denominations for later customers is a real, different objective. |
| Insufficient cash | one decline reason | distinguish total-short, not-dispensable, denomination-low, below-floor | Distinguish. Each has a different response, and "nearest dispensable amount" removes most abandonment. |
| Low cash | `OUT_OF_SERVICE` | disable withdrawals only | Capability restriction. Deposits and balance enquiries should keep working. |
| Idempotency key | host-generated on receipt | machine sequence number | Machine's. A key created after the retry boundary dedups nothing. |
| Dispense watchdog | timer inside the machine | durable timer in the host | Host. The watchdog must not live in the component it watches. |
| Cash inventory storage | JSONB on the ATM row | one row per denomination with its own `version` | Per-denomination rows. Contention granularity should match the unit of concurrent modification. |
| Account concurrency | `synchronized` in the service | conditional `UPDATE` with the Guard in the predicate | Conditional `UPDATE`. A JVM monitor protects nothing across two instances. |
| Daily-limit check | conditional `UPDATE` | `SELECT … FOR UPDATE` plus aggregation | Row lock. The check sums other rows and cannot be expressed as a single predicate. |
| Balance storage | mutable balance column | append-only ledger with a materialized balance | Ledger at bank scale; a mutable balance with `version` is correct and much simpler below it. |
| Post-indeterminate device policy | keep serving | take out of service | Out of service. A machine with an untrusted cash count will plan dispenses it cannot fulfil. |

## Interview Angle

- The highest-value question is what happens if the ATM loses power after the shutter opens. Candidates who answer "roll back the transaction" have not registered that cash is not transactional. The `Unknown` State plus resolution by physical cash balancing is the answer, and it generalizes to every irreversible external Action in the book.
- Ask whether to debit before or after dispensing. Hold-then-debit, with the reasoning that a release is a cheap local compensation while a refund is a second money movement, shows the candidate thinks in terms of compensating Actions rather than transactions.
- Ask where the PIN attempt counter lives. Session-scoped is the instinctive answer and is defeated by ejecting and reinserting the card. This is a good, quick probe for whether the candidate reasons about who owns an invariant.
- Ask them to write the retry Guard. `attempts >= 3` versus `attempts + 1 >= 3` decides whether the policy is three attempts or four, and the ones who pause on it are the ones who write correct Guards generally.
- Ask for the denomination algorithm and then hand them a non-canonical denomination set (₹500 and ₹200, request ₹600). Greedy failing there is a concrete, immediate demonstration, and recognizing it as bounded coin change is the expected level for a senior candidate.
- Ask how the machine behaves when it is down to ₹400. "Out of service" is defensible but weaker than restricting withdrawals while continuing balance enquiries and deposits — the difference between States and computed capabilities.
- Ask how a shared bank-side balance stays correct across a thousand machines. `synchronized` is disqualifying; conditional `UPDATE` with the Guard in the `WHERE` clause is the answer, and mentioning consistent lock ordering across account and inventory rows is a strong signal of production experience.

## Key Takeaways

- Split the device, the session, and the withdrawal into separate Contexts. The withdrawal has its own identity, outlives the session, and needs its own `version` and Transition Log; nesting it as a third level makes crash recovery impossible.
- Hold funds before dispensing and debit only after cash is confirmed presented. Releasing a hold is a cheap, local, reliable compensation; refunding a completed debit is not.
- Physical Actions with no compensating Action require an honest `Unknown` State, settled later by an out-of-band process — here, end-of-day cash balancing. Never let the machine guess.
- Positive evidence of failure (a jam before presentation) and absence of evidence (silence) are different Triggers with different Transitions. Conflating them is how money is lost.
- Attempt counters belong to whatever the invariant protects — the card, globally — not to the session, and the retry Guard must account for the current attempt (`attempts + 1 >= max`).
- Denomination breakdown is bounded coin change, not greedy; greedy fails on non-canonical denomination sets. Make the objective a Strategy, because "fewest notes" and "preserve small notes" are both legitimate.
- The watchdog for a physical Action must live outside the component performing it, as a durable timer keyed to an absolute deadline.
- Concurrency on a shared balance is resolved in the database — the Guard inside the `UPDATE` predicate — with `FOR UPDATE` reserved for decisions that need aggregates, and consistent lock ordering across account and cash-inventory rows.
- Next: [Ride and Trip Status Lifecycle](../04-ride-and-trip-status-lifecycle/README.md) moves to a Guard-heavy linear lifecycle where the Triggers arrive as unordered events from two independent mobile clients.

## Further Reading

- ISO 8583 financial-transaction message specification — the reversal and advice message types exist precisely because of the indeterminate-dispense problem this chapter models as an `Unknown` State; reading the message catalogue is a useful confirmation that the design is the industry's.
- XFS (CEN/XFS) Cash Dispenser Module specification — the actual device Trigger vocabulary, including the distinction between notes *dispensed* to the presenter and notes *presented* to the customer, which is where the partial-dispense and purge-bin logic comes from.
