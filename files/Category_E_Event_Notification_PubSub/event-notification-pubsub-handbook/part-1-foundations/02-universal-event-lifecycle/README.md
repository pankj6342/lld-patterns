# Universal Event Lifecycle

> What are the exact states an Event passes through between "it happened" and "we are done with it"?

**Depends on:** [Understanding Event-Driven and Notification Systems](../01-understanding-event-driven-and-notification-systems/README.md)
**Used by:** [Classification Framework](../03-classification-framework/README.md), [Delivery Guarantees](../06-delivery-guarantees/README.md), [State Machines](../../part-2-domain-model/12-state-machines/README.md)

## Core Idea

An Event does not simply "get sent." It traverses a fixed sequence of stages — Occurrence, Publication, Routing, Delivery Attempt, Acknowledgment — and terminates in exactly one of three outcomes: acknowledged, dead-lettered, or expired. Every reliability mechanism in this book is a mechanism for surviving a failure at one specific stage.

Naming the stages precisely matters because *the stage at which a failure occurs determines what recovery is even possible*. A failure between Occurrence and Publication is unrecoverable without an outbox — the fact is simply lost. A failure between Delivery and Acknowledgment is recoverable but creates duplicates. These are different problems that get conflated when the whole path is called "sending a message."

## Concept

### The six stages

| Stage | What happens | Owner | Dominant failure mode |
|---|---|---|---|
| **Occurrence** | A state change happens in the business domain — a row is written, a threshold is crossed, a sensor reads a value | Domain service | The fact is committed but never published (lost event) |
| **Publication** | The Event is materialized as a Message and written to a Topic | Publisher | Broker unavailable; partial write; duplicate publish on client retry |
| **Routing** | The broker resolves which Subscriptions match, applies filters, and enqueues per-Subscription | Broker / dispatcher | Subscription misconfiguration; filter drops a needed Event silently |
| **Delivery Attempt** | One concrete handoff of the Message to a Subscriber or Recipient over a Channel | Broker (push) or Subscriber (pull) | Timeout, connection reset, provider 5xx, subscriber exception |
| **Acknowledgment** | The Subscriber signals successful processing | Subscriber | Processing succeeded but the ack was lost → redelivery → duplicate |
| **Terminal** | The Event reaches `ACKNOWLEDGED`, `DEAD_LETTERED`, or `EXPIRED` for this Subscription | System | Silent stalls: nothing terminal, nothing retrying |

Two things about this table are worth stating explicitly.

First, **the lifecycle is per-Subscription, not per-Event**. An `OrderPaid` Event with six Subscriptions has one Occurrence, one Publication, one Routing step, and *six independent lifecycles* from Delivery Attempt onward. The analytics Subscription can be acknowledged while the partner webhook Subscription is on its fourth retry. Modeling a single `status` column on the Event itself is the single most common domain-model error in this space — see [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md).

Second, **Acknowledgment is a stage, not a return value**. In a synchronous in-process bus, "the handler returned without throwing" *is* the Acknowledgment, and it is indistinguishable from Delivery — which is exactly why in-process buses give weak guarantees. The moment Delivery and Acknowledgment are separated by a network, the gap between them becomes the place duplicates are born.

### The state machine

```mermaid
stateDiagram-v2
    [*] --> OCCURRED: domain state change committed
    OCCURRED --> PUBLISHED: written to Topic
    OCCURRED --> LOST: publish failed, no outbox
    PUBLISHED --> ROUTED: Subscriptions matched
    PUBLISHED --> FILTERED_OUT: no matching Subscription
    ROUTED --> PENDING: enqueued per Subscription
    PENDING --> IN_FLIGHT: Delivery Attempt started
    IN_FLIGHT --> ACKNOWLEDGED: ack received
    IN_FLIGHT --> FAILED: nack / timeout / error
    FAILED --> PENDING: retry budget remaining
    FAILED --> DEAD_LETTERED: retry budget exhausted
    PENDING --> EXPIRED: TTL elapsed before delivery
    IN_FLIGHT --> PENDING: visibility timeout elapsed
    ACKNOWLEDGED --> [*]
    DEAD_LETTERED --> [*]
    EXPIRED --> [*]
    LOST --> [*]
    FILTERED_OUT --> [*]
```

