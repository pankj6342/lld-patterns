# Layered Architecture for Stateful Systems

> Where does each part of a Transition live — who turns a request into a Trigger, who decides whether the move is legal, who writes it down, and who tells the outside world?

**Depends on:** [Part I — Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md), [Part I — Triggers vs Actions vs Side Effects](../../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md), [Part I — Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md), [Part II — Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Part II — Context](../../part-2-domain-model/02-context/README.md), [Part II — Transition](../../part-2-domain-model/04-transition/README.md), [Part II — Guard](../../part-2-domain-model/05-guard/README.md), [Part II — Action](../../part-2-domain-model/07-action/README.md), [Part II — Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md)
**Used by:** [State Pattern vs Transition Table vs Framework](../02-state-pattern-vs-transition-table-vs-framework/README.md), [Event-Driven State Transitions](../04-event-driven-state-transitions/README.md), [API Design for Stateful Resources](../05-api-design-for-stateful-resources/README.md), [Concurrency Control for Transitions](../06-concurrency-control-for-transitions/README.md), [Persistence Strategies](../07-persistence-strategies/README.md)

## Core Idea

A Transition is not one operation; it is four operations that happen to run back to back — *interpret the request as a Trigger*, *decide whether the Transition is permitted*, *durably record the new Status*, *let the outside world know*. Each of those has a different failure mode, a different testability profile, and a different transactional requirement, which is exactly why they belong in different layers. Systems that collapse them into one method are the ones where a notification failure rolls back a completed trip, or where a Guard silently depends on the HTTP request object.

## Concept

### The four layers, and why the boundaries fall where they do

```mermaid
flowchart TD
    subgraph L1["1. Command / Intake layer"]
        A["REST controller, queue consumer,<br/>timer poller, device driver"]
        A2["Translates an external request<br/>into a typed Trigger"]
    end
    subgraph L2["2. Transition-evaluation layer"]
        B["Machine definition: find(from, trigger)"]
        B2["Guard evaluation -> permit or reject"]
        B3["Produces a TransitionResult<br/>— decides nothing about I/O"]
    end
    subgraph L3["3. Persistence layer"]
        C["UPDATE context SET status, version"]
        C2["INSERT transition_log row"]
        C3["One ACID transaction"]
    end
    subgraph L4["4. Side-effect / notification layer"]
        D["Actions: notify, charge, dispense,<br/>publish domain event"]
        D2["Runs after commit, retried,<br/>never rolls the Transition back"]
    end
    L1 --> L2 --> L3 --> L4
```

The layer boundaries are chosen by **what must be true for the layer to be correct**:

- The intake layer is correct if it produces a well-formed Trigger with an authenticated actor and a stable identity. It knows about HTTP, JSON, Kafka, and clocks. It knows nothing about which Transitions exist.
- The evaluation layer is correct if, given a Context and a Trigger, it returns the same decision every time. It is pure in the sense that matters: no I/O, no clock reads it did not receive as input, no randomness. This is what makes the business rules of a lifecycle testable without a database.
- The persistence layer is correct if the Context's `status` and its newest Transition Log entry are always consistent with each other — the single transaction boundary established in [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md).
- The side-effect layer is correct if every Action for a committed Transition eventually runs, at least once, and if running twice is not catastrophic.

Those four correctness statements are independent. That independence is the architecture.

### The dependency rule

Dependencies point inward, toward the evaluation layer. The evaluation layer imports nothing from Spring Web, nothing from the repository interfaces, nothing from the notification client. It receives a Context snapshot and a Trigger, and returns a decision object.

```mermaid
flowchart LR
    IN["Intake<br/>(controller, consumer)"] -->|"depends on"| APP["Application service<br/>(orchestrates the 4 steps)"]
    APP -->|"depends on"| EVAL["Transition-evaluation<br/>(definition + Guards)"]
    APP -->|"depends on"| REPO["Repository interface"]
    APP -->|"depends on"| SFX["Action dispatcher interface"]
    REPOIMPL["JPA / JDBC impl"] -.->|"implements"| REPO
    SFXIMPL["Kafka / SMS / motor driver"] -.->|"implements"| SFX
    EVAL -->|"depends on"| DOM["Domain: Context, State,<br/>Trigger, Guard, TransitionResult"]
```

