# Caching

> Which lookups on the routing hot path can be cached, and what is the cost of serving one stale Preference?

**Depends on:** [Template](../../part-2-domain-model/09-template/README.md), [Preference](../../part-2-domain-model/10-preference/README.md), [Subscription](../../part-2-domain-model/04-subscription/README.md), [API Design](../07-api-design/README.md), [Layered Architecture](../01-layered-architecture/README.md)
**Used by:** [Background Workers and Scaling](../10-background-workers-and-scaling/README.md), [Generic Notification Engine](../../part-6-case-studies/12-generic-notification-engine/README.md)

## Core Idea

Routing performs the same three lookups for every single Delivery — Subscriptions on the Topic, the Recipient's Preference, the Template for the chosen Channel — against data that changes orders of magnitude less often than it is read. Caching these is not an optimisation; without it, a fan-out to 50 000 Recipients issues 100 000 queries. But one of the three has a *correctness* cost when stale: serving a cached Preference after an opt-out sends a Notification the Recipient legally asked not to receive.

## Concept

### Read:write ratios decide the strategy

```mermaid
flowchart LR
    E[Event] --> R[Routing]
    R -->|"per Event"| S["Subscription list<br/>read: very high<br/>write: rare"]
    R -->|"per Recipient"| P["Preference<br/>read: very high<br/>write: occasional,<br/>correctness-sensitive"]
    R -->|"per Notification"| T["Template<br/>read: very high<br/>write: rare,<br/>versioned"]
    R --> RL["Throttle counters<br/>read+write: very high<br/>(not a cache — source of truth)"]
```

| Data | Reads per Event | Write frequency | Staleness cost | Strategy |
|---|---|---|---|---|
| Topic → Subscriptions | 1 (× fan-out expansion) | Minutes to days | New Subscriber misses a few Events | Local in-process cache, 30-60 s TTL |
| Preference | 1 per Recipient | Hours, user-initiated | **Sends a suppressed Notification** | Two-tier with explicit invalidation, short TTL |
| Template (by key + version) | 1 per Notification | Days, deploy-cadence | Renders an old body | Immutable per version — cache forever |
| Recipient contact address | 1 per Delivery | Occasional | Sends to a stale address | Two-tier, invalidate on change |
| Routing rules | 1 per Event | Product cadence | Wrong Channel set briefly | Local cache, 30 s TTL |

The asymmetry is the whole chapter. Templates are *immutable when versioned*, so they need no invalidation at all. Preferences are mutable and legally significant, so they need invalidation that is not merely a TTL.

### Version the Template, never mutate it

A Template identified by `(key, version)` where the row is never updated in place converts a cache-invalidation problem into a cache-key problem. Editing a Template creates version N+1; a Notification records the version it rendered from; the cache entry for version N is valid forever because version N cannot change.

This buys three things beyond cache simplicity: an audit trail of exactly what text a Recipient received, safe rollback by pointing the active pointer back to N, and the ability to re-render a historical Notification identically. A system that mutates Template rows in place can do none of these, and it must invalidate caches across every worker on every edit.

The only mutable thing is a small pointer: `template_key → active_version`. That pointer is tiny, read constantly, and cheap to cache with a short TTL, because being 30 seconds late to a Template change is harmless.

### Preference is the correctness-sensitive one

An opt-out must take effect promptly. "Prompt" is a product decision, but the engineering positions are clear:

- **TTL alone is not sufficient** for a marketing opt-out. A 5-minute TTL means up to 5 minutes of Notifications the Recipient has already refused, which is both a trust failure and, in some jurisdictions, a compliance failure.
- **Write-through plus invalidation broadcast** is the correct shape: the preference write updates the database, then the cache, then publishes a `preference.changed` Event that every routing worker consumes to evict its local entry.
- **Short local TTL as a backstop.** The invalidation broadcast can be missed (worker starting up, transient Redis outage), so local entries still expire — 30 seconds, not 30 minutes.
- **Bypass the cache for critical categories.** A fraud alert reads Preference directly; the volume is negligible and the cost of being wrong is high.

```mermaid
sequenceDiagram
    participant U as Recipient
    participant API
    participant DB as PostgreSQL
    participant RD as Redis (L2)
    participant W1 as Routing worker 1 (L1)
    participant W2 as Routing worker 2 (L1)
    U->>API: PUT /preferences {marketing: off}
    API->>DB: UPDATE preferences
    API->>RD: SET pref:c-88 (new value)
    API->>RD: PUBLISH pref-invalidate c-88
    RD-->>W1: invalidate c-88
    RD-->>W2: invalidate c-88
    W1->>W1: evict local entry
    W2->>W2: evict local entry
    Note over W1,W2: next read repopulates from Redis
```

Note the ordering: database first, then Redis, then broadcast. Writing the cache before the database creates a window where a crash leaves the cache ahead of the truth — and for an opt-out, "cache ahead of truth" happens to fail safe, but for an opt-*in* it means silently dropping wanted Notifications. Database-first is unconditionally correct.

### Two-tier structure