Three transitions in this diagram carry most of the system's difficulty:

- **`OCCURRED → LOST`.** The dual-write problem. The domain transaction committed; the publish did not. Nothing downstream will ever know. Only a transactional outbox closes this — covered in [Saga and Outbox](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md).
- **`IN_FLIGHT → PENDING` via visibility timeout.** The Subscriber may have processed the Message successfully and *then* crashed before acknowledging. The broker cannot distinguish "still working," "crashed before processing," and "crashed after processing." It must assume the worst and redeliver. This is the mechanical origin of at-least-once Delivery, and therefore of the need for [Deduplication](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md).
- **`FAILED → DEAD_LETTERED`.** A Dead Letter Queue is not a failure state; it is a *decision* state. It means the system has stopped spending resources on this Message and handed responsibility to a human or a replay tool. A system without a DLQ either retries forever (poison-message livelock) or drops silently.

### Retry is not a stage

A frequent modeling mistake is drawing `Retry` as a lifecycle stage between Delivery and Acknowledgment. It is not. Retry is a *loop back to a prior stage*, and which stage it loops back to is a design decision with visible consequences:

```mermaid
flowchart LR
    subgraph Retry targets
    direction TB
    R1["Retry the Delivery Attempt<br/>(same Message, same Channel)"] 
    R2["Retry Routing<br/>(re-resolve Channel: SMS after Push failed)"]
    R3["Retry Publication<br/>(republish from outbox)"]
    end
```

Retrying the Delivery Attempt is the common case: same Message, same Channel, later. Retrying Routing is channel failover — the Push provider is down, so the Notification is re-rendered for SMS, which means a *new* Delivery Attempt against a *different* Channel, and possibly a different Deduplication key. Retrying Publication is outbox recovery. Conflating these produces bugs like "the user got both the push and the SMS" — a Routing-level retry treated as a Delivery-level retry.

### Timing: the same lifecycle across two topologies

The stages are identical whether Delivery is push or pull; only who initiates the transition changes.

```mermaid
sequenceDiagram
    participant D as Domain Service
    participant B as Broker
    participant S as Subscriber
    Note over D,S: Push topology
    D->>B: publish(Event)  [Publication]
    B-->>D: publish ack
    B->>B: match Subscriptions  [Routing]
    B->>S: deliver(Message)  [Delivery Attempt]
    S->>S: process
    S-->>B: ack  [Acknowledgment]
    Note over D,S: Pull topology
    D->>B: publish(Event)
    S->>B: poll(subscription)
    B-->>S: Message batch  [Delivery Attempt]
    S->>S: process
    S->>B: commit offset  [Acknowledgment]
```

In the push topology, the broker owns the retry timer and the visibility timeout. In the pull topology, the Subscriber owns the pacing and the broker owns only the offset. This is precisely why pull topologies handle [Backpressure](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) naturally and push topologies need explicit rate limiting — a point developed in [Push vs Pull Delivery](../../part-3-architecture/03-push-vs-pull-delivery/README.md).

### Where notification lifecycles diverge

For a Notification, two extra stages sit inside Routing, and one extra terminal state exists:

- **Audience resolution** — expand the Event into a set of Recipients using Preferences. An Event with zero eligible Recipients terminates as `FILTERED_OUT`, which is a success, not a failure.
- **Rendering** — produce channel-specific content from a Template. Rendering failure (missing template variable, unsupported locale) is a *non-retryable* failure: retrying a broken template a hundred times is pure waste. It should go directly to `DEAD_LETTERED`.
- **`SUPPRESSED`** — a terminal state unique to Notifications: the Recipient is inside quiet hours, has hit a rate cap, or has unsubscribed. Suppression is deliberate non-delivery and must be recorded distinctly from failure, or on-call engineers will chase phantom outages.

The retryability distinction generalizes: **classify every failure as transient or permanent at the point of failure**, because retry policy depends on it entirely. A 429 or 503 is transient. A 400 (malformed payload), 404 (endpoint gone), or a template compilation error is permanent. Retrying permanent failures is the most common source of DLQ noise and wasted provider quota.

