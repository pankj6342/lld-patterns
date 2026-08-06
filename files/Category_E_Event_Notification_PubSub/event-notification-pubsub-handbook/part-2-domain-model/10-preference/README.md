# Preference

> The entity that decides whether to send at all: a layered resolution of global, tenant, category, and Channel rules, plus quiet hours — and the one place in the domain where "no" is the most important answer.

**Depends on:** [Notification](../08-notification/README.md), [Topic and Channel](../03-topic-and-channel/README.md), [Template](../09-template/README.md)
**Used by:** [Dead Letter](../11-dead-letter/README.md), [Part III — Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md), [Part III — Rate Limiting and Throttling](../../part-3-architecture/08-rate-limiting-and-throttling/README.md)

## Core Idea

Preference is the policy layer between an [Event](../02-event/README.md) and a [Notification](../08-notification/README.md). It answers, per Recipient: which [Channels](../03-topic-and-channel/README.md) are permitted, for which categories of Notification, at what times, at what maximum rate, and to which address. It exists as a first-class entity because the answer is legally binding — an unsubscribe that is not honoured is a regulatory violation in most jurisdictions — and because it is the primary defence against the failure mode that kills notification systems: users muting them entirely.

## Concept

### Layered resolution

Preference is never a single row. It is the resolution of an ordered stack, where a "deny" at any layer wins and specificity increases downward.

```mermaid
flowchart TD
    A["1. Global suppression list<br/>(hard bounce, spam complaint, legal)"] -->|deny wins| Z[Deny]
    A --> B["2. Tenant policy<br/>(this org disables SMS entirely)"]
    B -->|deny wins| Z
    B --> C["3. Recipient global opt-out<br/>('unsubscribe from everything')"]
    C -->|deny wins| Z
    C --> D["4. Category preference<br/>(MARKETING off, SOCIAL on)"]
    D -->|deny wins| Z
    D --> E["5. Channel preference within category<br/>(SOCIAL: push yes, email no)"]
    E -->|deny wins| Z
    E --> F["6. Quiet hours<br/>(defer, do not deny)"]
    F --> G["7. Rate limit<br/>(deny or defer)"]
    G --> H["8. Valid address exists?"]
    H -->|no| Z
    H -->|yes| Y[Allow]
```

Two structural rules make this tractable.

**Deny wins, and denial is monotonic downward.** A more specific layer can never re-enable something a broader layer disabled. A Recipient who globally unsubscribed cannot be re-enabled by a category preference, no matter what the UI last wrote. Systems that allow specificity to override suppression eventually send email to an address on the global bounce list and damage their sending reputation.

**Quiet hours defer; they do not deny.** This is the one layer that produces `SCHEDULED` rather than `SUPPRESSED`. Conflating the two either drops Notifications that should have arrived in the morning, or sends them at 3am.

### Defaults and the tri-state problem

The most common modelling error is a boolean `enabled` column. A boolean cannot distinguish "the Recipient explicitly wants this on" from "the Recipient has never expressed an opinion and is currently on by default." That distinction determines what happens when the *default* changes.

If a product decides that `SOCIAL` push Notifications should default to off, every Recipient who never touched the setting should flip to off — but every Recipient who explicitly enabled it must stay on. With a boolean, both groups are indistinguishable `true` rows, and the change either overrides explicit choices (a trust violation) or applies to nobody (the change does nothing).

The fix is a three-valued state: `ENABLED`, `DISABLED`, `UNSET`, where `UNSET` resolves against the current default at read time. Only explicit user action writes `ENABLED` or `DISABLED`.

```java
public enum PreferenceState { ENABLED, DISABLED, UNSET }
```

The corollary: `TRANSACTIONAL` Notifications are not preference-controlled at all. A Recipient cannot opt out of a password-reset email or a payment-failure notice while continuing to use the account. Marketing opt-outs must not suppress transactional messages, and a system that stores one flat opt-out list gets this wrong — this is both a product failure and, in the opposite direction, a compliance failure.

### Quiet hours and timezones