- **L1, in-process** (Caffeine): nanosecond reads, no network, per-worker. Bounded by size and a short TTL. Absorbs the extreme repetition inside a single fan-out batch, where the same Template is read 50 000 times.
- **L2, shared** (Redis): microsecond reads, shared across workers, survives worker restarts, holds the larger Preference working set.
- **L3, the database**, is the source of truth and should see only cold misses.

The negative-cache case matters here: a Recipient with no explicit Preference row is common, and without caching the absence, every Event for that Recipient produces a database miss. Cache the default explicitly, with a shorter TTL than a positive entry, because the transition from absent to present is the interesting one.

### What must never be cached

- **Throttle counters.** They are mutable shared state, not cached reads; the Redis entry *is* the source of truth ([Rate Limiting and Throttling](../08-rate-limiting-and-throttling/README.md)).
- **[Deduplication](../07-api-design/README.md) keys.** An idempotency check served from a stale local cache produces duplicate Notifications. It must be a strongly-consistent read against a store with a unique constraint.
- **Delivery Attempt status.** Written far more often than read, and a stale status causes double-sends.
- **Circuit breaker state**, if it is per-process. It should be per-process by design; a shared, cached breaker state introduces coordination for no benefit.

### Stampede protection

Two failure patterns that appear specifically at fan-out scale:

- **Thundering herd on expiry.** 200 workers miss the same Template key at the same instant and all query the database. Fixed by per-key single-flight locking (one loader per key per process) plus TTL jitter (`ttl ± 10%`).
- **Cold-start stampede after a deploy.** Every worker starts with an empty L1 at once. Fixed by L2 surviving the deploy, plus warming the small hot sets — active Templates and routing rules — on startup before the worker begins claiming work.

## Model / Design

### Cache key design

```
sub:{topic}:v{registryVersion}       → List<Subscription>
pref:{recipientId}                   → Preference (or NEGATIVE marker)
tmpl:{key}:{version}:{channel}       → CompiledTemplate   (immutable, no TTL)
tmpl-active:{key}                    → int version        (30 s TTL)
rule:{eventType}:{urgency}           → RoutingRule        (30 s TTL)
addr:{recipientId}:{channel}         → verified address
```

`sub:{topic}:v{registryVersion}` uses a monotonic registry version rather than invalidation: bumping a single counter when any Subscription changes invalidates every Subscription cache entry atomically and without a broadcast. This is cheaper than per-topic invalidation and appropriate because Subscription changes are rare and a global refresh costs little.

## Code

```java
@Configuration
public class CacheConfig {

    @Bean
    Cache<UUID, Preference> preferenceL1() {
        return Caffeine.newBuilder()
                .maximumSize(200_000)
                .expireAfterWrite(Duration.ofSeconds(30))    // backstop only
                .recordStats()
                .build();
    }

    @Bean
    Cache<String, CompiledTemplate> templateL1() {
        return Caffeine.newBuilder()
                .maximumSize(5_000)
                .build();                                     // immutable keys: no expiry
    }
}
```

```java
@Service
public class PreferenceService {

    private final Cache<UUID, Preference> l1;
    private final StringRedisTemplate l2;
    private final PreferenceRepository repo;
    private final ObjectMapper json;

    /** Hot path: L1 → L2 → DB, with the absence of a row cached as a default. */
    public Preference forRecipient(UUID recipientId) {
        return l1.get(recipientId, id -> fromL2OrDb(id));
    }

    /** Critical Notifications bypass every cache. */
    public Preference forRecipientAuthoritative(UUID recipientId) {
        Preference fresh = repo.find(recipientId).orElseGet(Preference::defaults);
        l1.put(recipientId, fresh);
        return fresh;
    }

    private Preference fromL2OrDb(UUID id) {
        String cached = l2.opsForValue().get("pref:" + id);
        if (cached != null) {
            return read(cached);
        }
        Preference p = repo.find(id).orElseGet(Preference::defaults);
        l2.opsForValue().set("pref:" + id, write(p), jitter(Duration.ofMinutes(10)));
        return p;
    }

    @Transactional
    public void update(UUID recipientId, PreferenceUpdate update) {
        repo.save(recipientId, update);                       // 1. source of truth
        l2.delete("pref:" + recipientId);                     // 2. shared tier
        l2.convertAndSend("pref-invalidate", recipientId.toString()); // 3. fan out eviction
    }
}

@Component
class PreferenceInvalidationListener implements MessageListener {
    private final Cache<UUID, Preference> l1;

    @Override
    public void onMessage(Message message, byte[] pattern) {
        l1.invalidate(UUID.fromString(new String(message.getBody())));
    }
}
```

`l2.delete` rather than `l2.set(newValue)` is deliberate: deleting and letting the next read repopulate from the database avoids a lost-update race between two concurrent preference writes, at the cost of one extra database read.

Template resolution, exploiting immutability:

