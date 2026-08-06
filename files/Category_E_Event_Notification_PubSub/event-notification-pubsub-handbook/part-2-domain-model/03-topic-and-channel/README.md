# Topic and Channel

> Two words that sound interchangeable and are not: a Topic is a logical stream Events are published to; a Channel is the physical medium a Notification travels through.

**Depends on:** [Event](../02-event/README.md), [Part I — Channel Models](../../part-1-foundations/05-channel-models/README.md), [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md)
**Used by:** [Subscription](../04-subscription/README.md), [Notification](../08-notification/README.md), [Part III — Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md)

## Core Idea

A Topic decouples *who produces* from *who consumes*: a Publisher writes to a name, and the set of Subscribers behind that name is invisible to it. A Channel decouples *what to say* from *how it physically reaches a human*: Email, SMS, Push, Webhook, In-App. Topics live on the ingest side of the domain and answer "where does this Event go?"; Channels live on the delivery side and answer "how does this Notification arrive?" Systems that use one word for both end up unable to express a Notification that fans out to three media from one Event.

## Concept

### The two axes, drawn once

```mermaid
flowchart LR
    P[Publisher] -->|publish| T["Topic<br/>order.placed"]
    T --> S1[Subscription: fulfilment]
    T --> S2[Subscription: analytics]
    T --> S3[Subscription: notifier]
    S3 --> N["Notification<br/>per Recipient"]
    N --> C1["Channel: EMAIL"]
    N --> C2["Channel: SMS"]
    N --> C3["Channel: PUSH"]
    C1 --> R[Recipient]
    C2 --> R
    C3 --> R
```

The left half is pub-sub: one Event, many logical Subscribers, no human involved. The right half is notification: one Notification per Recipient per Channel, each with its own rendering, rate limit, and failure mode. The notifier Subscription is the hinge between them.

### Topic naming and scoping

A Topic name is a public API. Once a Subscription exists against it, renaming it is a coordinated multi-service deployment. Three properties make a name durable:

**Hierarchical, dot-separated, domain-first.** `commerce.order.placed`, not `order_events` or `kafka-topic-3`. The hierarchy enables prefix-based wildcard Subscriptions (`commerce.order.*`) in brokers that support them, and makes authorization grantable by prefix.

**Scoped to a bounded context, not to a consumer.** `commerce.order.placed` is correct; `order.placed.for.analytics` is wrong, because it encodes a consumer into the producer's namespace. The moment a second consumer wants the same Event, the name is a lie. This is the single most common Topic-naming failure, and it is a direct violation of the Publisher's ignorance of Subscribers established in [Publisher](../05-publisher/README.md).

**Tenant and environment out of the name where the broker supports namespaces.** `prod/commerce.order.placed` as a namespace-plus-name is preferable to `prod_commerce_order_placed_v2`, because namespaces are enforceable isolation boundaries while name prefixes are conventions.

### Granularity: how many Topics?

| Granularity | Example | Consequence |
|---|---|---|
| One Topic per system | `events` | Every Subscriber reads everything and filters; wasted I/O, no per-stream authorization or retention |
| One Topic per bounded context | `commerce`, `identity` | Reasonable default; mixed Event types require type-based filtering |
| One Topic per Event type | `commerce.order.placed`, `commerce.order.cancelled` | Precise Subscriptions and authorization; Topic count grows into the thousands; cross-type Ordering is lost |
| One Topic per entity instance | `order.12345` | Almost always wrong — unbounded Topic count, per-Topic metadata overhead dominates |

The defensible default is **one Topic per aggregate per bounded context** (`commerce.order`), carrying multiple Event types distinguished by `type`, because that granularity is exactly the scope within which Ordering is usually required. All Events for one order arrive in causal order; ordering across orders is nobody's requirement. Per-Event-type Topics look tidier and silently destroy that guarantee: `order.placed` and `order.cancelled` on separate Topics can be consumed out of order.

### Partitions: the unit of ordered parallelism

A Topic is a logical name; a partition is the physical, append-only log the Events actually land in. A Topic with *N* partitions is *N* independent ordered sequences, and the `partitionKey` on the [Event](../02-event/README.md) decides which one an Event lands in.

```mermaid
flowchart TD
    E1["Event key=order-1"] --> H{"hash(key) mod 3"}
    E2["Event key=order-2"] --> H
    E3["Event key=order-1"] --> H
    H -->|0| P0["Partition 0<br/>ordered log"]
    H -->|1| P1["Partition 1<br/>ordered log"]
    H -->|2| P2["Partition 2<br/>ordered log"]
```

Two consequences, both important enough to state now even though the mechanics belong to [Part IV](../../part-4-distributed-systems/04-ordering-guarantees/README.md):