Quiet hours are stored as a local time range plus the Recipient's timezone, never as UTC offsets. Offsets change twice a year under daylight saving; a stored `-05:00` becomes wrong in March.

```mermaid
sequenceDiagram
    participant N as Notifier
    participant P as PreferenceService
    N->>P: resolve(recipient=R, category=SOCIAL, at=2026-08-05T03:10Z)
    P->>P: tz = America/New_York -> local 23:10
    P->>P: quiet hours 22:00-07:00 -> inside window
    P-->>N: DEFER until 2026-08-05T11:00Z (local 07:00)
    Note over N: Notification status = SCHEDULED,<br/>next_attempt_at = 11:00Z
```

Three details that are always needed and usually forgotten. A window that crosses midnight (22:00–07:00) is not a simple `BETWEEN` comparison — it is two ranges, and the naive query silently matches nothing. `TRANSACTIONAL` and `HIGH` priority Notifications bypass quiet hours entirely. And the deferral target must be jittered across Recipients: without jitter, every deferred Notification for a whole timezone fires in the same second at 07:00, producing a thundering-herd spike against the provider that trips its rate limits.

### Rate limits as preference

A per-Recipient rate limit belongs here rather than in the delivery layer, because the limit is a property of the person's tolerance, not of the provider's capacity. Provider capacity limits are a separate concern handled in [Part III](../../part-3-architecture/08-rate-limiting-and-throttling/README.md).

| Scope | Typical limit | Rationale |
|---|---|---|
| Recipient × `SMS` × hour | 3 | Cost and intrusiveness |
| Recipient × `PUSH` × hour | 30 | Attention budget |
| Recipient × `MARKETING` × day | 1 | Unsubscribe avoidance |
| Recipient × `TRANSACTIONAL` | unlimited | Never throttle a password reset |

When a rate limit is hit the decision is a product one: suppress (the Notification is low value and stale by the time the window opens) or defer and collapse (accumulate into a digest, per [Notification](../08-notification/README.md)). Suppressing a `SOCIAL` like-notification is correct; suppressing the fourth "your build failed" of the hour probably is not. Encode the choice per category rather than globally.

### Addresses live here

The authoritative delivery address per Channel — email address, E.164 phone number, one or more device tokens — belongs with Preference, because address validity and consent are inseparable. A verified email that later hard-bounces must become unusable, and that state change must be visible to the routing decision.

Push is the case that forces structure: one Recipient has *many* device tokens (phone, tablet, an old phone that was traded in), each with its own platform and validity. A single `push_token` column silently means "only the most recently registered device receives Notifications," which is wrong and reported as a bug.

Addresses also need a `verified` flag distinct from `present`. Sending to an unverified email address is how notification systems get abused as spam relays: an attacker sets a victim's email on their own account and triggers Notifications. Verification is a prerequisite for delivery on any Channel a user can self-assert.

### The feedback loop from delivery

[Delivery Attempt](../07-delivery-attempt/README.md) established that `HARD_BOUNCE`, `TOKEN_UNREGISTERED`, and `UNSUBSCRIBED` errors must write back into Preference. This is the loop that closes the system:

```mermaid
flowchart LR
    DA["Delivery Attempt<br/>error_class = HARD_BOUNCE"] --> S["Suppression entry<br/>scope=ADDRESS, reason=HARD_BOUNCE"]
    S --> P["Preference resolution<br/>-> NoValidAddress"]
    P --> N["Future Notifications<br/>SUPPRESSED, not attempted"]
```

Without it, every future Notification to that address burns a full retry budget against a permanent failure. At scale this is not merely wasteful: sustained hard-bounce rates get a sending domain blocklisted, and high invalid-token rates get an app throttled by FCM. The write-back is a reputation-protection mechanism, not an optimisation.

### Common mistakes