```java
@Service
public class TemplateResolver {

    private final Cache<String, CompiledTemplate> l1;
    private final TemplateRepository repo;
    private final ActiveVersionResolver active;   // 30 s TTL cache over template_key → version

    public CompiledTemplate resolve(String templateKey, ChannelType channel, Integer pinnedVersion) {
        int version = pinnedVersion != null ? pinnedVersion : active.versionOf(templateKey);
        String key = "tmpl:%s:%d:%s".formatted(templateKey, version, channel);
        return l1.get(key, k -> repo.load(templateKey, version, channel)
                .map(CompiledTemplate::compile)
                .orElseThrow(() -> new TemplateNotFoundException(templateKey, version, channel)));
    }
}
```

`pinnedVersion` is what makes retries and re-renders reproducible: a Delivery Attempt retried three days later renders the version recorded on the Notification, not today's.

## Database

```sql
CREATE TABLE templates (
    id           UUID PRIMARY KEY,
    template_key VARCHAR(128) NOT NULL,
    version      INT NOT NULL,
    channel      VARCHAR(32) NOT NULL,
    locale       VARCHAR(16) NOT NULL DEFAULT 'en',
    subject      TEXT,
    body         TEXT NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (template_key, version, channel, locale)
);

-- Immutability enforced, not merely documented.
CREATE RULE templates_no_update AS ON UPDATE TO templates DO INSTEAD NOTHING;

CREATE TABLE template_active_versions (
    template_key VARCHAR(128) PRIMARY KEY,
    version      INT NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by   VARCHAR(128)
);

CREATE TABLE preferences (
    recipient_id UUID PRIMARY KEY,
    settings     JSONB NOT NULL,          -- per-category, per-channel flags
    quiet_start  TIME,
    quiet_end    TIME,
    timezone     VARCHAR(64) NOT NULL DEFAULT 'UTC',
    version      INT NOT NULL DEFAULT 0,  -- optimistic locking
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Audit: preference changes are disputed often enough to need history.
CREATE TABLE preference_history (
    id           BIGSERIAL PRIMARY KEY,
    recipient_id UUID NOT NULL,
    settings     JSONB NOT NULL,
    changed_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    changed_by   VARCHAR(128),
    source       VARCHAR(32) NOT NULL      -- USER | ADMIN | UNSUBSCRIBE_LINK | IMPORT
);

-- The Notification records what it rendered from, enabling identical re-render.
ALTER TABLE notifications
    ADD COLUMN template_key     VARCHAR(128),
    ADD COLUMN template_version INT;
```

`CREATE RULE templates_no_update` is blunt but effective: it makes the immutability assumption that the entire caching strategy rests on impossible to violate by accident. `preference_history` with a `source` column exists because "I never unsubscribed" is a support ticket that needs an answer.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Preference freshness | TTL only | Write-through + invalidation broadcast + short TTL | Invalidation; a stale opt-out is a compliance issue, not a performance one |
| Template mutability | Mutate rows | Version immutably | Version — removes invalidation entirely and enables audit and rollback |
| Cache tiers | Redis only | L1 in-process + L2 Redis | Both; L1 absorbs intra-batch repetition that would otherwise be 50 000 network calls |
| Invalidation on write | Overwrite cache value | Delete key | Delete; avoids lost-update races between concurrent writers |
| Missing Preference row | Query every time | Cache the default as a negative entry | Cache it, with a shorter TTL than positive entries |
| Critical Notifications | Use the cache | Read authoritatively | Bypass cache; volume is negligible, cost of error is not |
| Subscription list | Per-topic invalidation | Global registry-version counter in the key | Version counter — atomic, broadcast-free, and Subscription churn is low |

## Interview Angle

- The high-signal answer separates the two categories immediately: Templates are versioned and immutable so caching is trivial; Preferences are mutable and correctness-sensitive so caching needs explicit invalidation. Treating both as "cache with a TTL" misses the only interesting part.
- Expect "the user unsubscribes and immediately receives another marketing email — why?" The answer is a cached Preference with TTL-only invalidation, and the fix is write-through plus a pub-sub eviction broadcast plus a short backstop TTL.
- Naming what must *not* be cached (idempotency keys, throttle counters, delivery status) is as valuable as naming what should. Candidates who propose caching dedup lookups have introduced duplicate Notifications.
- Stampede protection — single-flight loading plus TTL jitter — is worth one sentence; at fan-out scale, synchronised expiry is a real database outage cause.
- Recording `template_version` on the Notification demonstrates thinking about retries and audit: a Delivery retried after a Template edit must render the original.

## Key Takeaways

- Routing's three hot lookups are Subscriptions, Preference, and Template; caching them is structural, not optional, because fan-out multiplies every uncached read.
- Version Templates immutably — cache invalidation disappears and audit, rollback, and identical re-render come free.
- Preference caching needs database-first writes, key deletion, an invalidation broadcast, and a short backstop TTL; critical Notifications bypass the cache entirely.
- Two tiers: in-process L1 for intra-batch repetition, shared L2 for cross-worker reuse and restart survival.
- Never cache deduplication keys, throttle counters, or Delivery Attempt status — all three cause duplicate Notifications when stale.
- Jitter TTLs and single-flight loads; synchronised expiry across a worker fleet is a self-inflicted database incident.
