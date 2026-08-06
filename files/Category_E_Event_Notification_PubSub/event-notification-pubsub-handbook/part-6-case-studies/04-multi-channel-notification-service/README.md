# Multi-Channel Notification Service

> One Event, many Recipients, several Channels each with its own provider, cost, latency and failure mode — how does routing stay a policy decision rather than a pile of conditionals?

**Depends on:** [Webhook Delivery System](../03-webhook-delivery-system/README.md), [Part I — Channel Models](../../part-1-foundations/05-channel-models/README.md), [Part I — Message vs Event vs Notification](../../part-1-foundations/07-message-vs-event-vs-notification/README.md), [Part II — Notification](../../part-2-domain-model/08-notification/README.md), [Part II — Template](../../part-2-domain-model/09-template/README.md), [Part II — Preference](../../part-2-domain-model/10-preference/README.md), [Part II — Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Part III — Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md), [Part III — Rate Limiting and Throttling](../../part-3-architecture/08-rate-limiting-and-throttling/README.md), [Part III — Caching](../../part-3-architecture/09-caching/README.md), [Part IV — Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), [Part V — Strategy Pattern](../../part-5-design-patterns/04-strategy-pattern/README.md), [Part V — Factory Pattern](../../part-5-design-patterns/05-factory-pattern/README.md), [Part V — Circuit Breaker Pattern](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md)
**Used by:** [Waitlist and Back-in-Stock Notifier](../05-waitlist-and-back-in-stock-notifier/README.md), [Generic Notification Engine](../12-generic-notification-engine/README.md)

## Core Idea

This is the configuration where the Event-to-Notification boundary becomes the central design problem. One Event fans out to Recipients; each Recipient's Preference, the Event's urgency, and quiet-hours policy decide *which* Channels are used and in *what order*; each Channel renders its own Template and sends through a provider with its own quotas and failure taxonomy. The whole system reduces to a pipeline of independent decisions — suppress, route, render, rate-limit, send, retry, escalate — and its quality is measured by how little of that pipeline needs to change when a fourth Channel or a second SMS provider arrives.

## Concept

### Requirements

| Functional | Detail |
|---|---|
| Channels | Email, SMS, Push, In-App, and Webhook via the [previous chapter](../03-webhook-delivery-system/README.md) |
| Preference routing | Per Recipient, per Notification category, per Channel opt-in/opt-out |
| Fallback chains | Try In-App, escalate to Push, then SMS if unacknowledged within a window |
| Templates | Per (category, Channel, locale), versioned, with a rendering-failure path |
| Rate limiting | Per Recipient per Channel, plus per-category caps and a global provider quota |
| Quiet hours | Recipient-local time windows; non-urgent Notifications deferred, urgent bypass |
| Retry | Exponential backoff with jitter, per-Channel budgets, DLQ on exhaustion |
| Deduplication | One `(event_id, recipient_id, channel)` Notification, ever |
| Provider failover | Two or more providers per Channel with circuit breaking |
| Digest | Collapse many Events into one Notification per window |
| Auditability | Every Notification and every Delivery attempt queryable for a year |

Non-functional numbers shape the architecture: ingest bursts of 100,000 Events per minute without dropping; urgent Notifications delivered within seconds while bulk marketing may take an hour; a dead SMS provider must not delay email; and no Recipient may receive the same Notification twice, because duplicate Notifications are the most visible possible defect in this domain.

### Chain instantiation

| Chain link | Instantiation |
|---|---|
| **Event** | `payment.failed`, `order.shipped` — a domain fact ingested once, persisted, never mutated |
| **Topic** | The Notification category (`BILLING`, `SECURITY`, `MARKETING`) — the unit Preference and rate limits are scoped to |
| **Channel** | `EMAIL`, `SMS`, `PUSH`, `IN_APP`, `WEBHOOK`, each with providers behind it |
| **Subscription** | Preference: the Recipient's standing registration of interest, per category per Channel |
| **Notification** | The rendered, Recipient-facing artifact — one per (Event, Recipient, Channel) |
| **Delivery** | One provider API call, recorded as a `delivery_attempts` row |
| **Acknowledgment** | Provider accept (immediate) plus provider webhook confirmation (asynchronous) plus optionally Recipient engagement |
| **Retry / DLQ** | Per-Channel backoff schedules; exhaustion writes a dead letter |
| **Ordering** | Not guaranteed globally; per-Recipient-per-Channel sequencing for conversational Channels |
| **Idempotency** | `UNIQUE (event_id, recipient_id, channel)` — the structural guarantee against double-sending |

Acknowledgment is genuinely three-tiered here, and conflating the tiers is a common modelling error. `ACCEPTED` means the provider took the Message. `DELIVERED` means the provider's own webhook later confirmed it reached the device or mailbox. `ENGAGED` means the Recipient opened or clicked. Retry logic depends on the first, fallback escalation on the second, and product analytics on the third. A design with a single boolean `sent` flag cannot express "the SMS provider accepted it and then told us the handset was unreachable," which is exactly when escalation should fire.

### Architecture

```mermaid
flowchart TD
    ING["POST /v1/events<br/>or Kafka consumer"] --> DEDUP{"event_id seen?"}
    DEDUP -- yes --> ACK1["Ack, discard"]
    DEDUP -- no --> EVT["events table<br/>(source of truth)"]
    EVT --> RES["Recipient resolution:<br/>audience -> recipient ids"]
    RES --> PLAN["Routing planner (per Recipient)"]
    PLAN --> PREF["Preference lookup (cached)"]
    PREF --> SUP{"category opted out<br/>or global unsubscribe?"}
    SUP -- yes --> SUPPRESS["Record SUPPRESSED, stop"]
    SUP -- no --> QH{"quiet hours<br/>and not urgent?"}
    QH -- yes --> DEFER["scheduled_for = window end"]
    QH -- no --> CHAN["Resolve Channel plan:<br/>ordered list + mode"]
    CHAN --> RL{"per-Recipient-per-Channel<br/>rate limit?"}
    RL -- exceeded --> DGST["Route to digest bucket"]
    RL -- ok --> NOTIF["notifications rows<br/>UNIQUE(event, recipient, channel)"]
    DEFER --> NOTIF
    NOTIF --> WQ["Due-time work queue"]
    WQ --> WRK["Delivery workers"]
    WRK --> TMPL["Template render (cached, versioned)"]
    TMPL --> FAC["ChannelSenderFactory"]
    FAC --> PSEL["Provider selection<br/>+ circuit breaker"]
    PSEL --> SEND["Provider API call"]
    SEND --> OUT{"result"}
    OUT -- accepted --> ACC["status=SENT, await provider webhook"]
    OUT -- transient --> RQ["next_attempt_at = now()+backoff(n)"]
    OUT -- permanent --> DL["dead_letters + Preference write-back"]
    RQ --> WQ
    ACC --> CB["Provider callback:<br/>DELIVERED / BOUNCED"]
    CB --> ESC{"fallback chain<br/>pending and unacked?"}
    ESC -- yes --> NEXT["Materialize next Channel in chain"]
```