| Mistake | Consequence |
|---|---|
| Boolean `enabled` instead of tri-state | Default changes either override explicit choices or affect nobody |
| One flat opt-out list | Marketing opt-out suppresses password resets, or vice versa |
| Quiet hours stored as UTC offset | Breaks twice a year at DST transitions |
| Midnight-crossing window as `BETWEEN` | Quiet hours silently never apply |
| No jitter on deferred sends | 07:00 thundering herd trips provider rate limits |
| Single push token per Recipient | Only the newest device is notified |
| No `verified` flag | System becomes a spam relay via self-asserted addresses |
| Preference read from the primary DB on every send | Hottest read in the system; must be cached |
| No audit of preference changes | Cannot prove consent during a regulatory dispute |

The last one is worth emphasising: consent must be *provable*, which means preference changes need an append-only audit trail recording who changed what, when, and from where. "The user opted in" is not a defensible claim without the record.

## Model / Design

```mermaid
classDiagram
    class PreferenceSet {
        +String recipientId
        +String tenantId
        +String timezone
        +String locale
        +boolean globalOptOut
        +Instant updatedAt
    }
    class ChannelPreference {
        +String recipientId
        +NotificationCategory category
        +Channel channel
        +PreferenceState state
        +int maxPerHour
        +OverflowAction overflowAction
    }
    class QuietHours {
        +String recipientId
        +LocalTime startLocal
        +LocalTime endLocal
        +Set~DayOfWeek~ days
        +boolean bypassForTransactional
    }
    class RecipientAddress {
        +UUID id
        +String recipientId
        +Channel channel
        +String address
        +String platform
        +boolean verified
        +AddressStatus status
        +Instant lastUsedAt
    }
    class Suppression {
        +UUID id
        +SuppressionScope scope
        +String value
        +DeliveryErrorClass reason
        +Instant createdAt
        +Instant expiresAt
    }
    PreferenceSet "1" *-- "many" ChannelPreference
    PreferenceSet "1" *-- "0..1" QuietHours
    PreferenceSet "1" *-- "many" RecipientAddress
```

### Fields

| Entity | Field | Notes |
|---|---|---|
| `PreferenceSet` | `recipientId` | Primary key; one set per Recipient |
| | `timezone` | IANA zone id (`America/New_York`), never an offset |
| | `locale` | Feeds [Template](../09-template/README.md) resolution |
| | `globalOptOut` | Layer 3; blocks all non-transactional |
| `ChannelPreference` | `(category, channel)` | The grain of the decision |
| | `state` | Tri-state `ENABLED`/`DISABLED`/`UNSET` |
| | `maxPerHour` | Null means use the category default |
| | `overflowAction` | `SUPPRESS` or `DEFER_AND_COLLAPSE` |
| `QuietHours` | `startLocal`, `endLocal` | Local times; may cross midnight |
| | `days` | Weekday subset — "quiet on weekends" is a real request |
| `RecipientAddress` | `platform` | `IOS`, `ANDROID`, `WEB` for push tokens |
| | `verified` | Prerequisite for any delivery |
| | `status` | `ACTIVE`, `BOUNCED`, `UNREGISTERED`, `REVOKED` |
| `Suppression` | `scope` | `ADDRESS`, `RECIPIENT`, `DOMAIN` |
| | `expiresAt` | Null for permanent; set for soft-bounce cooldowns |

`Suppression` is a separate entity from `ChannelPreference` deliberately. Preferences express *what the Recipient wants*; suppressions express *what the system has learned or been legally required to enforce*. Merging them means a UI toggle can accidentally clear a hard-bounce suppression, and it makes "why was this suppressed?" ambiguous between user choice and system enforcement.

`DOMAIN` scope on suppressions handles the case where an entire corporate mail domain rejects a sender — suppressing per address would require thousands of entries and would keep generating bounces in the meantime.

## Code

```java
package com.handbook.events.preference;

public record RoutingDecision(
        String locale,
        List<Channel> candidateChannels,
        Map<Channel, SuppressionReason> suppressions,
        Map<Channel, String> addresses,
        Map<Channel, Instant> sendAfter
) {
    public Optional<SuppressionReason> suppressionFor(Channel c) {
        return Optional.ofNullable(suppressions.get(c));
    }
    public Instant sendAfter(Channel c) {
        return sendAfter.getOrDefault(c, Instant.now());
    }
}
```

