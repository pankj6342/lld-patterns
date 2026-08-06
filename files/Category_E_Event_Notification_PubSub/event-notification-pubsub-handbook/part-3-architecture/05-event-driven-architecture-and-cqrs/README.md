# Event-Driven Architecture and CQRS

> Where does a notification system sit inside a larger event-driven system, and why is a Notification just another read model?

**Depends on:** [Message vs Event vs Notification](../../part-1-foundations/07-message-vs-event-vs-notification/README.md), [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md), [Event](../../part-2-domain-model/02-event/README.md), [Publisher](../../part-2-domain-model/05-publisher/README.md), [Fan-out Strategies](../04-fan-out-strategies/README.md)
**Used by:** [Multi-Channel Routing](../06-multi-channel-routing/README.md), [Saga and Outbox for Reliable Publishing](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md), [Social Feed and Activity Notifications](../../part-6-case-studies/08-social-feed-and-activity-notifications/README.md)

## Core Idea

A notification system is not a peer service that other services call — it is a **Subscriber to the domain's Event stream**, and the Notifications it produces are read models derived from that stream. Recognising this replaces N point-to-point integrations ("Orders calls Notifications, Payments calls Notifications, Shipping calls Notifications") with one subscription to a Topic, and it removes notification concerns from every producing service.

## Concept

### Command, Event, and the direction of knowledge

The distinction that organises everything else:

| | Command | Event |
|---|---|---|
| Intent | "Do this" | "This happened" |
| Tense | Imperative — `PlaceOrder` | Past — `OrderPlaced` |
| Recipients | Exactly one handler | Zero to many Subscribers |
| Can be rejected | Yes | No — the fact already exists |
| Coupling | Sender knows the receiver | Publisher knows nothing about Subscribers |
| Retry semantics | Needs [Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) at the handler | Redelivery is expected |

`SendWelcomeEmail` is a command; `UserRegistered` is an Event. This is not pedantry — it decides who owns the decision. If the registration service sends `SendWelcomeEmail`, then the registration service owns the policy "new users get a welcome email," and changing that policy means changing the registration service. If it publishes `UserRegistered`, the notification service owns the policy, and product changes touch one service.

**The rule: producers publish Events, never commands to a notification system.** A `POST /notifications` command API still has legitimate uses — a marketing tool sending a campaign, an operator resending a receipt — but the default integration for domain services is an Event on a Topic.

### The anti-pattern this replaces

```mermaid
flowchart LR
    subgraph Before["Point-to-point (N couplings)"]
      O1[Orders] --> N1[Notification service]
      P1[Payments] --> N1
      S1[Shipping] --> N1
      A1[Auth] --> N1
    end
    subgraph After["Event-driven (1 coupling)"]
      O2[Orders] --> T[(Domain event topics)]
      P2[Payments] --> T
      S2[Shipping] --> T
      A2[Auth] --> T
      T --> N2[Notification service]
      T --> AN[Analytics]
      T --> SR[Search indexer]
    end
```

Concretely, the point-to-point version means: every producer imports a notification client; every producer knows Channel and Template names; a notification-service outage degrades order placement; and adding an analytics consumer requires touching all four producers. The event-driven version fixes all four at the cost of eventual consistency and a broker to operate.

### Notification as a read model

CQRS separates the write model — the aggregate that enforces invariants — from read models optimised per query. A notification system is a textbook read-model builder:

- The **write model** lives in the producing service: `Order` with its invariants, persisted transactionally.
- The **Event stream** is the integration boundary: `OrderPlaced`, `OrderShipped`, `OrderCancelled`.
- The **read models** the notification system maintains are the Recipient inbox (from [fan-out-on-write](../04-fan-out-strategies/README.md)), the per-Recipient unread counter, and the rendered [Notification](../../part-2-domain-model/08-notification/README.md) itself.

```mermaid
flowchart LR
    C["Command<br/>PlaceOrder"] --> W["Write model<br/>Order aggregate"]
    W -->|"outbox"| ES[("Event stream<br/>order.events")]
    ES --> RM1["Read model:<br/>recipient inbox"]
    ES --> RM2["Read model:<br/>unread counters"]
    ES --> RM3["Read model:<br/>rendered Notifications"]
    ES --> RM4["Read model:<br/>analytics"]
    RM1 --> UI[In-app feed]
    RM3 --> DEL[Delivery layer]
```