Two decisions in that flow deserve justification.

The Event is persisted before Recipient resolution, and Notifications are materialized as durable rows before any send. This is the same materialization argument as [webhooks](../03-webhook-delivery-system/README.md), and it buys more here: the unique constraint on `(event_id, recipient_id, channel)` becomes the database-enforced Deduplication guarantee. Ingest is at-least-once — a Kafka consumer will redeliver, an HTTP client will retry — so without that constraint every ingest duplicate becomes a duplicate SMS. Making Deduplication a constraint rather than an application check is the difference between "usually correct" and "correct under concurrency."

Recipient resolution is separated from routing because their scales differ by orders of magnitude. `order.shipped` resolves to one Recipient; `feature.announced` resolves to eight million. The planner must therefore run in batches with its own checkpoint, so a crash halfway through a large audience resumes rather than restarts — restarting a partially-completed eight-million-Recipient fan-out is only safe *because* of the unique constraint, which is the second thing it buys.

### Preference resolution and its precedence rules

Preference is layered, and the layers must be applied in a fixed precedence or the result is arbitrary.

```mermaid
flowchart TD
    A["1. Legal suppression<br/>(global unsubscribe, hard bounce,<br/>SMS STOP, GDPR erasure)"] --> B["2. Transactional override<br/>(security/billing cannot be muted)"]
    B --> C["3. Explicit per-category<br/>per-Channel Preference"]
    C --> D["4. Category default"]
    D --> E["5. System default"]
    A -.->|"wins over everything"| Z["Effective Channel set"]
    B -.-> Z
    C -.-> Z
    D -.-> Z
    E -.-> Z
```

Legal suppression outranks everything including transactional Notifications on the Channel it applies to — an SMS `STOP` is binding regardless of how important the message is, though it does not suppress email. Transactional overrides come next: a Recipient cannot opt out of a password-reset or fraud-alert Notification, and modelling this as "some categories ignore Preference" rather than hoping nobody opts out is the correct approach. The remaining layers are ordinary defaulting.

Preference is read on every routing decision, which makes it the hottest read in the system. It is cached per Recipient with a short TTL and explicit invalidation on write, following [Caching](../../part-3-architecture/09-caching/README.md). The one rule that cannot be relaxed: suppression-list changes must invalidate immediately and are checked again at send time, not only at planning time. A Recipient who unsubscribes while ten thousand Notifications sit in the queue must not receive them, and a planning-time-only check sends every one.

### Fallback chains versus parallel Channels

"Notify on Email and SMS" and "notify on Email, and if that fails, SMS" are different products, and the model must distinguish them explicitly.

| Mode | Behaviour | Correct for |
|---|---|---|
| `ALL` | Materialize every Channel in the plan immediately | Order confirmations the Recipient wants in the inbox and the app |
| `FIRST_SUCCESS` | Try Channels in order; stop at the first provider acceptance | Cost control — do not pay for an SMS when Push worked |
| `ESCALATE` | Try Channel 1; if not *Acknowledged* within a window, try Channel 2 | On-call alerts, fraud confirmations, delivery-code handoffs |

`FIRST_SUCCESS` and `ESCALATE` differ in what counts as success, and this is the subtle part. `FIRST_SUCCESS` stops at provider acceptance, which happens in milliseconds. `ESCALATE` waits for a real Acknowledgment — a provider `DELIVERED` callback or Recipient engagement — and therefore needs a timer. Implementing `ESCALATE` as `FIRST_SUCCESS` produces the classic bug where a push Notification to an uninstalled app is "successful" and the SMS never fires, so the Recipient never learns their account was compromised.

Escalation timers are scheduled rows, not in-memory timers, for the same reason retry is a due-time: an in-memory timer dies with the process, and an escalation that silently never fires is worse than no escalation at all.

```mermaid
sequenceDiagram
    participant EV as Event ingest
    participant PL as Routing planner
    participant PR as Preference cache
    participant WK as Delivery worker
    participant TM as Template renderer
    participant PU as Push provider
    participant SM as SMS provider
    EV->>PL: fraud.suspected (URGENT, ESCALATE)
    PL->>PR: effectiveChannels(recipient, SECURITY)
    PR-->>PL: [IN_APP, PUSH, SMS] escalation window 120s
    PL->>PL: quiet hours bypassed (URGENT)
    PL->>WK: notifications: IN_APP now, PUSH now,<br/>SMS scheduled_for = now()+120s (PENDING_ESCALATION)
    WK->>TM: render(SECURITY.fraud, PUSH, locale=en-GB, v3)
    TM-->>WK: RenderedMessage
    WK->>PU: send(idempotencyKey = notification.id)
    PU-->>WK: 202 accepted, providerMessageId
    WK->>WK: notification -> SENT
    PU->>WK: callback: DELIVERED
    WK->>WK: notification -> DELIVERED
    Note over WK: Recipient taps the Notification
    WK->>WK: notification -> ENGAGED,<br/>cancel the pending SMS escalation
    WK->>SM: (never called — escalation cancelled)
```

### Rate limiting at four scopes

Four independent limits exist and they answer four different questions.

