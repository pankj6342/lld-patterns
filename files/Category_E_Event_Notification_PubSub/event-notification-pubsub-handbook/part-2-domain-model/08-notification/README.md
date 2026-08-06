# Notification

> The human-facing artifact derived from Events: one row per Recipient per Channel, with its own lifecycle, its own retry budget, and its own reasons to never be sent at all.

**Depends on:** [Event](../02-event/README.md), [Topic and Channel](../03-topic-and-channel/README.md), [Delivery Attempt](../07-delivery-attempt/README.md), [Part I — Message vs Event vs Notification](../../part-1-foundations/07-message-vs-event-vs-notification/README.md)
**Used by:** [Template](../09-template/README.md), [Preference](../10-preference/README.md), [Dead Letter](../11-dead-letter/README.md), [State Machines](../12-state-machines/README.md), [Part III — Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md)

## Core Idea

An [Event](../02-event/README.md) is a fact; a Notification is a decision to tell a specific Recipient about it on a specific [Channel](../03-topic-and-channel/README.md). The two are separated by a policy layer — [Preference](../10-preference/README.md), rate limits, quiet hours, deduplication windows — that can legitimately produce zero, one, or many Notifications from a single Event. The Notification is where all the *per-person* concerns live, which is exactly why it cannot be collapsed back into the Event.

## Concept

### The Event-to-Notification expansion

```mermaid
flowchart TD
    E["Event: order.shipped<br/>orderId=A1, customerId=C9"] --> R[Resolve Recipients]
    R --> P["Consult Preference<br/>for C9"]
    P -->|"EMAIL enabled"| N1["Notification<br/>C9 / EMAIL / PENDING"]
    P -->|"PUSH enabled"| N2["Notification<br/>C9 / PUSH / PENDING"]
    P -->|"SMS opted out"| N3["Notification<br/>C9 / SMS / SUPPRESSED"]
    N1 --> D1[Delivery Attempts]
    N2 --> D2[Delivery Attempts]
```

Three things in that diagram are deliberate.

**One Notification per (Recipient, Channel) pair.** Not one Notification with a set of Channels. Each Channel has an independent outcome, an independent retry budget, an independent rate limit, and an independent provider — a single row with `channels: [EMAIL, SMS]` cannot represent "email delivered, SMS hard-bounced," which is the normal case, not the edge case.

**Suppressed Notifications are recorded, not skipped.** When Preference says no, a row is still written with `status = SUPPRESSED` and a reason. Silently not creating a row makes the most common support question — "the customer says they never got it" — unanswerable, because there is no evidence distinguishing "we chose not to send" from "we lost it."

**Recipient resolution is a separate step from Event consumption.** The Event carries a `customerId`; turning that into "these three users plus the account's billing contact" is domain logic that belongs in the notifier, not in the Event payload. Fan-out ratios here can be extreme: a `document.commented` Event in a shared workspace can produce hundreds of Notifications.

### Notification versus Event, field by field

| | Event | Notification |
|---|---|---|
| Answers | What happened | Who should be told, how |
| Audience | Any Subscriber | One Recipient |
| Mutability | Immutable | Status mutates through its lifecycle |
| Count per occurrence | Exactly one | Zero to thousands |
| Content | Structured domain data | Rendered text/HTML for a specific Channel and locale |
| Retention driver | Replay and audit | User-visible history, support, compliance |
| Suppression | Meaningless | Central (Preference, quiet hours, rate limits) |

### Rendering: eager or lazy?

A Notification needs rendered content before a [Delivery Attempt](../07-delivery-attempt/README.md) can send it. There are two moments to produce it.

**Render at creation (eager).** Content is stored on the Notification row. Retries re-send identical bytes, the [Template](../09-template/README.md) can change without altering already-created Notifications, and a support engineer can see exactly what the Recipient received. The cost is storage — rendered HTML email bodies dwarf the structured payload.

