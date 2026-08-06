# Trigger and Event

> What actually arrives to request a Transition — a command aimed at one Context, an external event that happened elsewhere, or a clock — and why the difference changes the design.

**Depends on:** [Transition](../04-transition/README.md), [Guard](../05-guard/README.md), [Part I — Triggers vs Actions vs Side Effects](../../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md)
**Used by:** [Action](../07-action/README.md), [Timeout and Timer-Driven Transitions](../10-timeout-and-timer-driven-transitions/README.md), [Part III — Event-Driven State Transitions](../../part-3-architecture/04-event-driven-state-transitions/README.md), [Part IV — Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)

## Core Idea

A Trigger is the stimulus that requests a Transition. It carries a type (which Transition to look up), a payload (facts the Guard and Actions need), and an identity (so a duplicate can be recognised). Its critical property is *arrival semantics*: a Trigger that arrives as a synchronous method call can be rejected to the caller's face, while one that arrives as an asynchronous message from another system may be duplicated, delayed, or out of order — and the machine that ignores that difference will corrupt state under load.

## Concept

### Three arrival modes

**Command-style Trigger.** An explicit, synchronous request aimed at one Context, from a caller who is waiting for an answer. `POST /trips/{id}/start`, a button press on a vending machine, `atm.enterPin("1234")`. The caller knows the Context's identity, expects a result, and can be told "no." Rejection is cheap and informative.

**Event-style Trigger.** Something happened elsewhere, and this Context should react. A `payment.captured` message from the billing service, a GPS ping crossing a geofence, a driver's app reporting arrival. The producer is not waiting, does not know the outcome, and — this is the part that matters — the message may be delivered twice, delivered late, or delivered after a subsequent message.

**Timer Trigger.** The clock fired. No human, no external system, just elapsed time: `searchTimeout`, `greenPhaseExpired`, `authenticationExpired`. Structurally these look like Events, but their scheduling and cancellation is a whole discipline, covered in [Timeout and Timer-Driven Transitions](../10-timeout-and-timer-driven-transitions/README.md).

```mermaid
flowchart TD
    subgraph CMD["Command-style"]
        C1["Caller waits"] --> C2["Trigger to known Context id"]
        C2 --> C3["Rejection returned to caller<br/>409 / 422"]
    end
    subgraph EVT["Event-style"]
        E1["Producer does not wait"] --> E2["Message must be routed<br/>to a Context id"]
        E2 --> E3["May be duplicate, late,<br/>or out of order"]
        E3 --> E4["Rejection has nowhere to go<br/>-> DLQ or ignore-by-policy"]
    end
    subgraph TMR["Timer"]
        T1["Clock fires"] --> T2["Must verify Context is still<br/>in the expected State"]
    end
```

### Why the difference is structural, not cosmetic

Four design decisions differ between the two, and each is a real defect if got wrong.

**Where rejection goes.** A command rejection returns to the caller as an HTTP status. An event rejection has no caller. It must go somewhere: a dead-letter queue for genuine errors, or be classified as an *expected* rejection and dropped. The classification matters — a `payment.captured` event for an already-`COMPLETED` Trip is not an error, it is a duplicate, and dead-lettering it will page someone at 3am. Distinguishing "invalid because duplicate" from "invalid because genuinely inconsistent" is the core of [Part IV — Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md).

**Identity requirements.** A command can rely on the client sending an `Idempotency-Key` header. An event *must* have a stable id from the producer, because at-least-once delivery makes duplicates a certainty rather than a possibility.

**Routing.** A command names its Context in the URL. An event names a business fact, and the consumer must derive the Context id — `payment.captured` carries an `orderId`, and mapping that to a Trip requires a lookup that may find nothing (the event arrived before the Trip was created) or find several.

**Ordering.** Commands from one user are naturally ordered by that user's own sequencing. Events are not. A `driverArrived` event may arrive after `tripStarted`, and the machine must decide whether that is a stale message to drop or a real inconsistency to alarm on.

### The Trigger is not the Event of the Event/Notification handbook

The sibling [Event/Notification handbook](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-2-domain-model/02-event/README.md) defines an Event as an immutable fact broadcast to an unknown set of subscribers, whose producer is indifferent to who consumes it. That is a different object from the Trigger in this book, and the distinction is worth stating precisely because the same word is used for both.