| Scope | Question | Mechanism | Action on breach |
|---|---|---|---|
| Recipient × Channel | Is this person being spammed? | Sliding window in Redis | Divert to digest |
| Recipient × category | Too many marketing messages this week? | Long-window counter | Suppress or defer |
| Provider account | Are we exceeding the vendor's quota? | Global token bucket | Delay all sends on that Channel |
| Tenant | Is one customer consuming the whole system? | Token bucket per tenant | Shed or queue with lower priority |

The distinction that matters most: a Recipient-scope breach must **not** be a Delivery failure. Dropping the Notification loses information the Recipient wanted, and retrying it later at full volume defeats the limit. Diverting to a digest bucket — where the Notification waits and is collapsed with its peers into one summary Message — is the answer, and it is why `notification_digest_buckets` exists in the schema. Marketing categories divert; transactional categories are exempt from Recipient-scope limits entirely, because rate-limiting a password reset is a support incident.

Provider-scope limits are different again: they are true [backpressure](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md). Exceeding a vendor's quota returns 429s that consume the retry budget, so the limiter must sit before the send and defer rather than let the provider reject. `Retry-After` from the provider feeds back into the bucket so the system learns the real limit rather than guessing.

### Provider failover and the Strategy/Factory pair

Each Channel has two or more providers. `ChannelSender` is the [Strategy](../../part-5-design-patterns/04-strategy-pattern/README.md) — one implementation per provider, each owning its own error classification, because only the Twilio adapter knows that error `21610` means "recipient unsubscribed" and is therefore permanent *and* should write back into Preference. `ChannelSenderFactory` is the [Factory](../../part-5-design-patterns/05-factory-pattern/README.md), resolving `(channel, Recipient shard, circuit state)` to a live sender.

Failover has a trap. Retrying through a *different* provider after a timeout means the idempotency key is meaningless — the first provider may have delivered — so a timeout on provider A followed by a send through provider B can double-send. The rule: retry the same provider for timeouts (where the outcome is unknown) and only fail over on definitive rejections or an open circuit. Failing over on timeouts trades a rare outage for routine duplicates, which is the wrong trade in a Channel the Recipient reads.

```mermaid
sequenceDiagram
    participant WK as Delivery worker
    participant CB as Circuit registry
    participant RL as Provider limiter
    participant T as Twilio
    participant M as MessageBird
    participant DLQ as Dead letters
    participant PF as Preference
    WK->>CB: state(SMS, twilio)
    CB-->>WK: CLOSED
    WK->>RL: tryAcquire(SMS, twilio)
    RL-->>WK: granted
    WK->>T: send(to, body, key=notification.id)
    T--xWK: 503 (provider outage)
    WK->>CB: recordFailure -> 12 consecutive -> OPEN 60s
    WK->>WK: attempt 1 FAILED_TRANSIENT, backoff 30s
    Note over WK: attempt 2, 30s later
    WK->>CB: state(SMS, twilio)
    CB-->>WK: OPEN
    WK->>CB: state(SMS, messagebird)
    CB-->>WK: CLOSED — definitive failover, not a timeout
    WK->>M: send(to, body, key=notification.id)
    M-->>WK: 400 invalid_phone_number
    WK->>WK: attempt 2 FAILED_PERMANENT
    WK->>PF: markChannelUnusable(recipient, SMS, INVALID_ADDRESS)
    WK->>DLQ: record(notification, cause=INVALID_ADDRESS)
    WK->>WK: escalate fallback chain -> EMAIL
```

The Preference write-back on the permanent failure is what stops the system from re-attempting a dead phone number for every future Notification. Without it the same invalid address consumes a full retry budget forever, and the dead-letter queue fills with the same Recipient.

### API surface

```
POST   /v1/events                          {type, category, urgency, audience, payload, dedupeKey}
                                            Idempotency-Key: <uuid>            -> 202 {eventId}
GET    /v1/events/{id}                                                          -> 200 {fanout stats}
GET    /v1/notifications?recipientId=&status=&category=&after=&cursor=          -> 200
GET    /v1/notifications/{id}                                                   -> 200 {attempts[]}
POST   /v1/notifications/{id}/cancel                                            -> 204 (PENDING only)
POST   /v1/notifications/{id}/replay                                            -> 202
GET    /v1/recipients/{id}/preferences                                          -> 200
PUT    /v1/recipients/{id}/preferences     {categories: {...}, quietHours: {...}} -> 200
POST   /v1/recipients/{id}/suppressions    {channel, reason}                    -> 201
DELETE /v1/recipients/{id}/suppressions/{channel}                               -> 204
GET    /v1/templates?category=&channel=&locale=                                 -> 200
POST   /v1/templates                       {category, channel, locale, body}    -> 201 (new version)
POST   /v1/templates/{id}/preview          {sampleData}                         -> 200
POST   /v1/providers/{channel}/callbacks/{provider}                              -> 204 (signed)
GET    /v1/dead-letters?channel=&errorClass=&cursor=                            -> 200
```

`POST /v1/events` returns 202 rather than 200 because fan-out is asynchronous; returning 200 implies the Notifications were sent, which is a promise the endpoint cannot keep. `Idempotency-Key` is required — the whole Deduplication chain starts there, and an ingest without it cannot distinguish a retry from a genuine second Event.

Provider callback endpoints must verify the provider's signature exactly as the [webhook receiver](../03-webhook-delivery-system/README.md) does. An unauthenticated callback endpoint lets anyone mark Notifications delivered, which cancels escalations — a way to suppress fraud alerts.

## Model / Design

