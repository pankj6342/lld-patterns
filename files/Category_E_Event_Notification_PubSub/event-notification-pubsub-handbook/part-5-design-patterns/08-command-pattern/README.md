# Command Pattern

> A Retry that must survive a process restart, be inspected by an operator, and be replayed six hours later — what shape must the work take?

**Depends on:** [Part II — Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Part II — Dead Letter](../../part-2-domain-model/11-dead-letter/README.md), [Part IV — Retries, Backoff, and Dead Letter Queues](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), [Part IV — Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), [Strategy Pattern](../04-strategy-pattern/README.md)
**Used by:** [Mediator and Event Bus](../09-mediator-and-event-bus/README.md), [Circuit Breaker Pattern](../10-circuit-breaker-pattern/README.md)

## Core Idea

Command turns an invocation into a data object: instead of calling `sender.send(message)`, the system constructs a `DeliverNotificationCommand` that fully describes the work and can be persisted, queued, scheduled, audited, and re-executed. This is what makes Retry and replay possible at all — a method call cannot be stored in a table, delayed by fifteen minutes, or reissued by an operator after a provider outage. The GoF motivation for Command was undo; in this domain undo is unavailable, and the motivation is durability and deferral instead.

## Concept

### Why Retry forces Command

A Retry is not "call the method again". It is a piece of work that must exist independently of the thread and the process that first attempted it, because the Retry happens minutes or hours later, possibly on a different node, possibly after a deployment. That requirement dictates three properties:

| Property | Consequence for design |
|---|---|
| **Serializable** | The command carries only values — IDs, keys, primitives, a JSON variables map. Never a live object reference, a JPA entity, or an injected bean |
| **Self-contained** | Everything needed to re-execute must be in the command or reachable from IDs inside it; no reliance on thread-locals, request scope, or in-memory caches |
| **Version-tolerant** | A command persisted before a deploy must be executable after it, so the payload needs a schema version and additive-only evolution |

The most common implementation bug is capturing state that does not survive serialization — a `Notification` entity, a `ChannelSender` reference, a `SecurityContext`. It works in tests, where execution is immediate and in-process, and fails the first time a command is genuinely resumed after a restart.

### Command against Event

Both travel as Messages; they are not interchangeable.

| | Event | Command |
|---|---|---|
| Semantics | A fact that happened, immutable | An instruction to do something, not yet done |
| Naming | Past tense: `OrderPlaced` | Imperative: `DeliverNotification` |
| Consumers | Any number; Publisher does not care | Exactly one handler |
| Failure meaning | The fact remains true | The work must be retried or dead-lettered |
| Rejection | Meaningless | Legitimate — a command can be refused |

A `retry_queue` holds Commands, not Events. Blurring this leads to a queue whose entries are ambiguous: is this row a record that something happened, or work still owed? Retry logic depends on the second reading.

### The command lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING : enqueued
    PENDING --> CLAIMED : worker leases it
    CLAIMED --> COMPLETED : handler succeeded
    CLAIMED --> PENDING : transient failure, rescheduled with backoff
    CLAIMED --> DEAD_LETTERED : permanent failure or budget exhausted
    CLAIMED --> PENDING : lease expired (worker crashed)
    DEAD_LETTERED --> PENDING : operator replay
    COMPLETED --> [*]
    DEAD_LETTERED --> [*] : discarded after review
```

Two transitions carry most of the operational value. Lease expiry returning `CLAIMED` to `PENDING` is what makes a worker crash survivable — the command is not lost, it is simply unclaimed again. And `DEAD_LETTERED → PENDING` is replay: an operator, after the provider is fixed, reissues the exact original work rather than reconstructing it by hand.

### Why undo does not apply

Undo requires a reversible effect. Delivery is not reversible:

- An SMS delivered to a handset cannot be recalled. The Recipient has read it.
- An Email accepted by the receiving mail server is out of the system's control.
- A Push Notification has already vibrated the device.
- A Webhook consumed by a third party may have triggered irreversible action on their side — a charge, a shipment.

The honest framing is that the effect crossed a trust boundary into the physical world or another organisation, and no amount of in-process bookkeeping reverses it. What *is* available is compensation, and it is a different mechanism with different semantics:

| | Undo | Compensation |
|---|---|---|
| Effect | The original action never happened | The original action happened, and a second action mitigates it |
| Artifact | State rolled back | A **new** Notification: "disregard the previous message" |
| Audit trail | Erased or reverted | Both actions permanently recorded |
| Applicability | In-memory or transactional state | Cross-boundary side effects |

So a `DeliverNotificationCommand` has no `undo()`. Where mitigation is required, the system issues a new command — `SendCorrectionNotificationCommand` — and both appear in the audit trail, which is the correct record of what the Recipient actually experienced. Adding an `undo()` that merely marks a row `CANCELLED` is worse than having none, because it implies to callers that the Notification was un-sent.

The narrow exception is cancelling a command that has not yet executed. That is not undo; it is dequeuing. A `PENDING` command can be cancelled cleanly, and a `CLAIMED` one cannot, which is exactly why the status column exists.

## Model / Design

```mermaid
classDiagram
    class Command {
        <<sealed interface>>
        +String commandId
        +String idempotencyKey
        +int schemaVersion
    }
    class DeliverNotificationCommand {
        +String notificationId
        +ChannelType channel
        +String destination
        +String templateId
        +Map variables
        +int attemptNumber
    }
    class ReplayEventCommand {
        +String eventId
        +String subscriptionId
    }
    class CommandHandler~C~ {
        <<interface>>
        +handle(C command) CommandOutcome
    }
    class CommandBus {
        +dispatch(Command c)
        +schedule(Command c, Duration delay)
    }
    Command <|.. DeliverNotificationCommand
    Command <|.. ReplayEventCommand
    CommandBus --> CommandHandler
    CommandBus --> CommandStore