Two consequences follow immediately. First, read models are **disposable and rebuildable** — if the unread counter drifts, the fix is a replay from the Event stream, which is only possible with a retained log ([Broker Architectures](../02-broker-architectures/README.md)). Second, read models are **eventually consistent**, so a user who places an order and immediately opens their notification centre may see nothing. The UI must be designed for that, usually by optimistically rendering from the command's own response rather than waiting for the read model.

### Event granularity and the enrichment problem

The Event's payload decides whether the notification system needs to call back into the producer. Three options:

| Style | Payload | Cost |
|---|---|---|
| Thin / notification-only | `{orderId}` | Subscriber must call back; producer load scales with Subscriber count; callback may see *newer* state than the Event described |
| Fat / state-transfer | Full order snapshot | No callback, self-contained, replayable — but larger, and couples Subscribers to the producer's schema |
| Delta | Changed fields plus identity | Compact, but reconstruction requires all prior Events in order |

For notification systems the position is clear: **publish fat Events containing everything a Template needs**. A Notification rendered from a callback is not reproducible — replaying a six-month-old Event would render today's order state into yesterday's Event. Fat Events make the rendered Notification a pure function of the Event, which is what makes replay, audit, and debugging tractable.

The counterweight is schema coupling, managed by versioning the Event type (`order.placed.v2`) and keeping producers additive-only: new optional fields yes, removed or retyped fields no.

### Choreography vs orchestration

Two ways multi-step processes involving notifications are coordinated:

- **Choreography.** Each service subscribes to Events and reacts. The notification service hears `PaymentFailed` and sends a dunning Notification. No central coordinator; the process exists only as the emergent sum of subscriptions. Easy to extend, hard to see — "what happens when payment fails?" has no single place to read the answer.
- **Orchestration.** A process manager (saga) holds the state of the workflow and issues commands, including `SendNotification`. Visible, testable, and appropriate when steps must be compensated in order.

Notifications are almost always choreographed, because a Notification has no compensating action — an SMS cannot be un-sent, so it does not belong in a saga's compensation chain. The exception is a workflow whose *timing* matters: "if the reservation is not confirmed within 15 minutes, notify the next person on the waitlist" is a stateful timeout, which is orchestration. That pattern is developed in [Saga and Outbox](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md).

### Where the notification service's boundary sits

The notification service owns: Subscriptions, [Preference](../../part-2-domain-model/10-preference/README.md), [Templates](../../part-2-domain-model/09-template/README.md), routing rules, Channel adapters, the delivery ledger, and throttling. It does not own: domain state, the decision that a business fact occurred, or Recipient identity (it holds a reference plus contact addresses, not the user record).

Anything that makes the notification service ask "is this order actually still valid?" is a boundary violation — the Event asserted the fact, and re-verifying it makes the notification system a domain participant.

## Model / Design

### Subscribing to domain Events

```java
package com.handbook.events.integration;

@Component
public class DomainEventSubscriber {

    private final NotificationRoutingService routing;

    @KafkaListener(topics = "order.events", groupId = "notification-service")
    public void onOrderEvent(EventEnvelope envelope, Acknowledgment ack) {
        // Reject unknown types loudly rather than silently dropping —
        // a producer adding a type must not become an invisible gap.
        NotificationIntent intent = switch (envelope.eventType()) {
            case "order.placed.v1"    -> NotificationIntent.of("ORDER_CONFIRMATION", Urgency.TRANSACTIONAL);
            case "order.shipped.v1"   -> NotificationIntent.of("SHIPMENT_UPDATE",   Urgency.INFORMATIONAL);
            case "order.cancelled.v1" -> NotificationIntent.of("ORDER_CANCELLED",   Urgency.TRANSACTIONAL);
            default -> null;
        };
        if (intent == null) {
            routing.recordUnmappedEventType(envelope);   // observable, not silent
            ack.acknowledge();
            return;
        }
        routing.route(envelope, intent);
        ack.acknowledge();
    }
}
```