```mermaid
classDiagram
    class Event {
        +UUID id
        +String type
        +NotificationCategory category
        +Urgency urgency
        +String dedupeKey
        +JsonNode payload
        +Instant occurredAt
    }
    class Notification {
        +UUID id
        +UUID eventId
        +UUID recipientId
        +Channel channel
        +NotificationStatus status
        +int chainPosition
        +ChainMode chainMode
        +Instant scheduledFor
        +Instant nextAttemptAt
        +int attemptCount
        +UUID templateVersionId
        +String idempotencyKey
    }
    class RoutingPlan {
        <<record>>
        +List~Channel~ orderedChannels
        +ChainMode mode
        +Duration escalationWindow
        +Instant earliestSendAt
        +SuppressionReason suppressedBy
    }
    class RoutingPlanner {
        <<interface>>
        +plan(Event, Recipient) RoutingPlan
    }
    class PreferenceResolver {
        <<interface>>
        +resolve(UUID, NotificationCategory) EffectivePreference
    }
    class ChannelSender {
        <<interface>>
        +channel() Channel
        +provider() String
        +send(RenderedMessage, String) SendResult
    }
    class ChannelSenderFactory {
        +forChannel(Channel) ChannelSender
        +forChannelExcluding(Channel, Set~String~) ChannelSender
    }
    class TemplateRenderer {
        <<interface>>
        +render(NotificationCategory, Channel, Locale, JsonNode) RenderedMessage
    }
    class NotificationRateLimiter {
        <<interface>>
        +check(UUID, Channel, NotificationCategory) RateDecision
    }
    RoutingPlanner --> PreferenceResolver
    RoutingPlanner --> RoutingPlan
    Notification --> Event
    ChannelSenderFactory --> ChannelSender
    ChannelSender <|.. TwilioSmsSender
    ChannelSender <|.. MessageBirdSmsSender
    ChannelSender <|.. SendGridEmailSender
    ChannelSender <|.. FcmPushSender
    ChannelSender <|.. InAppSender
```

### Notification state machine

```mermaid
stateDiagram-v2
    [*] --> PENDING : materialized
    [*] --> SUPPRESSED : Preference or suppression list
    PENDING --> DEFERRED : quiet hours / digest window
    DEFERRED --> PENDING : window opens
    PENDING --> PENDING_ESCALATION : later link in an ESCALATE chain
    PENDING_ESCALATION --> PENDING : escalation timer fires unacknowledged
    PENDING_ESCALATION --> CANCELLED : earlier Channel Acknowledged
    PENDING --> IN_FLIGHT : worker claims a lease
    IN_FLIGHT --> SENT : provider accepted
    IN_FLIGHT --> PENDING : transient failure, budget remains
    IN_FLIGHT --> FAILED : permanent failure or budget exhausted
    IN_FLIGHT --> PENDING : lease expired (worker died)
    SENT --> DELIVERED : provider callback confirms
    SENT --> BOUNCED : provider callback reports failure
    DELIVERED --> ENGAGED : Recipient opened or clicked
    BOUNCED --> FAILED : no budget, or permanent bounce
    PENDING --> CANCELLED : caller cancels, or chain satisfied
    FAILED --> [*]
    ENGAGED --> [*]
    DELIVERED --> [*]
    SUPPRESSED --> [*]
    CANCELLED --> [*]
```

`SENT` and `DELIVERED` are separate states because the transition between them is asynchronous, provider-driven, and may never happen. A Notification stuck in `SENT` for an hour on a Channel that normally confirms in seconds is the signal that the provider's callback pipeline is broken — invisible if the two states are merged. `SUPPRESSED` is recorded as a row rather than "no row" for a reason: "why did this customer not get the email" is the single most common support question, and the answer must be a queryable row with a reason.

### Concurrency model

| Concern | Mechanism |
|---|---|
| Ingest Deduplication | `UNIQUE (dedupe_key)` on `events`; conflicting insert returns the existing id |
| Notification Deduplication | `UNIQUE (event_id, recipient_id, channel)` — the structural guarantee |
| Large-audience fan-out | Batched planner with a checkpoint cursor; resumable, safe because of the constraint above |
| Work claiming | `SELECT ... WHERE status='PENDING' AND next_attempt_at <= now() ORDER BY priority, next_attempt_at FOR UPDATE SKIP LOCKED LIMIT 200` |
| Crashed worker | `leased_until` sweeper returns `IN_FLIGHT` rows to `PENDING` |
| Duplicate attempt insert | `UNIQUE (notification_id, attempt_number)` fails before the provider call |
| Rate limiting | Redis Lua script for atomic check-and-increment across workers |
| Circuit state | Shared Redis counters per `(channel, provider)` |
| Provider idempotency | `notification.id` passed as the provider's idempotency key |
| Escalation cancellation | Conditional `UPDATE ... WHERE status = 'PENDING_ESCALATION'` — a no-op if it already fired |
| Preference writes | Optimistic locking on `version` |
| Per-Recipient Channel ordering | Priority queue keyed by Recipient for SMS/Push; a single worker per Recipient shard |

The escalation cancellation being a conditional update rather than a delete-plus-check is the interesting race: the escalation timer and the Acknowledgment callback can fire simultaneously, and whichever transaction commits first wins. Worst case the Recipient gets one redundant SMS, which is acceptable; the alternative — checking then updating non-atomically — can cancel an escalation that has already fired and leave the chain in an inconsistent state.

Per-Recipient Channel ordering matters only on conversational Channels. Two SMS messages arriving out of order ("Your code is 4821" after "That code expired") is a visible defect, so SMS and Push work is claimed with a per-Recipient priority so one Recipient's Messages are processed by one worker in sequence. Email does not need this — mail clients sort by timestamp — and forcing global ordering would destroy throughput for no benefit.

## Code

```java
package com.handbook.events.notification;

public enum Channel { EMAIL, SMS, PUSH, IN_APP, WEBHOOK }
public enum Urgency { CRITICAL, URGENT, NORMAL, BULK }
public enum ChainMode { ALL, FIRST_SUCCESS, ESCALATE }

public record EffectivePreference(
        Set<Channel> enabledChannels,
        List<Channel> priorityOrder,
        ChainMode chainMode,
        Duration escalationWindow,
        QuietHours quietHours,
        Locale locale,
        Set<Channel> suppressed,
        boolean transactionalOverride
) {
    public List<Channel> usableChannels() {
        return priorityOrder.stream()
                .filter(c -> transactionalOverride || enabledChannels.contains(c))
                .filter(c -> !suppressed.contains(c))     // legal suppression always wins
                .toList();
    }
}
```

`suppressed` is filtered after the `transactionalOverride` check, encoding the precedence rule: a transactional Notification ignores opt-out but never ignores a legal suppression.