| | Event (pub/sub sense) | Trigger / Event (state-machine sense) |
|---|---|---|
| Addressing | A Topic; subscribers unknown to the producer | Exactly one Context, identified by id |
| Intent | "This happened" | "This Context should now move" |
| Consumers | 0..N, independent | 1 — the addressed Context's machine |
| Outcome | Producer does not care | A Transition is applied or rejected |
| Duplicate handling | Deduplicated per Subscription | Deduplicated per Context, keyed on `triggerId` |
| Failure | Retried per Subscription, then DLQ | Rejected as an Invalid Transition, or dropped as stale |

The two meet at a seam: a pub/sub Event is often the *transport* for a state-machine Trigger. The billing service publishes `payment.captured` to a Topic with no knowledge of Trips; a Trip-service consumer subscribes, resolves the `orderId` to a Trip id, and constructs a `PAYMENT_CAPTURED` Trigger aimed at that one Trip. The Event fans out to many subscribers; the Trigger it produces targets one Context. Keeping the two objects distinct in code — a `PaymentCapturedEvent` DTO at the messaging boundary, a `TripTrigger` in the domain — prevents the machine from acquiring transport concerns and prevents the transport from acquiring domain rules.

### Trigger identity and idempotency

Every Trigger that can arrive twice needs a `triggerId` that is stable across retries. Its sources differ by mode: a client-supplied `Idempotency-Key` for commands, the producer's event id for events, and a deterministic composite for timers (`{contextId}:{timerName}:{scheduledFireAt}` — deliberately not a random UUID, so a re-scheduled timer firing twice is recognisable).

The `triggerId` is recorded on the [Transition Log entry](../09-transition-log-and-history/README.md), which makes deduplication a unique-index concern rather than an application one: if a Transition with this `triggerId` has already been applied to this Context, the second attempt returns the first attempt's result instead of transitioning again. The mechanics — including the case where the duplicate arrives while the first is still in flight — belong to [Part IV — Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md). What belongs here is the modelling obligation: **a Trigger without an id cannot be made idempotent, so the id is a required field, not an optional one.**

### Payload: facts, not instructions

A Trigger's payload carries what the Guard and Actions need to decide and to act. `startTrip` carries the driver's reported location, because `driverAtPickup` needs it and because capturing it at Trigger time makes the Guard pure and the decision auditable. `completeTrip` carries the final odometer reading and the route polyline, because the fare calculation needs them.

Two things must not be in a payload. **The target State** — `{"newStatus": "COMPLETED"}` lets the caller decide the outcome, bypassing the Transition table entirely; the payload says what happened, the machine decides where that leads. And **the decision itself** — `{"guardsPassed": true}` from a client is not a fact, it is a request to skip the Guards.

A payload should also carry the *time the stimulus occurred*, distinct from when it was processed. A driver's arrival at 10:04 may be processed at 10:07 because the message queue was backed up; the Guard that checks "arrived within the pickup window" must use 10:04. This is the same `occurredAt` / `recordedAt` split the Event handbook establishes, and it applies here for the same reason.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip (command)
    Requested --> DriverAssigned : assignDriver (command) [driverAvailable]
    Requested --> Cancelled : searchTimeout (timer) [noDriverFound]
    DriverAssigned --> DriverArrived : driverGeofenceEntered (event) [withinPickupGeofence]
    DriverArrived --> InProgress : startTrip (command) [riderConfirmed]
    DriverAssigned --> Cancelled : cancel (command)
    DriverArrived --> Cancelled : riderNoShowTimeout (timer) [waitedFiveMinutes]
    InProgress --> Completed : completeTrip (command) [atDropoff]
    Completed --> [*]
    Cancelled --> [*]