**Render at send (lazy).** Store the template reference plus variables; render inside each attempt. Storage is minimal, but a template edit between attempt 1 and attempt 2 changes the content mid-retry, and the historical record of what was sent is gone.

The position this book takes: **render eagerly, store the rendered content, and store the template version used.** The determinism of retries and the auditability are worth the bytes, and large bodies can be offloaded to object storage with a reference on the row (the claim-check approach from [Event](../02-event/README.md)). Systems that render lazily invariably end up adding a `rendered_snapshot` column after their first content-related incident.

### Deduplication and collapsing

Two distinct problems get confused here.

**Deduplication** prevents the same logical Notification being created twice — typically because the source Event was delivered twice under at-least-once semantics. The mechanism is a uniqueness constraint on a `dedupe_key`, usually `hash(eventId, recipientId, channel)`. This is a correctness guarantee.

**Collapsing** (or digesting) merges many genuinely distinct Notifications into one artifact: "12 people liked your post" instead of twelve pushes. This is a product decision with its own key (`hash(recipientId, category, timeWindow)`) and a deliberate delay while the window accumulates. It is *not* deduplication — the underlying facts are all real and all different.

```mermaid
flowchart LR
    subgraph Dedup["Deduplication (correctness)"]
        A["Event X delivered twice"] --> B["1 Notification<br/>unique(dedupe_key)"]
    end
    subgraph Collapse["Collapsing (product)"]
        C["12 distinct like Events"] --> D["1 digest Notification<br/>'12 people liked your post'"]
    end
```

Conflating them produces one of two bugs: either real Notifications are dropped as "duplicates," or duplicate Notifications are sent because the dedupe key included a timestamp that differed between retries. The dedupe key must be derived only from immutable inputs.

### Priority and urgency

Not all Notifications are equal, and the difference is structural rather than cosmetic. A `TRANSACTIONAL` Notification (password reset, OTP, payment failure) must bypass quiet hours, bypass marketing rate limits, and jump the delivery queue. A `MARKETING` Notification must respect every suppression rule and can be delayed indefinitely without harm. `SYSTEM` and `SOCIAL` sit between.

This category is also the correct place for regulatory logic: in most jurisdictions, transactional messages do not require marketing consent while promotional ones do. Encoding urgency as a boolean `urgent` flag rather than a category loses the compliance dimension and, in practice, results in every team setting `urgent = true`.

### Common mistakes

| Mistake | Consequence |
|---|---|
| One Notification row with a list of Channels | Cannot represent per-Channel outcomes; retry budgets entangle |
| Not persisting suppressed Notifications | Support cannot distinguish "not sent by policy" from "lost" |
| Rendering lazily with no snapshot | Content changes mid-retry; no record of what was sent |
| Dedupe key containing a timestamp | Deduplication silently never fires |
| Storing the Recipient's email address only on the Notification | Address changes are not reflected; also a PII duplication problem |
| Treating collapsing as deduplication | Either real Notifications are dropped, or digests are sent repeatedly |
| No `read_at` for In-App | The unread badge count becomes unqueryable |
| Foreign key to `events` | Blocks Event retention; Notifications must outlive Events |

The address point deserves elaboration. The Notification should store a *resolved address snapshot* — the email or token actually used — because it is part of the audit record, but the authoritative address lives with [Preference](../10-preference/README.md). Storing only a reference means an address change rewrites history; storing only a snapshot means the system cannot find all Notifications sent to a since-changed address. Store the snapshot and keep the reference.

## Model / Design