```java
public interface RoutingPlanner {
    RoutingPlan plan(Event event, Recipient recipient);
}

@Service
class PreferenceDrivenRoutingPlanner implements RoutingPlanner {

    private final PreferenceResolver preferences;
    private final QuietHoursPolicy quietHours;
    private final NotificationRateLimiter rateLimiter;

    @Override
    public RoutingPlan plan(Event event, Recipient recipient) {
        EffectivePreference pref = preferences.resolve(recipient.id(), event.category());
        List<Channel> channels = pref.usableChannels();
        if (channels.isEmpty()) {
            return RoutingPlan.suppressed(SuppressionReason.NO_USABLE_CHANNEL);
        }

        Instant earliest = quietHours.earliestSendAt(event.urgency(), pref.quietHours(), Instant.now());

        List<Channel> allowed = new ArrayList<>(channels.size());
        for (Channel channel : channels) {
            RateDecision decision = rateLimiter.check(recipient.id(), channel, event.category());
            switch (decision) {
                case ALLOW -> allowed.add(channel);
                case DIGEST -> digests.add(recipient.id(), channel, event);   // not a failure
                case SUPPRESS -> { /* over the category cap: intentionally dropped */ }
            }
        }
        if (allowed.isEmpty()) {
            return RoutingPlan.suppressed(SuppressionReason.RATE_LIMITED);
        }
        return new RoutingPlan(allowed, pref.chainMode(), pref.escalationWindow(), earliest, null);
    }
}
```

```java
@Service
public class NotificationMaterializer {

    @Transactional
    public List<UUID> materialize(Event event, Recipient recipient, RoutingPlan plan) {
        if (plan.isSuppressed()) {
            notifications.insertSuppressed(event.id(), recipient.id(), plan.suppressedBy());
            return List.of();
        }
        List<Notification> rows = new ArrayList<>();
        List<Channel> channels = plan.orderedChannels();
        for (int i = 0; i < channels.size(); i++) {
            boolean firstLink = i == 0;
            NotificationStatus status = switch (plan.mode()) {
                case ALL -> NotificationStatus.PENDING;
                case FIRST_SUCCESS -> firstLink ? NotificationStatus.PENDING
                                                : NotificationStatus.PENDING_ESCALATION;
                case ESCALATE -> firstLink ? NotificationStatus.PENDING
                                           : NotificationStatus.PENDING_ESCALATION;
            };
            Instant sendAt = plan.mode() == ChainMode.ESCALATE
                    ? plan.earliestSendAt().plus(plan.escalationWindow().multipliedBy(i))
                    : plan.earliestSendAt();
            rows.add(Notification.pending(event, recipient, channels.get(i), i, plan.mode(), status, sendAt));
        }
        // ON CONFLICT DO NOTHING on (event_id, recipient_id, channel): re-planning is safe.
        return notifications.insertIgnoringConflicts(rows);
    }
}
```

```java
public interface ChannelSender {
    Channel channel();
    String provider();
    SendResult send(RenderedMessage message, String idempotencyKey);
}

@Component
public class ChannelSenderFactory {

    private final Map<Channel, List<ChannelSender>> byChannel;
    private final CircuitRegistry circuits;

    public ChannelSenderFactory(List<ChannelSender> senders, CircuitRegistry circuits) {
        this.byChannel = senders.stream().collect(groupingBy(ChannelSender::channel));
        this.circuits = circuits;
    }

    /** Returns the highest-priority provider whose circuit is not open. */
    public ChannelSender forChannel(Channel channel) {
        List<ChannelSender> candidates = byChannel.getOrDefault(channel, List.of());
        return candidates.stream()
                .filter(s -> circuits.state(channel, s.provider()) != CircuitState.OPEN)
                .findFirst()
                .orElseThrow(() -> new NoHealthyProviderException(channel));
    }
}
```

Injecting `List<ChannelSender>` means adding a Channel or provider is a new `@Component` and nothing else — no switch to edit, which is the entire point of pairing Strategy with Factory here.

```java
@Service
public class NotificationDeliveryExecutor {

    @Transactional
    public void execute(Notification notification) {
        // Re-check suppression at send time: the Recipient may have unsubscribed
        // while this Notification sat in the queue.
        if (preferences.isSuppressed(notification.recipientId(), notification.channel())) {
            notifications.markSuppressed(notification.id(), SuppressionReason.UNSUBSCRIBED_LATE);
            return;
        }
        if (!providerLimiter.tryAcquire(notification.channel())) {
            notifications.reschedule(notification.id(), providerLimiter.retryAfter(notification.channel()));
            return;                                   // provider-quota backpressure, not a failure
        }

        int attemptNo = notification.attemptCount() + 1;
        RenderedMessage rendered;
        try {
            rendered = templates.render(notification);
        } catch (TemplateRenderException e) {
            // Rendering failure is permanent: retrying a broken template never helps.
            notifications.markFailed(notification.id());
            deadLetters.record(notification, null, "TEMPLATE_RENDER_FAILED");
            templateAlerts.renderFailed(notification.templateVersionId(), e);
            return;
        }

        ChannelSender sender = attemptNo == 1
                ? senders.forChannel(notification.channel())
                : senders.forChannelExcluding(notification.channel(), notification.failedProviders());
        UUID attemptId = attempts.insertInFlight(notification.id(), attemptNo, sender.provider());

        // The provider idempotency key is the notification id — stable across retries,
        // so a provider that already accepted returns its original result.
        switch (sender.send(rendered, notification.id().toString())) {
            case SendResult.Success s -> {
                attempts.markSucceeded(attemptId, s.providerMessageId(), s.latencyMs());
                notifications.markSent(notification.id(), s.providerMessageId());
                circuits.recordSuccess(notification.channel(), sender.provider());
                if (notification.chainMode() == ChainMode.FIRST_SUCCESS) {
                    notifications.cancelRemainingChain(notification.eventId(), notification.recipientId());
                }
            }
            case SendResult.TransientFailure f -> {
                attempts.markFailed(attemptId, f);
                circuits.recordFailure(notification.channel(), sender.provider());
                RetryPolicy policy = retryPolicies.forChannel(notification.channel());
                if (attemptNo >= policy.maxAttempts()) {
                    notifications.markFailed(notification.id());
                    deadLetters.record(notification, attemptId, "retry budget exhausted");
                    chains.escalateNow(notification);          // move to the next Channel early
                } else {
                    notifications.reschedule(notification.id(),
                            policy.nextAttemptAt(attemptNo, f.retryAfter()));
                }
            }
            case SendResult.PermanentFailure f -> {
                attempts.markFailed(attemptId, f);
                notifications.markFailed(notification.id());
                preferences.recordDeliveryFailure(
                        notification.recipientId(), notification.channel(), f.errorClass());
                deadLetters.record(notification, attemptId, f.errorClass().name());
                chains.escalateNow(notification);
            }
        }
    }
}
```

