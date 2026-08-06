# Multi-Channel Routing

> Given one Event and a Recipient with five Channels enabled, which Channels actually get used — and in what order?

**Depends on:** [Channel Models](../../part-1-foundations/05-channel-models/README.md), [Notification](../../part-2-domain-model/08-notification/README.md), [Template](../../part-2-domain-model/09-template/README.md), [Preference](../../part-2-domain-model/10-preference/README.md), [Broker Architectures](../02-broker-architectures/README.md), [Event-Driven Architecture and CQRS](../05-event-driven-architecture-and-cqrs/README.md)
**Used by:** [API Design](../07-api-design/README.md), [Rate Limiting and Throttling](../08-rate-limiting-and-throttling/README.md), [Multi-Channel Notification Service](../../part-6-case-studies/04-multi-channel-notification-service/README.md), [Circuit Breaker Pattern](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md)

## Core Idea

Channel selection is a decision function, not a configuration lookup. Four inputs collide — the Recipient's [Preference](../../part-2-domain-model/10-preference/README.md), the Event's urgency, the Channel's cost and latency, and the Channel's current health — and they routinely disagree. The routing layer's job is to resolve that disagreement deterministically, and to distinguish *parallel* Channels (send to all) from a *fallback chain* (try in order until one succeeds).

## Concept

### Parallel fan-out vs sequential fallback

These are different intents and confusing them produces either duplicate Notifications or silent non-delivery.

| | Parallel | Fallback chain |
|---|---|---|
| Semantics | Deliver on every selected Channel | Deliver on the first Channel that succeeds |
| Success condition | All (or best-effort all) | Any one |
| Example | Order receipt: email + in-app | 2FA code: push → SMS → voice |
| Failure meaning | One Channel failed, others fine | Escalate to next Channel |
| Cost profile | Sum of all Channels | Usually cheapest Channel only |

A fallback chain requires something a parallel send does not: a definition of *failure* per hop and a *timeout* for the hop. Push notification delivery is asynchronous and often silently dropped, so "push failed" usually means "no device acknowledged within 60 seconds," not "the API returned an error." Without that timeout, the chain never advances and the Recipient never gets the 2FA code.

```mermaid
flowchart TD
    E[Event + Recipient] --> EL["Eligible Channels<br/>(Preference ∩ urgency policy)"]
    EL --> M{Routing mode}
    M -->|parallel| P1[Email] & P2[In-app]
    M -->|fallback| F1[Push]
    F1 -->|"no ack in 60s<br/>or hard failure"| F2[SMS]
    F2 -->|"no ack in 120s"| F3[Voice call]
    F3 -->|exhausted| DL[Dead Letter + operator alert]
```

### The four inputs, and their precedence

The inputs must be applied in a fixed order, because the order encodes policy. The correct order:

1. **Urgency class** determines which Preferences may be overridden. This is first because it is the only input allowed to violate the others.
2. **Preference** filters the Channel set: opt-outs, quiet hours, per-category settings, verified addresses only.
3. **Channel capability** filters further: no SMS without a verified phone, no push without a registered device token, no email to a hard-bounced address.
4. **Channel health** reorders or removes: an open [circuit breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md) on the SMS provider moves SMS to the back of a chain or drops it from a parallel set.

Urgency classes worth distinguishing:

| Class | Example | Preference override | Quiet hours | Fallback |
|---|---|---|---|---|
| Critical / security | 2FA code, fraud alert, account lockout | Yes — cannot be opted out | Ignored | Aggressive chain |
| Transactional | Order confirmation, password reset, receipt | Channel choice honoured, category not | Deferred only if non-time-critical | One fallback hop |
| Operational | Shipment update, waitlist availability | Fully honoured | Deferred | None |
| Marketing | Promotions, digests | Fully honoured, opt-out is absolute | Deferred, batched | None |

The "cannot be opted out" row is a legal and product decision, not an engineering one, and it must be explicit in the model. A system where every Notification is equally suppressible will eventually fail to deliver a fraud alert; a system where nothing is suppressible will be reported as spam.

### Cost and latency as routing inputs

Channels differ by roughly three orders of magnitude in cost and two in latency:

| Channel | Relative cost | Typical latency | Ack fidelity | Payload |
|---|---|---|---|---|
| In-app / WebSocket | ~free | <1 s | Read receipt possible | Rich |
| Push (FCM/APNs) | ~free | 1-5 s | Weak — accepted ≠ shown | Short + deep link |
| Email | very low | seconds to minutes | Bounce/open webhooks | Rich, long |
| SMS | high (per message, per country) | 1-30 s | Carrier receipt, sometimes | 160 chars |
| Voice | highest | 10-60 s | Answer/no-answer | Audio |

This table is why fallback chains are ordered cheap-to-expensive rather than fast-to-slow: escalating to SMS on every push is a direct, linear increase in operating cost. The routing rule "SMS only after push has demonstrably failed and only for critical urgency" is a cost control implemented as routing logic.