```

All three arrival modes in one machine, annotated by mode. This annotation is worth carrying in real diagrams: it immediately shows which Transitions can be duplicated (the events), which need a scheduled timer created and cancelled (the timers), and which are safe to reject loudly to a caller (the commands).

### Trigger types are a closed set

Like States, Trigger types should be an enum or sealed hierarchy, not free strings. A Trigger type that arrives and matches nothing in the table must be rejected as unknown rather than treated as a no-op, because "unknown trigger silently ignored" is how a renamed producer field causes a silent outage — every message accepted, nothing happening, no errors anywhere.

## Model / Design

### Fields

| Field | Type | Required | Notes |
|---|---|---|---|
| `triggerId` | String | Yes | Idempotency key; stable across retries. Client key, producer event id, or deterministic timer id |
| `type` | TriggerType (enum) | Yes | Closed set; the lookup key with the current Status |
| `contextId` | UUID | Yes | Exactly one target Context. Resolved before the machine is invoked |
| `mode` | COMMAND / EVENT / TIMER | Yes | Determines rejection handling, ordering assumptions, and metrics |
| `payload` | typed record / Map | No | Facts needed by Guards and Actions — never the target State |
| `occurredAt` | Instant | Yes | When the stimulus happened in the world |
| `receivedAt` | Instant | Yes | When this system took custody |
| `actor` | String | No | Who or what caused it; copied to the Transition Log |
| `causationId` | String | No | The upstream message or Trigger that led to this one |
| `expectedVersion` | long | No | For commands supporting conditional Transitions ([Part IV](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)) |
| `expectedStatus` | Status | No | Set by timers; the timer is stale if the Context has moved |

`expectedStatus` is the one field unique to timers and it is what makes a fired timer safe: a `riderNoShowTimeout` that fires after the Trip already started must be discarded, and comparing the Context's current Status against the Status the timer was scheduled in is how that is detected without a race.

### Relationships

| Related concept | Cardinality | Nature |
|---|---|---|
| [Context](../02-context/README.md) | Trigger → exactly 1 | Addressed to |
| [Transition](../04-transition/README.md) | `(status, type)` → 0..1 | Selects |
| [Guard](../05-guard/README.md) | payload is an input | Read by |
| [Action](../07-action/README.md) | payload is an input | Read by |
| [Transition Log entry](../09-transition-log-and-history/README.md) | 1 → 0..1 | `triggerId` and `actor` are recorded on it |
| Pending timer | timer Triggers only | Produced by |
| pub/sub Event | 1 Event → 0..N Triggers | Transport for; distinct object |

### Common mistakes

**A Trigger that names the target State.** `PATCH /trips/{id} {"status": "COMPLETED"}` is not a Trigger, it is remote-controlled field assignment. The API-level treatment is in [Part III — API Design for Stateful Resources](../../part-3-architecture/05-api-design-for-stateful-resources/README.md); the modelling point is that Triggers are verbs (`complete`), not assignments.

**One Trigger type meaning several things.** `updateTrip` with a discriminator field inside the payload. Two Transitions now depend on payload inspection rather than the table, and the machine's diagram no longer tells the truth.

**No `triggerId` on events.** Guarantees duplicate processing under at-least-once delivery. This surfaces as double-charged customers, not as an error log.

**Treating an event rejection as an error.** Dead-lettering a duplicate `payment.captured` for an already-completed Order generates alerts for correct behaviour, and teams respond by muting the alert, which loses the genuine failures too.

**Using `receivedAt` in Guards.** Makes correctness depend on queue latency. Guards read `occurredAt`.

**Free-string Trigger types.** An unmatched string silently doing nothing is worse than an exception.

## Code

The Trigger as a sealed hierarchy — the type carries its own payload shape, so a `START_TRIP` cannot be constructed without a location:

```java
package com.handbook.statemachine.domain.trip;

public sealed interface TripTrigger {

    String triggerId();
    UUID contextId();
    TriggerMode mode();
    Instant occurredAt();

    default TripTriggerType type() {
        return switch (this) {
            case RequestTrip ignored   -> TripTriggerType.REQUEST_TRIP;
            case AssignDriver ignored  -> TripTriggerType.ASSIGN_DRIVER;
            case StartTrip ignored     -> TripTriggerType.START_TRIP;
            case CompleteTrip ignored  -> TripTriggerType.COMPLETE_TRIP;
            case Cancel ignored        -> TripTriggerType.CANCEL;
            case SearchTimeout ignored -> TripTriggerType.SEARCH_TIMEOUT;
        };
    }

    record RequestTrip(String triggerId, UUID contextId, Instant occurredAt,
                       UUID riderId, Location pickup, Location dropoff) implements TripTrigger {
        public TriggerMode mode() { return TriggerMode.COMMAND; }
    }

    record AssignDriver(String triggerId, UUID contextId, Instant occurredAt,
                        UUID driverId, Location driverLocation) implements TripTrigger {
        public TriggerMode mode() { return TriggerMode.COMMAND; }
    }