Note that the application service is not a fifth layer of business logic — it is a *sequencer*. It contains no `if (status == ...)`. The moment a conditional on Status appears in the application service, the evaluation layer has been bypassed and the machine definition is no longer the single source of truth about what is legal.

### Why Guards must not do I/O — and what to do when they must

A Guard is a boolean predicate over the Context and the Trigger ([Guard](../../part-2-domain-model/05-guard/README.md)). Many real Guards appear to need external data: "may this Trip start? only if the driver is within 100m of the pickup point"; "may this withdrawal proceed? only if the host says the account balance is sufficient."

The resolution is that the *fact* is fetched by the intake or application layer and passed **into** the evaluation layer as part of the Trigger payload or an explicit `GuardContext`. The Guard then evaluates against a value, not against a network. This is not pedantry; it has three concrete payoffs. Guards become unit-testable with plain values. The set of external facts a Transition depends on becomes explicit and auditable — you can enumerate them. And the fetch happens before the database transaction opens, so a slow remote call does not hold a row lock (a real production pathology, revisited in [Concurrency Control for Transitions](../06-concurrency-control-for-transitions/README.md)).

```mermaid
sequenceDiagram
    participant C as Controller (intake)
    participant S as TripService (application)
    participant F as DriverLocationClient
    participant E as TransitionEngine (evaluation)
    participant R as TripRepository (persistence)
    participant D as ActionDispatcher (side effects)

    C->>S: startTrip(tripId, Trigger START, actor)
    S->>F: currentLocation(driverId)
    F-->>S: LatLng
    Note over S,E: external facts gathered BEFORE the transaction
    S->>R: begin tx; load Trip (id, status, version)
    S->>E: evaluate(trip, trigger, guardFacts)
    E-->>S: Permitted(from=DRIVER_ASSIGNED, to=IN_PROGRESS, actions=[...])
    S->>R: UPDATE trips SET status, version+1 WHERE id AND version
    S->>R: INSERT transition_log
    S->>R: commit
    S->>D: dispatch(actions) — after commit
    D-->>S: accepted (async, retried)
    S-->>C: 200 {status: IN_PROGRESS, version: 4}
```

### Actions belong after the commit, and that is a deliberate consistency choice

Firing an Action inside the transaction is tempting because it looks atomic. It is not: sending an SMS or turning a motor cannot be rolled back, so a transaction that fires the Action and then fails to commit has produced a side effect for a Transition that never happened. The inverse ordering — commit, then fire — can lose the Action if the process dies in between, which is a *recoverable* failure because the committed Transition Log row tells a recovery process exactly which Actions are owed.

Choose the recoverable failure. The mechanism for making "eventually fire, at least once" real is the transactional outbox: the Action intent is written as a row inside the same transaction as the Status change, and a dispatcher drains it afterward. That is the same shape as the timer table in [Timers and Scheduled Transitions](../08-timers-and-scheduled-transitions/README.md), and its failure semantics are worked out fully in [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md).

### Where Invalid Transitions are detected and reported

An Invalid Transition is detected in the evaluation layer and *reported* by the intake layer, and the two must not be merged. The evaluation layer returns a typed rejection — "no Transition from `COMPLETED` on trigger `CANCEL`", or "Guard `DriverNearPickup` failed" — with no knowledge of HTTP. The intake layer maps that rejection onto the protocol it speaks: a `409 Conflict` for REST ([API Design for Stateful Resources](../05-api-design-for-stateful-resources/README.md)), a nack-to-DLQ decision for a queue consumer, a beep and a card ejection for an ATM.

The same rejection therefore produces three different externally visible behaviors without the business rule being written three times.

