# Domain Boundaries

> Where does "a business fact happened" end and "a user was told" begin — and what crosses that line?

**Depends on:** [Event Models](../04-event-models/README.md), [Channel Models](../05-channel-models/README.md), [Message vs Event vs Notification](../07-message-vs-event-vs-notification/README.md)
**Used by:** [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Preference](../../part-2-domain-model/10-preference/README.md), [Layered Architecture](../../part-3-architecture/01-layered-architecture/README.md), [Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md)

## Core Idea

There are three bounded contexts in every notification-bearing system, not one: the **producing domain** (which knows what happened), the **messaging fabric** (which knows how bytes move), and the **notification domain** (which knows who should be told, how, and in what words). Almost every organizational and technical pathology in this space is a boundary violation — most often the producing domain reaching across two boundaries to call an email provider directly.

The boundary is defined by *knowledge asymmetry*, not by code layout. The producing domain is the only place that knows the business fact. The notification domain is the only place that knows Preferences, Templates, locales, quiet hours, and Channel health. Neither can do the other's job correctly, and code that mixes them has taken on a dependency it cannot satisfy.

## Concept

### The three contexts and what each owns

```mermaid
flowchart LR
    subgraph PD["Producing domain (Orders, Payments, Inventory)"]
    A1[Business rules]
    A2[State transitions]
    A3[Domain Event emission]
    end
    subgraph MF["Messaging fabric (infrastructure)"]
    B1[Topics and partitions]
    B2[Subscriptions and routing]
    B3[Retry, DLQ, offsets]
    end
    subgraph ND["Notification domain"]
    C1[Audience resolution]
    C2[Preferences and quiet hours]
    C3[Templates and localization]
    C4[Channel selection and senders]
    C5[Rate caps and suppression]
    end
    PD -->|"publishes Events<br/>(past-tense facts)"| MF
    MF -->|"delivers Messages<br/>(via Subscription)"| ND
    ND -->|"Notifications over Channels"| R[Recipients]
```

| Context | Owns | Must not know |
|---|---|---|
| Producing domain | Business invariants, state machine, Event schema | Channels, Templates, Recipients' contact details, Preferences |
| Messaging fabric | Topics, Subscriptions, Delivery, retry, DLQ, Ordering | Business semantics, notification content |
| Notification domain | Audience resolution, Preferences, Templates, Channel senders, suppression, rate caps | Business rules that produced the fact |

The single hardest rule to hold: **the producing domain must not know the Recipient**. `OrderShipped` contains `orderId` and `customerId`, never `customerEmail`. The moment a contact address appears in a Domain Event, the producing domain has taken on responsibility for contact-data freshness, Preference compliance, and (in regulated contexts) consent — three things it has no mechanism to verify.

### The three tests for boundary placement

Rather than reasoning case by case, three questions locate any piece of logic:

1. **Would this change if the Channel changed?** Template selection, truncation, and locale formatting change when Push replaces SMS. That logic is notification-domain. The definition of "shipped" does not change. That is producing-domain.
2. **Would this change if the business rule changed?** "An order is shipped when the carrier scans it" is a business rule. "Ship notifications are suppressed during quiet hours" is a notification-domain policy. They change on different schedules, driven by different teams.
3. **Who gets paged when it is wrong?** If the wrong people get an email, the notification team investigates Preferences and audience resolution. If the wrong orders are marked shipped, the orders team investigates. Logic should live where its on-call lives.

### The four boundary violations

**Violation 1 — the producing domain sends.** The most common. `OrderService` calls `EmailClient` directly.

Consequences: the order service redeploys for copy changes; it cannot honour Preferences it cannot read; SMTP latency enters the order transaction; and a provider outage fails order processing. This is the design the seed multi-channel notification service exists to replace.

**Violation 2 — the notification domain reads the producing domain's database.** The notifier joins the `orders` table to enrich a Notification.

This looks pragmatic and is worse than it appears. It creates a hidden schema dependency invisible to the orders team, so an innocuous column rename breaks notifications. It also breaks replay: enriching from *current* state while processing a *past* Event produces content describing a state the Event never described. The correct fix is a thicker Event payload (see [Event Models](../04-event-models/README.md)) or a read model the notification domain owns.