Rate limiting must be atomic across workers, which means a Lua script rather than a read-modify-write:

```java
@Component
class RedisNotificationRateLimiter implements NotificationRateLimiter {

    private static final String SLIDING_WINDOW = """
        local now    = tonumber(ARGV[1])
        local window = tonumber(ARGV[2])
        local limit  = tonumber(ARGV[3])
        redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)
        local used = redis.call('ZCARD', KEYS[1])
        if used >= limit then return 0 end
        redis.call('ZADD', KEYS[1], now, ARGV[4])
        redis.call('PEXPIRE', KEYS[1], window)
        return 1
        """;

    @Override
    public RateDecision check(UUID recipientId, Channel channel, NotificationCategory category) {
        if (category.isTransactional()) {
            return RateDecision.ALLOW;              // never throttle a password reset
        }
        RateLimitRule rule = rules.forChannel(channel, category);
        boolean granted = redis.eval(SLIDING_WINDOW, ...) == 1L;
        return granted ? RateDecision.ALLOW
                       : (rule.digestOnBreach() ? RateDecision.DIGEST : RateDecision.SUPPRESS);
    }
}
```

Escalation is driven by the same due-time worker that drives retry — no separate scheduler:

```java
@Component
class EscalationSweeper {

    @Scheduled(fixedDelay = 5_000)
    void promoteDueEscalations() {
        // Promote PENDING_ESCALATION rows whose earlier chain links are still unacknowledged.
        notifications.promoteDueEscalations(Instant.now(), 500);
    }
}
```

## Database

```sql
CREATE TYPE notification_status AS ENUM (
    'PENDING','PENDING_ESCALATION','DEFERRED','IN_FLIGHT','SENT','DELIVERED',
    'ENGAGED','BOUNCED','FAILED','SUPPRESSED','CANCELLED');

CREATE TYPE notification_urgency AS ENUM ('CRITICAL','URGENT','NORMAL','BULK');
CREATE TYPE chain_mode AS ENUM ('ALL','FIRST_SUCCESS','ESCALATE');

CREATE TABLE events (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id     UUID NOT NULL,
    type          TEXT NOT NULL,
    category      VARCHAR(32) NOT NULL REFERENCES notification_categories(code),
    urgency       notification_urgency NOT NULL DEFAULT 'NORMAL',
    dedupe_key    TEXT NOT NULL,
    payload       JSONB NOT NULL,
    audience      JSONB NOT NULL,
    fanout_cursor TEXT,                            -- resumable large-audience planning
    fanout_status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
                      CHECK (fanout_status IN ('PENDING','IN_PROGRESS','COMPLETE','FAILED')),
    occurred_at   TIMESTAMPTZ NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, dedupe_key)                 -- ingest Deduplication
);

CREATE INDEX idx_events_fanout ON events (fanout_status, created_at)
    WHERE fanout_status IN ('PENDING','IN_PROGRESS');

CREATE TABLE notifications (
    id                  UUID NOT NULL DEFAULT gen_random_uuid(),
    event_id            UUID NOT NULL,
    recipient_id        UUID NOT NULL,
    tenant_id           UUID NOT NULL,
    channel             VARCHAR(16) NOT NULL,
    category            VARCHAR(32) NOT NULL,
    urgency             notification_urgency NOT NULL,
    status              notification_status NOT NULL DEFAULT 'PENDING',
    chain_mode          chain_mode NOT NULL DEFAULT 'ALL',
    chain_position      INT NOT NULL DEFAULT 0,
    priority            SMALLINT NOT NULL DEFAULT 100,   -- lower is sooner
    template_version_id UUID,
    locale              VARCHAR(16) NOT NULL DEFAULT 'en',
    scheduled_for       TIMESTAMPTZ NOT NULL DEFAULT now(),
    next_attempt_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    attempt_count       INT NOT NULL DEFAULT 0,
    failed_providers    TEXT[] NOT NULL DEFAULT '{}',
    leased_until        TIMESTAMPTZ,
    leased_by           TEXT,
    provider_message_id TEXT,
    suppression_reason  VARCHAR(48),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at             TIMESTAMPTZ,
    delivered_at        TIMESTAMPTZ,
    PRIMARY KEY (id, created_at),
    -- The structural Deduplication guarantee: one Notification per Event per Recipient per Channel.
    UNIQUE (event_id, recipient_id, channel, created_at)
) PARTITION BY RANGE (created_at);

CREATE TABLE notifications_2026_08 PARTITION OF notifications
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

-- The claim query: priority first so CRITICAL never queues behind BULK.
CREATE INDEX idx_notif_due ON notifications (priority, next_attempt_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_notif_escalation ON notifications (scheduled_for)
    WHERE status = 'PENDING_ESCALATION';

CREATE INDEX idx_notif_deferred ON notifications (scheduled_for)
    WHERE status = 'DEFERRED';

-- Support query: "what did we send this person, and why not the rest?"
CREATE INDEX idx_notif_recipient ON notifications (recipient_id, created_at DESC);

-- Stuck-in-SENT detector: provider callbacks have stopped arriving.
CREATE INDEX idx_notif_awaiting_callback ON notifications (sent_at)
    WHERE status = 'SENT';

CREATE INDEX idx_notif_stuck ON notifications (leased_until)
    WHERE status = 'IN_FLIGHT';

CREATE TABLE recipient_preferences (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    recipient_id   UUID NOT NULL,
    category       VARCHAR(32) NOT NULL,
    channel        VARCHAR(16) NOT NULL,
    enabled        BOOLEAN NOT NULL DEFAULT true,
    priority_order SMALLINT NOT NULL DEFAULT 100,
    version        INT NOT NULL DEFAULT 1,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (recipient_id, category, channel)
);

CREATE TABLE recipient_channel_settings (
    recipient_id      UUID PRIMARY KEY,
    locale            VARCHAR(16) NOT NULL DEFAULT 'en',
    timezone          VARCHAR(64) NOT NULL DEFAULT 'UTC',
    quiet_hours_start TIME,
    quiet_hours_end   TIME,
    chain_mode        chain_mode NOT NULL DEFAULT 'ALL',
    escalation_window INTERVAL NOT NULL DEFAULT '2 minutes',
    version           INT NOT NULL DEFAULT 1
);

-- Legal suppression: outranks every Preference, checked at plan time AND send time.
CREATE TABLE channel_suppressions (
    recipient_id UUID NOT NULL,
    channel      VARCHAR(16) NOT NULL,
    reason       VARCHAR(32) NOT NULL
                     CHECK (reason IN ('USER_UNSUBSCRIBED','HARD_BOUNCE','SPAM_COMPLAINT',
                                       'SMS_STOP','TOKEN_UNREGISTERED','GDPR_ERASURE')),
    suppressed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (recipient_id, channel)
);

CREATE TABLE notification_digest_buckets (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    recipient_id  UUID NOT NULL,
    channel       VARCHAR(16) NOT NULL,
    category      VARCHAR(32) NOT NULL,
    window_end    TIMESTAMPTZ NOT NULL,
    event_ids     UUID[] NOT NULL DEFAULT '{}',
    item_count    INT NOT NULL DEFAULT 0,
    status        VARCHAR(16) NOT NULL DEFAULT 'OPEN'
                      CHECK (status IN ('OPEN','FLUSHED')),
    UNIQUE (recipient_id, channel, category, window_end)
);

CREATE INDEX idx_digest_due ON notification_digest_buckets (window_end)
    WHERE status = 'OPEN';

CREATE TABLE notification_templates (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    category     VARCHAR(32) NOT NULL,
    channel      VARCHAR(16) NOT NULL,
    locale       VARCHAR(16) NOT NULL,
    version      INT NOT NULL,
    subject      TEXT,
    body         TEXT NOT NULL,
    required_vars TEXT[] NOT NULL DEFAULT '{}',
    active       BOOLEAN NOT NULL DEFAULT false,
    created_by   TEXT NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (category, channel, locale, version)
);

-- Exactly one active version per (category, channel, locale).
CREATE UNIQUE INDEX idx_template_active
    ON notification_templates (category, channel, locale) WHERE active;
```