### Deduplication across Channels

Multi-Channel routing introduces a duplicate class that single-Channel systems do not have: the same logical Notification arriving on two Channels within seconds, which the Recipient experiences as spam even though the system considers it correct.

Two mechanisms:

- **A per-Channel idempotency key**, `(event_id, recipient_id, channel)`, prevents the *same* Channel duplicating — this is the unique constraint from [Chapter 1](../01-layered-architecture/README.md).
- **A cross-Channel suppression window**, keyed `(recipient_id, notification_category)`, prevents a second Channel firing when one already succeeded within N minutes. This is the mechanism that makes "email only if push was not opened within 10 minutes" implementable.

The second is a *policy* on the Notification, not a bug fix: some Notifications genuinely want both (a receipt in email plus an in-app record); others must pick exactly one.

## Model / Design

### The routing decision as a pipeline of filters

```mermaid
flowchart LR
    A["All Channels"] --> B["Urgency policy<br/>(which may override Preference)"]
    B --> C["Preference filter<br/>(opt-out, category, quiet hours)"]
    C --> D["Capability filter<br/>(verified address, device token)"]
    D --> E["Health filter<br/>(circuit breaker state)"]
    E --> F["Suppression filter<br/>(recent success on sibling Channel)"]
    F --> G["Throttle filter<br/>(per-Recipient caps)"]
    G --> H{"Non-empty?"}
    H -->|yes| I["Ordered plan:<br/>parallel set or chain"]
    H -->|no| J["Record SUPPRESSED with reason"]
```

The `SUPPRESSED` terminal state matters more than it looks. A Notification that was correctly not sent is not a failure and must not enter the retry path, but it must still be recorded with its reason — "why did the customer not get the email" is the single most common support question, and an unrecorded suppression makes it unanswerable.

### Routing as data

Routing rules belong in a table so product can change them, with the routing engine evaluating rows in priority order.

```java
public record RoutingRule(
        UUID id,
        String eventType,          // or category
        Urgency urgency,
        RoutingMode mode,          // PARALLEL or FALLBACK_CHAIN
        List<ChannelType> channels,// ordered; order is meaningful for FALLBACK_CHAIN
        Duration hopTimeout,       // only for FALLBACK_CHAIN
        Duration suppressionWindow,
        int priority,
        boolean enabled) {}

public sealed interface RoutingDecision {
    record Parallel(List<PlannedDelivery> deliveries) implements RoutingDecision {}
    record Chain(List<PlannedDelivery> ordered, Duration hopTimeout) implements RoutingDecision {}
    record Suppressed(SuppressionReason reason) implements RoutingDecision {}
}
```

Making `Suppressed` a first-class member of the sealed result — rather than an empty list — forces every caller to handle it explicitly. An empty `List<PlannedDelivery>` gets silently ignored; a `Suppressed` record gets logged with its reason.

## Code

```java
@Service
public class RoutingStrategyResolver {

    private final PreferenceService preferences;      // cached, see Ch. 9
    private final ChannelHealthRegistry health;       // circuit breaker state
    private final SuppressionStore suppression;
    private final RoutingRuleRepository rules;

    public RoutingDecision resolve(EventEnvelope event, Recipient recipient, NotificationIntent intent) {
        RoutingRule rule = rules.highestPriorityMatch(event.eventType(), intent.urgency())
                .orElseThrow(() -> new NoRoutingRuleException(event.eventType()));

        Preference pref = preferences.forRecipient(recipient.id());

        List<ChannelType> eligible = rule.channels().stream()
                .filter(c -> intent.urgency().overridesPreference() || pref.allows(c, intent.category()))
                .filter(c -> intent.urgency().ignoresQuietHours() || !pref.inQuietHours(c, Instant.now()))
                .filter(recipient::hasVerifiedAddressFor)
                .filter(health::isUsable)
                .toList();

        if (eligible.isEmpty()) {
            return new Suppressed(SuppressionReason.NO_ELIGIBLE_CHANNEL);
        }
        if (suppression.recentlyDelivered(recipient.id(), intent.category(), rule.suppressionWindow())) {
            return new Suppressed(SuppressionReason.CROSS_CHANNEL_WINDOW);
        }

        List<PlannedDelivery> planned = eligible.stream()
                .map(c -> plan(event, recipient, intent, c))
                .toList();

        return rule.mode() == RoutingMode.FALLBACK_CHAIN
                ? new Chain(planned, rule.hopTimeout())
                : new Parallel(planned);
    }
}
```

The chain is executed by a scheduled advance rather than a blocking loop: hop 1 is dispatched, and a delayed task fires at `hopTimeout` to check whether an Acknowledgment arrived; if not, hop 2 is dispatched. Blocking a worker for 60 seconds waiting on a push ack does not scale, and the delayed-check formulation also survives worker restarts because the state lives in the delivery ledger.