```mermaid
classDiagram
    class Notification {
        +UUID id
        +UUID eventId
        +String recipientId
        +Channel channel
        +NotificationCategory category
        +Priority priority
        +UUID templateId
        +int templateVersion
        +String locale
        +String resolvedAddress
        +String renderedSubject
        +String renderedBody
        +JsonNode variables
        +String dedupeKey
        +String collapseKey
        +NotificationStatus status
        +String suppressionReason
        +int attemptCount
        +Instant nextAttemptAt
        +Instant createdAt
        +Instant deliveredAt
        +Instant readAt
    }
    class NotificationStatus {
        <<enumeration>>
        PENDING
        SCHEDULED
        SENDING
        DELIVERED
        READ
        FAILED
        SUPPRESSED
        EXPIRED
    }
    class NotificationCategory {
        <<enumeration>>
        TRANSACTIONAL
        SYSTEM
        SOCIAL
        MARKETING
    }
    Notification --> NotificationStatus
    Notification --> NotificationCategory
    Notification "1" *-- "many" DeliveryAttempt
```

### Fields

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Identity; also the Delivery Attempt `targetId` |
| `eventId` | UUID | Source Event, no FK (Events are retention-limited) |
| `recipientId` | String | The end user or system being told |
| `channel` | enum | One Notification per Channel |
| `category` | enum | Drives suppression and compliance rules |
| `priority` | enum | `HIGH`, `NORMAL`, `LOW` — queue ordering |
| `templateId` / `templateVersion` | UUID / int | Exact Template version used; see [Template](../09-template/README.md) |
| `locale` | String | Resolved at creation from Recipient profile |
| `resolvedAddress` | String | Snapshot of the address actually used |
| `renderedSubject` / `renderedBody` | Text | Eager render output |
| `variables` | JSONB | Inputs to rendering, retained for re-render and debugging |
| `dedupeKey` | String | Unique; derived from immutable inputs only |
| `collapseKey` | String, nullable | Digest grouping key |
| `status` | enum | Lifecycle below |
| `suppressionReason` | String, nullable | Required when status is `SUPPRESSED` |
| `attemptCount` | int | Denormalised count of Delivery Attempts |
| `nextAttemptAt` | Instant, nullable | Drives the worker claim query |
| `expiresAt` | Instant, nullable | After which sending is pointless (an OTP, a flash sale) |
| `deliveredAt` / `readAt` | Instant, nullable | Delivery and engagement timestamps |

`expiresAt` is easy to omit and expensive to omit. A ten-minute OTP that finally succeeds after a two-hour provider outage is worse than useless — it confuses the Recipient and can look like an attack. Any Notification whose value decays needs an expiry, checked immediately before send.

### Lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING : created from Event
    PENDING --> SUPPRESSED : Preference / rate limit / dedupe
    PENDING --> SCHEDULED : deferred by quiet hours or collapse window
    SCHEDULED --> PENDING : window opens
    PENDING --> SENDING : worker claims, attempt in flight
    SENDING --> DELIVERED : provider accepted
    SENDING --> PENDING : transient failure, budget remains
    SENDING --> FAILED : permanent failure or budget exhausted
    PENDING --> EXPIRED : expiresAt passed before send
    DELIVERED --> READ : Recipient engagement signal
    FAILED --> [*]
    SUPPRESSED --> [*]
    EXPIRED --> [*]
    READ --> [*]
```

`DELIVERED` means *the provider accepted it*, not that a human saw it. This distinction is worth stating in any design discussion: for SMS and email, actual receipt is asynchronous and only knowable via provider webhooks, which arrive minutes later and sometimes never. `READ` is a separate, optional, and unreliable signal — available for In-App and Push, approximate for email (tracking pixels), and unavailable for SMS.

## Code

```java
package com.handbook.events.notification;

public record NotificationRequest(
        UUID eventId,
        String recipientId,
        NotificationCategory category,
        String templateKey,
        Map<String, Object> variables,
        Instant expiresAt
) { }

@Service
public class NotificationFactory {

    private final PreferenceService preferences;
    private final TemplateRenderer renderer;
    private final NotificationRepository repository;