Returning one decision object covering every candidate Channel — rather than a boolean per Channel — is what allows [Notification](../08-notification/README.md) creation to write `SUPPRESSED` rows with structured reasons in the same pass as the sendable ones.

```java
@Service
public class PreferenceService {

    private final PreferenceRepository preferences;
    private final SuppressionRepository suppressions;
    private final RateLimiter rateLimiter;
    private final CategoryDefaults defaults;

    @Cacheable(cacheNames = "preferences", key = "#recipientId")
    public PreferenceSnapshot snapshot(String recipientId) {
        return preferences.loadSnapshot(recipientId);   // one round trip, cached
    }

    public RoutingDecision resolve(String recipientId, NotificationCategory category) {
        PreferenceSnapshot p = snapshot(recipientId);
        Instant now = Instant.now();
        var suppressed = new EnumMap<Channel, SuppressionReason>(Channel.class);
        var addresses  = new EnumMap<Channel, String>(Channel.class);
        var sendAfter  = new EnumMap<Channel, Instant>(Channel.class);

        boolean transactional = category == NotificationCategory.TRANSACTIONAL;

        for (Channel channel : Channel.values()) {
            // Layer 3: global opt-out never blocks transactional.
            if (p.globalOptOut() && !transactional) {
                suppressed.put(channel, new SuppressionReason.GlobalUnsubscribe());
                continue;
            }
            // Layers 4-5: tri-state resolved against the current default.
            PreferenceState state = p.stateFor(category, channel);
            boolean allowed = switch (state) {
                case ENABLED  -> true;
                case DISABLED -> transactional;              // transactional overrides
                case UNSET    -> defaults.isOn(category, channel);
            };
            if (!allowed) {
                suppressed.put(channel, new SuppressionReason.ChannelOptedOut(channel));
                continue;
            }
            // Layer 8 (checked early: no address makes the rest moot).
            var address = p.activeAddress(channel);
            if (address.isEmpty()) {
                suppressed.put(channel, new SuppressionReason.NoValidAddress(channel));
                continue;
            }
            // Layer 1: system-enforced suppression outranks everything except nothing.
            if (suppressions.isSuppressed(address.get(), channel)) {
                suppressed.put(channel, new SuppressionReason.NoValidAddress(channel));
                continue;
            }
            // Layer 6: quiet hours defer rather than deny.
            Optional<Instant> deferUntil = transactional
                    ? Optional.empty()
                    : p.quietHours().deferralFor(now, p.timezone());
            // Layer 7: rate limit.
            if (!rateLimiter.tryAcquire(recipientId, channel, category)) {
                if (p.overflowAction(category, channel) == OverflowAction.SUPPRESS) {
                    suppressed.put(channel, new SuppressionReason.RateLimited(
                            p.maxPerHour(category, channel), Duration.ofHours(1)));
                    continue;
                }
                deferUntil = Optional.of(rateLimiter.nextWindowStart(recipientId, channel));
            }
            addresses.put(channel, address.get().value());
            deferUntil.ifPresent(t -> sendAfter.put(channel, jitter(t, recipientId)));
        }
        return new RoutingDecision(p.locale(), List.copyOf(addresses.keySet()),
                                   suppressed, addresses, sendAfter);
    }

    /** Deterministic per-Recipient spread, so a whole timezone does not fire in one second. */
    private static Instant jitter(Instant target, String recipientId) {
        return target.plusSeconds(Math.floorMod(recipientId.hashCode(), 900));
    }
}
```

The `transactional` variable threading through every layer is the compliance logic made explicit. It is deliberately not hidden behind a helper, because a reviewer needs to see exactly which layers a transactional Notification bypasses.