## Model / Design

The lifecycle used throughout Part III is the Trip, because it exercises every layer: user-initiated Triggers, an event-initiated Trigger, a timer-initiated Trigger, Guards that need external facts, and Actions with real-world consequences.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    Requested --> Cancelled : cancel [actor == rider]
    Requested --> Expired : noDriverTimeout [elapsed > 5min]
    DriverAssigned --> InProgress : startTrip [driverNearPickup]
    DriverAssigned --> Requested : driverCancel [reassignAttempts < 3]
    DriverAssigned --> Cancelled : cancel
    InProgress --> Completed : completeTrip [dropoffConfirmed]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Mapping each element of that diagram onto a layer is the whole point of the chapter:

| Diagram element | Owning layer | Artifact |
|---|---|---|
| Trigger names (`startTrip`, `cancel`) | Intake | Endpoint / consumer / poller that constructs the Trigger |
| Edges (from → to on trigger) | Evaluation | Machine definition lookup |
| Guards in brackets | Evaluation | `Guard` predicates over Context + supplied facts |
| Facts the Guards need (`driverNearPickup`) | Application | Fetched pre-transaction, passed in |
| Node occupancy (`status` column) | Persistence | `trips.status` + `version` |
| Edge traversal record | Persistence | `transition_log` row |
| Consequences (notify rider, start meter) | Side effects | Actions drained from outbox |
| Rejected edges (`cancel` from `Completed`) | Evaluation decides, Intake reports | `InvalidTransitionException` → `409` |

### The request path, end to end

```mermaid
flowchart TD
    R1["POST /trips/{id}/start<br/>Idempotency-Key: k"] --> R2{"Auth + payload valid?"}
    R2 -->|no| E1["400 / 403 — never reaches evaluation"]
    R2 -->|yes| R3["Build Trigger(type=START, triggerId=k, actor)"]
    R3 --> R4["Gather Guard facts (driver location)"]
    R4 --> R5["BEGIN TX; SELECT trip"]
    R5 --> R6{"Duplicate triggerId in log?"}
    R6 -->|yes| E2["Return prior result — Idempotent Transition"]
    R6 -->|no| R7{"Definition has (status, START)?"}
    R7 -->|no| E3["Reject: InvalidTransitionException -> 409"]
    R7 -->|yes| R8{"Guard holds?"}
    R8 -->|no| E4["Reject: GuardFailedException -> 422"]
    R8 -->|yes| R9["UPDATE status,version; INSERT log; INSERT outbox"]
    R9 --> R10["COMMIT"]
    R10 --> R11["Drain outbox: fire Actions"]
    R11 --> R12["200 with new status + allowed transitions"]
```

Two checks precede the definition lookup, and their order matters. Idempotency is checked *before* legality, because a duplicate delivery of `startTrip` for a Trip already `InProgress` is a success to be replayed, not an Invalid Transition to be rejected — the distinction that [Event-Driven State Transitions](../04-event-driven-state-transitions/README.md) builds on and [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) formalizes.

## Code

The evaluation layer's contract. It takes values and returns a decision; there is deliberately no repository, no clock, and no publisher in sight.

```java
package com.handbook.statemachine.engine;

public sealed interface TransitionResult<S extends Enum<S>> {

    record Permitted<S extends Enum<S>>(
            S from, S to, TriggerType trigger, List<ActionSpec> actions
    ) implements TransitionResult<S> {}

    /** No Transition is defined from this State for this Trigger. */
    record NotDefined<S extends Enum<S>>(S from, TriggerType trigger)
            implements TransitionResult<S> {}

    /** A Transition exists, but its Guard rejected the attempt. */
    record GuardRejected<S extends Enum<S>>(S from, TriggerType trigger, String guardName, String reason)
            implements TransitionResult<S> {}

    /** Already in the target State because of an earlier identical Trigger. */
    record AlreadyApplied<S extends Enum<S>>(S current, String triggerId)
            implements TransitionResult<S> {}
}

public interface TransitionEngine<S extends Enum<S>> {
    TransitionResult<S> evaluate(StateSnapshot<S> snapshot, Trigger trigger, GuardFacts facts);
    Set<TriggerType> permittedTriggers(S from);
}
```

