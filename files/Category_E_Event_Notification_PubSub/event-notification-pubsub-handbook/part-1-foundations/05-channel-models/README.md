# Channel Models

> A Topic is where an Event is published; a Channel is what it physically travels over — and Channels differ by six orders of magnitude in latency and reliability.

**Depends on:** [Classification Framework](../03-classification-framework/README.md), [Event Models](../04-event-models/README.md)
**Used by:** [Delivery Guarantees](../06-delivery-guarantees/README.md), [Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md), [Circuit Breaker Pattern](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md)

## Core Idea

**Topic** and **Channel** are frequently used interchangeably and must not be. A Topic is a *logical* stream of Events, addressed by name, with no notion of transport. A Channel is the *physical* medium a Message or Notification traverses: a method call, a TCP connection, a broker partition, an HTTPS request to a third party, an SMTP handshake, a carrier's SMS gateway.

The reason to keep them separate is that the Topic is under the system's control and the Channel usually is not. Topic semantics can be designed; Channel semantics must be *discovered and accommodated*. An Email Channel takes seconds and reports success before the mail is delivered. A method call takes nanoseconds and reports success only after the work is done. Designing as though these are interchangeable is how systems end up claiming a Notification was delivered when it was merely accepted.

## Concept

### Topic vs Channel, precisely

```mermaid
flowchart TD
    E[Event: order.shipped.v1] --> T["Topic: order.shipped<br/>(logical, our design)"]
    T --> S1[Subscription: notifier]
    T --> S2[Subscription: analytics]
    S1 --> N[Notification rendered per Recipient]
    N --> C1["Channel: Email<br/>(SMTP / SendGrid)"]
    N --> C2["Channel: SMS<br/>(Twilio → carrier)"]
    N --> C3["Channel: Push<br/>(FCM / APNs)"]
    N --> C4["Channel: In-App<br/>(WebSocket / DB row)"]
    S2 --> C5["Channel: broker partition<br/>(Kafka)"]
```

One Topic, five Channels. The Topic name says *what happened*; the Channel says *how the bytes move*. Notice that a broker partition is itself a Channel — the abstraction is uniform, which is why the same retry, circuit-breaker, and Acknowledgment machinery applies to a Kafka write and a Twilio call.

### The five Channel families

Channels cluster into five families with sharply different properties.

**1. In-process Channel.** A method call, possibly via a bounded queue and thread pool. Latency in nanoseconds to microseconds; no serialization; failure is an exception with a stack trace. Capacity is bounded by the queue, and overflow forces an immediate policy decision — block the Publisher, drop the oldest, drop the newest, or throw. A logging framework's appender chain is exactly this.

**2. Broker Channel.** A partition/queue in Kafka, RabbitMQ, SQS, or Redis. Latency in single-digit to tens of milliseconds; durable (except Redis Pub/Sub); Acknowledgment is explicit and well-defined (offset commit, `DeleteMessage`, `basic.ack`). This is the only family that reliably supports Ordering, replay, and consumer-group scaling.

**3. Third-party gateway Channel.** Email (SES, SendGrid), SMS (Twilio, MessageBird), Push (FCM, APNs). Latency in hundreds of milliseconds to seconds; rate-limited by quota; and critically, **the synchronous response is an acceptance receipt, not a Delivery confirmation**. The real outcome arrives asynchronously — a bounce webhook, a carrier DLR, an APNs feedback entry — minutes later, or never.

**4. Webhook Channel.** An HTTPS POST to an endpoint the system does not control. Latency and availability are entirely at the mercy of the receiver; a receiver may be slow, return 200 while failing internally, or expose an endpoint that has silently been decommissioned. Requires per-endpoint circuit breaking, signature-based authentication, and aggressive timeouts, because one bad endpoint can otherwise consume the entire worker pool.

**5. Long-lived connection Channel.** WebSocket, SSE, gRPC stream, MQTT. Latency in milliseconds; inherently stateful — the Channel exists only while the Recipient is connected, so the system must decide what happens to a Notification for a disconnected Recipient. That decision (drop, buffer with TTL, or persist and replay on reconnect) is the entire design of a chat fan-out system.

