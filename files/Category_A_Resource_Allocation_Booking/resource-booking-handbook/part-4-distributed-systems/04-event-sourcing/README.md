# Event Sourcing

> Instead of storing current state and overwriting it, store every state change as an immutable event and derive current state by replay. When does this actually pay off for a booking system?

**Depends on:** [Redis and Kafka in Booking Systems](../03-redis-and-kafka-in-booking-systems/README.md), [Part II — State Machines](../../part-2-domain-model/12-state-machines/README.md)
**Used by:** [Saga and Outbox](../05-saga-and-outbox/README.md)

## Core Idea

Event sourcing stores the sequence of domain events that happened to an aggregate (`HoldCreated`, `PaymentSucceeded`, `ReservationConfirmed`) as the system of record, rather than storing only the current row state. Current state becomes a derived view (replay the events), not the primary artifact. This is a significant architectural commitment, not a default — it pays off specifically where audit history, temporal queries, and reliable event replay matter more than the complexity cost, which for booking systems is usually the Reservation/Allocation/Payment lifecycle, not every entity in the system.

## Concept

### State as a fold over events, not a stored row

```mermaid
flowchart LR
    E1[HoldCreated] --> E2[ItemAdded]
    E2 --> E3[PaymentSucceeded]
    E3 --> E4[ReservationConfirmed]
    E1 & E2 & E3 & E4 --> Fold[fold/replay]
    Fold --> State[Current Reservation state]
```

Instead of a `reservations` table row being directly mutated by each transition (Part II, Chapter 2's approach — the conventional, and for most entities, correct approach), an event-sourced Reservation is reconstructed by replaying its event stream: `Reservation.empty().apply(HoldCreated).apply(ItemAdded).apply(PaymentSucceeded).apply(ReservationConfirmed)` yields the current state.

### Why this is attractive specifically for Reservation/Payment

Booking systems already need durable audit trails (an Invoice's payment history, a reservation's full modification history for customer support and dispute resolution) and already need to react to fine-grained lifecycle events (Part II, Chapter 12's coupling table). Event sourcing makes the audit trail *the* system of record instead of a separate log bolted on beside a mutable row — there's no way for the audit trail to drift from "what actually happened" because they're the same data. It also makes temporal queries ("what was this reservation's state as of last Tuesday") a natural replay-up-to-a-point operation rather than requiring a separate history table maintained by triggers or application code discipline.

### The cost

Every read of current state requires either a replay (expensive for long event streams) or a maintained snapshot/projection (adds complexity: the projection must be kept in sync, and snapshot invalidation on replay logic changes is a real operational concern). Querying "all reservations with status CONFIRMED" — trivial with a mutable row and a `status` column — requires either a maintained projection table (which is, in effect, exactly the mutable-row model, kept as a read-side cache) or an expensive full replay across all streams. In practice, nearly every event-sourced system pairs the event log with a projected read model — meaning event sourcing doesn't replace CQRS (Part III, Chapter 4), it becomes its underlying write-side mechanism, with the projection filling the same role the "read model" always played.

### Where event sourcing is and isn't justified in this domain

| Entity | Event-source it? | Reasoning |
|---|---|---|
| Reservation, Payment | Often yes | Rich audit/dispute requirements, fine-grained lifecycle already modeled as events |
| Inventory bucket counters | Almost never | High-frequency numeric mutation; replaying thousands of increments/decrements to answer "what's the count" is pure overhead versus a directly maintained counter |
| Resource (catalog data) | Rarely | Low mutation frequency, little audit value in most domains |

This table is a direct application of a general principle: event source the entities whose *history* is valuable, not the entities whose *current value* is all that ever matters.

## Model / Design

```java
public sealed interface ReservationEvent permits HoldCreated, ItemAdded, PaymentSucceeded, ReservationConfirmed {}

public class Reservation {
    private ReservationStatus status;
    private final List<ReservationItem> items = new ArrayList<>();

    public static Reservation replay(List<ReservationEvent> history) {
        Reservation r = new Reservation();
        history.forEach(r::apply);
        return r;
    }

    private void apply(ReservationEvent event) {
        switch (event) {
            case HoldCreated e -> this.status = ReservationStatus.HELD;
            case ItemAdded e -> this.items.add(e.item());
            case PaymentSucceeded e -> this.status = ReservationStatus.PAID;
            case ReservationConfirmed e -> this.status = ReservationStatus.CONFIRMED;
        }
    }
}
```

Java's sealed interfaces + pattern matching (`switch` over a sealed type) make the event-application logic exhaustive and compiler-checked — adding a new event type without handling it in `apply` fails to compile, which is a meaningful correctness benefit for a mechanism this central.

## Database

```sql
CREATE TABLE reservation_events (
    id               BIGSERIAL PRIMARY KEY,
    reservation_id   UUID NOT NULL,
    event_type       VARCHAR(64) NOT NULL,
    event_payload    JSONB NOT NULL,
    sequence_number  INT NOT NULL,
    occurred_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (reservation_id, sequence_number)   -- enforces strict ordering per aggregate
);

-- Read-model projection, kept in sync by a projector consuming this table/stream
CREATE TABLE reservation_projections (
    reservation_id UUID PRIMARY KEY,
    status         VARCHAR(32) NOT NULL,
    last_event_seq INT NOT NULL
);
```

The `UNIQUE (reservation_id, sequence_number)` constraint is what prevents two concurrent writers from both claiming to write "event #7" for the same reservation — a form of optimistic concurrency control (Chapter 2) applied specifically to the append-only event log.

## Tradeoffs

| | Conventional mutable-row model (Part II default) | Event sourcing |
|---|---|---|
| Simplicity | Simpler; most engineers already know this model | Significant conceptual and operational overhead |
| Audit trail | Requires a separate, potentially drifting history mechanism | Built in, by construction, cannot drift |
| Query performance | Fast, direct | Requires projections; raw replay is slow for long streams |
| Recommendation | Default for most entities | Reserve for entities with genuine audit/dispute/temporal-query value — Reservation and Payment are the strongest candidates in this domain |

## Interview Angle

- "Would you event-source the Reservation aggregate?" — a strong answer weighs the audit-trail benefit against projection complexity, rather than treating event sourcing as an automatic upgrade. Interviewers are often testing whether a candidate applies architectural patterns because they fit, not because they're fashionable.
- A good, specific point to raise: event sourcing doesn't eliminate the need for a read model — it becomes the write side of a CQRS setup, with a projection filling the query role.

## Key Takeaways

- Event sourcing stores state transitions as the system of record; current state is derived by replay or maintained via a projection.
- It pays off where audit trail, dispute resolution, and temporal queries have real business value — Reservation and Payment are the strongest candidates in this domain; high-frequency numeric counters (Inventory) are the weakest.
- Event sourcing and CQRS are complementary, not competing — the event log is the write side, a projection is the read side.
- A strict per-aggregate sequence-number uniqueness constraint provides the concurrency control for the append-only event log itself.
- Next: [Saga and Outbox](../05-saga-and-outbox/README.md) covers coordinating multi-step, cross-aggregate workflows (like Reservation → Payment → Allocation) without a single ACID transaction.