```java
/** Handles the midnight-crossing case the naive BETWEEN comparison gets wrong. */
public Optional<Instant> deferralFor(Instant now, ZoneId tz) {
    LocalTime local = now.atZone(tz).toLocalTime();
    boolean crossesMidnight = endLocal.isBefore(startLocal);
    boolean inside = crossesMidnight
            ? !local.isBefore(startLocal) || local.isBefore(endLocal)
            : !local.isBefore(startLocal) && local.isBefore(endLocal);
    if (!inside) return Optional.empty();
    ZonedDateTime resume = now.atZone(tz).with(endLocal);
    if (!resume.toInstant().isAfter(now)) resume = resume.plusDays(1);
    return Optional.of(resume.toInstant());
}
```

## Database

```sql
CREATE TABLE preference_sets (
    recipient_id   VARCHAR(128) PRIMARY KEY,
    tenant_id      VARCHAR(128),
    timezone       VARCHAR(64) NOT NULL DEFAULT 'UTC',
    locale         VARCHAR(16) NOT NULL DEFAULT 'en',
    global_opt_out BOOLEAN NOT NULL DEFAULT FALSE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE channel_preferences (
    recipient_id    VARCHAR(128) NOT NULL REFERENCES preference_sets(recipient_id) ON DELETE CASCADE,
    category        VARCHAR(32) NOT NULL,
    channel         VARCHAR(32) NOT NULL REFERENCES channels(channel),
    state           VARCHAR(16) NOT NULL DEFAULT 'UNSET'
                        CHECK (state IN ('ENABLED','DISABLED','UNSET')),
    max_per_hour    INT,
    overflow_action VARCHAR(24) NOT NULL DEFAULT 'SUPPRESS'
                        CHECK (overflow_action IN ('SUPPRESS','DEFER_AND_COLLAPSE')),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (recipient_id, category, channel)
);

CREATE TABLE quiet_hours (
    recipient_id  VARCHAR(128) PRIMARY KEY REFERENCES preference_sets(recipient_id) ON DELETE CASCADE,
    start_local   TIME NOT NULL,
    end_local     TIME NOT NULL,
    days          INT[] NOT NULL DEFAULT '{1,2,3,4,5,6,7}',
    bypass_for_transactional BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE recipient_addresses (
    id            UUID PRIMARY KEY,
    recipient_id  VARCHAR(128) NOT NULL REFERENCES preference_sets(recipient_id) ON DELETE CASCADE,
    channel       VARCHAR(32) NOT NULL REFERENCES channels(channel),
    address       TEXT NOT NULL,
    platform      VARCHAR(16),
    verified      BOOLEAN NOT NULL DEFAULT FALSE,
    status        VARCHAR(24) NOT NULL DEFAULT 'ACTIVE'
                      CHECK (status IN ('ACTIVE','BOUNCED','UNREGISTERED','REVOKED')),
    last_used_at  TIMESTAMPTZ,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (recipient_id, channel, address)
);

-- Only ACTIVE + verified addresses are ever selected.
CREATE INDEX idx_addresses_active ON recipient_addresses (recipient_id, channel)
    WHERE status = 'ACTIVE' AND verified;

-- System-enforced suppression, separate from user preference.
CREATE TABLE suppressions (
    id         UUID PRIMARY KEY,
    scope      VARCHAR(16) NOT NULL CHECK (scope IN ('ADDRESS','RECIPIENT','DOMAIN')),
    value      TEXT NOT NULL,
    channel    VARCHAR(32) REFERENCES channels(channel),
    reason     delivery_error_class NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ,
    UNIQUE (scope, value, channel)
);

CREATE INDEX idx_suppressions_lookup ON suppressions (value, channel)
    WHERE expires_at IS NULL OR expires_at > now();

-- Append-only consent audit. Required to prove opt-in during a dispute.
CREATE TABLE preference_audit (
    id           BIGSERIAL PRIMARY KEY,
    recipient_id VARCHAR(128) NOT NULL,
    category     VARCHAR(32),
    channel      VARCHAR(32),
    old_state    VARCHAR(16),
    new_state    VARCHAR(16),
    changed_by   VARCHAR(128) NOT NULL,
    source_ip    INET,
    changed_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_pref_audit_recipient ON preference_audit (recipient_id, changed_at DESC);
```

