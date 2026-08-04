# Saga and Outbox

> Reservation, Payment, and Allocation are separate aggregates by design (Part II, Chapter 1). Coordinating a workflow across them without a single ACID transaction is what sagas exist to do.

**Depends on:** [Event Sourcing](../04-event-sourcing/README.md), [Part II — Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Part III — Event-Driven Architecture](../../part-3-architecture/04-event-driven-architecture-and-cqrs/README.md)
**Used by:** [Failure Recovery and Idempotency](../08-failure-recovery-and-idempotency/README.md)

## Core Idea

A saga is a sequence of local transactions, each in a different aggregate/service, coordinated so that if a later step fails, earlier steps are undone via explicit **compensating actions** — because there is no cross-service ACID rollback available. Booking a reservation that requires a hold, a payment, an allocation, and a ticket is a canonical saga: each step is a real, committed local transaction, and a failure partway through must be compensated, not rolled back.

## Concept

### The booking saga

```mermaid
sequenceDiagram
    participant Res as Reservation Service
    participant Pay as Payment Service
    participant Alloc as Allocation Service
    participant Tick as Ticket Service

    Res->>Res: create Hold (local transaction, commits)
    Res->>Pay: charge (local transaction, commits)
    alt payment succeeds
        Pay->>Alloc: allocate unit (local transaction, commits)
        alt allocation succeeds
            Alloc->>Tick: issue ticket (local transaction, commits)
        else allocation fails (sold out during processing)
            Alloc->>Pay: compensate: refund
            Pay->>Res: compensate: release hold
        end
    else payment fails
        Pay->>Res: compensate: release hold
    end
```

Each arrow represents a committed local transaction plus an event/message triggering the next step — never a distributed transaction spanning services. If Allocation fails after Payment succeeded, there is no way to "roll back" the payment transaction from the outside; the only option is to explicitly call a refund operation, which is itself a new, separate transaction — a **compensating action**, not an undo.

### Orchestration vs. choreography

Two ways to coordinate the steps:

- **Orchestration**: a central coordinator (a saga orchestrator) explicitly calls each step in sequence and decides what compensating action to trigger on failure. Easier to reason about and debug (the whole workflow is visible in one place) but introduces a central component with its own availability requirements.
- **Choreography**: each service reacts to events from the previous step and publishes its own event when done, with no central coordinator — this is the event-driven coupling table from Part II, Chapter 12, extended to include compensating events (`PaymentFailed` triggers `Reservation`'s own hold-release logic, without any orchestrator telling it to).

For the specific booking saga above, orchestration is generally preferred once more than two or three steps are involved — choreography's failure paths (which service is responsible for which compensation, in what order) become hard to reason about as the chain grows, because there's no single place to read the whole workflow.

### The outbox pattern — solving the "publish and commit" atomicity gap

Each step above needs to both commit its local transaction *and* reliably notify the next step. If these two things aren't atomic, a crash between them (transaction committed, event never published) leaves the saga stuck — this is exactly the gap [Part III, Chapter 4](../../part-3-architecture/04-event-driven-architecture-and-cqrs/README.md) flagged and deferred to this chapter.

```mermaid
flowchart LR
    subgraph Transaction[Single local DB transaction]
        Write[Update aggregate state]
        Outbox[INSERT into outbox table]
    end
    Transaction --> Relay[Outbox Relay Process]
    Relay -->|polls outbox, publishes, marks sent| Bus[Event Bus]
```

Writing the event into an `outbox` table in the *same* database transaction as the aggregate update guarantees the two either both happen or neither does — ordinary ACID guarantees, since both are just rows in the same database. A separate relay process (polling the outbox table, or using a change-data-capture tool like Debezium reading the database's write-ahead log) then publishes each outbox row to the actual event bus and marks it sent.

```sql
CREATE TABLE outbox (
    id           UUID PRIMARY KEY,
    aggregate_id UUID NOT NULL,
    event_type   VARCHAR(64) NOT NULL,
    payload      JSONB NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ    -- null until the relay successfully publishes it
);

-- Application code, in one transaction:
-- 1. UPDATE reservations SET status = 'CONFIRMED' WHERE id = :id;
-- 2. INSERT INTO outbox (...) VALUES (...);
-- COMMIT — both rows exist, or neither does.
```

The relay's own publish step must be idempotent-tolerant (it may publish the same row twice if it crashes between publishing and marking `published_at`) — which is, once again, exactly why Part II, Chapter 12's idempotent-handler requirement is not optional infrastructure ceremony, but the specific mechanism that makes the outbox pattern's at-least-once relay behavior safe.

## Model / Design

```java
public class BookingSagaOrchestrator {
    public void run(ReservationId reservationId) {
        try {
            paymentService.charge(reservationId);
        } catch (PaymentFailedException e) {
            reservationService.releaseHold(reservationId);
            return;
        }
        try {
            allocationService.allocate(reservationId);
        } catch (AllocationFailedException e) {
            paymentService.refund(reservationId);      // compensate payment
            reservationService.releaseHold(reservationId);
            return;
        }
        ticketService.issue(reservationId);
    }
}
```

Every step and every compensation here is itself expected to be idempotent and safely retryable — a saga step that partially fails (e.g., the refund call times out but actually succeeded server-side) must be safe to retry without double-refunding, which is Part IV, Chapter 8's subject.

## Tradeoffs

| | Orchestration | Choreography |
|---|---|---|
| Visibility | Whole workflow in one place | Scattered across services' event handlers |
| Coupling | Orchestrator knows about all services | Services only know about events, not each other |
| Best fit | 3+ step workflows, complex compensation logic | Simple, 2-step reactions |

## Interview Angle

- "How do you handle a payment succeeding but allocation failing afterward?" is a direct saga-compensation question — the answer must include an explicit refund/compensation call, not "roll back the transaction," which doesn't exist across service boundaries.
- The outbox pattern, named specifically in response to "how do you guarantee the event gets published," is one of the highest-signal details a candidate can offer in a distributed-systems-focused booking interview.

## Key Takeaways

- A saga coordinates multi-step workflows across separate aggregates/services using committed local transactions plus explicit compensating actions — there is no cross-service rollback.
- Orchestration centralizes workflow logic and compensation decisions; choreography distributes it via events — orchestration scales better for workflows with 3+ steps or complex compensation.
- The outbox pattern (write event + aggregate update in one local transaction, relay asynchronously) is the standard fix for the "commit and publish" atomicity gap.
- Every saga step and compensation must be idempotent and safely retryable, connecting directly to Chapter 8's failure-recovery treatment.
- Next: [CAP Theorem and Consistency](../06-cap-theorem-and-consistency/README.md) covers the consistency-model choices underlying all of this.