```

The `CommandBus` owns the durability contract: `schedule` writes the command to the store before returning, so an enqueued command survives a crash. `dispatch` for immediate execution still writes first — the write is what distinguishes a Command-based Retry system from an in-memory `ScheduledExecutorService`, whose queue evaporates on restart.

## Code

```java
package com.handbook.events.command;

public sealed interface Command {
    String commandId();
    String idempotencyKey();
    default int schemaVersion() { return 1; }
}

public record DeliverNotificationCommand(
        String commandId,
        String idempotencyKey,
        String notificationId,
        ChannelType channel,
        String destination,
        String templateId,
        Map<String, String> variables,
        int attemptNumber) implements Command {}

public record ReplayEventCommand(
        String commandId,
        String idempotencyKey,
        String eventId,
        String subscriptionId) implements Command {}
```

Only values. No `Notification` entity, no sender reference, no `Clock`. The handler resolves collaborators itself:

```java
package com.handbook.events.command;

public interface CommandHandler<C extends Command> {
    Class<C> commandType();
    CommandOutcome handle(C command);
}

public sealed interface CommandOutcome {
    record Completed() implements CommandOutcome {}
    record Retry(Duration delay) implements CommandOutcome {}
    record DeadLetter(String reason) implements CommandOutcome {}
}
```

```java
package com.handbook.events.command;

@Component
public class DeliverNotificationHandler implements CommandHandler<DeliverNotificationCommand> {

    private final SenderFactory senderFactory;
    private final RetryStrategy retryStrategy;
    private final DeduplicationStore dedupe;

    // ... constructor ...

    @Override
    public Class<DeliverNotificationCommand> commandType() {
        return DeliverNotificationCommand.class;
    }

    @Override
    public CommandOutcome handle(DeliverNotificationCommand cmd) {
        // Re-execution safety: the command may be delivered to a handler more than once.
        if (dedupe.alreadyDelivered(cmd.idempotencyKey())) {
            return new CommandOutcome.Completed();
        }
        var sender = senderFactory.resolve(cmd.channel(), TenantContext.of(cmd.notificationId()));
        var result = sender.send(OutboundMessage.from(cmd));

        return switch (result) {
            case DeliveryResult.Sent s -> {
                dedupe.markDelivered(cmd.idempotencyKey());
                yield new CommandOutcome.Completed();
            }
            case DeliveryResult.TransientFailure f -> retryStrategy
                    .nextDelay(cmd.attemptNumber())
                    .<CommandOutcome>map(CommandOutcome.Retry::new)
                    .orElseGet(() -> new CommandOutcome.DeadLetter(f.reason()));
            case DeliveryResult.PermanentFailure f -> new CommandOutcome.DeadLetter(f.reason());
        };
    }
}
```

The idempotency check at the top is mandatory, not defensive. A command store with at-least-once semantics — which is what lease expiry produces — will hand the same command to a handler twice whenever a worker dies after sending but before marking completion.

The worker loop, with the claim mechanics that make leases work:

```java
package com.handbook.events.command;

@Component
public class CommandWorker {

    private final CommandStore store;
    private final Map<Class<? extends Command>, CommandHandler<Command>> handlers;

    @Scheduled(fixedDelay = 500)
    public void drain() {
        for (StoredCommand stored : store.claimDue(Instant.now(), 50, Duration.ofMinutes(2))) {
            var command = stored.deserialize();
            var outcome = handlers.get(command.getClass()).handle(command);
            switch (outcome) {
                case CommandOutcome.Completed c -> store.markCompleted(stored.id());
                case CommandOutcome.Retry r -> store.reschedule(stored.id(),
                        Instant.now().plus(r.delay()));
                case CommandOutcome.DeadLetter d -> store.markDeadLettered(stored.id(), d.reason());
            }
        }
    }
}
```

Replay is then trivial to expose, because the command is already the complete description of the work:

```java
package com.handbook.events.command;

@RestController
@RequestMapping("/v1/dead-letters")
public class DeadLetterReplayController {

    private final CommandStore store;