```java
@Transactional
public void advanceChain(UUID notificationId) {
    Notification n = notifications.lockById(notificationId);
    if (n.hasAcknowledgedDelivery()) {
        n.complete();                       // some hop succeeded; stop escalating
        return;
    }
    n.nextHop().ifPresentOrElse(
            hop -> { deliveryQueue.enqueue(hop); scheduler.checkAfter(n.id(), n.hopTimeout()); },
            () -> { n.exhaust(); deadLetters.record(n, "all channels exhausted"); });
}
```

## Database

```sql
CREATE TABLE routing_rules (
    id                 UUID PRIMARY KEY,
    event_type         VARCHAR(128) NOT NULL,
    urgency            VARCHAR(32)  NOT NULL,
    mode               VARCHAR(16)  NOT NULL,   -- PARALLEL | FALLBACK_CHAIN
    channels           VARCHAR(32)[] NOT NULL,  -- ordered
    hop_timeout_secs   INT,
    suppression_secs   INT NOT NULL DEFAULT 0,
    priority           INT NOT NULL DEFAULT 100,
    enabled            BOOLEAN NOT NULL DEFAULT true,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_routing_lookup ON routing_rules(event_type, urgency, priority)
    WHERE enabled;

-- Cross-Channel suppression ledger: one row per successful category delivery.
CREATE TABLE delivery_suppression (
    recipient_id UUID NOT NULL,
    category     VARCHAR(64) NOT NULL,
    delivered_at TIMESTAMPTZ NOT NULL,
    channel      VARCHAR(32) NOT NULL,
    PRIMARY KEY (recipient_id, category, delivered_at)
);

CREATE INDEX idx_suppression_recent ON delivery_suppression(recipient_id, category, delivered_at DESC);

-- Chain progress lives on the Notification, so restarts resume correctly.
ALTER TABLE notifications
    ADD COLUMN routing_mode   VARCHAR(16) NOT NULL DEFAULT 'PARALLEL',
    ADD COLUMN channel_plan   VARCHAR(32)[],
    ADD COLUMN current_hop    INT NOT NULL DEFAULT 0,
    ADD COLUMN hop_deadline   TIMESTAMPTZ,
    ADD COLUMN suppressed_reason VARCHAR(64);
```

`idx_routing_lookup` as a partial index over enabled rules keeps rule resolution a single index hit even with thousands of historical rules retained for audit — rules are disabled, never deleted, because a delivery ledger row from last year references the rule that produced it.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Rule storage | Code | Database rows | Database, with audit and review; routing changes are product changes |
| Chain execution | Blocking wait per hop | Scheduled advance on timeout | Scheduled — blocking a worker on a 60 s push ack wastes the pool and loses state on restart |
| Preference override | Never | For critical/security only | Critical only, and the exempt set must be short and explicit |
| Default mode | Parallel everywhere | Parallel for records, chain for actionable | Mixed: receipts parallel, action-required (2FA, alerts) chained |
| Suppression scope | Per Event | Per (Recipient, category, window) | Per category — the Recipient experiences categories, not Event types |
| Unknown Event type | Silent drop | Fail loudly and record | Fail loudly; a silently unrouted Event is the hardest notification bug to find |

## Interview Angle

- Distinguishing parallel from fallback unprompted is the key signal. Most candidates describe "send to all preferred Channels," which is wrong for 2FA and expensive for everything.
- The follow-up is always "how do you know push failed?" A strong answer names the ambiguity — FCM accepting a Message says nothing about display — and resolves it with a hop timeout plus a client-side ack, not with the provider's response code.
- Precedence order (urgency → Preference → capability → health → suppression → throttle) is worth stating explicitly; it demonstrates that the candidate sees routing as a deterministic pipeline rather than a pile of `if`s.
- Mentioning the `SUPPRESSED` terminal state with a recorded reason marks operational experience: it is the difference between answering and not answering "why didn't my customer get this."
- Cost-ordered chains (push before SMS) is the answer to "how do you keep the SMS bill down" — and it should be volunteered, because unbounded SMS escalation is a real way to lose money quickly.

## Key Takeaways

- Parallel delivery and fallback chains are different intents: all-Channels versus first-success-wins, with different failure semantics and cost profiles.
- Apply routing inputs in fixed precedence: urgency, then Preference, then Channel capability, then Channel health, then cross-Channel suppression, then throttling.
- Only a short, explicit set of critical Notification categories may override Preference or quiet hours.
- Execute fallback chains via scheduled hop-timeout advances persisted on the Notification, never by blocking a worker.
- Record `SUPPRESSED` with a reason as a first-class terminal state; a suppressed Notification is a correct outcome that must remain explainable.
- Order chains cheapest-Channel-first; escalation cost is a routing decision, not an accounting surprise.