The mapping table from `eventType` to notification intent is the notification service's *policy*, held in one place. Adding "also SMS the customer on cancellation" is a change here or in routing configuration, and nowhere else.

### Read-model projection with replay safety

```java
@Component
public class UnreadCounterProjection {

    private final JdbcTemplate jdbc;

    public void apply(EventEnvelope e, UUID recipientId) {
        // Idempotent projection: the seq guard makes replay a no-op.
        jdbc.update("""
            INSERT INTO unread_counters (recipient_id, unread, last_seq)
            VALUES (?, 1, ?)
            ON CONFLICT (recipient_id) DO UPDATE
               SET unread   = unread_counters.unread + 1,
                   last_seq = EXCLUDED.last_seq
             WHERE unread_counters.last_seq < EXCLUDED.last_seq
            """, recipientId, e.seq());
    }
}
```

`WHERE last_seq < EXCLUDED.last_seq` is the whole trick: a redelivered Event cannot double-increment, so an at-least-once broker plus this projection yields an exactly-once *effect*.

## Database

```sql
-- Consumer progress, so replay and lag are both explicit.
CREATE TABLE projection_offsets (
    projection_name VARCHAR(64) PRIMARY KEY,
    topic           VARCHAR(128) NOT NULL,
    last_seq        BIGINT NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE unread_counters (
    recipient_id UUID PRIMARY KEY,
    unread       INT  NOT NULL DEFAULT 0,
    last_seq     BIGINT NOT NULL DEFAULT 0
);

-- Event-type to notification policy: data, not code.
CREATE TABLE event_notification_policies (
    id           UUID PRIMARY KEY,
    event_type   VARCHAR(128) NOT NULL,
    template_key VARCHAR(128) NOT NULL,
    urgency      VARCHAR(32)  NOT NULL,
    enabled      BOOLEAN NOT NULL DEFAULT true,
    version      INT NOT NULL DEFAULT 1,
    UNIQUE (event_type, template_key, version)
);
```

Storing the policy as rows rather than a `switch` is what lets product change notification behaviour without a deploy — the tradeoff being that a bad row is now a production incident with no code review. Gate it behind the same review as a migration.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Integration style | Producers call notification API | Producers publish Events | Events, with a command API retained only for operator/marketing sends |
| Event payload | Thin (ID only) | Fat (self-contained) | Fat — a Notification must be a pure function of the Event to remain replayable |
| Coordination | Choreography | Orchestration | Choreography for notifications; orchestration only when a timeout owns the workflow |
| Read-model consistency | Wait for projection | Accept eventual consistency | Accept it; render optimistically in the UI from the command response |
| Policy location | Code (`switch`) | Config table | Table once more than a handful of Event types exist, with change review |
| Schema evolution | Mutate Event type | Version the Event type | Version; producers stay additive-only |

## Interview Angle

- Stating "the notification service subscribes to domain Events rather than being called by every service" early reframes the whole design and is the single highest-signal sentence available in this question.
- Expect the probe on granularity: "does the notification service call back to Orders to get details?" The right answer is no — fat Events — with the reason being replay reproducibility, not just load.
- Command vs Event confusion is the most common conceptual error. `SendEmail` on a Topic means the producer has decided the Channel, which defeats the entire point of [Preference](../../part-2-domain-model/10-preference/README.md) and routing.
- Bringing up "read models are rebuildable by replay, which requires a retained log" connects Part III to Part IV and shows the candidate understands why broker choice constrains recovery options.
- A weak answer treats CQRS as "separate read and write databases." The relevant part here is that a Notification *is* a projection, with the idempotent-projection guard as its correctness mechanism.

## Key Takeaways

- Producers publish Events (past tense, many Subscribers); commands to a notification system are the exception, not the integration pattern.
- The notification service is a Subscriber and read-model builder — inbox rows, unread counters, and rendered Notifications are all projections of an Event stream.
- Publish fat, self-contained, versioned Events so a Notification is a pure function of the Event and remains reproducible on replay.
- Notifications are choreographed, not orchestrated, because a sent Notification has no compensating action.
- Idempotent projections (`last_seq` guard) convert at-least-once delivery into an exactly-once effect on read models.