| Family | Typical latency | Durable | Ack semantics | Failure isolation needed |
|---|---|---|---|---|
| In-process | 10 ns – 100 µs | No | Return without throwing | Queue bound + overflow policy |
| Broker | 1 – 50 ms | Yes | Explicit offset/ack | Consumer group isolation |
| Third-party gateway | 100 ms – 5 s | Provider-side | Two-phase: accept, then async receipt | Rate limit + circuit breaker + quota tracking |
| Webhook | 50 ms – 30 s (timeout) | No | HTTP 2xx (unreliable proxy for success) | Per-endpoint circuit breaker + hard timeout |
| Long-lived connection | 1 – 50 ms | No | Application-level ack or none | Presence tracking + offline fallback |

The 100,000× latency spread across families is the reason a single `send()` timeout constant cannot be right for all of them, and the reason Channel-specific configuration is a first-class part of the domain model rather than an afterthought.

### Two-phase Acknowledgment on gateway Channels

This is the most commonly mishandled Channel property. On a gateway Channel, a Delivery has two outcomes separated in time:

```mermaid
sequenceDiagram
    participant W as Notification worker
    participant G as Gateway (Twilio/SendGrid)
    participant R as Recipient
    W->>G: POST /messages (Notification)
    G-->>W: 202 Accepted, messageId=SM123
    Note over W: Phase 1 ack: ACCEPTED, not DELIVERED
    G->>R: carrier / SMTP delivery
    R-->>G: DLR / bounce / open
    G->>W: webhook: status=delivered | failed | bounced
    Note over W: Phase 2: true terminal outcome, minutes later
```

Treating the `202` as terminal produces a system whose dashboards report 99.99% delivery while users complain nothing arrived — because hard bounces and carrier rejections are invisible. Two consequences follow. First, the Delivery record needs a distinct `ACCEPTED` status between `IN_FLIGHT` and `ACKNOWLEDGED`, keyed by the provider's `messageId` so the later webhook can be correlated. Second, some Channels never send phase two at all (plain SMTP, many push tokens), so the system must be explicit about which Channels can prove delivery and which can only prove acceptance. Product promises like "we confirmed your alert was received" must only be made on Channels that can actually support the claim.

### Channel capacity is a hard constraint, not a tuning parameter

Each Channel family imposes capacity limits that cannot be engineered away, only accommodated:

- **Provider quota.** A Twilio account has messages-per-second limits per sender number; FCM limits per project; SES has a sending rate that increases only with reputation. Exceeding these produces 429s, and retrying 429s aggressively makes it worse.
- **Recipient-side tolerance.** An email address can absorb a few messages per day before it is a spam complaint; a push token perhaps a few per hour. This is a *product* capacity limit, enforced by per-Recipient rate limiting and quiet hours — see [Rate Limiting and Throttling](../../part-3-architecture/08-rate-limiting-and-throttling/README.md).
- **Connection capacity.** A WebSocket gateway holds a bounded number of concurrent connections per node; fan-out to 100,000 connected Recipients is a distributed problem, not a loop.
- **Queue depth.** An in-process bounded queue overflows. There is no correct universal policy: dropping DEBUG logs under load is right; dropping payment Events is not.

Because these limits differ per Channel, the correct architecture gives **each Channel its own queue, its own worker pool, its own rate limiter, and its own circuit breaker**. Sharing a worker pool across Channels means a 30-second webhook timeout starves the email queue — the bulkhead violation that turns one provider's outage into a total notification outage.

```mermaid
flowchart LR
    R[Router] --> QE[Email queue]
    R --> QS[SMS queue]
    R --> QP[Push queue]
    R --> QW[Webhook queue]
    QE --> WE[Email workers<br/>rate limit + breaker]
    QS --> WS[SMS workers<br/>rate limit + breaker]
    QP --> WP[Push workers<br/>rate limit + breaker]
    QW --> WW[Webhook workers<br/>per-endpoint breaker]
```

### Channel fallback and its trap

When Push fails, trying SMS looks obviously correct. It is a Routing-level retry, and it introduces a duplicate risk the Delivery-level retry does not have: if the Push actually succeeded but its acknowledgment was lost, the Recipient gets both.

Fallback is therefore only safe when three conditions hold: the Channel's failure is *definitively* known (a hard 404 on an unregistered push token, not a timeout), the Notification is idempotent from the Recipient's perspective (informational, not "you have been charged"), and the Deduplication key is scoped so that the fallback is recognized as the same logical Notification. In practice this means fallback chains should be short, driven by permanent errors only, and recorded as distinct Delivery Attempts against distinct Channels under one logical Notification id.

## Model / Design

The uniform Channel abstraction, with Channel-specific capability declared rather than assumed:

```mermaid
classDiagram
    class ChannelSender {
        <<interface>>
        +ChannelType type()
        +SendResult send(OutboundMessage msg)
        +ChannelCapabilities capabilities()
    }
    class ChannelCapabilities {
        boolean supportsDeliveryReceipt
        boolean supportsOrdering
        Duration typicalLatency
        int maxPayloadBytes
        boolean requiresRecipientOptIn
    }
    class EmailSender
    class SmsSender
    class PushSender
    class WebhookSender
    class InAppSender
    ChannelSender <|.. EmailSender
    ChannelSender <|.. SmsSender
    ChannelSender <|.. PushSender
    ChannelSender <|.. WebhookSender
    ChannelSender <|.. InAppSender
    ChannelSender --> ChannelCapabilities
```

`ChannelCapabilities` exists so the orchestrator can make correct decisions without hard-coded per-Channel `if` statements: whether to expect a phase-two receipt, whether to truncate content, whether opt-in must be verified before sending.

## Code

The Channel interface, deliberately narrow so a new Channel is a new class and nothing else changes:

```java
package com.handbook.events.channel;

public interface ChannelSender {

    ChannelType type();

    /** One Delivery Attempt. Must not retry internally — retry policy is the caller's. */
    SendResult send(OutboundMessage message);

    ChannelCapabilities capabilities();
}

public enum ChannelType { EMAIL, SMS, PUSH, WEBHOOK, IN_APP }
```

The result type must be able to express *accepted-but-not-confirmed*, and must classify retryability at the point where provider-specific knowledge lives:

```java
package com.handbook.events.channel;

public sealed interface SendResult {

    /** Terminal success: the Channel can prove the Recipient got it. */
    record Delivered(String providerMessageId) implements SendResult {}

    /** Phase-1 success: provider took custody; true outcome arrives via webhook. */
    record Accepted(String providerMessageId) implements SendResult {}

    /** Transient: retry with backoff. */
    record TransientFailure(String reason, java.time.Duration retryAfter) implements SendResult {}

    /** Permanent: do not retry — invalid address, unregistered token, 400. */
    record PermanentFailure(String reason) implements SendResult {}
}
```

A concrete sender showing where provider error taxonomy is translated into the two failure kinds. This mapping is the highest-value code in a notification service and the most commonly missing:

```java
package com.handbook.events.channel.sms;

import org.springframework.stereotype.Component;

@Component
public class SmsSender implements ChannelSender {

    private final TwilioClient twilio;
    private final RateLimiter rateLimiter;      // per sender number, provider quota

    public SmsSender(TwilioClient twilio, RateLimiter rateLimiter) {
        this.twilio = twilio;
        this.rateLimiter = rateLimiter;
    }

    @Override public ChannelType type() { return ChannelType.SMS; }

    @Override
    public ChannelCapabilities capabilities() {
        return new ChannelCapabilities(
            true,                                  // carrier DLR gives a delivery receipt
            false,                                 // no ordering guarantee across messages
            java.time.Duration.ofSeconds(2),
            1600,                                  // concatenated SMS limit
            true                                   // opt-in required by regulation
        );
    }

    @Override
    public SendResult send(OutboundMessage message) {
        if (!rateLimiter.tryAcquire(message.senderId())) {
            return new SendResult.TransientFailure("local quota", java.time.Duration.ofSeconds(1));
        }
        try {
            var resp = twilio.createMessage(message.recipientAddress(), message.body());
            return new SendResult.Accepted(resp.sid());          // never Delivered here
        } catch (TwilioApiException e) {
            return switch (e.status()) {
                case 429                -> new SendResult.TransientFailure("provider 429", e.retryAfter());
                case 500, 502, 503, 504 -> new SendResult.TransientFailure("provider 5xx", null);
                case 400, 401, 403, 404 -> new SendResult.PermanentFailure(e.code() + ": " + e.message());
                default                 -> new SendResult.PermanentFailure("unmapped: " + e.status());
            };
        }
    }
}
```

Returning `Accepted` rather than `Delivered` from an SMS gateway is not pedantry — it is what allows the phase-two webhook to move the Delivery to its real terminal state instead of finding it already closed.

## Database

Channel configuration is data, not code. Provider credentials, quotas, timeouts, and breaker thresholds change without a deploy.