Three schema decisions carry weight. `ON DELETE CASCADE` is correct throughout because these tables are one aggregate rooted at `preference_sets`; deleting a Recipient's preferences should remove their channel rows and quiet hours. `suppressions` deliberately has no FK to `preference_sets` — a hard bounce must be recordable for an address that has no Recipient record, which happens with `DOMAIN` scope and with addresses removed after the bounce. And `preference_audit` uses `BIGSERIAL` rather than UUID because it is append-only, never referenced by other tables, and benefits from insert locality.

The preference read is the hottest query in a notification system: one lookup per Recipient per candidate Notification. Loading it as a single cached snapshot per Recipient, rather than four separate queries in the send loop, is the difference between a working system and one that saturates its database at moderate volume. Cache invalidation on preference write is covered in [Part III](../../part-3-architecture/09-caching/README.md).

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Preference state | Boolean `enabled` | Tri-state with `UNSET` | Tri-state — default changes must not override explicit choices |
| Grain | Per Channel | Per (category, Channel) | Per pair; "push yes for social, no for marketing" is the normal ask |
| Transactional messages | Preference-controlled | Bypass preferences | Bypass — a Recipient cannot opt out of a password reset |
| Quiet hours storage | UTC offset | Local time + IANA zone | Local + zone; offsets break at DST |
| Quiet hours effect | Suppress | Defer | Defer, with per-Recipient jitter |
| Rate limit overflow | Always suppress | Suppress or defer-and-collapse, per category | Per category — a suppressed build failure is a bug, a suppressed like is not |
| Suppression list | Same table as preferences | Separate entity | Separate — user choice and system enforcement must not overwrite each other |
| Push tokens | One column | Separate multi-row entity | Multi-row; users have several devices |
| Address verification | Implicit | Explicit `verified` flag | Explicit — otherwise the system is a spam relay |
| Preference read | Query per send | Cached per-Recipient snapshot | Cached; this is the hottest read in the system |
| Consent history | Current state only | Append-only audit table | Audit table — consent must be provable |

## Interview Angle

- Preference is the most frequently skipped entity in notification-system designs and the most valuable to raise unprompted, because it is where product, legal, and engineering constraints intersect.
- The tri-state argument is a genuinely differentiating point. Most candidates propose a boolean; explaining the default-change scenario shows the data model was reasoned about over time, not at one instant.
- Expect "should transactional messages respect preferences?" The answer is no, with the compliance justification — and the inverse trap, a single opt-out list that kills password resets, is worth naming.
- Quiet hours invite two specific bugs interviewers probe for: DST-unsafe storage and the midnight-crossing comparison. Naming both is cheap credibility.
- The jitter point ("otherwise every deferred Notification in a timezone fires at 07:00:00") signals operational experience more than any architectural statement.
- Closing the loop from `HARD_BOUNCE` back into suppression demonstrates thinking about the system's health over months, and connects this chapter to [Delivery Attempt](../07-delivery-attempt/README.md).

## Key Takeaways

- Preference resolution is a layered stack — global suppression, tenant, Recipient opt-out, category, Channel, quiet hours, rate limit, address validity — where deny wins and specificity never re-enables a broader denial.
- Use tri-state (`ENABLED`/`DISABLED`/`UNSET`), not a boolean, so default changes respect explicit user choices.
- `TRANSACTIONAL` Notifications bypass preferences, quiet hours, and rate limits; conflating them with marketing opt-outs is both a product and a compliance failure.
- Quiet hours defer rather than suppress, are stored as local time plus an IANA zone, and need per-Recipient jitter on resumption.
- System-enforced suppressions are a separate entity from user preferences, fed by permanent [Delivery Attempt](../07-delivery-attempt/README.md) failures — this protects sender reputation.
- Addresses are multi-row per Channel with an explicit `verified` flag; a single push-token column silently notifies only the newest device.
- Preference is the hottest read in the system: load it as one cached snapshot per Recipient, and audit every change for provable consent.
- Next: [Dead Letter](../11-dead-letter/README.md) handles what happens when delivery is permitted but never succeeds.
