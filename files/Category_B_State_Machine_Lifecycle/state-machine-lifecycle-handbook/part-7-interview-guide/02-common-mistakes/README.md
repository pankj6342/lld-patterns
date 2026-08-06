# Common Mistakes

> Nine recurring wrong turns in state-machine design, each traced from the concrete decision that caused it to the specific production failure it produces.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [State](../../part-2-domain-model/03-state/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md), [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
**Used by:** [Follow-up Questions](../03-follow-up-questions/README.md), [Interview Checklist](../05-interview-checklist/README.md)

## Core Idea

Each mistake below is a *decision*, not a coding slip — a defensible-sounding choice made at a specific branch of the [decision tree](../01-decision-tree/README.md) that produces a predictable class of incident. They are ordered by how often they appear in interviews, and each is stated in the same shape: the decision, what breaks, and the correction.

## Concept

### 1. Boolean flag soup instead of an explicit State

**The decision.** The `Order` table grows `is_paid`, `is_shipped`, `is_cancelled`, `is_refunded` — each added by a different engineer in a different sprint, each individually reasonable.

**What breaks.** Four booleans describe sixteen combinations, of which perhaps five are legal. Nobody ever enumerated the other eleven, so nothing prevents `is_shipped = true AND is_cancelled = true`. That row exists in production right now in more systems than anyone would like, and it produces a shipped order the finance system reports as cancelled. Worse, there is no single place to ask "what is legal from here", because legality is a predicate over a product of flags rather than a lookup on one value.

```mermaid
stateDiagram-v2
    state "Flag soup: 16 combinations, 5 legal" as SOUP {
        [*] --> F0000 : create
        F0000 --> F1000 : setPaid [flag write, no Guard]
        F1000 --> F1100 : setShipped [flag write, no Guard]
        F1000 --> F1010 : setCancelled [flag write, no Guard]
        F1100 --> F1110 : setCancelled [nothing forbids this]
        F1110 --> F1111 : setRefunded [shipped AND cancelled AND refunded]
    }
    note right of SOUP
        F1110 is impossible in the domain
        and perfectly representable in the schema.
        No Guard exists because there is
        no Transition to attach one to.
    end note
```

**The correction.** One `status` column, a `CHECK` constraint listing the legal values, and the flags demoted to derived data or deleted. The rule from [Part I](../../part-1-foundations/09-glossary-and-decision-framework/README.md) is worth memorizing: a boolean beside `status` is forbidden if it appears in any Guard, because such a flag is an undiscovered State multiplying the space invisibly.

### 2. Silently ignoring an Invalid Transition

**The decision.** The service reads `if (order.getStatus() == PAID) { ship(order); }` and returns `200 OK` regardless, on the reasoning that a no-op is harmless.

**What breaks.** The caller believes the shipment was requested. Nothing was requested. This is the mistake with the longest detection latency in the entire book: the symptom appears weeks later as inventory that was never released, revenue that was never captured, or an order that sits in `PAID` forever while the warehouse waits for an instruction it was never sent. In an event-driven variant the failure is worse, because the consumer acks the message and the Trigger is gone.

**The correction.** An [Invalid Transition](../../part-1-foundations/06-guards-and-invariants/README.md) is rejected with a typed error carrying the current Status, the attempted Trigger, and a retryable flag — `422` when the move is permanently impossible from that State, `409` when it may become legal, and a genuine `200` only when the Transition was already applied with the same idempotency key. The three cases must be distinguishable by the caller; a bare `200` collapses all three into "something happened, probably."

### 3. A Guard that trusts the caller's view of the current State

**The decision.** The API accepts the caller's belief about where the Context is — `PATCH /orders/42 {"fromStatus": "PAID", "toStatus": "SHIPPED"}` — and the Guard validates against `fromStatus` from the request body.

**What breaks.** The Guard is now evaluating a claim, not a fact. Between the caller's read and its write the Order may have been cancelled; the Guard passes because the caller still believes it is `PAID`, and the cancelled order ships. The same defect appears in a subtler form when the Guard reads the current Status but the write is unconditional:

```java
// WRONG — the Guard's fact is stale by the time the UPDATE lands.
Order order = repo.findById(id).orElseThrow();
if (order.getStatus() == PAID) {          // read
    order.setStatus(SHIPPED);             // decide
    repo.save(order);                     // write — unconditional
}
```

Two concurrent requests both read `PAID`, both pass the Guard, and both write. The insight [Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md) insists on is not "a write is lost" — it is that *a forbidden Transition committed*, because the Guard's premise expired between evaluation and application.

**The correction.** The Guard re-checks the current State as part of the write, not before it. Either a conditional update, or optimistic locking on `version`:

```java
int rows = orders.applyTransition(id, /* expected */ "PAID", /* to */ "SHIPPED", expectedVersion);
if (rows == 0) {
    throw new ConcurrentTransitionException(id, Trigger.SHIP, expectedVersion);
}
```

A caller-supplied `fromStatus` is acceptable only as an *additional* precondition (an `If-Match` style check that fails fast), never as the Guard's source of truth.

### 4. Conflating State with Status

**The decision.** The customer-facing label and the internal State are the same value, so `AWAITING_CARRIER_PICKUP`, `IN_TRANSIT_TO_HUB`, and `OUT_FOR_DELIVERY` all appear in the API response and on the customer's page.

**What breaks.** Two directions, both painful. Adding an internal State — splitting `IN_TRANSIT_TO_HUB` into two operational phases — becomes a customer-visible change requiring client updates, so it doesn't happen and operational detail gets crammed into a JSONB blob instead. And renaming a customer-facing label for a marketing decision becomes a database migration plus a `CHECK` constraint change plus a backfill of the Transition Log.

**The correction.** Internal **State** and external **Status** are separate mappings, and the mapping is many-to-one. Three internal States project to one customer-visible "Shipped". The projection lives in a presentation-layer function, not in the column:

```java
static String customerStatus(OrderState state) {
    return switch (state) {
        case AWAITING_CARRIER_PICKUP, IN_TRANSIT_TO_HUB, OUT_FOR_DELIVERY -> "SHIPPED";
        case DELIVERED -> "DELIVERED";
        case CANCELLED, REFUNDED -> "CLOSED";
        case PLACED, PAYMENT_AUTHORIZED, FULFILLING -> "PROCESSING";
    };
}
```

The exhaustive `switch` over a sealed set is the point: adding a State forces the mapping decision at compile time rather than leaking a raw enum name to a customer.

### 5. Missing idempotency on transition endpoints

**The decision.** `POST /machines/7/dispense` applies the Transition and fires the Action. Retries are the client's problem.

**What breaks.** The first mobile-network timeout produces two dispenses, or two charges, or two cancellation-fee captures. The Transition itself may be harmless to repeat — `DISPENSING → IDLE` twice lands in `IDLE` either way — but the Action is not, and *State idempotence is not Action idempotence*. This is why "the Transition is naturally idempotent" is an incomplete answer.

There is a second-order version of this mistake that catches strong candidates: after adding a dedup table, the retry is answered from the stored result and *never reaches the Action* — so a crash between commit and Action dispatch produces a silently lost Action that no retry will ever recover. [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) works this through in full.

**The correction.** An idempotency key on the Trigger, scoped `(context_id, idempotency_key)`, with the dedup row inserted inside the Transition's transaction, plus an outbox row for every externally visible Action carrying a key derived from the Trigger's key. Both halves are required; neither substitutes for the other.

### 6. A full State-pattern class hierarchy where a transition table would do

**The decision.** A twenty-two-State document approval workflow gets twenty-two classes implementing a `DocumentState` interface, each with eleven methods, most of which throw.

**What breaks.** The interesting question at that size is not polymorphism, it is *inspectability*: "which Transitions are legal from `PENDING_LEGAL_REVIEW`?" needs to be answerable at runtime for an API response, and answering it requires adding a method to twenty-two classes. Reviewing a topology change means diffing twenty-two files. And a workflow whose topology is configured by non-engineers cannot be expressed in classes at all, because the topology is deployed code.

The mirror-image mistake also exists: a transition table for a six-State vending machine whose States carry genuinely different data (`Dispensing` holds a selected product and a change plan; `Idle` holds nothing) forces that data into a shared blob and loses compile-time exhaustiveness.

**The correction.** Choose by counting, per the position in [State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md): transition table as the default for backend lifecycles, the hybrid (topology as data, per-State data as a sealed interface) once States carry different fields, the State pattern for small behavior-heavy device controllers, and a framework only when hierarchy, parallelism, durable cross-service orchestration, or runtime configurability is a stated requirement.

### 7. Shared Context ownership without a concurrency answer

**The decision.** The matching service writes `trips.status = 'DRIVER_ASSIGNED'`; the rider service writes `trips.status = 'CANCELLED'`. Both are "just updating the trip."

**What breaks.** Two writers on one column with no coordination. Optimistic locking *detects* the collision but resolves nothing, because there is no rule for which write should win — and the two services will disagree about the rule. The observable failure is a driver dispatched to a cancelled trip, or a cancellation silently overwritten by an assignment that arrived 40 ms later.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestRide [noActiveTripForRider]
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    Requested --> Cancelled : cancel [requesterIsRider]
    DriverAssigned --> Cancelled : cancel [requesterIsRider]
    Cancelled --> [*]
    DriverAssigned --> [*]
    note right of Requested
        Two writers race here.
        Correct: Trip service is the ONLY
        writer of trips.status. Matching
        emits driverMatched as an event;
        the Trip service interprets it
        into the assignDriver Trigger.
    end note
```

**The correction.** Exactly one named writer per Context, always. Every other service emits events, and the owning service's intake layer interprets those events into Triggers — see [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md). Readers accept staleness explicitly rather than reading and writing back.

### 8. Modelling counters and retries as States

**The decision.** PIN attempts become `PIN_ATTEMPT_1`, `PIN_ATTEMPT_2`, `PIN_ATTEMPT_3`. Dunning becomes `DUNNING_RETRY_1` through `DUNNING_RETRY_4`.

**What breaks.** The State set stops being finite in any useful sense: changing the retry limit from three to five is a schema migration, a `CHECK` constraint change, and five new rows in every transition table. Every edge that applies to "any attempt State" must be duplicated N times, and the Nth copy is the one someone forgets — which is how an abort path works from attempts 1 and 2 and silently fails from attempt 3.

**The correction.** One `Authenticating` State, an `attempts` column on the Context, and two Guarded Transitions on the same Trigger: `enterPin [pinInvalid && attempts < 3]` as a self-loop, and `enterPin [attempts >= 3]` to `CardRetained`. The count is data; the *threshold* is a Guard.

### 9. No intermediate State for a long, externally visible Action

**The decision.** `AUTHENTICATED → IDLE` on `withdraw`, with the cash dispense happening somewhere inside that Transition.

**What breaks.** The window between "debited the account" and "dispensed the cash" has no name, so a crash inside it is invisible. The Context is in `IDLE`, the ledger says debited, the customer has no money, and there is no query that finds the affected rows. The incident is discovered by the customer, which is the definition of an unmonitored failure.

**The correction.** Name the window: `AUTHENTICATED → DISPENSING → IDLE`, with a `transition_deadline_at` column set on entry to `DISPENSING`. Now "which Contexts are stuck mid-dispense?" is a one-line indexed query, and the reaper described in [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) can probe the dispenser by the original derived idempotency key and resolve forward, compensate, or escalate. The general rule: every Transition with two irreversible effects gets an intermediate State between them.

## Model / Design

The nine mistakes map cleanly onto the causal chain, which is why walking the chain catches them:

| Chain link | Mistake it prevents |
|---|---|
| State | 1 (flag soup), 4 (State/Status conflation), 8 (counters as States) |
| Transition | 6 (wrong representation for the machine's size and shape) |
| Guard | 3 (Guard trusting a caller-supplied or stale current State) |
| Trigger / Event | 8 (retry Triggers modelled as State progression) |
| Action / Side Effect | 5 (Action fired without idempotency), 9 (unnamed in-flight window) |
| Invalid Transition Handling | 2 (silent no-op returning 200) |
| Persistence & Recovery | 7 (two writers), 9 (undetectable crash window) |

Every mistake is a link skipped, and every link skipped is a specific, nameable incident. That correspondence is the practical reason to narrate the chain rather than jump to a diagram.

## Tradeoffs

| Mistake | The seductive argument for it | Why it loses |
|---|---|---|
| Flag soup | Each flag is a one-line migration; a single `status` column needs a design conversation | The design conversation happens anyway, three years later, as a data-cleanup project |
| Silent no-op | Idempotent-looking, never throws, no error handling needed | Callers cannot distinguish "done" from "did nothing"; detection latency is weeks |
| Caller-supplied current State | Removes a read; feels RESTful | Turns the Guard into a validation of a claim, permitting the exact Transition it exists to forbid |
| State = Status | One concept, one column, no mapping code | Every internal refactor becomes a public API change, so internal refactors stop happening |
| No idempotency | "The Transition is naturally idempotent" | True of the State, false of the Action; the first network timeout charges twice |
| State-pattern everywhere | Compile-time exhaustiveness, clean OO | At 20+ States the valuable property is inspectability, which classes do not provide |
| Shared ownership | Both services "own the trip" | Detection without a resolution rule is not concurrency control |
| Counters as States | Every State is explicit and diagrammable | The State set becomes unbounded and shared edges get duplicated N times |
| No intermediate State | Fewer States, simpler diagram | The most expensive failure mode in the system becomes unqueryable |

## Interview Angle

- The flag-soup question is usually posed as an existing schema to critique. The expected move is to count the combinations (2^n) against the legal ones and name a specific impossible row that the schema permits.
- "What do you return if someone cancels an already-shipped order?" tests mistake 2. `200` fails, `500` fails, and "we ignore it" fails hardest. `422` with the current Status and the attempted Trigger passes.
- Mistake 3 is probed by writing the read-check-write code and asking "two requests, same instant." The pass condition is identifying that *both Guards pass and a forbidden Transition commits* — not merely that an update is lost.
- Volunteering the State/Status distinction when designing the API response is a strong unprompted signal, because it shows the candidate has had to rename a customer-facing label at some point.
- On mistake 5, the deep probe is the second-order version: "your dedup table works — now the process dies after commit but before the charge. What happens on retry?" The answer is the outbox; candidates who reach it unprompted are demonstrating that idempotency and recovery are one design.
- Mistake 6 is often baited directly: "would you use the State pattern here?" for a 20-State workflow. Naming inspectability as the property that matters at that size, and the runtime-legal-transitions API as the concrete test, is the senior answer.
- Mistake 8 is the fastest one to catch and the fastest to demonstrate judgment on, because the fix — a counter column plus a threshold Guard — is one sentence.

## Key Takeaways

- A boolean beside `status` that appears in any Guard is an undiscovered State; n flags admit 2^n combinations and nobody has enumerated the illegal ones.
- An Invalid Transition is rejected with a typed error, never absorbed into a `200`. The three responses — 422 permanent, 409 retryable, 200 idempotent replay — must be distinguishable by the caller.
- A Guard must re-check the current State as part of the write. Trusting a caller-supplied `fromStatus`, or reading before an unconditional write, permits exactly the Transition the Guard forbids.
- State is internal and richer; Status is the projected external label, many-to-one. Fusing them makes every internal refactor a public API change.
- Idempotent State is not idempotent Action. A dedup row inside the transaction plus an outbox row per external Action are both required.
- Choose the representation by counting States and by whether States carry different data — not by preference. Twenty-two classes lose to one table; one table loses to a sealed hybrid when States carry different fields.
- One writer per Context, always. Optimistic locking detects a second writer and resolves nothing.
- Counters are columns and thresholds are Guards; retry attempts modelled as States make the State set unbounded and duplicate every shared edge.
- Every Transition with two irreversible effects needs an intermediate State between them, or its crash window is unqueryable.
- Next: [Follow-up Questions](../03-follow-up-questions/README.md) covers the escalations interviewers reach for once the base model survives these nine.