    record StartTrip(String triggerId, UUID contextId, Instant occurredAt,
                     Location driverLocation, boolean riderConfirmed) implements TripTrigger {
        public TriggerMode mode() { return TriggerMode.COMMAND; }
    }

    record CompleteTrip(String triggerId, UUID contextId, Instant occurredAt,
                        Location dropoff, int distanceMetres, RoutePolyline route) implements TripTrigger {
        public TriggerMode mode() { return TriggerMode.COMMAND; }
    }

    record Cancel(String triggerId, UUID contextId, Instant occurredAt,
                  CancellationReason reason, String actor) implements TripTrigger {
        public TriggerMode mode() { return TriggerMode.COMMAND; }
    }

    /** Timer Triggers carry the Status they were scheduled in, so staleness is detectable. */
    record SearchTimeout(String triggerId, UUID contextId, Instant occurredAt,
                         TripStatus expectedStatus) implements TripTrigger {
        public TriggerMode mode() { return TriggerMode.TIMER; }
    }
}

public enum TriggerMode { COMMAND, EVENT, TIMER }
```

There is no `newStatus` field anywhere in the hierarchy, and no constructor that accepts one. The machine decides targets; the Trigger reports facts.

The messaging boundary, where a pub/sub Event becomes a Trigger. This is the only place the two vocabularies touch:

```java
@Component
public class PaymentEventConsumer {

    private final TripLookup tripLookup;
    private final TripTransitionService transitions;

    /**
     * A fan-out Event from the billing Topic, translated into a Trigger aimed at one Trip.
     * The Event's own id becomes the triggerId — that is what makes redelivery idempotent.
     */
    @KafkaListener(topics = "payments.v1")
    public void onPaymentCaptured(PaymentCapturedEvent event, Acknowledgment ack) {
        Optional<UUID> tripId = tripLookup.byOrderId(event.orderId());
        if (tripId.isEmpty()) {
            // The Event arrived before the Trip exists. Not an error — retry later.
            throw new RetryableRoutingException("No Trip yet for order " + event.orderId());
        }

        var trigger = new TripTrigger.PaymentCaptured(
                event.id(),                 // producer's Event id == triggerId
                tripId.get(),
                event.occurredAt(),         // domain time, NOT now()
                event.amountCents());

        TransitionOutcome outcome = transitions.handle(trigger);

        // An event-mode rejection is classified, not blindly dead-lettered.
        switch (outcome) {
            case Applied ignored, AlreadyApplied ignored -> ack.acknowledge();
            case StaleRejected ignored -> ack.acknowledge();          // duplicate/late: expected
            case InvalidRejected r -> throw new DeadLetterException(r.reason());
        }
    }
}
```

`AlreadyApplied` and `StaleRejected` acknowledging rather than dead-lettering is the whole point of the classification. Without it, normal at-least-once redelivery produces a steady drip of false alarms.

Dispatch, showing where each mode's rejection ends up:

```java
public interface TripTransitionService {

    /**
     * COMMAND mode: throws InvalidTransitionException (409) or GuardFailedException (422).
     * EVENT mode:   returns a classified TransitionOutcome; never throws for expected staleness.
     * TIMER mode:   returns StaleRejected when the Context has left expectedStatus.
     */
    TransitionOutcome handle(TripTrigger trigger);
}

public sealed interface TransitionOutcome {
    record Applied(TripStatus from, TripStatus to, long newVersion) implements TransitionOutcome { }
    record AlreadyApplied(TripStatus current, long version) implements TransitionOutcome { }
    record StaleRejected(TripStatus current, String reason) implements TransitionOutcome { }
    record InvalidRejected(TripStatus current, String reason) implements TransitionOutcome { }
}
```

## Database

Command Triggers arriving over HTTP with an `Idempotency-Key` need a short-lived record so a retried request returns the original response rather than re-attempting the Transition:

```sql
CREATE TABLE trigger_inbox (
    trigger_id     VARCHAR(128) NOT NULL,
    context_id     UUID         NOT NULL,
    trigger_type   VARCHAR(48)  NOT NULL,
    mode           VARCHAR(8)   NOT NULL,
    payload_hash   CHAR(64)     NOT NULL,   -- detects key reuse with a different body
    outcome        VARCHAR(16)  NOT NULL,   -- APPLIED | REJECTED
    resulting_status VARCHAR(32),
    response_body  JSONB,
    occurred_at    TIMESTAMPTZ  NOT NULL,
    received_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (context_id, trigger_id),
    CONSTRAINT inbox_mode_valid CHECK (mode IN ('COMMAND','EVENT','TIMER'))
);