    /**
     * Expands one request into one Notification per allowed Channel.
     * Disallowed Channels still produce a row, marked SUPPRESSED with a reason.
     */
    @Transactional
    public List<Notification> create(NotificationRequest request) {
        RoutingDecision decision = preferences.resolve(request.recipientId(), request.category());
        List<Notification> created = new ArrayList<>();

        for (Channel channel : decision.candidateChannels()) {
            String dedupeKey = dedupeKey(request.eventId(), request.recipientId(), channel);
            Optional<SuppressionReason> blocked = decision.suppressionFor(channel);

            Notification n = blocked
                    .map(reason -> Notification.suppressed(request, channel, dedupeKey, reason))
                    .orElseGet(() -> {
                        var rendered = renderer.render(request.templateKey(), channel,
                                decision.locale(), request.variables());
                        return Notification.pending(request, channel, dedupeKey,
                                decision.addressFor(channel), rendered, decision.sendAfter(channel));
                    });

            // Insert-if-absent: the unique index on dedupe_key absorbs duplicate Events.
            repository.insertIgnoringDuplicate(n).ifPresent(created::add);
        }
        return created;
    }

    private static String dedupeKey(UUID eventId, String recipientId, Channel channel) {
        return DigestUtils.sha256Hex(eventId + "|" + recipientId + "|" + channel);   // no timestamp
    }
}
```

The comment on `dedupeKey` marks the trap: any time-varying input makes the key unique on every retry and the constraint useless. The key is a pure function of the Event, the Recipient, and the Channel.

```java
public sealed interface SuppressionReason {
    record ChannelOptedOut(Channel channel) implements SuppressionReason { }
    record CategoryOptedOut(NotificationCategory category) implements SuppressionReason { }
    record RateLimited(int limit, Duration window) implements SuppressionReason { }
    record QuietHours(LocalTime until) implements SuppressionReason { }
    record NoValidAddress(Channel channel) implements SuppressionReason { }
    record GlobalUnsubscribe() implements SuppressionReason { }
}
```

An enumerated, structured suppression reason rather than a free-text string is what lets a dashboard answer "how many Notifications did we suppress yesterday and why" without parsing prose. `QuietHours` carries the resolution time, which is also the `nextAttemptAt` for a deferred send — the reason doubles as the schedule.

## Database

```sql
CREATE TYPE notification_status AS ENUM (
    'PENDING','SCHEDULED','SENDING','DELIVERED','READ','FAILED','SUPPRESSED','EXPIRED');

CREATE TABLE notifications (
    id                 UUID PRIMARY KEY,
    event_id           UUID NOT NULL,               -- no FK: Events are retention-limited
    recipient_id       VARCHAR(128) NOT NULL,
    channel            VARCHAR(32) NOT NULL REFERENCES channels(channel),
    category           VARCHAR(32) NOT NULL
                           CHECK (category IN ('TRANSACTIONAL','SYSTEM','SOCIAL','MARKETING')),
    priority           VARCHAR(16) NOT NULL DEFAULT 'NORMAL',
    template_id        UUID,
    template_version   INT,
    locale             VARCHAR(16) NOT NULL DEFAULT 'en',
    resolved_address   TEXT,
    rendered_subject   TEXT,
    rendered_body      TEXT,
    variables          JSONB NOT NULL DEFAULT '{}'::jsonb,
    dedupe_key         VARCHAR(64) NOT NULL,
    collapse_key       VARCHAR(128),
    status             notification_status NOT NULL DEFAULT 'PENDING',
    suppression_reason JSONB,
    attempt_count      INT NOT NULL DEFAULT 0,
    next_attempt_at    TIMESTAMPTZ,
    expires_at         TIMESTAMPTZ,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    delivered_at       TIMESTAMPTZ,
    read_at            TIMESTAMPTZ,
    CONSTRAINT suppressed_needs_reason
        CHECK (status <> 'SUPPRESSED' OR suppression_reason IS NOT NULL)
);