1. **Ordering exists only within a partition.** Same key means same partition means ordered. Different keys means no cross-key ordering guarantee, ever.
2. **Partition count caps consumer parallelism.** A Topic with 3 partitions cannot be consumed by more than 3 members of one consumer group in an ordered fashion. Partition count is therefore a capacity decision made at Topic creation and painful to change afterwards, because increasing it re-maps keys to partitions and breaks ordering across the change boundary.

Choosing the key is a domain decision: `orderId` for order Events, `deviceId` for telemetry, `conversationId` for chat, `userId` for activity feeds. The key should be the identity whose event sequence must not be reordered — and it should have high enough cardinality that partitions stay balanced. A `tenantId` key with one dominant tenant produces a hot partition that no amount of scaling fixes.

### Channel as a delivery medium

A Channel is not a stream and has no log, no offsets, and no partitions. It is a *transport with a personality*: each one has a distinct address format, latency profile, size limit, cost, failure taxonomy, and rate-limit regime.

| Channel | Address | Typical latency | Size limit | Failure modes | Cost |
|---|---|---|---|---|---|
| `EMAIL` | Email address | Seconds–minutes | ~100 KB practical | Bounce (hard/soft), spam filtering, greylisting | Very low |
| `SMS` | E.164 phone number | Seconds | 160 chars/segment | Carrier rejection, invalid number, country blocks | Per-message, significant |
| `PUSH` | Device token (APNs/FCM) | Sub-second | ~4 KB | Token expired/unregistered, app uninstalled | Negligible |
| `WEBHOOK` | HTTPS URL | Sub-second | Large | 4xx (permanent), 5xx (transient), timeout, TLS failure | Egress only |
| `IN_APP` | Internal user id | Instant on read | Large | Effectively none; storage-backed | Storage only |

This table is why Channel must be a first-class dimension of the domain rather than a formatting flag. Retry policy differs per Channel (retrying a hard email bounce is pointless; retrying a 503 webhook is mandatory). Rate limits differ per Channel (three SMS per hour is generous; thirty In-App notifications is unremarkable). Rendering differs per Channel, which is why [Template](../09-template/README.md) is keyed by Channel. And a permanent failure on one Channel says nothing about the others, which is why per-Channel Notification rows exist rather than one row with a set of Channels.

### The bridge: Topic to Channel

The transition from Topic to Channel happens in exactly one place: a Subscriber whose job is notification consumes Events from a Topic, resolves Recipients, consults [Preference](../10-preference/README.md), and materialises one [Notification](../08-notification/README.md) per (Recipient, Channel) pair. Nothing upstream of that Subscriber knows Channels exist. Nothing downstream of it knows Topics exist. Keeping this boundary sharp is what allows the pub-sub core to be reused unchanged by a logging pipeline, an analytics sink, and a notification service simultaneously.

## Model / Design

```mermaid
classDiagram
    class Topic {
        +UUID id
        +String name
        +int partitionCount
        +Duration retention
        +String dlqTopicName
        +TopicStatus status
    }
    class Partition {
        +int index
        +long highWatermark
    }
    class Channel {
        <<enumeration>>
        EMAIL
        SMS
        PUSH
        WEBHOOK
        IN_APP
    }
    class ChannelPolicy {
        +Channel channel
        +int maxPayloadBytes
        +int maxPerRecipientPerHour
        +Duration providerTimeout
        +boolean retryOnPermanentFailure
    }
    Topic "1" *-- "many" Partition
    ChannelPolicy "1" --> "1" Channel
```

`Topic` fields worth noting: `retention` determines how long replay is possible, and therefore bounds how far a broken Subscriber can fall behind before data loss becomes permanent. `dlqTopicName` is declared on the Topic rather than on each Subscription so that operational tooling has one place to look — see [Dead Letter](../11-dead-letter/README.md).

`ChannelPolicy` is the entity that carries the personality from the table above. It is configuration, cached aggressively, and read on every send.

## Code

```java
package com.handbook.events.domain;

public enum Channel { EMAIL, SMS, PUSH, WEBHOOK, IN_APP }

public record Topic(
        UUID id,
        String name,
        int partitionCount,
        Duration retention,
        String dlqTopicName
) {
    private static final Pattern VALID =
            Pattern.compile("^[a-z0-9]+(\\.[a-z0-9-]+){1,4}$");

    public Topic {
        if (!VALID.matcher(name).matches()) {
            throw new IllegalArgumentException(
                "Topic name must be dot-separated lowercase, e.g. commerce.order.placed: " + name);
        }
        if (partitionCount < 1) {
            throw new IllegalArgumentException("partitionCount must be >= 1");
        }
    }

    /** Same key always resolves to the same partition — the whole basis of Ordering. */
    public int partitionFor(String partitionKey) {
        if (partitionKey == null) {
            return ThreadLocalRandom.current().nextInt(partitionCount); // no ordering requested
        }
        return Math.floorMod(partitionKey.hashCode(), partitionCount);
    }
}
```