CREATE INDEX idx_inbox_received ON trigger_inbox (received_at);
```

The primary key is `(context_id, trigger_id)` rather than `trigger_id` alone, because idempotency is scoped per Context: the same client key legitimately means different things against different Trips, and a global key space invites accidental cross-Context collisions. `payload_hash` catches the genuinely dangerous case of a client reusing an idempotency key with a *different* body, which must be rejected with `422` rather than silently returning the earlier result.

Insert-first is what makes this work under concurrency:

```sql
-- Claim the Trigger before doing any work; a duplicate loses the race here.
INSERT INTO trigger_inbox (trigger_id, context_id, trigger_type, mode, payload_hash,
                           outcome, occurred_at)
VALUES ($1, $2, $3, $4, $5, 'IN_PROGRESS', $6)
ON CONFLICT (context_id, trigger_id) DO NOTHING
RETURNING trigger_id;
-- Zero rows returned => a duplicate; read the existing row and return its recorded outcome.
```

Retention: this table is a deduplication window, not a ledger. The durable record of Triggers that actually caused Transitions is the [Transition Log](../09-transition-log-and-history/README.md), which keeps `trigger_id` permanently. Purge inbox rows older than the maximum plausible retry horizon — typically 24–72 hours:

```sql
DELETE FROM trigger_inbox WHERE received_at < now() - INTERVAL '72 hours';
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Trigger type representation | Free string | Enum / sealed hierarchy | Closed set; an unmatched Trigger must fail loudly |
| Payload shape | Generic `Map` | Typed record per Trigger type | Typed — makes required facts non-optional at construction |
| Target State in the payload | Allowed (`newStatus`) | Forbidden | Forbidden; the machine owns targets |
| `triggerId` source | Server-generated | Client key / producer event id / deterministic timer id | Caller-supplied; server-generated ids cannot deduplicate retries |
| Idempotency key scope | Global | Per Context | Per Context |
| Event rejection handling | Always dead-letter | Classify stale vs invalid | Classify; dead-lettering duplicates trains teams to mute alerts |
| Guard time source | `receivedAt` | `occurredAt` | `occurredAt`; queue latency must not change correctness |
| Event → Trigger translation | Consume Events directly in the domain | Translate at the boundary | Translate; keeps transport concerns out of the machine |
| Unroutable event (no Context yet) | Drop | Retry with backoff, then DLQ | Retry — arrival before creation is common and transient |

## Interview Angle

- "How does this Transition get requested?" A candidate who only ever describes synchronous API calls has not thought about events, and will not have designed for duplicates.
- The duplicate-event question is the highest-yield follow-up in this chapter: "the `payment.captured` event is delivered twice — what happens?" The answer requires a `triggerId` and a per-Context uniqueness check, and candidates without one usually realise mid-sentence that they will double-charge.
- Ask where a rejected event goes. Distinguishing "duplicate, acknowledge it" from "genuinely inconsistent, dead-letter it" is a strong operational signal.
- A candidate who proposes `PATCH /trips/{id} {"status":"COMPLETED"}` has designed a database editor, not a state machine. Ask how they would prevent a client from skipping `IN_PROGRESS`.
- The `occurredAt` versus `receivedAt` distinction usually needs prompting; candidates who volunteer it have debugged a backed-up consumer before.

## Key Takeaways

- A Trigger has a type, a payload of facts, a target Context id, and a stable `triggerId`. The id is required, because a Trigger without one cannot be deduplicated.
- Command, event, and timer Triggers differ in where rejection goes, whether duplicates are certain, how routing works, and whether ordering can be assumed.
- This book's Trigger is aimed at exactly one Context; the Event/Notification handbook's Event is a fact broadcast to unknown subscribers. A pub/sub Event is often the transport that produces a Trigger, translated at the boundary.
- A payload carries facts and `occurredAt`, never the target State and never the Guard verdict.
- Timer Triggers carry the `expectedStatus` they were scheduled in, which is how a stale firing is detected.
- Classify event rejections: duplicate and stale are expected outcomes to acknowledge; genuine inconsistency goes to the dead-letter queue.
- Next: [Action](../07-action/README.md) covers what fires once a Transition is permitted, and in what order.