-- Deduplication guarantee.
CREATE UNIQUE INDEX uq_notifications_dedupe ON notifications (dedupe_key);

-- Delivery worker claim query: the hottest read in the system.
CREATE INDEX idx_notifications_due ON notifications (next_attempt_at, priority)
    WHERE status IN ('PENDING','SCHEDULED');

-- In-App inbox: "unread notifications for this user, newest first".
CREATE INDEX idx_notifications_inbox ON notifications (recipient_id, created_at DESC)
    WHERE channel = 'IN_APP' AND read_at IS NULL;

-- Collapse-window lookup.
CREATE INDEX idx_notifications_collapse ON notifications (collapse_key)
    WHERE collapse_key IS NOT NULL AND status = 'SCHEDULED';

-- Support query: everything sent to one Recipient.
CREATE INDEX idx_notifications_recipient ON notifications (recipient_id, created_at DESC);
```

The `suppressed_needs_reason` check turns a documentation convention into an invariant. The three partial indexes exist because each supports a different, high-frequency access pattern, and none of them would be served well by a single composite index: the worker reads by due time across all Recipients, the inbox reads by Recipient within one Channel, and the collapse job reads by key.

Retention is a compliance decision rather than a technical one. Rendered bodies contain personal data, so a common policy is to null out `rendered_body`, `rendered_subject`, and `resolved_address` after 90 days while retaining the status and timestamp columns indefinitely for audit — enough to prove a Notification was sent without retaining its contents.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Channel modelling | One row, list of Channels | One row per (Recipient, Channel) | Row per pair — outcomes are independent |
| Rendering | Lazy at send | Eager at creation | Eager, with the template version recorded |
| Suppressed Notifications | Not persisted | Persisted with structured reason | Persisted — the "never received it" question is unanswerable otherwise |
| Body storage | On the row | Object storage with a reference | On the row until bodies exceed ~64 KB; then claim check |
| `eventId` FK | Enforced | Not enforced | Not enforced — Notifications must outlive Events |
| Dedupe vs collapse | One mechanism | Two distinct keys | Two — one is correctness, the other is product policy |
| Urgency | Boolean flag | Category enum | Category — carries compliance meaning and resists "everything is urgent" |
| Expiry | Send whenever it succeeds | `expires_at` checked before send | Expiry — a late OTP is worse than no OTP |
| PII retention | Keep bodies forever | Null out content after N days | Null out content, keep audit columns |

## Interview Angle

- The first structural question is whether the candidate separates Event from Notification at all. A design where the Event row has `emailSent` and `smsSent` columns has already failed.
- "One Notification per Channel or one with multiple Channels?" is a direct probe. The answer is per Channel, justified by independent outcomes and retry budgets.
- Persisting suppressed Notifications is rarely volunteered and immediately credible — frame it around the support workflow, not around tidiness.
- The dedupe-versus-collapse distinction is a strong senior signal. Most candidates only know one of the two, and conflating them is a real production bug.
- If asked what `DELIVERED` means, the precise answer is "the provider accepted it," with the follow-up that true receipt arrives later via provider webhooks and sometimes never.
- Mentioning `expires_at` for OTPs and time-sensitive Notifications shows product awareness on top of mechanical correctness.

## Key Takeaways

- A Notification is a per-Recipient, per-Channel decision derived from an Event; the expansion ratio can be zero to thousands.
- One row per (Recipient, Channel): outcomes, retry budgets, rate limits, and providers are all independent.
- Persist suppressed Notifications with a structured reason — silence destroys the audit trail.
- Render eagerly and record the Template version, so retries are byte-identical and history is provable.
- Deduplication (correctness, key from immutable inputs) and collapsing (product digests, key over a time window) are different mechanisms with different keys.
- Category, not a boolean urgency flag, drives suppression and compliance; `expires_at` prevents pointless late sends.
- Next: [Template](../09-template/README.md) covers how rendered content is produced and versioned.