    @PostMapping("/{commandId}/replay")
    public ResponseEntity<Void> replay(@PathVariable String commandId,
                                       @RequestHeader("Idempotency-Key") String requestKey) {
        store.requeue(commandId, requestKey);   // DEAD_LETTERED -> PENDING, attempt counter reset
        return ResponseEntity.accepted().build();
    }
}
```

## Database

```sql
CREATE TABLE commands (
    id               UUID PRIMARY KEY,
    command_type     TEXT NOT NULL,
    schema_version   INT  NOT NULL DEFAULT 1,
    idempotency_key  TEXT NOT NULL,
    payload          JSONB NOT NULL,
    status           VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    attempt_number   INT  NOT NULL DEFAULT 0,
    due_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_expires_at TIMESTAMPTZ,
    leased_by        TEXT,
    last_error       TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (command_type, idempotency_key)
);

-- The worker's only hot query: due, unclaimed work, oldest first.
CREATE INDEX idx_commands_due ON commands(due_at)
    WHERE status = 'PENDING';

-- Reclaiming work from crashed workers.
CREATE INDEX idx_commands_expired_leases ON commands(lease_expires_at)
    WHERE status = 'CLAIMED';

CREATE INDEX idx_commands_dead_letters ON commands(command_type, updated_at DESC)
    WHERE status = 'DEAD_LETTERED';
```

Claiming, with the lock discipline that lets many workers share one table:

```sql
UPDATE commands
   SET status = 'CLAIMED',
       leased_by = :worker_id,
       lease_expires_at = now() + :lease_duration,
       updated_at = now()
 WHERE id IN (
        SELECT id FROM commands
         WHERE status = 'PENDING' AND due_at <= now()
         ORDER BY due_at
         LIMIT :batch_size
         FOR UPDATE SKIP LOCKED
       )
RETURNING id, command_type, schema_version, payload, attempt_number;
```

`FOR UPDATE SKIP LOCKED` is what makes this a competing-consumer queue rather than a contention point: each worker claims a disjoint batch without blocking the others. A separate sweeper resets `CLAIMED` rows whose `lease_expires_at` has passed, which is the mechanism behind the crash-recovery transition in the lifecycle diagram.

The `UNIQUE (command_type, idempotency_key)` constraint makes enqueuing itself idempotent — a double-submitted Retry cannot create two commands.

## Where not to use Command

- **Synchronous, immediate work with no Retry requirement.** Wrapping a direct call in a command object adds a table row and a worker hop for nothing.
- **When the payload is large.** Storing a full rendered Email body in `payload` bloats the queue table and slows the claim query. Store the `notificationId` and re-render at execution time; the [Template](../../part-2-domain-model/09-template/README.md) is the source of truth anyway.
- **When re-execution is unsafe and no Idempotency key exists.** A command that cannot be safely re-run must not enter an at-least-once queue. Fix the Idempotency first.
- **As a god-object.** A `ProcessNotificationCommand` carrying twelve optional fields and a `mode` flag is a procedure with a class around it. One command type per unit of work.
- **When undo is the actual requirement.** It is not available. Design a compensating action instead, and name it as such.

## Tradeoffs

| Concern | Command objects in a durable store | Direct call | In-memory scheduled task |
|---|---|---|---|
| Survives restart | Yes | N/A | No |
| Operator replay | Built in | Impossible | Impossible |
| Audit trail | Every attempt is a row | Logs only | Logs only |
| Latency | Enqueue plus poll interval | Immediate | Immediate after delay |
| Throughput ceiling | Bound by the claim query | Bound by the provider | Bound by the pool |
| Complexity | Store, worker, lease sweeper | None | Small |
| Schema coupling | Persisted payloads must stay readable across deploys | None | None |

The persisted-payload coupling is the underrated cost. Once commands are durable, the payload is a published schema with in-flight consumers across deployments: fields may be added, never renamed or removed, and `schema_version` must be honoured by handlers.

## Interview Angle

- Explaining that Retry *requires* the work to be a data object — because a method call cannot be persisted, delayed, or reissued — connects the pattern to the domain rather than reciting GoF.
- The undo question is a deliberate probe. The correct answer distinguishes undo from compensation and states plainly that a delivered SMS cannot be recalled, so the system issues a new corrective Notification and keeps both in the audit trail.
- Commands must carry values only. Volunteering the "never capture an entity or a bean" rule signals experience with a real Retry queue.
- `FOR UPDATE SKIP LOCKED` plus lease expiry is the expected answer to "how do multiple workers share the retry queue without double-sending?" — and the idempotency check in the handler is the necessary complement, since leases make at-least-once unavoidable.
- Cancelling a `PENDING` command is dequeuing, not undo. Making that distinction explicitly is a precise, differentiating point.

## Key Takeaways

- Command exists here for durability and deferral, not undo: it is what allows a Retry to outlive the process that first attempted Delivery.
- Commands carry values only — IDs, keys, a variables map — and are versioned, because persisted payloads must survive deployments.
- Commands are imperative and single-handler; Events are past-tense facts with any number of consumers. A retry queue holds Commands.
- Undo is unavailable because Delivery crosses a trust boundary; use a compensating Notification and keep both actions in the audit trail.
- Lease-based claiming with `FOR UPDATE SKIP LOCKED` gives competing consumers on one table, and makes handler-level Idempotency mandatory rather than optional.
- Replay is a status transition on an already-complete description of the work, which is why Command makes operator recovery cheap.