## Model / Design

A minimal representation of the per-Subscription lifecycle. Note that `status` names the terminal-or-current stage, and `attempt_count` plus `next_attempt_at` encode the retry loop rather than a separate state:

```mermaid
classDiagram
    class Event {
        UUID id
        String type
        String topic
        Instant occurredAt
        JsonNode payload
    }
    class DeliveryAttempt {
        UUID id
        UUID eventId
        UUID subscriptionId
        int attemptNumber
        Status status
        Instant startedAt
        Instant completedAt
        String failureReason
        boolean retryable
    }
    class Subscription {
        UUID id
        String topic
        String subscriberId
        RetryPolicy retryPolicy
    }
    Event "1" --> "*" DeliveryAttempt
    Subscription "1" --> "*" DeliveryAttempt
```

The lifecycle status set, as a closed enum — worth writing as a sealed type because exhaustiveness checking catches unhandled states at compile time:

```java
package com.handbook.events.lifecycle;

public enum DeliveryStatus {
    PENDING,        // routed, awaiting a Delivery Attempt
    IN_FLIGHT,      // attempt started, no Acknowledgment yet
    ACKNOWLEDGED,   // terminal: success
    FAILED,         // transient failure, retry scheduled
    DEAD_LETTERED,  // terminal: retry budget exhausted or permanent failure
    EXPIRED,        // terminal: TTL elapsed before successful Delivery
    SUPPRESSED;     // terminal: deliberately not delivered (preference, quiet hours, cap)

    public boolean isTerminal() {
        return switch (this) {
            case ACKNOWLEDGED, DEAD_LETTERED, EXPIRED, SUPPRESSED -> true;
            case PENDING, IN_FLIGHT, FAILED -> false;
        };
    }
}
```

## Code

The lifecycle expressed as an explicit transition guard, rather than scattered `status = ...` assignments across a service. Centralizing legal transitions is what prevents the "acknowledged after dead-lettered" class of bug:

```java
package com.handbook.events.lifecycle;

import java.util.Map;
import java.util.Set;
import static com.handbook.events.lifecycle.DeliveryStatus.*;

public final class DeliveryLifecycle {

    private static final Map<DeliveryStatus, Set<DeliveryStatus>> LEGAL = Map.of(
        PENDING,   Set.of(IN_FLIGHT, EXPIRED, SUPPRESSED),
        IN_FLIGHT, Set.of(ACKNOWLEDGED, FAILED, PENDING),   // PENDING = visibility timeout
        FAILED,    Set.of(PENDING, DEAD_LETTERED)
    );

    public static void assertTransition(DeliveryStatus from, DeliveryStatus to) {
        if (from.isTerminal() || !LEGAL.getOrDefault(from, Set.of()).contains(to)) {
            throw new IllegalDeliveryTransitionException(from, to);
        }
    }

    private DeliveryLifecycle() {}
}
```

And the decision that drives `FAILED → PENDING` versus `FAILED → DEAD_LETTERED`, keyed off retryability rather than attempt count alone:

```java
public DeliveryStatus nextStatusAfterFailure(DeliveryAttempt attempt, RetryPolicy policy) {
    if (!attempt.retryable()) {
        return DEAD_LETTERED;                       // permanent: do not burn the budget
    }
    return attempt.attemptNumber() >= policy.maxAttempts()
        ? DEAD_LETTERED
        : PENDING;
}
```

## Database

The lifecycle needs exactly two indexes to be operable: one to find work due now, and one to answer "what happened to Event X?" during an incident.