```sql
CREATE TYPE channel_type AS ENUM ('EMAIL', 'SMS', 'PUSH', 'WEBHOOK', 'IN_APP');

CREATE TABLE channels (
    id                        UUID PRIMARY KEY,
    type                      channel_type NOT NULL,
    name                      TEXT NOT NULL,           -- 'sendgrid-primary', 'ses-fallback'
    provider                  TEXT NOT NULL,
    priority                  INT  NOT NULL DEFAULT 100, -- lower = preferred within a type
    enabled                   BOOLEAN NOT NULL DEFAULT TRUE,
    max_rate_per_second       INT,
    send_timeout_ms           INT  NOT NULL DEFAULT 5000,
    supports_delivery_receipt BOOLEAN NOT NULL DEFAULT FALSE,
    max_payload_bytes         INT,
    breaker_failure_threshold INT  NOT NULL DEFAULT 20,
    breaker_open_seconds      INT  NOT NULL DEFAULT 60,
    config                    JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at                TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (type, name)
);

CREATE INDEX idx_channels_active ON channels (type, priority)
    WHERE enabled;

-- Correlating the phase-two provider webhook back to a Delivery Attempt.
CREATE TABLE provider_receipts (
    id                  UUID PRIMARY KEY,
    channel_id          UUID NOT NULL REFERENCES channels (id),
    provider_message_id TEXT NOT NULL,
    status              TEXT NOT NULL,        -- delivered | bounced | failed | rejected
    reason              TEXT,
    received_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (channel_id, provider_message_id, status)
);

CREATE INDEX idx_receipts_provider_msg ON provider_receipts (provider_message_id);
```

The `UNIQUE (channel_id, provider_message_id, status)` constraint deduplicates provider webhooks, which are themselves delivered at-least-once — gateways retry their receipts, and a naive handler will process the same bounce three times.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Queue per Channel vs shared queue | Shared is simpler | One queue and worker pool per Channel. Shared pools let the slowest Channel (webhooks) starve the fastest, converting one provider outage into total outage |
| Gateway ack interpretation | Treat `202` as delivered / model `ACCEPTED` separately | Model `ACCEPTED` separately. Otherwise bounce and carrier-rejection rates are structurally invisible |
| Channel fallback | Always chain Push→SMS→Email / only on permanent failure | Only on permanent, definitively-known failure, with a shared Deduplication key. Timeout-triggered fallback duplicates |
| Provider abstraction depth | Thin wrapper per provider / full normalization behind `ChannelSender` | Normalize behind `ChannelSender` including the error taxonomy. Leaking provider error codes into orchestration logic makes multi-provider failover impossible |
| Channel config location | Code/properties / database rows | Database. Quotas and breaker thresholds must change during an incident without a deploy |
| Long-lived connection offline handling | Drop / buffer with TTL / persist and replay | Depends on payload value: presence pings drop, chat messages persist. Buffering with TTL is the middle ground and needs an explicit expiry policy |

## Interview Angle

- Using "Topic" and "Channel" interchangeably is an immediate vocabulary flag. Stating the distinction — Topic is logical and ours, Channel is physical and often someone else's — sets up every later answer about retries and guarantees.
- "What does success mean when you send an SMS?" is a depth probe. The complete answer names two phases: provider acceptance now, carrier receipt later via webhook, with correlation by `providerMessageId`, and notes that some Channels cannot report phase two at all.
- Interviewers look for bulkheading. Asking "the SMS provider is down for two hours — what happens to email notifications?" tests whether Channels were isolated. "Nothing, they have separate queues, workers, and breakers" is the answer.
- Distinguishing transient from permanent provider errors, with concrete status codes, demonstrates having operated one of these systems rather than only diagrammed it.
- A strong closing point: Channel capacity limits are partly *product* limits (spam thresholds, quiet hours), not just technical quotas. Candidates who mention per-Recipient caps alongside provider quotas show they understand the user-facing side.

## Key Takeaways

- Topic is logical and system-controlled; Channel is physical and usually externally controlled. Never conflate them.
- Five Channel families — in-process, broker, third-party gateway, webhook, long-lived connection — span roughly 100,000× in latency and differ fundamentally in durability and ack semantics.
- Gateway Channels acknowledge in two phases: synchronous acceptance, then an asynchronous receipt. Modeling only the first hides all bounces and carrier rejections.
- Give every Channel its own queue, worker pool, rate limiter, and circuit breaker. Shared pools convert one provider's outage into a total outage.
- Channel fallback is a Routing-level retry and duplicates unless triggered only by definitive permanent failures under a shared Deduplication key.
- Channel configuration belongs in the database: quotas, timeouts, and breaker thresholds must be changeable mid-incident.
- Next: [Delivery Guarantees](../06-delivery-guarantees/README.md) formalizes what "delivered" can be promised over these Channels.