**Violation 3 — the producing domain decides the Channel.** The Event carries `preferredChannel: "SMS"` or, worse, `channels: ["EMAIL","SMS"]`.

Channel selection depends on Preferences, Channel health, rate caps, and time of day — none of which the producer can see. What the producer *may* legitimately express is **urgency or category**, e.g. `severity: CRITICAL` or `category: SECURITY`, because those are properties of the fact. The mapping from category to Channel is notification-domain policy. This distinction — producer states *what kind of fact*, notifier decides *how it travels* — is the single most useful boundary heuristic in this chapter.

**Violation 4 — the notification domain makes business decisions.** The notifier decides that a shipment is "delayed" by comparing timestamps, or computes a refund amount for the email body.

Any derived business fact computed inside the notifier will eventually disagree with the producing domain's own computation, and users will receive an email contradicting the UI. Derived facts must be computed once, in the owning domain, and published as Events (`shipment.delayed.v1`) or carried in the payload.

```mermaid
flowchart TD
    V1["Producer calls email provider"] --> C1["Coupling: copy changes redeploy orders;<br/>provider outage fails orders"]
    V2["Notifier reads producer's DB"] --> C2["Hidden schema dependency;<br/>replay produces wrong content"]
    V3["Event carries channel choice"] --> C3["Preferences and Channel health ignored"]
    V4["Notifier computes business facts"] --> C4["Email contradicts the UI"]
```

### What legitimately crosses the boundary

The contract between contexts is narrow and worth writing down explicitly:

| Crosses | Direction | Example |
|---|---|---|
| Domain Event (fact + identifiers + changed fields + category/severity) | Producer → fabric → notifier | `order.shipped.v1 { orderId, customerId, carrier, trackingId, category: TRANSACTIONAL }` |
| Stable entity identifiers | Producer → notifier | `customerId`, not `customerEmail` |
| Correlation and causation ids | Producer → everyone | Incident reconstruction across contexts |
| Delivery outcome Events | Notifier → fabric → interested producers | `notification.bounced.v1` so the CRM can flag a dead address |
| Nothing else | | |

The reverse flow is worth noting because it is usually forgotten: the notification domain produces Events too. A hard bounce is a fact the customer-data domain needs. Modeling this as an Event rather than a direct call keeps the boundary symmetric and avoids a circular dependency between the two services.

### Contact data belongs to a third owner

If the producing domain must not hold contact details and the notification domain must not read the producing domain's database, where does `customerEmail` live?

In a **contact/identity context** that the notification domain queries by `customerId` at send time. This placement is deliberate:

- Contact data changes independently of both orders and notifications.
- It carries consent and verification state (email verified, phone opted-in, push token valid) that is regulated and audited.
- Resolving it **at send time rather than at Event time** is what makes "the user changed their email an hour ago" produce the right result.

The last point is a genuine tradeoff against replay fidelity: replaying a six-month-old Event resolves today's address, not the address of record then. For Notifications this is almost always correct — the goal is to reach the person now. For audit reconstruction, the *Delivery Attempt* record must store the address actually used, so history remains answerable without denormalizing contact data into Events.

### Boundaries when everything is one deployable

None of this requires microservices. In a modular monolith the boundary is a package boundary plus an in-process Topic:

```
com.handbook.orders          → publishes OrderShipped to the in-process bus
com.handbook.messaging       → the bus, Subscriptions, dispatch, retry
com.handbook.notifications   → subscribes, resolves audience, renders, sends
com.handbook.contacts        → owns addresses, consent, verification
```

The enforcement mechanism differs (ArchUnit rules or module boundaries instead of network calls) but the discipline is identical: `com.handbook.orders` must not import anything from `com.handbook.notifications`, and neither may import the other's repositories. Getting boundaries right inside a monolith is what makes later extraction to a service a deployment change rather than a rewrite.

## Model / Design

The contract surface between contexts, with an anti-corruption layer where the Event crosses out of the producing context:

```mermaid
classDiagram
    class OrderShipped {
        UUID orderId
        UUID customerId
        String carrier
        String trackingId
        EventCategory category
        Instant shippedAt
    }
    class NotificationRequest {
        UUID sourceEventId
        UUID subjectId
        String notificationType
        EventCategory category
        Map~String,Object~ templateData
    }
    class AudienceResolver {
        <<interface>>
        List~Recipient~ resolve(NotificationRequest r)
    }
    class PreferenceService {
        <<interface>>
        Set~ChannelType~ enabledChannels(UUID recipientId, EventCategory c)
        boolean withinQuietHours(UUID recipientId, Instant at)
    }
    class ContactService {
        <<interface>>
        ContactPoint resolve(UUID recipientId, ChannelType channel)
    }
    OrderShipped --> NotificationRequest : mapped by anti-corruption layer
    NotificationRequest --> AudienceResolver
    AudienceResolver --> PreferenceService
    AudienceResolver --> ContactService
```

`NotificationRequest` is the notification domain's own input type, not the producer's Event type. Translating at the edge means a producer schema change touches one mapper rather than the whole notification pipeline — the anti-corruption layer pattern applied at exactly the point where two contexts' vocabularies meet.

## Code

The producing domain, in its entirety with respect to notifications. Note the absence of any Channel, Template, or contact concept:

```java
package com.handbook.orders;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {

    private final OrderRepository orders;
    private final DomainEventPublisher publisher;   // outbox-backed

    public OrderService(OrderRepository orders, DomainEventPublisher publisher) {
        this.orders = orders;
        this.publisher = publisher;
    }

    @Transactional
    public void markShipped(UUID orderId, String carrier, String trackingId) {
        Order order = orders.findByIdForUpdate(orderId)
            .orElseThrow(() -> new OrderNotFoundException(orderId));
        order.markShipped(carrier, trackingId);
        orders.save(order);

        // A fact, with a category. No channel, no template, no address.
        publisher.publish(new OrderShipped(
            order.id(), order.customerId(), carrier, trackingId,
            EventCategory.TRANSACTIONAL, order.shippedAt()));
    }
}
```

The boundary crossing — an anti-corruption mapper owned by the notification domain, translating the producer's vocabulary into its own:

```java
package com.handbook.notifications.inbound;

import org.springframework.stereotype.Component;

@Component
public class OrderShippedMapper implements EventMapper<OrderShipped> {

    @Override
    public NotificationRequest map(EventEnvelope<OrderShipped> envelope) {
        var e = envelope.payload();
        return new NotificationRequest(
            envelope.id(),
            e.customerId(),                       // subject: who the fact is about
            "order.shipped",                      // notification type → template family
            e.category(),
            Map.of("carrier", e.carrier(),
                   "trackingId", e.trackingId(),
                   "shippedAt", e.shippedAt())    // payload data only, no enrichment join
        );
    }
}
```

Channel selection, entirely inside the notification domain, combining the three inputs the producer cannot see:

```java
package com.handbook.notifications.routing;

@Service
public class ChannelRouter {

    private final PreferenceService preferences;
    private final ChannelHealthService health;
    private final CategoryChannelPolicy policy;

    public List<ChannelType> selectChannels(UUID recipientId, EventCategory category, Instant now) {
        Set<ChannelType> allowed = preferences.enabledChannels(recipientId, category);

        // Producer said "what kind of fact"; policy decides "how it travels".
        List<ChannelType> candidates = policy.channelsFor(category).stream()
            .filter(allowed::contains)
            .filter(health::isAvailable)
            .toList();

        boolean deferrable = category != EventCategory.CRITICAL;
        if (deferrable && preferences.withinQuietHours(recipientId, now)) {
            return List.of();                     // → SUPPRESSED, not failed
        }
        return candidates;
    }
}
```

## Database

Separate schemas per context, with no cross-schema foreign keys. The absence of a foreign key is the boundary made physical:

```sql
CREATE SCHEMA orders;
CREATE SCHEMA notifications;
CREATE SCHEMA contacts;

-- Producing domain: no contact details, no channel columns.
CREATE TABLE orders.orders (
    id          UUID PRIMARY KEY,
    customer_id UUID NOT NULL,          -- identifier only, deliberately not an FK
    status      TEXT NOT NULL,
    shipped_at  TIMESTAMPTZ
);

-- Contact context: owns addresses, consent, verification.
CREATE TABLE contacts.contact_points (
    id            UUID PRIMARY KEY,
    subject_id    UUID NOT NULL,        -- the customer/user id
    channel       channel_type NOT NULL,
    address       TEXT NOT NULL,        -- email, E.164 phone, push token
    verified_at   TIMESTAMPTZ,
    opted_in_at   TIMESTAMPTZ,
    revoked_at    TIMESTAMPTZ,
    UNIQUE (subject_id, channel, address)
);

CREATE INDEX idx_contact_active ON contacts.contact_points (subject_id, channel)
    WHERE revoked_at IS NULL AND verified_at IS NOT NULL;

-- Notification domain: references subjects by id, snapshots the address used.
CREATE TABLE notifications.notifications (
    id              UUID PRIMARY KEY,
    source_event_id UUID NOT NULL,
    subject_id      UUID NOT NULL,      -- no FK across schemas
    channel         channel_type NOT NULL,
    resolved_address TEXT NOT NULL,     -- snapshot: what we actually sent to
    rendered_body   TEXT NOT NULL,
    dedup_key       TEXT NOT NULL UNIQUE,
    rendered_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

`resolved_address` is the audit snapshot: contact data is resolved at send time from the contacts context, but the address actually used is frozen on the Notification. This answers "where did we send it?" six months later without the notification domain owning contact data or joining across the boundary.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Contact data in the Event | Include `customerEmail` / include `customerId` only | Identifier only. Embedding addresses makes every producer responsible for consent and freshness it cannot verify |
| Enrichment | Notifier joins producer's DB / thicker Event payload / notifier-owned read model | Thicker payload first; a notifier-owned read model built from Events if more is genuinely needed. Never a cross-context join |
| Channel choice in the Event | Producer specifies Channel / producer specifies category, notifier maps | Category. Producers legitimately own urgency and kind; Channel depends on Preferences and health they cannot see |
| Cross-schema foreign keys | Enforce referential integrity / identifiers only | Identifiers only. An FK across contexts couples deploy and migration schedules and blocks later extraction |
| Contact resolution timing | At Event time (denormalize into Event) / at send time | At send time, with the resolved address snapshotted on the Delivery record. Reaching the person now matters more than historical address fidelity |
| Boundary enforcement | Separate services / packages in one deployable | Either. Package boundaries with automated import rules are sufficient and far cheaper; the discipline, not the topology, is what matters |
| Delivery outcomes back to producers | Direct call / publish `notification.bounced.v1` | Publish an Event. A direct call creates a cycle between the two contexts |

## Interview Angle

- "Where does the notification logic live?" is a bounded-context question in disguise. Answering with three contexts and the knowledge-asymmetry argument is substantially stronger than describing a `NotificationService` class.
- Interviewers plant the violation deliberately: "the order service can just call SendGrid, right?" The complete rebuttal names four consequences — redeploys for copy changes, inability to honour Preferences, latency in the order transaction, provider outages failing orders.
- The producer-states-category / notifier-decides-Channel split is a compact, memorable answer to "how does the system know whether to send SMS or push?"
- Expect "how do you handle the user updating their email?" Resolving contact data at send time answers it; adding that the Delivery record snapshots the address used shows the audit requirement was also considered.
- Noting that the notification domain *publishes* Events too (bounces, unsubscribes) demonstrates thinking about the boundary as bidirectional, which most candidates do not.

## Key Takeaways

- Three bounded contexts, not one: producing domain (the fact), messaging fabric (the transport), notification domain (the audience, content, and Channel).
- Boundaries follow knowledge asymmetry. Only the producer knows the fact; only the notifier knows Preferences, Templates, and Channel health.
- Domain Events carry identifiers and category/severity, never contact addresses or Channel choices.
- The four violations — producer sends, notifier joins the producer's DB, Event names a Channel, notifier computes business facts — each produce a distinct, recognizable defect.
- Contact data belongs to a third context and is resolved at send time; the address actually used is snapshotted on the Delivery record for audit.
- The notification domain publishes Events too (bounces, unsubscribes); modeling those as Events keeps the boundary acyclic.
- Boundaries are enforceable inside a single deployable with package rules — the discipline matters, not the deployment topology.
- Next: [Glossary and Decision Framework](../09-glossary-and-decision-framework/README.md) consolidates Part I into a repeatable procedure.