```sql
CREATE TYPE delivery_status AS ENUM (
    'PENDING', 'IN_FLIGHT', 'ACKNOWLEDGED',
    'FAILED', 'DEAD_LETTERED', 'EXPIRED', 'SUPPRESSED'
);

CREATE TABLE delivery_attempts (
    id               UUID PRIMARY KEY,
    event_id         UUID NOT NULL REFERENCES events (id),
    subscription_id  UUID NOT NULL REFERENCES subscriptions (id),
    attempt_number   INT  NOT NULL CHECK (attempt_number >= 1),
    status           delivery_status NOT NULL,
    retryable        BOOLEAN,
    failure_reason   TEXT,
    started_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at     TIMESTAMPTZ,
    next_attempt_at  TIMESTAMPTZ,
    UNIQUE (event_id, subscription_id, attempt_number)
);

-- Worker claim query: only non-terminal rows that are due.
CREATE INDEX idx_delivery_due
    ON delivery_attempts (next_attempt_at)
    WHERE status IN ('PENDING', 'FAILED');

-- Incident forensics: full lifecycle of one Event across all Subscriptions.
CREATE INDEX idx_delivery_by_event
    ON delivery_attempts (event_id, subscription_id, attempt_number);
```

The partial index on non-terminal rows matters at volume: in a healthy system 99.9% of rows are `ACKNOWLEDGED` and must never be scanned by the worker. A full index on `next_attempt_at` grows with total history; the partial index grows only with outstanding work.

```sql
-- "Nothing terminal, nothing retrying" — the silent stall detector every
-- production event system needs and most lack.
SELECT event_id, subscription_id, status, attempt_number, started_at
FROM delivery_attempts
WHERE status = 'IN_FLIGHT'
  AND started_at < now() - INTERVAL '15 minutes'
ORDER BY started_at;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Lifecycle granularity | One `status` per Event | One lifecycle per (Event, Subscription) | B. Per-Event status cannot represent "delivered to 5 of 6 Subscribers" and forces re-delivery to everyone on any failure |
| Attempt history | Overwrite a single row per Subscription | Append one row per attempt | Append. Attempt history is the primary debugging artifact; overwriting destroys the evidence you need at 3 a.m. |
| Expiry | Retry until the DLQ | Add a TTL → `EXPIRED` | Add TTL for time-sensitive Notifications (an OTP, a "table ready" alert). Delivering a 40-minute-late OTP is worse than not delivering it |
| Suppression modeling | Reuse `FILTERED_OUT` | Distinct `SUPPRESSED` terminal state | Distinct. Suppression is a product decision with its own metrics and audit requirements; folding it into filtering hides deliberate non-delivery |
| Permanent-failure handling | Retry uniformly, let the budget expire | Fail fast to the DLQ on permanent errors | Fail fast. Uniform retry wastes provider quota and delays the DLQ signal by the entire backoff window |

## Interview Angle

- Drawing the lifecycle as a linear pipeline (publish → deliver → done) is the tell of an incomplete model. The interesting content is entirely in the loops and the terminal branches.
- "What is the difference between Delivery and Acknowledgment?" is a filter question. The correct answer includes *why the gap exists*: a Subscriber may process successfully and die before acking, so the broker must redeliver, so at-least-once is the default and Idempotency is mandatory.
- Being asked "how do you know a Message is stuck?" is a request for the silent-stall query above. Systems that only alert on DLQ depth miss the worse failure: nothing progressing and nothing dead-lettering.
- Distinguishing retryable from non-retryable failures unprompted is a strong senior signal. So is naming a terminal `SUPPRESSED`/`EXPIRED` state instead of assuming everything ends in success or DLQ.

## Key Takeaways

- The lifecycle is fixed: Occurrence → Publication → Routing → Delivery Attempt → Acknowledgment → Terminal (`ACKNOWLEDGED`, `DEAD_LETTERED`, `EXPIRED`, or `SUPPRESSED`).
- The lifecycle instance is per (Event, Subscription), not per Event. One Event with six Subscriptions runs six independent lifecycles from Routing onward.
- Retry is a loop back to an earlier stage, not a stage. Which stage it targets — Delivery, Routing (channel failover), or Publication (outbox) — is a design decision with user-visible consequences.
- The gap between Delivery and Acknowledgment is where duplicates originate: a broker cannot distinguish "crashed before processing" from "crashed after processing, before acking."
- Classify failures as transient or permanent at the point of failure. Permanent failures should short-circuit to the DLQ rather than consume the retry budget.
- Next: [Classification Framework](../03-classification-framework/README.md) breaks these systems into the five axes that determine which lifecycle mechanisms are needed at all.