The application service sequences the layers and owns the transaction boundary. Note that it never inspects `status`.

```java
@Service
public class TripService {

    private final TripRepository trips;
    private final TransitionEngine<TripStatus> engine;
    private final GuardFactGatherer facts;
    private final OutboxWriter outbox;

    public TripService(TripRepository trips, TransitionEngine<TripStatus> engine,
                       GuardFactGatherer facts, OutboxWriter outbox) {
        this.trips = trips; this.engine = engine; this.facts = facts; this.outbox = outbox;
    }

    /** Gathers external facts OUTSIDE the transaction, then applies the Transition inside one. */
    public TripView handle(UUID tripId, Trigger trigger) {
        GuardFacts gathered = facts.gather(tripId, trigger);   // network calls happen here
        return applyInTransaction(tripId, trigger, gathered);
    }

    @Transactional
    protected TripView applyInTransaction(UUID tripId, Trigger trigger, GuardFacts gathered) {
        Trip trip = trips.findById(tripId).orElseThrow(() -> new ContextNotFoundException(tripId));

        TransitionResult<TripStatus> result =
                engine.evaluate(trip.snapshot(), trigger, gathered);

        return switch (result) {
            case TransitionResult.Permitted<TripStatus> p -> {
                trip.applyTransition(p.to(), trigger);          // sets status, bumps version, appends log
                trips.save(trip);
                outbox.enqueue(tripId, p.actions(), trigger);   // same transaction
                yield TripView.of(trip, engine.permittedTriggers(p.to()));
            }
            case TransitionResult.AlreadyApplied<TripStatus> a ->
                    TripView.of(trip, engine.permittedTriggers(a.current()));
            case TransitionResult.NotDefined<TripStatus> n ->
                    throw new InvalidTransitionException(n.from(), n.trigger());
            case TransitionResult.GuardRejected<TripStatus> g ->
                    throw new GuardFailedException(g.guardName(), g.reason());
        };
    }
}
```

The exhaustive `switch` over a sealed `TransitionResult` is doing architectural work: adding a fifth outcome (say, `RequiresApproval`) becomes a compile error in every service that sequences Transitions, rather than a silently unhandled branch.

The intake layer's only job is translation — protocol in, Trigger out, protocol out.

```java
@RestController
@RequestMapping("/trips/{id}")
public class TripController {

    private final TripService service;

    @PostMapping("/start")
    public ResponseEntity<TripView> start(@PathVariable UUID id,
                                          @RequestHeader("Idempotency-Key") String key,
                                          @AuthenticationPrincipal Actor actor) {
        Trigger trigger = Trigger.of(TriggerType.START_TRIP, key, actor);
        return ResponseEntity.ok(service.handle(id, trigger));
    }
}

@RestControllerAdvice
class TransitionExceptionHandler {
    @ExceptionHandler(InvalidTransitionException.class)
    ResponseEntity<ProblemDetail> invalid(InvalidTransitionException e) { /* 409 */ }
    @ExceptionHandler(GuardFailedException.class)
    ResponseEntity<ProblemDetail> guard(GuardFailedException e) { /* 422 */ }
}
```

## Database

The persistence layer's footprint for one Transition is three writes in one transaction: the Context row, the log row, and the outbox row.

