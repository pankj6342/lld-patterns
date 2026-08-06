# Event-Driven State Transitions

> What changes when a Trigger arrives from a queue instead of a method call — duplicates, reordering, unknown senders, and no caller to return an error to.

**Depends on:** [Part I — Triggers vs Actions vs Side Effects](../../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md), [Part II — Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Part II — Guard](../../part-2-domain-model/05-guard/README.md), [Part II — Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Layered Architecture for Stateful Systems](../01-layered-architecture-for-stateful-systems/README.md), [Explicit vs Implicit Modeling](../03-explicit-vs-implicit-modeling/README.md)
**Used by:** [API Design for Stateful Resources](../05-api-design-for-stateful-resources/README.md), [Timers and Scheduled Transitions](../08-timers-and-scheduled-transitions/README.md), [Part IV — Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [Part IV — Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)

## Core Idea

A synchronous Trigger has three properties the transition-evaluation layer quietly relies on: it arrives exactly once, it arrives in the order the caller intended, and there is a caller waiting who can be told "no". Move the same Trigger onto a queue or topic and all three properties disappear. The machine definition does not change — the *intake layer* must absorb the difference, and the Guards must be written knowing that a Trigger they already honored may show up again five minutes later.

## Concept

### Commands and event-derived Triggers are not the same thing

Two distinct things arrive over a broker, and conflating them is the root of most event-driven lifecycle bugs.

A **command message** is an instruction addressed to this Context: "start trip 42." It names the Trigger, it expects to be honored, and if it cannot be honored that is an error somebody needs to know about. It is a Trigger in transit.

A **domain event** is a statement of fact published by another service with no knowledge of this machine: `PaymentCaptured{orderId, amount}`. It is not a Trigger. It becomes one only after the intake layer *interprets* it — deciding that `PaymentCaptured` for an order in `PLACED` means the Trigger `paymentCaptured`, and that the same event for an order in `CANCELLED` means "initiate a refund," which is a different Trigger entirely.

```mermaid
flowchart TD
    subgraph EXT["External world"]
        CMD["Command message<br/>StartTripCommand{tripId, triggerId}"]
        EVT["Domain event<br/>PaymentCaptured{orderId, amount, eventId}"]
    end
    subgraph INTAKE["Intake layer — the only layer that knows about the broker"]
        D["Deserialize + validate schema"]
        DEDUP["Deduplicate on triggerId / eventId"]
        MAP["Interpret: event -> Trigger,<br/>using current status if needed"]
        D --> DEDUP --> MAP
    end
    CMD --> D
    EVT --> D
    MAP --> ENG["Transition-evaluation layer<br/>(unchanged from Chapter 1)"]
    ENG --> ACK{"Outcome"}
    ACK -->|Permitted / AlreadyApplied| A1["ack the message"]
    ACK -->|GuardRejected, retryable| A2["nack -> redeliver with backoff"]
    ACK -->|NotDefined / permanently invalid| A3["ack + route to DLQ or drop deliberately"]
```

The interpretation step in the middle is the piece that does not exist in a synchronous design, and it must be explicit code with its own tests. An event's *meaning as a Trigger* is a function of the event type **and** the Context's current State — which is why interpretation belongs in the intake layer, where it may read the Context, and not in the broker configuration.

### At-least-once delivery makes duplicate Triggers normal

Every mainstream broker delivers at least once. A duplicate is not an anomaly to be logged and investigated; it is a Tuesday. A rebalance, a consumer restart mid-processing, a slow ack, a producer retry after a timeout — all produce the same message twice.

The critical distinction, and the single most important sentence in this chapter: **a duplicate Trigger is not an Invalid Transition.** `startTrip` arriving for a Trip already `IN_PROGRESS` because of a redelivery must be answered "already done, nothing to do, ack" — not rejected. Rejecting it produces a poison message that redelivers forever, or a DLQ full of successes.

Three mechanisms distinguish the two cases, in increasing order of strength.

**Trigger-identity deduplication (strongest, always prefer).** Every command carries a `triggerId` that is stable across retries of the *same logical attempt*. The Transition Log has a unique index on `(context_id, trigger_id)`. Before evaluating, look it up: if present, this exact attempt already succeeded — return the recorded outcome and ack. This is the Idempotent Transition property, and it works regardless of what State the Context is now in, including several States later.

**Target-State reentry (weaker, useful as a fallback).** If the Context is already in the Transition's target State and the Transition is marked `idempotentReentry`, treat the attempt as a satisfied no-op. This handles duplicates from producers that do not supply a stable id, but it is unsound in cyclic machines: a vending machine that legitimately returns to `Idle` many times cannot distinguish "duplicate cancel" from "second, genuine cancel."

**Monotonic sequence fencing (for ordering, not duplication).** Events carrying a producer-assigned monotonic sequence or version let the intake layer drop anything older than what has already been applied.

```mermaid
sequenceDiagram
    participant B as Broker
    participant C as Consumer (intake)
    participant DB as DB (transition_log)
    participant E as Engine

    B->>C: StartTrip{tripId=42, triggerId=k1}
    C->>DB: SELECT 1 FROM transition_log WHERE context_id=42 AND trigger_id='k1'
    DB-->>C: no rows
    C->>E: evaluate(status=DRIVER_ASSIGNED, START_TRIP)
    E-->>C: Permitted -> IN_PROGRESS
    C->>DB: UPDATE trips; INSERT transition_log(trigger_id='k1'); COMMIT
    C--xB: ack lost (network blip)
    B->>C: StartTrip{tripId=42, triggerId=k1}  (redelivery)
    C->>DB: SELECT 1 ... trigger_id='k1'
    DB-->>C: 1 row
    Note over C: AlreadyApplied — NOT an Invalid Transition
    C->>B: ack
```

### Guards must be idempotence-aware, not merely correct

A Guard written for synchronous invocation asks "is this move legal right now?" A Guard on an event-driven path must additionally tolerate being asked *after* the move has already happened. Concretely, three Guard patterns break under at-least-once delivery.

**Guards with side effects.** A Guard that increments a counter ("allow at most 3 reassignment attempts" implemented by incrementing on evaluation) will exhaust the budget through duplicate deliveries alone. Guards are pure predicates; the counter is mutated by an Action on the successful Transition, never by the Guard.

**Guards that read a moving external value.** "Allow `completeTrip` if the driver is within 50m of the dropoff" evaluated on a redelivery five minutes later reads a *different* driver location and now fails, turning a completed trip into a stuck message. The fix is that the Guard's input facts must come from the *event payload* — the location as observed when the event was produced — not from a live lookup at consumption time. This is a strengthening of the "pass facts in" rule from [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md): for event-driven Triggers, the facts must be *carried by the event*, because the moment of production and the moment of evaluation are unboundedly far apart.

**Guards that assume the current State is the origin State.** After a duplicate, the Context has moved on. `NotDefined` is the *expected* result, not an error — which is why the dedup check must precede the definition lookup, exactly as ordered in [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md)'s request-path flowchart.

### There is no caller to reject to

Synchronously, an Invalid Transition becomes a `409` and the caller decides what to do. On a queue, the "caller" is a broker that only understands ack and nack, and nack means *try again*, which is the wrong response to a permanent rejection. Retrying a `NotDefined` result a thousand times will not make the Transition legal.

The consumer must therefore classify every rejection as transient or permanent, and this classification is a design decision per Trigger type, not a global policy.

| Outcome | Nature | Consumer action |
|---|---|---|
| `Permitted` | success | commit, ack |
| `AlreadyApplied` | success (duplicate) | ack, no write |
| `GuardRejected` on a fact that may change (driver not yet near pickup) | transient | nack with backoff, bounded attempts |
| `GuardRejected` on an immutable fact (actor not authorized) | permanent | ack, emit rejection event, DLQ the message |
| `NotDefined`, Context already past this State | benign | ack, count a metric, do not alert |
| `NotDefined`, Context nowhere near this State | genuine bug or lost event | ack, DLQ, alert |
| Context not found | possibly out-of-order arrival | nack with backoff, then DLQ |
| DB conflict (`version` mismatch) | transient | retry immediately, small bounded count |

The two `NotDefined` rows are distinguished by asking whether the target State is *behind* or *ahead of* the current State in the machine's topology — a question only answerable because the machine is inspectable data ([Chapter 2](../02-state-pattern-vs-transition-table-vs-framework/README.md)). "Complete" arriving for an already-`COMPLETED` trip is behind and benign; "complete" arriving for a `REQUESTED` trip is ahead, meaning `assignDriver` and `startTrip` were lost or reordered, and that deserves a page.

Out-of-order arrival deserves one more architectural note: **partition by Context id**. A broker that guarantees ordering within a partition (Kafka, or a FIFO queue with a message group) keyed on `context_id` gives per-Context ordering for free and eliminates the majority of reordering scenarios, at the cost of tying throughput per Context to a single consumer. This is the same sharding argument developed in [Scaling Stateful Services](../10-scaling-stateful-services/README.md), and the residual cases — reordering *across* producers, which partitioning cannot fix — are handled in [Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md).

### Emitting events as the Action, not instead of the Transition

An event-driven lifecycle both consumes and produces events. The produced event is an **Action** ([Action](../../part-2-domain-model/07-action/README.md)) — `TripStarted` is published *because* the Transition committed, from the outbox, after commit. Publishing it before the commit, or in place of writing the Status, is the mistake that makes the Transition Log and the event stream disagree. The event stream is derived from the log; the log is authoritative. That relationship inverts only under full event sourcing, which is [Event Sourcing for State History](../../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md).

## Model / Design

The Trip lifecycle with Trigger sources annotated. The topology is identical to the synchronous version; only the arrival mechanism differs.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip (API command)
    Requested --> DriverAssigned : driverMatched (event from matching service) [driverStillAvailable]
    Requested --> Expired : noDriverTimeout (timer)
    Requested --> Cancelled : cancel (API command)
    DriverAssigned --> InProgress : startTrip (event from driver app) [nearPickupAtEventTime]
    DriverAssigned --> Requested : driverCancel (event from driver app) [reassignAttempts < 3]
    DriverAssigned --> Cancelled : cancel (API command)
    InProgress --> Completed : completeTrip (event from driver app) [dropoffConfirmed]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Three of these Triggers arrive over a broker with at-least-once semantics, one arrives from a timer, and three arrive synchronously from an API. The evaluation layer cannot tell the difference, and that is the design goal: **one machine definition, several intake adapters.**

### Consumer pipeline

```mermaid
flowchart TD
    M["Message from topic trip.events<br/>(partitioned by trip_id)"] --> V{"Schema valid?"}
    V -->|no| DLQ1["DLQ immediately — no retry<br/>will fix a malformed payload"]
    V -->|yes| ID{"trigger_id present?"}
    ID -->|no| REJ["DLQ + alert: producer contract violation"]
    ID -->|yes| TX["BEGIN TX"]
    TX --> DUP{"trigger_id in transition_log<br/>for this context?"}
    DUP -->|yes| ACK1["COMMIT (no-op); ack;<br/>metric: duplicate_trigger"]
    DUP -->|no| LOAD["SELECT context (id, status, version)"]
    LOAD --> INTERP["Interpret event + status -> Trigger"]
    INTERP --> EVAL["engine.evaluate(snapshot, trigger, factsFromPayload)"]
    EVAL --> CL{"Classify outcome"}
    CL -->|Permitted| W["UPDATE status/version; INSERT log;<br/>INSERT outbox; COMMIT; ack"]
    CL -->|GuardRejected transient| NACK["ROLLBACK; nack with backoff"]
    CL -->|GuardRejected permanent| DLQ2["COMMIT rejection record; ack; DLQ"]
    CL -->|NotDefined, behind| ACK2["ack; metric: stale_trigger"]
    CL -->|NotDefined, ahead| DLQ3["ack; DLQ; ALERT — lost or reordered event"]
```

The `BEGIN TX` before the dedup check is deliberate: the dedup read and the log insert must be in the same transaction, or two concurrent deliveries of the same `trigger_id` can both see "no rows" and both proceed. The unique index is the real defense; the read is an optimization that avoids the exception in the common case.

## Code

The Trigger carries its own identity and the facts its Guards need. This is a contract with producers, not an implementation detail.

```java
package com.handbook.statemachine.intake;

public record Trigger(
        TriggerType type,
        String triggerId,          // stable across retries of the SAME logical attempt
        Instant observedAt,        // when the producer observed the fact, not when we read it
        Actor actor,
        Map<String, Object> payload
) {}
```

The consumer. Note that it contains no business rules — only classification of the engine's verdict into broker semantics.

```java
@Component
class TripEventConsumer {

    private final TripTransitionApplier applier;
    private final EventInterpreter interpreter;

    @KafkaListener(topics = "trip.events", concurrency = "8")   // partitioned by trip_id
    void onMessage(ConsumerRecord<String, TripEvent> record, Acknowledgment ack) {
        UUID tripId = UUID.fromString(record.key());
        TripEvent event = record.value();

        try {
            Outcome outcome = applier.apply(tripId, event, interpreter);
            switch (outcome) {
                case APPLIED, DUPLICATE, STALE -> ack.acknowledge();
                case PERMANENTLY_REJECTED      -> { deadLetter(record, "rejected"); ack.acknowledge(); }
                case AHEAD_OF_STATE            -> { alertAndDeadLetter(record); ack.acknowledge(); }
            }
        } catch (TransientRejectionException | ConcurrentTransitionException e) {
            // no ack: broker redelivers with backoff
            throw e;
        }
    }
}
```

Interpretation — the event-to-Trigger mapping that only exists on the event-driven path:

```java
@Component
class EventInterpreter {

    /** An event's meaning as a Trigger can depend on the Context's current State. */
    Optional<Trigger> toTrigger(TripEvent event, TripStatus current) {
        return switch (event) {
            case TripEvent.DriverMatched m -> Optional.of(
                    Trigger.of(ASSIGN_DRIVER, m.eventId(), m.observedAt(), m.actor(),
                               Map.of("driverId", m.driverId())));

            case TripEvent.DriverArrivedAndStarted s -> Optional.of(
                    Trigger.of(START_TRIP, s.eventId(), s.observedAt(), s.actor(),
                               // the location AS OBSERVED, so a redelivery evaluates identically
                               Map.of("driverLocation", s.location())));

            // Same event, two meanings, chosen by current State.
            case TripEvent.PaymentCaptured p -> Optional.of(
                    current == CANCELLED
                        ? Trigger.of(REFUND_PAYMENT, p.eventId(), p.observedAt(), p.actor(), Map.of())
                        : Trigger.of(CONFIRM_PAYMENT, p.eventId(), p.observedAt(), p.actor(), Map.of()));

            case TripEvent.DriverHeartbeat h -> Optional.empty();   // not a Trigger at all
        };
    }
}
```

The applier: dedup inside the transaction, then the unchanged evaluation call, then classification.

```java
@Service
class TripTransitionApplier {

    @Transactional
    Outcome apply(UUID tripId, TripEvent event, EventInterpreter interpreter) {
        if (log.existsByContextAndTriggerId(tripId, event.eventId())) return Outcome.DUPLICATE;

        Trip trip = trips.findById(tripId).orElseThrow(TransientRejectionException::new);
        Trigger trigger = interpreter.toTrigger(event, trip.status()).orElse(null);
        if (trigger == null) return Outcome.STALE;                 // event carries no Trigger meaning

        GuardFacts facts = GuardFacts.fromPayload(trigger.payload());   // never a live lookup
        var result = engine.evaluate(trip.snapshot(), trigger, facts);

        return switch (result) {
            case TransitionResult.Permitted<TripStatus> p -> {
                trip.applyTransition(p.to(), trigger);
                outbox.enqueue(tripId, p.actions(), trigger);
                yield Outcome.APPLIED;
            }
            case TransitionResult.AlreadyApplied<TripStatus> a -> Outcome.DUPLICATE;
            case TransitionResult.GuardRejected<TripStatus> g -> {
                if (g.retryable()) throw new TransientRejectionException(g.reason());
                yield Outcome.PERMANENTLY_REJECTED;
            }
            case TransitionResult.NotDefined<TripStatus> n ->
                    engine.isBehind(trip.status(), n.trigger()) ? Outcome.STALE : Outcome.AHEAD_OF_STATE;
        };
    }
}
```

## Database

The inbox is not a separate table when the Transition Log already records `trigger_id` — the log *is* the inbox, and that is a genuine simplification worth taking. The only requirement is a unique constraint.

```sql
-- Makes duplicate application impossible at the storage layer, not just unlikely.
CREATE UNIQUE INDEX idx_transition_log_trigger_id
    ON transition_log (context_id, trigger_id)
    WHERE trigger_id IS NOT NULL;
```

Events that are *not* Triggers, or that were rejected, leave no log row — so a separate table is needed when the requirement is "prove we saw every message," e.g. for reconciliation with a producer.

```sql
CREATE TABLE consumed_event (
    event_id     VARCHAR(128) PRIMARY KEY,      -- producer-assigned, globally unique
    context_id   UUID,
    topic        VARCHAR(128) NOT NULL,
    partition_no INT          NOT NULL,
    offset_no    BIGINT       NOT NULL,
    outcome      VARCHAR(24)  NOT NULL,
    observed_at  TIMESTAMPTZ  NOT NULL,          -- producer's timestamp
    consumed_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT consumed_event_outcome_valid CHECK (outcome IN
        ('APPLIED','DUPLICATE','STALE','PERMANENTLY_REJECTED','AHEAD_OF_STATE'))
);

CREATE INDEX idx_consumed_event_context ON consumed_event (context_id, observed_at DESC);
-- Retention: this table grows with traffic, not with Context count.
CREATE INDEX idx_consumed_event_purge ON consumed_event (consumed_at);
```

```sql
-- The operational query that matters: are we silently dropping meaningful events?
SELECT topic, outcome, count(*)
  FROM consumed_event
 WHERE consumed_at > now() - INTERVAL '1 hour'
 GROUP BY 1, 2
 ORDER BY 3 DESC;
```

A rising `AHEAD_OF_STATE` count means events are being lost or reordered upstream; a rising `DUPLICATE` count is normal and only interesting if it spikes, which usually indicates a consumer that is failing to ack.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Trigger identity | Producer supplies `triggerId` | Consumer derives a hash of the payload | Producer-supplied. A payload hash cannot distinguish two genuine identical Triggers (two coins inserted). |
| Duplicate detection | Unique index on `(context_id, trigger_id)` | Target-State reentry check | Unique index. Reentry is a fallback and is unsound in cyclic machines. |
| Guard facts | Carried in the event payload | Looked up live at consumption time | Carried in the payload. A live lookup makes redelivery non-deterministic. |
| Ordering | Partition by `context_id` | Global ordering | Partition by `context_id` — per-Context ordering is what the machine needs; global ordering is unaffordable. |
| Permanent rejection | nack and let it retry | ack, record, DLQ | ack + DLQ. Retrying a `NotDefined` forever is a poison-message outage. |
| Interpretation of events | In the broker/routing config | In an explicit intake-layer interpreter | Explicit interpreter — meaning depends on current State, which routing cannot see. |
| Emitting events | Publish inside the transaction | Publish from the outbox after commit | Outbox. See [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md). |
| Inbox table | Reuse `transition_log`'s `trigger_id` | Separate `consumed_event` table | Reuse the log by default; add the table when non-Trigger events must be provably accounted for. |

## Interview Angle

- The highest-signal question is "the same event is delivered twice — what happens?" A candidate who answers "409 / reject" has conflated duplication with invalidity and will build a system that DLQs its own successes.
- Ask where the Guard gets its data on an event-driven path. Answering "it queries the driver service" reveals a Guard whose verdict changes between the first delivery and the redelivery.
- Ask how they distinguish "this event is stale" from "this event arrived before its predecessor." The good answer uses the machine topology — is the requested Transition behind or ahead of the current State — which requires the machine to be inspectable data.
- Ask what the consumer does with a Guard failure. Strong candidates immediately split transient from permanent and note that nack means retry, so nacking a permanent rejection is an infinite loop.
- Partitioning by Context id is expected as a first-line answer for ordering; the follow-up worth probing is what it does *not* fix (reordering between independent producers) and what it costs (per-Context throughput ceiling).

## Key Takeaways

- Commands are Triggers in transit; domain events are facts that the intake layer must *interpret* into Triggers, and the interpretation can depend on the Context's current State.
- A duplicate Trigger is a success to be echoed, never an Invalid Transition. Dedup on `(context_id, trigger_id)` with a unique index, inside the same transaction as the log insert.
- Guards on an event-driven path must be pure and must evaluate against facts carried in the event payload, so that a redelivery reaches the same verdict.
- The consumer must classify each engine verdict into ack / nack / DLQ; nacking a permanent rejection creates a poison message that never drains.
- Partition the topic by `context_id` to obtain per-Context ordering, which removes most reordering cases and none of the cross-producer ones.
- Published events are Actions drained from the outbox after commit; the Transition Log stays authoritative and the event stream is derived from it.
