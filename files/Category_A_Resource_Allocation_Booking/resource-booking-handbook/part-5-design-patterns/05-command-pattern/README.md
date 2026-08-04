# Command Pattern

> Encapsulating a request as an object — the shape underlying saga steps, retry queues, and audit-logged operations already used in Part IV.

**Depends on:** [Part IV — Saga and Outbox](../../part-4-distributed-systems/05-saga-and-outbox/README.md), [Part IV — Retries, DLQ, and Backpressure](../../part-4-distributed-systems/09-retries-dlq-and-backpressure/README.md)
**Used by:** Part VI case studies

## Core Idea

The Command pattern turns a request (and its parameters) into a standalone object with a uniform `execute()` method, rather than a direct method call. This matters wherever a request needs to be queued, retried, logged, or undone independently of the moment it was originally issued — which describes nearly every write operation in a booking system once Part IV's concurrency and failure-recovery concerns are taken seriously.

## Concept

### Why a direct method call isn't always enough

`reservationService.confirm(id)` is a perfectly good direct call when execution is synchronous and immediate. It stops being enough the moment the operation needs to be: retried later with backoff (Part IV, Chapter 9), queued for a background worker (Part III, Chapter 10), logged for audit before execution, or composed as one step in a saga (Part IV, Chapter 5) that might need to replay from a specific point. Each of these needs the request itself — not just its immediate execution — to be a first-class, storable, inspectable thing.

### The pattern

```java
public interface Command {
    void execute();
    String idempotencyKey();
}

public class ConfirmReservationCommand implements Command {
    private final ReservationId reservationId;
    private final ReservationService service;
    private final String idempotencyKey;

    public void execute() {
        service.confirm(reservationId);
    }
    public String idempotencyKey() { return idempotencyKey; }
}
```

A `CommandQueue` (or a real message queue, per Part IV, Chapter 3) can now hold `Command` objects generically, regardless of what each one actually does — retry logic, backoff, and dead-lettering (Part IV, Chapter 9) are written once, against the `Command` interface, and apply uniformly to every kind of operation that implements it.

```java
public class RetryingCommandExecutor {
    public void executeWithRetry(Command command, int maxAttempts) {
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                command.execute();
                return;
            } catch (RetryableException e) {
                sleep(backoffDelay(attempt));
            }
        }
        deadLetterQueue.publish(command);
    }
}
```

This is precisely the generic retry/backoff/DLQ machinery from Part IV, Chapter 9, now shown operating on any `Command`, not just one specific operation — the payoff of the pattern is exactly this reusability.

### Command as saga steps

Each step in the [Chapter 5 booking saga](../../part-4-distributed-systems/05-saga-and-outbox/README.md) (charge payment, allocate unit, issue ticket) is naturally a `Command`, and each compensating action (refund, release hold) is naturally a *different* `Command` associated with the same step — an orchestrator holding a list of `(Command, CompensatingCommand)` pairs has a clean, uniform way to execute forward and, on failure, execute compensations in reverse order.

```java
public record SagaStep(Command forward, Command compensation) {}
```

### Undo/redo

Because a Command object holds everything needed to execute an operation, it can also hold everything needed to construct its inverse — this is where Command's classic "undo" use case appears, and it maps directly onto compensating actions: `ChargePaymentCommand`'s natural undo is `RefundPaymentCommand`, which is exactly the compensation step from the saga chapter, now understood as a design-pattern-level concept rather than a one-off saga mechanic.

## Where NOT to use Command

For a simple, synchronous, never-retried, never-queued operation — most read operations, and many simple writes with no failure-recovery requirements — wrapping a method call in a `Command` object adds ceremony with no payoff. The pattern earns its place specifically when an operation needs to be treated as data: queued, retried, logged, or composed into a larger workflow.

## Tradeoffs

| | Direct method call | Command object |
|---|---|---|
| Simplicity | Higher | Lower — extra class per operation type |
| Retryability / queueability | Not supported without extra plumbing | Native — the object itself is the queueable unit |
| Undo/compensation | Requires separate, ad hoc logic | Natural — compensating command alongside forward command |
| Best fit | Simple, synchronous, unretried operations | Saga steps, background job payloads, anything audit-logged before execution |

## Interview Angle

- "How would you implement retry logic generically across different kinds of operations?" is a direct Command-pattern probe — the strong answer wraps operations in a common interface rather than writing bespoke retry logic per operation type.
- Connecting Command directly to saga compensation (a forward command and its associated compensating command) demonstrates the pattern isn't abstract theory — it's the actual shape of the machinery Part IV already built.

## Key Takeaways

- Command encapsulates a request as an object with a uniform `execute()` method, making it possible to queue, retry, log, and compose operations generically.
- Part IV's retry/backoff/DLQ machinery and saga orchestration are both naturally expressed in terms of Command objects, once named as such.
- Compensating actions in a saga are a direct application of Command's classic undo/redo use case.
- Skip Command for simple, synchronous, never-retried operations — most reads and many simple writes don't need this.
- Next: [Specification Pattern](../06-specification-pattern/README.md) covers composing eligibility/business rules (like promotion eligibility or allocation constraints) as reusable, combinable objects.
