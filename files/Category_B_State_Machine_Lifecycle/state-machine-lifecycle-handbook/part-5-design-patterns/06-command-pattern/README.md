# Command Pattern

> What is gained by making a transition *request* a first-class object instead of a method call?

**Depends on:** [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Template Method Pattern](../03-template-method-pattern/README.md), [Memento Pattern](../05-memento-pattern/README.md), [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [API Design for Stateful Resources](../../part-3-architecture/05-api-design-for-stateful-resources/README.md)
**Used by:** [Factory Pattern](../07-factory-pattern/README.md), [Chain of Responsibility](../08-chain-of-responsibility/README.md)

## Core Idea

A [Trigger](../../part-2-domain-model/06-trigger-and-event/README.md) delivered as a method call — `trip.complete(dropoff)` — cannot be queued, deferred, persisted, replayed, rate-limited, authorized generically, or inspected before execution. Reify it as an object carrying the target Context's id, the Trigger name, its parameters, the requesting actor, and an idempotency key, and every one of those capabilities becomes available. Command is the pattern that turns "someone called a method" into "a durable, addressable request to change a State."

## Concept

### What a method call cannot do

A state machine that only accepts direct method calls has a specific set of unbuildable features.

**Deferred execution.** "Cancel this trip in 5 minutes if the driver has not arrived" requires storing the intent somewhere. A method call is not storable.

**Durable retry across process restart.** If applying a Transition fails because the database was momentarily unreachable, the retry must survive a pod restart. An in-flight stack frame does not.

**Ordered serialization per Context.** Two concurrent Triggers on one Context contend on the `version` column and one loses. Queueing Commands per Context id converts contention into sequencing, which is often the cheaper answer than retry loops.

**Uniform authorization and audit.** With one class per Trigger and a common interface, authorization is a single check against `command.requiredPermission()`. With eleven methods on a service, it is eleven `@PreAuthorize` annotations that drift.

**Replay for debugging.** "Reproduce the exact sequence that put trip X into this Status" requires the requests, not just the resulting log. The Transition Log records what *happened*; the Command log records what was *asked for*, including the requests that were rejected.

That last distinction is worth dwelling on. A [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md) entry exists because a Transition was applied. A Command exists because someone asked. The gap between the two — asked but refused, asked twice, asked out of order — is where most production incidents live.

### Command versus Trigger versus Event

The terminology table distinguishes Trigger/Event from Transition. Command adds a fourth term and the boundaries must stay sharp.

| | Command | Trigger | Event (published fact) |
|---|---|---|---|
| Tense / mood | Imperative: `CompleteTrip` | The stimulus that a Command carries | Past tense: `TripCompleted` |
| Direction | Inbound, into the state machine | Inbound | Outbound, away from it |
| Handlers | Exactly one | One | Zero or many |
| May be rejected | Yes — that is normal | Yes | No, it already happened |
| Carries | Intent plus parameters plus actor | Intent plus parameters | Consequences |

A Command *is* a Trigger plus delivery metadata: who asked, when, with which idempotency key, at what priority, with what deadline. The Trigger is the domain content; the Command is the envelope that makes the Trigger schedulable and auditable.

The outbound counterpart from [Observer Pattern](../04-observer-pattern/README.md) is not a Command. A `TripCompleted` fact leaving the system is a statement; the retry, acknowledgment, and dead-letter machinery that carries it belongs to the pub/sub discipline. There, "Command" names a queued *delivery attempt* — a retry of pushing a notification outward. Here, Command names a queued *transition request* — an attempt to change a State inward. Same pattern, opposite direction, and a system that uses one vocabulary for both produces conversations where nobody knows which queue is being discussed.

### The flow

```mermaid
sequenceDiagram
    participant API as REST Controller
    participant F as CommandFactory
    participant Q as CommandQueue (DB-backed)
    participant D as CommandDispatcher
    participant E as TransitionExecutor
    participant DB as PostgreSQL

    API->>F: POST /trips/{id}/complete + Idempotency-Key
    F->>F: build CompleteTripCommand(tripId, dropoff, actor, key)
    F->>Q: enqueue (INSERT, status=PENDING)
    Q-->>API: 202 Accepted + commandId
    D->>Q: claim next PENDING for this tripId (SKIP LOCKED)
    D->>E: execute(trip, trigger)
    E->>DB: guarded transition + log + outbox (one transaction)
    alt applied
        D->>Q: status=APPLIED, result recorded
    else guard failed
        D->>Q: status=REJECTED, reason recorded
    else transient failure
        D->>Q: status=PENDING, attempts+1, next_attempt_at=backoff
    end
```

Note what the API returns: `202 Accepted` with a command id, not `200 OK` with the new Status. That is the honest contract of a queued Command, and it is the main cost of the pattern — the caller must poll or subscribe to learn the outcome. Systems that want synchronous semantics can execute the Command inline and still keep the object (constructing and persisting the Command, then dispatching it immediately in the same request), which retains audit and idempotency while giving a synchronous response. That hybrid is the right default for user-facing APIs; full asynchrony is for Commands that are genuinely deferred or high-volume.

### Deferred Commands are how timers are implemented

The traffic light's `tick()` and the trip's "auto-cancel if the driver never arrives" are the same mechanism: a Command with a `not_before` timestamp.

```mermaid
stateDiagram-v2
    [*] --> Requested
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    DriverAssigned --> InProgress : startTrip [driverAtPickup]
    DriverAssigned --> Cancelled : autoCancelCommand [noShowDeadlinePassed and stillAwaitingDriver]
    InProgress --> Completed : completeTrip [atDropoff]
    Requested --> Expired : expireCommand [noDriverFoundWithin 5min]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]

    note right of Requested
        On entry: enqueue ExpireTripCommand
        with not_before = now + 5min.
        On exit: the deferred Command is
        cancelled, not executed.
    end note
```

Two properties this gives that a `ScheduledExecutorService` does not. The pending timer is visible in a table — an operator can answer "what is scheduled for this trip?" And it survives a restart, because the schedule is a row, not a heap entry. This is the concrete mechanism behind [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) and [Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md).

The deferred Command must still be guarded. A `noShowDeadlinePassed` Command that fires after the trip already started must be rejected by the Guard, not merely cancelled on exit — cancellation on exit is an optimization, the Guard is the correctness argument. Every deferred Command needs a Guard that re-checks the world at execution time, because the world moved between enqueue and dispatch.

### Undo: Command plus Memento

Command's classic `undo()` is only sound for Commands whose effects are internal. Combined with [Memento Pattern](../05-memento-pattern/README.md), an undoable Command captures a snapshot before executing and restores it on undo — but with the same caveat as that chapter: external effects cannot be undone, only compensated. In practice the honest interface has two shapes:

```java
public sealed interface CompensableCommand extends TransitionCommand {
    /** Returns the Command that logically reverses this one, if one exists. */
    Optional<TransitionCommand> compensation();
}
```

A `RevertDocumentCommand` is the compensation for `ApproveDocumentCommand`. A `RefundCommand` is the compensation for a charge. Neither is an `undo()` that erases history; both are new Commands producing new Transitions and new log entries.

## Model / Design

```mermaid
classDiagram
    class TransitionCommand {
        <<sealed interface>>
        +UUID commandId()
        +UUID contextId()
        +String contextType()
        +String triggerName()
        +String actorId()
        +String idempotencyKey()
        +Instant notBefore()
        +Set~Status~ expectedFromStatus()
    }
    class CompleteTripCommand {
        +Location dropoff
        +double distanceKm
    }
    class CancelTripCommand {
        +String reason
        +Actor cancelledBy
    }
    class AssignDriverCommand {
        +DriverId driverId
    }
    class ExpireTripCommand {
        +Instant deadline
    }
    class CommandDispatcher {
        +dispatch(TransitionCommand) CommandOutcome
    }
    class CommandQueue {
        +enqueue(TransitionCommand)
        +claimBatch(int) List~TransitionCommand~
        +cancelPendingFor(UUID contextId, String triggerName)
    }
    TransitionCommand <|.. CompleteTripCommand
    TransitionCommand <|.. CancelTripCommand
    TransitionCommand <|.. AssignDriverCommand
    TransitionCommand <|.. ExpireTripCommand
    CommandDispatcher --> TransitionCommand : routes to a TransitionDefinition
    CommandQueue --> TransitionCommand : persists
```

`expectedFromStatus` is the field that makes a queued Command safe. A Command enqueued when the trip was `DRIVER_ASSIGNED` and dispatched two seconds later, by which time the trip is `CANCELLED`, must be rejected — and the dispatcher can determine that without the Guard even running. It is a conditional-request precondition, the state-machine equivalent of an HTTP `If-Match` header, and it is what prevents a queue from applying stale intent.

## Code

```java
package com.handbook.statemachine.command;

public sealed interface TransitionCommand
        permits CompleteTripCommand, CancelTripCommand, AssignDriverCommand, ExpireTripCommand {

    UUID commandId();
    UUID contextId();
    String contextType();
    String triggerName();
    String actorId();
    /** Caller-supplied or derived; dedup boundary for the whole request. */
    String idempotencyKey();
    /** Earliest dispatch time. now() for immediate Commands, future for timers. */
    default Instant notBefore() { return Instant.EPOCH; }
    /** Optimistic precondition: reject without evaluating the Guard if the Status moved. */
    Set<Status> expectedFromStatus();
    /** Uniform authorization surface. */
    String requiredPermission();
}

public record CompleteTripCommand(
        UUID commandId, UUID contextId, String actorId, String idempotencyKey,
        Location dropoff, double distanceKm, Instant occurredAt
) implements TransitionCommand {
    @Override public String contextType() { return "TRIP"; }
    @Override public String triggerName() { return "completeTrip"; }
    @Override public Set<Status> expectedFromStatus() { return Set.of(Status.IN_PROGRESS); }
    @Override public String requiredPermission() { return "trip:complete"; }
}

public record ExpireTripCommand(
        UUID commandId, UUID contextId, String actorId, String idempotencyKey,
        Instant deadline
) implements TransitionCommand {
    @Override public String contextType() { return "TRIP"; }
    @Override public String triggerName() { return "expireTrip"; }
    @Override public Instant notBefore() { return deadline; }
    @Override public Set<Status> expectedFromStatus() { return Set.of(Status.REQUESTED); }
    @Override public String requiredPermission() { return "system:expire"; }
}
```

The dispatcher is thin: it authorizes, checks the precondition, and hands off to the pipeline of [Template Method Pattern](../03-template-method-pattern/README.md). It contains no per-Trigger logic.

```java
@Service
public class CommandDispatcher {

    private final TransitionExecutor executor;
    private final TransitionRegistry registry;      // triggerName -> TransitionDefinition
    private final TripRepository trips;
    private final PermissionChecker permissions;

    // constructor elided

    public CommandOutcome dispatch(TransitionCommand cmd) {
        permissions.require(cmd.actorId(), cmd.requiredPermission(), cmd.contextId());

        Trip trip = trips.findById(cmd.contextId())
                .orElseThrow(() -> new ContextNotFoundException(cmd.contextId()));

        // Stale intent: the Status moved between enqueue and dispatch.
        if (!cmd.expectedFromStatus().contains(trip.status())) {
            return CommandOutcome.stale(cmd.commandId(), trip.status(), cmd.expectedFromStatus());
        }

        var definition = registry.lookup(cmd.contextType(), cmd.triggerName());
        try {
            TransitionResult result = executor.run(trip, toTrigger(cmd), definition);
            return CommandOutcome.applied(cmd.commandId(), result);
        } catch (GuardFailedException e) {
            return CommandOutcome.rejected(cmd.commandId(), e.code(), e.getMessage());
        } catch (ConcurrentTransitionException e) {
            return CommandOutcome.retryable(cmd.commandId(), "VERSION_CONFLICT");
        }
    }
}
```

The distinction between `rejected` and `retryable` is the dispatcher's most important output. A Guard failure is terminal — retrying it will fail identically, and requeueing it burns capacity forever. A version conflict is transient — the correct response is to reload and retry with backoff. Queue implementations that treat every failure as retryable produce infinite loops on business-rule rejections; ones that treat every failure as terminal drop work on transient contention.

Enqueueing, with per-Context serialization:

```java
@Repository
public class DbCommandQueue implements CommandQueue {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    @Override
    public void enqueue(TransitionCommand cmd) {
        jdbc.update("""
            INSERT INTO command_queue
                (id, context_id, context_type, trigger_name, actor_id, idempotency_key,
                 payload, expected_from_status, not_before, status, attempts)
            VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, 'PENDING', 0)
            ON CONFLICT (idempotency_key) DO NOTHING
            """,
            cmd.commandId(), cmd.contextId(), cmd.contextType(), cmd.triggerName(),
            cmd.actorId(), cmd.idempotencyKey(), mapper.writeValueAsString(cmd),
            cmd.expectedFromStatus().stream().map(Enum::name).toArray(String[]::new),
            Timestamp.from(cmd.notBefore()));
    }

    /**
     * Claims at most one PENDING Command per context_id, so two workers never process
     * two Commands for the same Context concurrently. This converts version contention
     * into ordered execution.
     */
    @Override
    public List<TransitionCommand> claimBatch(int limit) {
        return jdbc.query("""
            WITH next AS (
                SELECT DISTINCT ON (context_id) id
                FROM command_queue
                WHERE status = 'PENDING' AND not_before <= now()
                ORDER BY context_id, not_before, created_at
                FOR UPDATE SKIP LOCKED
                LIMIT ?
            )
            UPDATE command_queue q
               SET status = 'IN_FLIGHT', claimed_at = now(), attempts = attempts + 1
             WHERE q.id IN (SELECT id FROM next)
            RETURNING q.payload, q.trigger_name
            """, this::deserialize, limit);
    }
}
```

`ON CONFLICT (idempotency_key) DO NOTHING` makes enqueueing idempotent, which is what allows a client to safely retry a `POST` after a network timeout. The `DISTINCT ON (context_id)` clause is the per-Context serialization: with it, the `version` column almost never conflicts, because there is at most one in-flight Transition per Context by construction.

The synchronous hybrid, for user-facing APIs:

```java
@RestController
@RequestMapping("/trips")
class TripCommandController {

    private final CommandFactory factory;
    private final CommandQueue queue;
    private final CommandDispatcher dispatcher;

    @PostMapping("/{tripId}/complete")
    ResponseEntity<?> complete(@PathVariable UUID tripId,
                               @RequestHeader("Idempotency-Key") String key,
                               @RequestBody CompleteTripRequest body,
                               Principal principal) {
        TransitionCommand cmd = factory.completeTrip(tripId, key, body, principal.getName());
        queue.enqueue(cmd);                       // durable record of the request, always
        CommandOutcome outcome = dispatcher.dispatch(cmd);   // executed inline for a sync response
        queue.recordOutcome(cmd.commandId(), outcome);

        return switch (outcome) {
            case CommandOutcome.Applied a   -> ResponseEntity.ok(TripView.of(a.result()));
            case CommandOutcome.Rejected r  -> ResponseEntity.status(HttpStatus.CONFLICT)
                                                  .body(new ErrorView(r.code(), r.message()));
            case CommandOutcome.Stale s     -> ResponseEntity.status(HttpStatus.CONFLICT)
                                                  .body(new ErrorView("STALE_STATUS", s.describe()));
            case CommandOutcome.Retryable t -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                                                  .header("Retry-After", "1").build();
        };
    }
}
```

The exhaustive `switch` over a sealed `CommandOutcome` means adding a fifth outcome forces every controller to decide its HTTP mapping — the same compile-time completeness argument as [State Pattern](../01-state-pattern/README.md), applied to the API edge.

## Database

```sql
CREATE TABLE command_queue (
    id                   UUID        PRIMARY KEY,
    context_id           UUID        NOT NULL,
    context_type         VARCHAR(32) NOT NULL,
    trigger_name         VARCHAR(64) NOT NULL,
    actor_id             VARCHAR(64) NOT NULL,
    idempotency_key      VARCHAR(160) NOT NULL,
    payload              JSONB       NOT NULL,
    expected_from_status VARCHAR(32)[] NOT NULL,
    not_before           TIMESTAMPTZ NOT NULL DEFAULT now(),
    status               VARCHAR(16) NOT NULL,   -- PENDING | IN_FLIGHT | APPLIED | REJECTED | STALE | CANCELLED
    attempts             SMALLINT    NOT NULL DEFAULT 0,
    outcome_code         VARCHAR(64),
    outcome_detail       TEXT,
    resulting_log_id     UUID,                   -- FK into transition_log when APPLIED
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    claimed_at           TIMESTAMPTZ,
    settled_at           TIMESTAMPTZ,

    CONSTRAINT command_queue_status_chk CHECK (status IN
        ('PENDING','IN_FLIGHT','APPLIED','REJECTED','STALE','CANCELLED')),
    CONSTRAINT command_queue_settled_chk CHECK (
        (status IN ('PENDING','IN_FLIGHT') AND settled_at IS NULL)
     OR (status NOT IN ('PENDING','IN_FLIGHT') AND settled_at IS NOT NULL)
    )
);

-- Client retries of the same request must not enqueue twice.
CREATE UNIQUE INDEX idx_command_idem ON command_queue (idempotency_key);

-- The dispatcher's claim query.
CREATE INDEX idx_command_due ON command_queue (context_id, not_before, created_at)
    WHERE status = 'PENDING';

-- "What is scheduled for this trip?" — the operator question that heap-based timers cannot answer.
CREATE INDEX idx_command_pending_by_context ON command_queue (context_id, trigger_name)
    WHERE status = 'PENDING';

-- Stuck detection: claimed but never settled means a worker died mid-dispatch.
CREATE INDEX idx_command_stuck ON command_queue (claimed_at)
    WHERE status = 'IN_FLIGHT';
```

The `command_queue` table and the `transition_log` table are deliberately separate, joined by `resulting_log_id`. The queue is requests, with a retention of days; the log is history, retained for years. Merging them produces a table where most rows are noise for auditors and where retention policy is unresolvable.

```sql
-- Requests that were refused, grouped by reason: the most useful product-facing query
-- this table enables, and one the Transition Log alone cannot answer well.
SELECT trigger_name, outcome_code, count(*)
FROM command_queue
WHERE status IN ('REJECTED','STALE')
  AND created_at > now() - INTERVAL '1 day'
GROUP BY trigger_name, outcome_code
ORDER BY count(*) DESC;

-- Reclaim Commands orphaned by a crashed worker.
UPDATE command_queue
   SET status = 'PENDING', claimed_at = NULL
 WHERE status = 'IN_FLIGHT'
   AND claimed_at < now() - INTERVAL '60 seconds'
   AND attempts < 5;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Trigger delivery | Direct method call | Reified Command object | Command once Triggers need scheduling, audit of refusals, or uniform authorization |
| Execution timing | Fully async (`202 Accepted`) | Enqueue then dispatch inline | Inline for user-facing APIs, async for deferred and high-volume Commands |
| Queue substrate | Database table | Message broker | Database — Commands need per-Context ordering, `not_before`, and cancellation, all awkward on a broker |
| Concurrency handling | Optimistic retry on version conflict | Per-Context serialization in the claim query | Serialize per Context; retry as the backstop, not the primary mechanism |
| Failure classification | Uniform retry | Distinguish rejected / stale / retryable | Distinguish; retrying a Guard failure loops forever |
| Stale intent | Let the Guard catch it | `expectedFromStatus` precondition on the Command | Precondition — cheaper, and it produces a clearer error than a Guard failure |
| Command and Transition history | One table | Separate `command_queue` and `transition_log` | Separate; different retention and different audiences |
| Undo | `undo()` on the Command | A compensating Command | Compensating Command; external effects cannot be erased |

### Where not to use it

- **Simple synchronous CRUD-shaped Transitions.** One service method with a Guard is clearer than a Command class plus a queue table plus a dispatcher. Introduce Command when a *second* capability (scheduling, replay, refusal audit) is actually needed.
- **In-memory machines with no persistence.** A game character's animation state machine or an embedded controller's tick loop gains nothing from reified Commands and pays allocation cost per frame.
- **When the caller needs the result and latency matters.** Full async Command handling adds a poll or a subscription to every client. Use the inline hybrid instead of forcing asynchrony.
- **As a replacement for the pub/sub layer.** Commands go inward and have one handler. Outbound facts with many subscribers are a different mechanism; see [Observer Pattern](../04-observer-pattern/README.md).
- **Very high throughput per single Context.** Per-Context serialization is a throughput ceiling by design. A Context receiving thousands of Triggers per second needs a different decomposition, not a deeper queue.

## Interview Angle

- The strong opening is naming what reification buys: scheduling, durable retry, per-Context ordering, uniform authorization, and an audit of *refused* requests. Candidates who justify Command with "it decouples the invoker from the receiver" are quoting the GoF motivation, which is the least valuable part of it here.
- The `expectedFromStatus` idea is a differentiator. Interviewers probing concurrency will ask what happens if the Status changed between enqueue and execution; a Command carrying its precondition answers it precisely, and connects to conditional HTTP requests.
- Expect "how do you implement the auto-cancel timeout?" A deferred Command row with `not_before` beats a `ScheduledExecutorService` on two counts that matter operationally: it survives restart and it is queryable.
- Say explicitly that a Guard failure is not retryable while a version conflict is. Conflating them is the single most common queue bug.
- A frequent wrong answer is putting Commands on a message broker for ordering. Explain why a database table wins here: `not_before`, cancellation of a pending Command, per-Context `DISTINCT ON` claiming, and joinability with the Transition Log.

## Key Takeaways

- A Command is a Trigger plus an envelope — actor, idempotency key, `not_before`, and the expected source Status — which is what makes a transition request storable, schedulable, and auditable.
- The Command log records what was *asked*, including refusals; the Transition Log records what *happened*. Most incidents live in the gap between them.
- `expectedFromStatus` rejects stale intent cheaply, before the Guard runs, and is the state-machine analogue of an `If-Match` precondition.
- Deferred Commands with `not_before` are the correct implementation of timeout-driven Transitions: durable across restarts and visible to operators.
- Claim at most one Command per Context id (`DISTINCT ON ... SKIP LOCKED`) to turn version contention into ordered execution.
- Classify failures into rejected (terminal), stale (terminal), and retryable (transient); a uniform retry policy loops forever on business-rule rejections.
- Commands flow inward with exactly one handler; published facts flow outward to many subscribers — the same pattern name in the pub/sub world means the opposite direction.
