# Strategy Pattern

> How does one Delivery pipeline support Email, SMS, Push, and Webhook — and three different Retry policies — without a single `switch` on Channel type in the orchestration code?

**Depends on:** [Part I — Channel Models](../../part-1-foundations/05-channel-models/README.md), [Part II — Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Part III — Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md), [Part IV — Retries, Backoff, and Dead Letter Queues](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
**Used by:** [Factory Pattern](../05-factory-pattern/README.md), [Template Method Pattern](../06-template-method-pattern/README.md), [Decorator Pattern](../07-decorator-pattern/README.md), [Circuit Breaker Pattern](../10-circuit-breaker-pattern/README.md)

## Core Idea

Strategy isolates a varying algorithm behind a stable interface so the calling code depends on the interface and never on the variants. In a notification system two axes vary independently and constantly: *how a Notification reaches a Recipient* (`ChannelSender`) and *how a failed Delivery is rescheduled* (`RetryStrategy`). Both are the textbook case for Strategy, because both grow new variants over the system's life while the orchestration around them does not change at all.

## Concept

### The problem Strategy removes

Without it, `NotificationService` accumulates a `switch` on Channel type, and every new Channel touches the orchestrator. Worse, the switch tends to replicate: once in send, once in retry-delay computation, once in metrics labelling, once in payload-size validation. Four switches over the same enum, drifting out of sync, is the actual production symptom — not the single tidy switch that appears in the seed pseudocode.

```mermaid
flowchart LR
    subgraph Without Strategy
        NS1[NotificationService] --> SW{switch channel}
        SW --> E1[email code inline]
        SW --> S1[sms code inline]
        SW --> P1[push code inline]
    end
    subgraph With Strategy
        NS2[NotificationService] --> CS[ChannelSender interface]
        CS --> E2[EmailSender]
        CS --> S2[SmsSender]
        CS --> P2[PushSender]
        CS --> W2[WebhookSender]
    end
```

### Designing the interface is the whole difficulty

Strategy is trivial to implement and easy to get wrong, because the interface must be narrow enough that all variants honour it and rich enough to be useful. Channels differ in ways that leak:

| Channel | Constraint that wants to leak into the interface |
|---|---|
| SMS | Length limits and segmentation; E.164 destination format; per-country routing |
| Email | Subject/body split; HTML plus plaintext alternative; attachments |
| Push | Platform token (APNs vs FCM); payload size ceiling; collapse keys |
| Webhook | Target URL, HMAC signature header, caller-defined timeout |

The discipline that keeps the interface clean: the strategy receives an **already-rendered** `OutboundMessage` plus a channel-specific address, and returns a **uniform** result. Rendering belongs to the [Template](../../part-2-domain-model/09-template/README.md) and is orchestrated by [Template Method](../06-template-method-pattern/README.md); address resolution belongs to [Preference](../../part-2-domain-model/10-preference/README.md). A `ChannelSender` that reaches back into user Preference or renders its own body has absorbed responsibilities that make it untestable and non-substitutable.

### The result type carries the decision the caller needs

The single most valuable thing a `ChannelSender` returns is not "did it work" but "is failure worth retrying". Only the strategy knows that a `429` from the SMS gateway is transient while an invalid phone number is permanent. Encoding that as a sealed result type moves the knowledge to where it exists and keeps the orchestrator free of provider-specific error handling.

```mermaid
stateDiagram-v2
    [*] --> Sent : Success
    [*] --> Retryable : TransientFailure
    [*] --> DeadLettered : PermanentFailure
    Retryable --> Sent : later attempt succeeds
    Retryable --> DeadLettered : retry budget exhausted
```

### Retry as a second, orthogonal strategy

Backoff policy varies by Channel and by Notification urgency, not by Channel alone: a password-reset SMS deserves tight, few retries; a marketing Email deserves long, patient ones; a Webhook to a customer endpoint deserves the longest schedule of all because the customer's outage may last hours. Making `RetryStrategy` a separate strategy allows the two axes to be combined freely instead of multiplied into concrete classes.

| Strategy | `nextDelay(attempt)` | Fits |
|---|---|---|
| `NoRetryStrategy` | empty | At-most-once Channels where a duplicate is worse than a loss (an outbound payment SMS with no Idempotency key) |
| `FixedDelayStrategy` | constant | Internal Channels with predictable recovery |
| `ExponentialBackoffStrategy` | `base * 2^attempt`, capped, jittered | The default for every external provider |
| `ScheduledWindowStrategy` | next allowed slot | Quiet hours, batch windows, per-Recipient throttling |

Jitter is not decoration. Without it, a provider outage synchronises every pending Delivery onto the same retry instants, and recovery is met with a thundering herd that re-breaks the provider — the retry storm discussed in [Circuit Breaker](../10-circuit-breaker-pattern/README.md).

## Model / Design

```mermaid
classDiagram
    class ChannelSender {
        <<interface>>
        +ChannelType supports()
        +DeliveryResult send(OutboundMessage m)
    }
    class RetryStrategy {
        <<interface>>
        +Optional~Duration~ nextDelay(int attempt)
        +int maxAttempts()
    }
    class DeliveryOrchestrator {
        -Map~ChannelType, ChannelSender~ senders
        -Map~ChannelType, RetryStrategy~ retryPolicies
        +attempt(Notification n)
    }
    class EmailSender
    class SmsSender
    class PushSender
    class WebhookSender
    ChannelSender <|.. EmailSender
    ChannelSender <|.. SmsSender
    ChannelSender <|.. PushSender
    ChannelSender <|.. WebhookSender
    DeliveryOrchestrator --> ChannelSender
    DeliveryOrchestrator --> RetryStrategy
```

The orchestrator holds maps keyed by `ChannelType`, not instances of concrete senders. That is the substitutability test: swapping the SMS provider means registering a different `ChannelSender` bean, with no change to the orchestrator, its tests, or the `delivery_attempts` schema.

## Code

```java
package com.handbook.events.channel;

public sealed interface DeliveryResult {
    record Sent(String providerMessageId, Duration latency) implements DeliveryResult {}
    record TransientFailure(String reason, Duration providerRetryAfter) implements DeliveryResult {}
    record PermanentFailure(String reason, String code) implements DeliveryResult {}
}

public interface ChannelSender {
    ChannelType supports();
    DeliveryResult send(OutboundMessage message);
}

public record OutboundMessage(
        String notificationId,
        String idempotencyKey,
        ChannelType channel,
        String destination,   // email address, E.164 number, device token, or webhook URL
        String subject,       // null for channels without one
        String body,
        Map<String, String> headers) {}
```

```java
package com.handbook.events.channel;

@Component
public class SmsSender implements ChannelSender {

    private final SmsGatewayClient gateway;

    public SmsSender(SmsGatewayClient gateway) {
        this.gateway = gateway;
    }

    @Override
    public ChannelType supports() {
        return ChannelType.SMS;
    }

    @Override
    public DeliveryResult send(OutboundMessage message) {
        try {
            var response = gateway.submit(message.destination(), message.body(),
                    message.idempotencyKey());
            return new DeliveryResult.Sent(response.messageId(), response.latency());
        } catch (SmsGatewayThrottledException ex) {
            return new DeliveryResult.TransientFailure("throttled", ex.retryAfter());
        } catch (InvalidPhoneNumberException ex) {
            // Retrying will never help; a bad number is bad forever.
            return new DeliveryResult.PermanentFailure("invalid_destination", ex.code());
        }
    }
}
```

The orchestrator consumes the sealed result with an exhaustive switch — adding a fourth result kind becomes a compile error rather than a silently unhandled branch:

```java
package com.handbook.events.channel;

@Service
public class DeliveryOrchestrator {

    private final Map<ChannelType, ChannelSender> senders;
    private final Map<ChannelType, RetryStrategy> retryPolicies;
    private final DeliveryAttemptRepository attempts;
    private final RetryQueue retryQueue;

    // Spring injects all ChannelSender beans; indexing by supports() removes every switch.
    public DeliveryOrchestrator(List<ChannelSender> senderBeans,
                                Map<ChannelType, RetryStrategy> retryPolicies,
                                DeliveryAttemptRepository attempts,
                                RetryQueue retryQueue) {
        this.senders = senderBeans.stream()
                .collect(toMap(ChannelSender::supports, identity()));
        this.retryPolicies = retryPolicies;
        this.attempts = attempts;
        this.retryQueue = retryQueue;
    }

    public void attempt(Notification notification, int attemptNumber) {
        var sender = senders.get(notification.channel());
        var result = sender.send(notification.toOutboundMessage());

        switch (result) {
            case DeliveryResult.Sent s ->
                    attempts.recordSuccess(notification.id(), attemptNumber, s.providerMessageId());
            case DeliveryResult.TransientFailure f -> {
                var policy = retryPolicies.get(notification.channel());
                policy.nextDelay(attemptNumber)
                      .map(d -> maxOf(d, f.providerRetryAfter()))   // honour provider hints
                      .ifPresentOrElse(
                          delay -> retryQueue.schedule(notification, attemptNumber + 1, delay),
                          () -> attempts.moveToDeadLetter(notification.id(), f.reason()));
            }
            case DeliveryResult.PermanentFailure f ->
                    attempts.moveToDeadLetter(notification.id(), f.reason());
        }
    }
}
```

Two details worth naming. Honouring `providerRetryAfter` when it exceeds the computed backoff prevents fighting a provider that has explicitly stated when to return. And a `PermanentFailure` bypasses Retry entirely and goes straight to the [Dead Letter](../../part-2-domain-model/11-dead-letter/README.md) — retrying an invalid destination twelve times wastes budget and pollutes provider reputation metrics.

```java
package com.handbook.events.retry;

public interface RetryStrategy {
    Optional<Duration> nextDelay(int attempt);
    int maxAttempts();
}

@Component("smsRetryStrategy")
public class ExponentialBackoffStrategy implements RetryStrategy {

    private final Duration base = Duration.ofSeconds(2);
    private final Duration cap = Duration.ofMinutes(15);
    private final int maxAttempts = 6;

    @Override
    public Optional<Duration> nextDelay(int attempt) {
        if (attempt >= maxAttempts) return Optional.empty();
        long millis = Math.min(cap.toMillis(), base.toMillis() * (1L << attempt));
        long jittered = ThreadLocalRandom.current().nextLong(millis / 2, millis + 1);
        return Optional.of(Duration.ofMillis(jittered));
    }

    @Override
    public int maxAttempts() {
        return maxAttempts;
    }
}
```

`Optional.empty()` as the "budget exhausted" signal keeps the exhaustion decision inside the strategy. The orchestrator does not compare attempt counts, so changing a Channel's budget requires no orchestrator change.

## Database

Strategy selection is frequently operational configuration rather than code:

```sql
CREATE TABLE channel_policies (
    id                 UUID PRIMARY KEY,
    channel_type       VARCHAR(16) NOT NULL,
    notification_class VARCHAR(32) NOT NULL,   -- TRANSACTIONAL | MARKETING | CRITICAL
    sender_bean        TEXT NOT NULL,
    retry_strategy     TEXT NOT NULL,
    max_attempts       INT NOT NULL,
    base_delay_ms      INT NOT NULL,
    max_delay_ms       INT NOT NULL,
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (channel_type, notification_class)
);
```

This is what makes "switch the SMS provider for marketing traffic only" a row update rather than a deployment, and it is why the strategy interface must not carry provider-specific parameters — the row can only name a strategy, not reshape a signature.

## Where not to use Strategy

- **One implementation with no credible second.** A `PersistenceStrategy` with a single JDBC implementation is indirection with no payoff. Extract the interface when the second variant appears, not in anticipation of it.
- **Variation in data, not behaviour.** Different SMS senders per country that differ only by base URL and credentials are configuration, not strategies. One `SmsSender` with a per-country config lookup is correct; six near-identical classes are not.
- **When variants need genuinely different inputs.** If `WebhookSender` needs an HMAC secret that no other sender has, resist widening `OutboundMessage` for all Channels — put it in the sender's own configuration or the `headers` map, or accept that Webhook is a different abstraction.
- **When the algorithm is chosen once at startup and never varies.** Constructor wiring of a single concrete class is simpler than a strategy lookup on every call.

## Tradeoffs

| Concern | Strategy | Inline switch |
|---|---|---|
| Adding a Channel | New class, new bean; orchestrator untouched | Edit every switch site |
| Testing | Fake sender injected; no provider stubbing | Must stub all providers to test one path |
| Runtime swap | Possible via configuration lookup | Requires redeploy |
| Readability | Flow spans several files | Whole flow visible at once |
| Interface risk | A leaky interface makes all variants awkward | No shared interface to corrupt |
| Class count | Grows linearly with Channels | Constant |

The main real cost is comprehension: the send path is no longer readable in one screen. That is an acceptable trade when variants exceed two and change independently, and a poor one below that threshold.

## Interview Angle

- Interviewers probe interface design, not the pattern. Stating that the sender receives a rendered `OutboundMessage` and returns a uniform result — keeping rendering and Preference resolution outside — demonstrates the actual skill.
- Distinguishing transient from permanent failure inside the sender, and having the orchestrator route on that, is the highest-value point in this chapter. Retrying an invalid phone number is the failure mode candidates most often ship.
- Naming `RetryStrategy` as a second, orthogonal strategy avoids the combinatorial-class-explosion trap of `SmsWithExponentialBackoffSender`.
- Jitter, and the retry-storm reasoning behind it, is a distinguishing detail.
- Mentioning `Map<ChannelType, ChannelSender>` built from injected beans shows how Spring makes the [Factory](../05-factory-pattern/README.md) nearly free.

## Key Takeaways

- Two axes vary independently in Delivery — Channel mechanics and Retry policy — and each deserves its own strategy interface.
- The hard part is the interface: pass a pre-rendered Message, return a uniform sealed result, and keep rendering, Preference, and address resolution out of the sender.
- Only the sender knows whether a provider failure is transient or permanent; encode that in the result so the orchestrator stays provider-agnostic.
- `Optional.empty()` from `nextDelay` is the clean way to express an exhausted Retry budget without the orchestrator counting attempts.
- Always jitter exponential backoff; synchronised retries turn a provider recovery into a second outage.
- Do not introduce a strategy for a single implementation, or for variation that is really configuration.