Pinning `template_version_id` on the Notification at materialization is a deliberate choice: a Notification retried three hours later renders with the template that was active when the Event happened, not whatever was published since. Without the pin, a mid-incident template fix silently changes the content of Notifications already in flight, and the audit trail no longer explains what a Recipient actually received.

The `UNIQUE (recipient_id, channel, category, window_end)` on digest buckets is what makes concurrent digest accumulation safe: two workers both diverting a Notification into the same window upsert into one row rather than creating two buckets that each send a partial digest.

```sql
-- The worker claim: priority ordering means CRITICAL is never behind a BULK backlog.
SELECT id, event_id, recipient_id, channel, attempt_count, failed_providers, template_version_id
FROM   notifications
WHERE  status = 'PENDING' AND next_attempt_at <= now()
ORDER  BY priority, next_attempt_at
FOR UPDATE SKIP LOCKED
LIMIT  200;

-- Promote escalations whose earlier chain links never reached DELIVERED/ENGAGED.
UPDATE notifications n
SET    status = 'PENDING', next_attempt_at = now()
WHERE  n.status = 'PENDING_ESCALATION'
  AND  n.scheduled_for <= now()
  AND  NOT EXISTS (
        SELECT 1 FROM notifications e
        WHERE e.event_id = n.event_id
          AND e.recipient_id = n.recipient_id
          AND e.chain_position < n.chain_position
          AND e.status IN ('DELIVERED','ENGAGED'));

-- Support answer: everything attempted for one Recipient, with the reason for each non-send.
SELECT n.channel, n.status, n.suppression_reason, n.created_at,
       a.attempt_number, a.error_class, a.error_message, a.provider_name
FROM   notifications n
LEFT   JOIN delivery_attempts a ON a.target_id = n.id AND a.target_type = 'NOTIFICATION'
WHERE  n.recipient_id = $1 AND n.created_at > now() - interval '7 days'
ORDER  BY n.created_at DESC, a.attempt_number;

-- Provider health, five-minute buckets — the input to the circuit breaker's dashboards.
SELECT provider_name, channel,
       count(*)                                              AS attempts,
       count(*) FILTER (WHERE status = 'SUCCEEDED')           AS ok,
       round(100.0 * count(*) FILTER (WHERE status <> 'SUCCEEDED') / count(*), 2) AS error_pct,
       percentile_disc(0.95) WITHIN GROUP (ORDER BY latency_ms) AS p95_ms
FROM   delivery_attempts
WHERE  created_at > now() - interval '15 minutes'
GROUP  BY provider_name, channel;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Notification materialization | Compute Channels at send time | Materialize a row per (Event, Recipient, Channel) | Materialize. The unique constraint *is* the Deduplication guarantee |
| Deduplication | Application-level check | Database unique constraint | Constraint. A check-then-insert races under concurrent ingest |
| Rate-limit breach | Fail the Delivery | Divert to a digest bucket | Divert. Dropping loses wanted information; retrying defeats the limit |
| Transactional throttling | Same limits as marketing | Exempt from Recipient-scope limits | Exempt. Throttling a password reset is a support incident |
| Ack modelling | One `sent` boolean | `SENT` / `DELIVERED` / `ENGAGED` | Three states. Escalation depends on `DELIVERED`, not on provider acceptance |
| Suppression records | Absence of a row | An explicit `SUPPRESSED` row with a reason | Explicit row. "Why didn't they get it?" is the most common support question |
| Suppression check timing | At planning only | At planning *and* send | Both. A late unsubscribe must stop queued Notifications |
| Failover on timeout | Switch providers | Retry the same provider | Same provider. Switching after an unknown outcome double-sends |
| Template version | Resolve at send | Pin at materialization | Pin. Otherwise a template edit rewrites in-flight Notifications |
| Template render failure | Retry | Permanent failure + alert | Permanent. A broken template will not fix itself between retries |
| Escalation timers | In-memory scheduler | Scheduled rows swept by a worker | Rows. In-memory timers die with the process and fail silently |
| Chain semantics | One "fallback" concept | `ALL` / `FIRST_SUCCESS` / `ESCALATE` | Three modes. Collapsing them produces silent non-delivery of alerts |
| Ordering | Global FIFO | Per-Recipient on conversational Channels only | Scoped. Global FIFO destroys throughput for no user-visible gain |
| Queue | One queue for everything | Priority column, or separate queues per urgency | Priority at minimum; separate queues once bulk volume can starve urgent |

### Scaling

The system has three distinct scaling regimes and they fail differently.

Ingest is the easiest: it is an append plus an enqueue, and it scales horizontally behind the `UNIQUE (tenant_id, dedupe_key)` constraint. The only real hazard is a burst of large-audience Events arriving together, which is why fan-out is a separate, checkpointed stage rather than part of the ingest request.

Fan-out is the amplification point. An Event for eight million Recipients produces up to twenty-four million Notification rows across three Channels. Batching at a few thousand Recipients per transaction with a resumable cursor keeps transactions short; partitioning `notifications` by `created_at` keeps indexes maintainable; and for very large audiences the planner should shard by `hash(recipient_id)` across workers so the work parallelizes. Bulk campaigns belong on a separate queue from transactional traffic entirely — a priority column helps, but once a campaign can occupy every worker for twenty minutes, physical separation is the only reliable isolation.

Delivery is provider-bound rather than compute-bound. Throughput ceilings are the vendors' quotas, so the levers are provider-quota-aware pacing, batch APIs where they exist (SendGrid accepts up to 1,000 personalizations per call, FCM accepts multicast), and connection reuse. Virtual threads make blocking provider calls cheap, so a node can hold tens of thousands of in-flight sends. Beyond a few thousand claims per second the due-time queue should move out of Postgres into Redis or SQS while the Notification row remains the durable source of truth — the same split as the [webhook](../03-webhook-delivery-system/README.md) system.

The read side scales differently again: the in-app inbox is a high-fanout read and belongs in a separate read model, per [Event-Driven Architecture and CQRS](../../part-3-architecture/05-event-driven-architecture-and-cqrs/README.md), rather than being served from the partitioned write table.

### Extensions

Digest and batching is the highest-value addition and is already half-modelled above: a `DAILY_DIGEST` Preference collapses everything non-urgent into one scheduled Message, cutting volume by an order of magnitude and improving engagement. Send-time optimization follows — choosing the hour within a window when a given Recipient historically engages — and only requires that the planner set `scheduled_for` from a learned model instead of `now()`.

Beyond that: localization is already present through `(category, channel, locale)` templates but needs fallback rules for missing locales; A/B testing on templates requires only a variant column plus deterministic assignment by `hash(recipient_id)`; a rendering preview and linting service catches missing variables before publication, which is worth building because template errors are permanent failures; and a per-tenant sending-domain and reputation model matters once email volume is large enough that one tenant's spam complaints can degrade everyone's deliverability.

## Interview Angle

- Distinguishing `ALL`, `FIRST_SUCCESS`, and `ESCALATE` unprompted is the highest-signal move in this question. Most candidates say "fallback" and mean only one of the three; naming what counts as success in each is the follow-up they are being set up for.
- Put the idempotency key in the schema, not the service layer. "`UNIQUE (event_id, recipient_id, channel)`" is a complete answer to "how do you avoid duplicate notifications," and an application-level check is not, because ingest is concurrent.
- A rate-limit breach is not a failure. Diverting to a digest, and exempting transactional categories entirely, shows the limiter was designed as product policy rather than as a throttle bolted on.
- On provider outage: circuit breaker per `(channel, provider)`, failover on definitive failures only, and the explicit reason for not failing over on timeouts (unknown outcome ⇒ possible double send).
- Three-tier Acknowledgment — accepted, delivered, engaged — and the observation that escalation must key on `DELIVERED` rather than acceptance, is what separates a design that actually pages a human from one that silently does not.
- Pinning the template version at materialization, and treating a render failure as permanent rather than retryable, are two small answers that demonstrate the Notification's audit obligation is understood.
- Re-checking suppression at send time is the detail interviewers probe with "what if the user unsubscribes while ten thousand notifications are queued?"

## Key Takeaways

- The Event-to-Notification boundary is the design's spine: one Event fans out to many Recipients, and Preference plus urgency plus quiet hours decide the Channel plan per Recipient.
- Materialize one Notification row per (Event, Recipient, Channel) and make `UNIQUE (event_id, recipient_id, channel)` the Deduplication guarantee. Do not rely on an application check.
- Preference precedence is fixed: legal suppression, then transactional override, then explicit Preference, then defaults. Suppression is re-checked at send time, not only at planning time.
- Three chain modes exist and are not interchangeable. `ESCALATE` waits for a real Acknowledgment; implementing it as `FIRST_SUCCESS` means alerts silently never escalate.
- Rate limiting operates at four scopes; Recipient-scope breaches divert to a digest rather than failing, and transactional categories are exempt.
- `ChannelSender` as Strategy plus `ChannelSenderFactory` as Factory means a new Channel or provider is one new `@Component` and no edited switch.
- Fail over to a second provider only on definitive failures. After a timeout the outcome is unknown, so switching providers risks a duplicate the Recipient will see.
- Model Acknowledgment in three tiers — accepted, delivered, engaged — and alert on Notifications stuck in `SENT`, which means the provider callback pipeline is broken.
- Pin the template version at materialization; treat render failures as permanent and alert, because retrying a broken template never succeeds.
- Next: [Waitlist and Back-in-Stock Notifier](../05-waitlist-and-back-in-stock-notifier/README.md) reuses this delivery machinery but adds ordered, one-at-a-time Delivery with a response deadline — Fan-out deliberately replaced by a queue.