The `null` key branch is deliberate: an Event that declares no `partitionKey` is asserting that its ordering does not matter, so spreading it randomly maximises throughput. Silently defaulting such Events to partition 0 — a real bug seen in production systems — creates a hot partition out of nothing.

```java
public record ChannelPolicy(
        Channel channel,
        int maxPayloadBytes,
        int maxPerRecipientPerHour,
        Duration providerTimeout
) {
    public boolean isRetryable(DeliveryErrorClass errorClass) {
        return switch (errorClass) {
            case TRANSIENT, RATE_LIMITED, TIMEOUT -> true;
            case INVALID_ADDRESS, HARD_BOUNCE, UNSUBSCRIBED, TOKEN_UNREGISTERED -> false;
        };
    }
}
```

## Database

```sql
CREATE TABLE topics (
    id               UUID PRIMARY KEY,
    name             VARCHAR(255) NOT NULL UNIQUE,
    partition_count  INT NOT NULL DEFAULT 1 CHECK (partition_count >= 1),
    retention_hours  INT NOT NULL DEFAULT 168,
    dlq_topic_name   VARCHAR(255),
    status           VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    archived_at      TIMESTAMPTZ,
    CONSTRAINT topics_name_format CHECK (name ~ '^[a-z0-9]+(\.[a-z0-9-]+){1,4}$')
);

CREATE TABLE channels (
    channel                    VARCHAR(32) PRIMARY KEY,
    max_payload_bytes          INT NOT NULL,
    max_per_recipient_per_hour INT NOT NULL,
    provider_timeout_ms        INT NOT NULL DEFAULT 5000,
    enabled                    BOOLEAN NOT NULL DEFAULT TRUE
);

INSERT INTO channels VALUES
    ('EMAIL',    102400, 20,  10000, TRUE),
    ('SMS',         640,  3,   5000, TRUE),
    ('PUSH',       4096, 30,   3000, TRUE),
    ('WEBHOOK', 1048576, 600, 10000, TRUE),
    ('IN_APP',  1048576, 500,  1000, TRUE);
```

Two notes. `archived_at` with a status column rather than a hard delete: dropping a Topic row while Events and Notifications still reference it destroys audit trails, so Topics are soft-deleted. And `channels` exists as a table despite Channel being an enum in code — it holds the mutable policy numbers and gives other tables a foreign key target, so a typo'd `'EMIAL'` fails at insert rather than at send time.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Topic granularity | One per Event type | One per aggregate/context | Per aggregate — it matches the natural Ordering scope |
| Partition count | Low (simple, ordered) | High (parallel, harder to reorder later) | Start at 2–3× expected consumer count; over-provisioning is far cheaper than repartitioning |
| Partition key | `tenantId` | Entity id (`orderId`, `deviceId`) | Entity id — tenant keys create hot partitions under skew |
| Wildcard Subscriptions | Supported (`commerce.*`) | Exact match only | Support them if the broker does; they remove a deploy from every new Event type |
| Channel modelling | Enum only | Enum + policy table | Both: closed set in code, mutable limits in data |
| Topic deletion | Hard delete | Soft delete via `archived_at` | Soft — referenced by immutable Events |
| Channel selection | On the Event | On the Notification | On the Notification; Events must not know Channels exist |

## Interview Angle

- Using "topic" and "channel" as synonyms is an immediate signal of shallow familiarity. State the distinction in one sentence early: Topics are logical streams for Events, Channels are physical media for Notifications.
- The strongest partition answer is not a number but a key: name the entity whose sequence must be preserved, then explain that partition count caps consumer parallelism.
- Naming a Topic after its consumer (`order.placed.for.analytics`) is a design error interviewers watch for, because it reveals a Publisher that knows its Subscribers.
- Expect "what happens when you need more partitions?" The answer is that key-to-partition mapping changes, so Ordering breaks across the boundary; the mitigation is to over-provision partitions at creation.
- Explaining that retry policy is per-Channel because failure taxonomies differ (hard bounce versus 503) shows the Channel abstraction is understood as more than a formatting switch.

## Key Takeaways

- Topic = logical Event stream (ingest side). Channel = physical Notification medium (delivery side). Never interchange the terms.
- Name Topics hierarchically, after the producing bounded context, never after a consumer.
- Default granularity is one Topic per aggregate per context; per-Event-type Topics silently destroy cross-type Ordering.
- Partitions are the unit of ordered parallelism: same `partitionKey` means same partition means ordered; partition count caps consumer group size.
- Each Channel has its own address format, size limit, cost, latency, and failure taxonomy — which is why retry, rate limiting, and rendering are all per-Channel.
- The Topic-to-Channel bridge lives in exactly one place: the notifier Subscriber that materialises Notifications.
- Next: [Subscription](../04-subscription/README.md) covers how interest in a Topic is registered and filtered.