```sql
-- Action intents, written transactionally with the Status change, drained afterward.
CREATE TABLE transition_outbox (
    id             UUID PRIMARY KEY,
    context_id     UUID        NOT NULL REFERENCES trips(id),
    sequence_no    BIGINT      NOT NULL,          -- matches the transition_log row
    action_type    VARCHAR(64) NOT NULL,
    payload        JSONB       NOT NULL,
    status         VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts       INT         NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT transition_outbox_status_valid
        CHECK (status IN ('PENDING','SENT','FAILED')),
    CONSTRAINT transition_outbox_unique UNIQUE (context_id, sequence_no, action_type)
);

-- The dispatcher's only query: due work, oldest first, claimed without blocking peers.
CREATE INDEX idx_outbox_due ON transition_outbox (next_attempt_at)
    WHERE status = 'PENDING';
```

```sql
-- Claiming pattern for the side-effect layer running on N nodes.
UPDATE transition_outbox
   SET status = 'SENT', attempts = attempts + 1
 WHERE id IN (
     SELECT id FROM transition_outbox
      WHERE status = 'PENDING' AND next_attempt_at <= now()
      ORDER BY next_attempt_at
      LIMIT 100
      FOR UPDATE SKIP LOCKED
 )
RETURNING id, context_id, action_type, payload;
```

`UNIQUE (context_id, sequence_no, action_type)` is what makes a replayed Transition unable to enqueue the same Action twice — the Idempotent Transition property pushed down into the schema rather than trusted in code.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Guard data access | Guards may call repositories/clients | Facts gathered by the caller, passed in | Pass facts in. Pure Guards are testable and never hold a row lock across a network call. |
| Action timing | Inside the Status transaction | After commit, via outbox | After commit. An un-rollbackable side effect for an uncommitted Transition is worse than a delayed one. |
| Who maps errors to HTTP | Evaluation layer throws `ResponseStatusException` | Evaluation returns typed results, intake maps | Typed results. The same rule must serve REST, a queue consumer, and a device with no HTTP at all. |
| Application service logic | May branch on `status` for special cases | Never branches on `status` | Never. Every such branch is a Transition rule living outside the machine definition. |
| Layer count | Merge intake + application (fat controller) | Keep separate | Merge only in a single-protocol system; separate the moment a second Trigger source (queue, timer) appears — which is always. |
| Transaction scope | Open transaction at controller entry | Open around the evaluate+write step only | Narrow scope. Long transactions turn a hot Context into a lock convoy. |
| Where the Transition Log is written | By an AOP/entity listener | Explicitly by the Context's `applyTransition` | Explicitly. A magically-appended log is a log that silently stops being appended after a refactor. |

## Interview Angle

- Ask where Actions run relative to the commit. "Inside the transaction, so it's atomic" is the common wrong answer; the follow-up ("what if the SMS succeeds and the commit fails?") separates candidates who have operated such a system from those who have only drawn one.
- A candidate who puts a repository call inside a Guard has produced a design that cannot be unit tested and that holds locks across the network. Probe by asking how they'd test the Guard.
- The strongest signal is spontaneously separating "decide" from "persist". If `evaluate()` returns a value object and the caller writes it, the candidate understands that a Transition decision is data.
- Ask what happens when the same Transition arrives twice. If the answer is "409 Conflict", they have conflated a duplicate with an Invalid Transition — a real production bug pattern for at-least-once event sources.
- Ask how a second Trigger source (a Kafka consumer, a timer) reuses the logic. If the answer requires copying the service method, the layering is wrong.

## Key Takeaways

- A Transition decomposes into four layers with four independent correctness conditions: intake produces a Trigger, evaluation decides, persistence records, side effects propagate.
- The evaluation layer is pure. External facts a Guard needs are gathered before the transaction and passed in as values.
- Context row, Transition Log row, and Action-intent (outbox) row are written in one transaction; Actions themselves fire after commit and are retried.
- The application service sequences the layers and never branches on `status`; every such branch is a Transition rule that escaped the machine definition.
- Invalid Transitions are *detected* in the evaluation layer as typed results and *reported* by the intake layer in whatever protocol it speaks — HTTP 409, a DLQ nack, or a card ejection.
- Idempotency is checked before legality, because a replayed Trigger is a success to be echoed, not a conflict to be rejected.
