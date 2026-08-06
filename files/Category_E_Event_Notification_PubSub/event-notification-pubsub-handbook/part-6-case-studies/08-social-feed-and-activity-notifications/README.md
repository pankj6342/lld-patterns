# Social Feed and Activity Notifications

> One `post_liked` Event has to become a feed entry for thousands of followers and a single collapsed Notification saying "Alice and 12 others liked your post" — two completely different Fan-out shapes from the same fact.

**Depends on:** [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md), [Event](../../part-2-domain-model/02-event/README.md), [Notification](../../part-2-domain-model/08-notification/README.md), [Subscription](../../part-2-domain-model/04-subscription/README.md), [Rate Limiting and Throttling](../../part-3-architecture/08-rate-limiting-and-throttling/README.md), [Event-Driven Architecture and CQRS](../../part-3-architecture/05-event-driven-architecture-and-cqrs/README.md), [Distributed Event Bus](../07-distributed-event-bus/README.md)
**Used by:** [Generic Notification Engine](../12-generic-notification-engine/README.md)

## Core Idea

A social product derives two different artifacts from one activity Event stream, and conflating them is the root of most bad designs in this space. The **feed** answers "what did the people I follow do?" — wide Fan-out, low value per entry, aggressively trimmable. The **activity Notification inbox** answers "what happened to my content?" — Fan-out of exactly one, high value per entry, and it must be *collapsed* because a hundred separate "X liked your post" Notifications is a product defect. Different Fan-out width, different retention, different write path.

## Concept

### Requirements

| # | Requirement |
|---|---|
| F1 | `post_created`, `post_liked`, `comment_added`, `user_followed` Events are published once and consumed by multiple Subscribers |
| F2 | A follower's home feed shows recent activity from followed accounts, paginated stably |
| F3 | A content owner's Notification inbox shows activity on their content, collapsed by object and type |
| F4 | Collapsed Notifications render as "Alice and 12 others liked your post" with a live actor count |
| F5 | Unread count is available in O(1) for the badge; marking read is idempotent |
| F6 | Push Notification for the first actor on an object; suppressed for subsequent actors within a window |
| F7 | Dormant Recipients receive an email digest instead of per-Event pushes |
| F8 | Unfollow, block, and content deletion remove or hide already-materialised entries |

Non-functional: 200 000 activity Events/s at peak, feed read p99 under 80 ms, follower counts spanning 0 to 80 million, unread badge read p99 under 10 ms, feed retention 30 days or 5 000 entries per Recipient.

### Two consumers, one Topic

```mermaid
flowchart TD
    APP[Application services] -->|outbox| BUS[(Topic: social.activity<br/>partitioned by actor_id)]
    BUS --> CG1["Consumer group: feed-fanout"]
    BUS --> CG2["Consumer group: activity-notifications"]
    BUS --> CG3["Consumer group: counters + analytics"]
    CG1 --> EXP[Expansion: follower slices]
    EXP --> MAT[Materialiser pool]
    MAT --> FEED[(feed_entries)]
    CG2 --> AGG[Aggregator: collapse by aggregation key]
    AGG --> NG[(notification_groups)]
    NG --> PUSHD[Push dispatcher]
    NG --> DIG[Digest scheduler]
    PUSHD --> IAPP[In-App / Push Channel]
    DIG --> EMAIL[Email Channel]
```

Three consumer groups on one Topic is the payoff of the [consumer-group Fan-out](../07-distributed-event-bus/README.md) model: adding the digest feature later costs one more group, not a change to the Publisher. Partitioning by `actor_id` gives per-actor Ordering, which is what makes "like then unlike" resolve deterministically.

### Feed: fan-out-on-write with a hot-author escape hatch

The [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md) chapter established the general rule; here it is instantiated with concrete thresholds.

Ordinary author, 400 followers: expansion emits one chunk, the materialiser writes 400 narrow rows, done in tens of milliseconds. Celebrity, 80 million followers: fan-out-on-write is 80 million rows per post, and worse, it monopolises the materialiser pool and delays every ordinary author's Event behind it.

The policy switch sits on the author, not the Event:

```mermaid
flowchart TD
    E["post_created by author A"] --> C{"follower_count > 100k?"}
    C -->|no| W["Fan-out-on-write:<br/>chunked inserts into feed_entries"]
    C -->|yes| H["Hot author:<br/>store activity row only"]
    W --> R["Feed read = single range scan on feed_entries"]
    H --> R2["Feed read = merge(feed_entries, live query on hot authors I follow)"]
    R --> OUT[Feed page]
    R2 --> OUT
```

The merge stays bounded because the number of hot authors any one user follows is small — a user following 2 000 accounts typically follows fewer than 30 above the threshold. The read becomes one indexed scan plus one `topic = ANY(:hotAuthors)` query, merged by `seq` in the application.

Two further reductions, both worth more than any micro-optimisation of the insert path:

- **Activity gating.** Skip materialisation for Recipients with no session in 30 days; rebuild lazily on next login from the hot-author path plus a bounded backfill. On a consumer product with a long dormant tail this typically removes the majority of Fan-out writes.
- **Trimming.** A background job keeps the newest 5 000 entries per Recipient. Nobody reads page 200, and unbounded growth in the widest table in the system is the dominant storage cost.

### Notifications: collapse before Delivery

The activity Notification path has Fan-out width one — the content owner — so the expensive part is not multiplication, it is *suppression*. The mechanism is an **aggregation key** that identifies the collapsed unit:

```
aggregation_key = (recipient_id, event_type, object_type, object_id, window_bucket)
```

A `post_liked` Event does not insert a Notification. It upserts a `notification_group` on that key, incrementing `actor_count` and appending the actor to a bounded sample list. Rendering reads the group and the sample, producing "Alice and 12 others liked your post" — actor names from the sample, the rest from the counter.

```mermaid
stateDiagram-v2
    [*] --> OPEN : first actor - group created, push sent
    OPEN --> OPEN : more actors - counter++, no push
    OPEN --> RE_NOTIFIABLE : cooldown elapsed
    RE_NOTIFIABLE --> OPEN : next actor - counter++, push re-sent
    OPEN --> CLOSED : window bucket rolls over
    CLOSED --> [*] : archived or trimmed
    OPEN --> READ : recipient opens inbox
    READ --> OPEN : new actor after read - counter++, push sent
```

Three rules make this behave like a real product rather than a counter:

1. **Push on the first actor, then suppress** for a cooldown (typically 1 hour per group). This is per-group [rate limiting](../../part-3-architecture/08-rate-limiting-and-throttling/README.md), not per-Recipient — a user with three popular posts should get three pushes, not one.
2. **Reading resets notifiability.** After the Recipient has seen the group, the next new actor is worth a push again. Without this rule, a post that trends for a day produces exactly one push.
3. **The window bucket bounds the group's lifetime.** A daily bucket means "12 others" resets each day rather than accumulating into "8 431 others," which reads as spam rather than signal.

Notably, `user_followed` uses a coarser aggregation key with no `object_id` (`(recipient, followed, -, -)`) because the collapsed unit is "you have 5 new followers," while `comment_added` deliberately does *not* collapse actor text — the comment body is the content, so the group holds at most a small number and then renders "and 12 more comments."

### Read and unread state

Two mechanisms, needed for two different questions.

The **badge count** must be O(1). A per-Recipient counter row, incremented when a group transitions to unread and reset on "mark all read," gives that. Recomputing it with `SELECT count(*) WHERE read_at IS NULL` at every app open is the single most common performance mistake in Notification inboxes.

Per-item read state needs `read_at` on the group, because the inbox renders individual items as read or unread and because reading resets notifiability per group.

The feed uses neither. It uses a **read watermark** — the highest `seq` the Recipient has scrolled past — because feed entries are not individually acknowledged and a watermark is one row per Recipient instead of one column write per entry. "12 new posts" is `count(seq > watermark)`, bounded by the trim limit.

Marking read must be idempotent, since the client retries on flaky mobile networks:

```sql
UPDATE notification_groups
   SET read_at = COALESCE(read_at, now())      -- second call is a no-op
 WHERE recipient_id = :me AND id = ANY(:ids) AND read_at IS NULL;
```

The `COALESCE` plus the `read_at IS NULL` guard means the first write wins and the counter decrement happens exactly once — the version-guard form of [Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) applied to a user action rather than an Event.

### Happy path

```mermaid
sequenceDiagram
    participant U as User Alice
    participant API as Social API
    participant OB as Outbox
    participant BUS as Topic social.activity
    participant AGG as Aggregator (group: activity-notifications)
    participant DB as notification_groups
    participant PD as Push dispatcher
    participant BOB as Recipient Bob

    U->>API: POST /posts/778/likes
    API->>API: insert like row + outbox row (one transaction)
    OB->>BUS: publish post_liked{eventId, actor=alice, object=post:778, owner=bob}
    BUS->>AGG: deliver (partition by actor_id)
    AGG->>DB: upsert group (bob, LIKE, post, 778, 2026-08-05)<br/>actor_count++, sample append
    DB-->>AGG: actor_count=1, notifiable=true
    AGG->>PD: enqueue push for group
    PD->>BOB: "Alice liked your post"
    Note over AGG,DB: 12 more likes in the next 10 minutes
    AGG->>DB: upsert x12 - actor_count=13, notifiable=false
    Note over BOB: inbox shows "Alice and 12 others liked your post"<br/>no further push
```

The Publisher writes the like row and the outbox row in one transaction ([Saga and Outbox](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)), so the Event cannot exist without the like or vice versa. Everything downstream is at-least-once, and the upsert is what makes redelivery harmless — with one caveat handled below.

### Failure paths

The counter is the fragile part, because `actor_count++` is *not* idempotent under redelivery. A duplicate `post_liked` Delivery would inflate the count. The fix is that the sample list doubles as a Deduplication set for small groups, and for large groups the count is derived from the actor set's cardinality rather than an unconditional increment:

```mermaid
sequenceDiagram
    participant BUS as Topic
    participant AGG as Aggregator
    participant DB as PostgreSQL
    BUS->>AGG: post_liked eventId=E9 actor=carol
    AGG->>DB: INSERT group_actors(group_id, actor_id) ON CONFLICT DO NOTHING
    DB-->>AGG: 1 row inserted
    AGG->>DB: UPDATE groups SET actor_count = actor_count + 1
    AGG->>BUS: ack
    Note over BUS: broker redelivers E9 (ack lost)
    BUS->>AGG: post_liked eventId=E9 actor=carol
    AGG->>DB: INSERT group_actors ON CONFLICT DO NOTHING
    DB-->>AGG: 0 rows inserted
    AGG->>AGG: no increment - duplicate absorbed
    AGG->>BUS: ack
```

The `(group_id, actor_id)` unique constraint is the idempotency key, and it is a *business* key rather than an `eventId` key — which is what makes it also handle the genuinely distinct case of Carol liking, unliking, and re-liking within the window. That is stronger than an `eventId` dedup table would be, and it needs no retention policy.

Other failures and their designed responses:

- **Fan-out worker dies at follower 3 000 000 of 8 000 000.** Chunks are independent work units with `ON CONFLICT DO NOTHING` inserts and per-chunk checkpoints, so the crashed chunk is redelivered and re-run harmlessly. Partial Fan-out is a normal state, not an error.
- **Unfollow after materialisation.** Deleting the follower's already-written entries is O(entries) and racy. The correct answer is a read-time filter joined against the current follow edge, plus a lazy purge job — reads already touch the follow set for the hot-author merge, so the filter is nearly free.
- **Post deleted.** Same shape: soft-delete the activity row and filter at read time. Chasing 8 million feed rows to delete them synchronously is a write storm triggered by a single user action.
- **Push provider down.** The push dispatcher is a separate worker pool behind a [circuit breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md); the Notification group is already durable in PostgreSQL, so the in-app inbox is correct even while push Delivery is failing. Exhausted retries go to the [DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), and — importantly — the DLQ entry is the push Delivery, never the Notification itself.
- **Aggregator lag spike from a viral post.** Lag is per-partition; a single viral object concentrates on one partition because it maps to one owner. Sub-partitioning by `object_id` for the notification group specifically (rather than `actor_id`) spreads it, at the cost of losing global per-actor Ordering, which the aggregator does not need.

### APIs

| Endpoint | Behaviour |
|---|---|
| `GET /v1/feed?cursor=<seq>&limit=50` | Cursor pagination on the monotonic `seq`; response includes `nextCursor` and merged hot-author entries. Never offset pagination — offsets shift as new Events arrive |
| `GET /v1/notifications?cursor=&filter=unread` | Returns collapsed groups with `actorCount`, `actorSample`, `readAt` |
| `GET /v1/notifications/unread-count` | Reads the counter row; cached in Redis with a 5-second TTL per [Caching](../../part-3-architecture/09-caching/README.md) |
| `POST /v1/notifications/read` | Body `{ids:[...]}` or `{beforeSeq}`; idempotent, returns the new unread count |
| `POST /v1/feed/read-watermark` | Body `{seq}`; monotonic — a lower value is ignored, not applied |
| `PUT /v1/preferences/notifications` | Per-`event_type`, per-Channel [Preference](../../part-2-domain-model/10-preference/README.md), including digest cadence |

## Model / Design

```mermaid
classDiagram
    class ActivityEvent {
        +UUID eventId
        +String type
        +UUID actorId
        +String objectType
        +UUID objectId
        +UUID ownerId
        +long seq
        +Instant occurredAt
    }
    class FeedEntry {
        +UUID recipientId
        +UUID activityId
        +long seq
    }
    class NotificationGroup {
        +UUID id
        +UUID recipientId
        +String eventType
        +UUID objectId
        +LocalDate windowBucket
        +int actorCount
        +Instant lastPushedAt
        +Instant readAt
        +boolean isNotifiable(Duration cooldown)
    }
    class AggregationKey {
        +UUID recipientId
        +String eventType
        +String objectType
        +UUID objectId
        +LocalDate windowBucket
    }
    class FeedFanoutService {
        +expand(ActivityEvent)
        +materialise(FanoutChunk)
    }
    class NotificationAggregator {
        +absorb(ActivityEvent) AbsorbResult
    }
    class DigestScheduler {
        +buildDigest(UUID recipientId, Duration period) Notification
    }
    ActivityEvent --> FeedEntry : materialised into
    ActivityEvent --> NotificationGroup : absorbed into
    AggregationKey --> NotificationGroup : identifies
    NotificationAggregator --> NotificationGroup
    FeedFanoutService --> FeedEntry
    DigestScheduler --> NotificationGroup : reads unread
```

Concurrency: the aggregator's upsert is a single atomic statement, so two workers processing two likes on the same object never lose a count. The `seq` used for feed ordering is a per-Recipient monotonic value derived from a global `BIGSERIAL` on the activity row, not from a wall clock — wall-clock ordering across producers is unreliable for exactly the reasons in [Clock Drift and Event Ordering](../../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md), and a cursor over a non-monotonic column silently skips or repeats entries.

## Code

```java
package com.handbook.events.social;

public record AggregationKey(UUID recipientId, String eventType,
                             String objectType, UUID objectId, LocalDate windowBucket) {
    public static AggregationKey from(ActivityEvent e, ZoneId zone) {
        // follows collapse per-recipient; content activity collapses per-object
        return e.type().equals("user_followed")
                ? new AggregationKey(e.ownerId(), e.type(), "user", e.ownerId(), bucket(e, zone))
                : new AggregationKey(e.ownerId(), e.type(), e.objectType(), e.objectId(), bucket(e, zone));
    }
    private static LocalDate bucket(ActivityEvent e, ZoneId zone) {
        return LocalDate.ofInstant(e.occurredAt(), zone);
    }
}
```

The aggregator, where Deduplication and counting are one operation:

```java
@Service
public class NotificationAggregator {

    private static final Duration PUSH_COOLDOWN = Duration.ofHours(1);

    private final NotificationGroupRepository groups;
    private final PushQueue pushQueue;

    @Transactional
    public AbsorbResult absorb(ActivityEvent event) {
        AggregationKey key = AggregationKey.from(event, ZoneOffset.UTC);
        UUID groupId = groups.upsertGroup(key);                       // ON CONFLICT DO UPDATE

        boolean newActor = groups.recordActor(groupId, event.actorId()); // ON CONFLICT DO NOTHING
        if (!newActor) {
            return AbsorbResult.duplicate(groupId);                   // redelivery or re-like
        }

        NotificationGroup group = groups.incrementAndLoad(groupId, event.actorId());
        if (group.isNotifiable(PUSH_COOLDOWN)) {
            groups.markPushed(groupId);
            pushQueue.enqueue(PushCommand.of(group, event.eventId())); // eventId = provider idempotency key
            return AbsorbResult.pushed(groupId);
        }
        return AbsorbResult.suppressed(groupId);
    }
}
```

`isNotifiable` holds the whole product rule and is worth reading as the specification it is:

```java
public boolean isNotifiable(Duration cooldown) {
    if (lastPushedAt == null) return true;                       // first actor always pushes
    if (readAt != null && readAt.isAfter(lastPushedAt)) return true;  // recipient saw it; re-notify
    return lastPushedAt.isBefore(Instant.now().minus(cooldown));  // cooldown elapsed
}
```

Feed expansion, delegating hot authors to the read path:

```java
@Service
public class FeedFanoutService {

    private static final int CHUNK = 5_000;
    private static final long HOT_THRESHOLD = 100_000L;

    public void expand(ActivityEvent event) {
        long followers = follows.countFollowers(event.actorId());
        if (followers > HOT_THRESHOLD) {
            authors.markHot(event.actorId());     // readers merge this author live
            return;
        }
        if (!activityGate.hasActiveFollowers(event.actorId())) return;
        for (long from = 0; from < followers; from += CHUNK) {
            chunks.enqueue(new FanoutChunk(event.eventId(), event.actorId(), from, from + CHUNK));
        }
    }
}
```

## Database

```sql
-- Activity body, stored once, referenced by every feed entry.
CREATE TABLE activities (
    id          UUID PRIMARY KEY,
    event_type  VARCHAR(48)  NOT NULL,
    actor_id    UUID         NOT NULL,
    object_type VARCHAR(32)  NOT NULL,
    object_id   UUID         NOT NULL,
    owner_id    UUID         NOT NULL,
    payload     JSONB        NOT NULL DEFAULT '{}',
    seq         BIGSERIAL    NOT NULL,
    occurred_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    deleted_at  TIMESTAMPTZ
);
CREATE INDEX idx_activities_author_seq ON activities(actor_id, seq DESC) WHERE deleted_at IS NULL;

-- Widest table in the system: narrow rows, hash-partitioned, trimmed.
CREATE TABLE feed_entries (
    recipient_id UUID   NOT NULL,
    activity_id  UUID   NOT NULL REFERENCES activities(id),
    seq          BIGINT NOT NULL,
    PRIMARY KEY (recipient_id, seq)
) PARTITION BY HASH (recipient_id);
CREATE UNIQUE INDEX uq_feed_once ON feed_entries(recipient_id, activity_id);

CREATE TABLE feed_read_state (
    recipient_id   UUID PRIMARY KEY,
    read_watermark BIGINT      NOT NULL DEFAULT 0,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Collapsed Notifications.
CREATE TABLE notification_groups (
    id            UUID PRIMARY KEY,
    recipient_id  UUID        NOT NULL,
    event_type    VARCHAR(48) NOT NULL,
    object_type   VARCHAR(32) NOT NULL,
    object_id     UUID        NOT NULL,
    window_bucket DATE        NOT NULL,
    actor_count   INT         NOT NULL DEFAULT 0,
    actor_sample  UUID[]      NOT NULL DEFAULT '{}',   -- bounded to 3 for rendering
    last_actor_id UUID,
    last_pushed_at TIMESTAMPTZ,
    read_at       TIMESTAMPTZ,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_group UNIQUE (recipient_id, event_type, object_type, object_id, window_bucket)
);
CREATE INDEX idx_groups_inbox  ON notification_groups(recipient_id, updated_at DESC);
CREATE INDEX idx_groups_unread ON notification_groups(recipient_id) WHERE read_at IS NULL;

-- Actor set: doubles as the Deduplication mechanism for the counter.
CREATE TABLE notification_group_actors (
    group_id  UUID NOT NULL REFERENCES notification_groups(id) ON DELETE CASCADE,
    actor_id  UUID NOT NULL,
    added_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (group_id, actor_id)
);

CREATE TABLE unread_counters (
    recipient_id UUID PRIMARY KEY,
    unread_count INT NOT NULL DEFAULT 0 CHECK (unread_count >= 0)
);

CREATE TABLE hot_authors (
    author_id      UUID PRIMARY KEY,
    follower_count BIGINT      NOT NULL,
    marked_hot_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

Normalization decisions worth defending. `actor_sample` is a denormalized `UUID[]` on the group because every inbox render needs three actor names and a join to a 40 000-row actor set to fetch three of them is wasteful; the authoritative set stays in `notification_group_actors`. `feed_entries` carries no payload at all — duplicating the post body 8 million times would multiply storage by the Fan-out factor. `unread_counters` is a separate table rather than a column on the user row to keep the hot, frequently-updated counter off the wide, frequently-read profile row and avoid row-level contention between profile edits and Notification arrivals.

```sql
-- The upsert that both creates and touches a group, returning its id.
INSERT INTO notification_groups (id, recipient_id, event_type, object_type, object_id, window_bucket)
VALUES (gen_random_uuid(), :recipient, :type, :objType, :objId, :bucket)
ON CONFLICT (recipient_id, event_type, object_type, object_id, window_bucket)
DO UPDATE SET updated_at = now()
RETURNING id;

-- Counter increment plus bounded sample append, in one statement.
UPDATE notification_groups
   SET actor_count  = actor_count + 1,
       last_actor_id = :actor,
       actor_sample = (ARRAY[:actor] || array_remove(actor_sample, :actor))[1:3],
       read_at      = NULL,                       -- new activity makes it unread again
       updated_at   = now()
 WHERE id = :groupId;

-- Feed page: single-partition indexed scan, plus a read-time visibility filter.
SELECT a.* FROM feed_entries f
  JOIN activities a ON a.id = f.activity_id
  JOIN follow_edges e ON e.follower_id = f.recipient_id AND e.followee_id = a.actor_id
 WHERE f.recipient_id = :me AND f.seq < :cursor AND a.deleted_at IS NULL
 ORDER BY f.seq DESC LIMIT 50;

-- Hot-author portion, merged by seq in the application.
SELECT * FROM activities
 WHERE actor_id = ANY(:hotAuthorsIFollow) AND seq < :cursor AND deleted_at IS NULL
 ORDER BY seq DESC LIMIT 50;

-- Trim job: bound each Recipient's feed.
DELETE FROM feed_entries f
 WHERE f.recipient_id = :recipient
   AND f.seq < (SELECT seq FROM feed_entries
                 WHERE recipient_id = :recipient
                 ORDER BY seq DESC OFFSET 5000 LIMIT 1);
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Feed Fan-out | On write for everyone | Hybrid with hot-author threshold | Hybrid; no write budget absorbs an 80M-follower Event |
| Hot threshold | Static (100k) | Adaptive on queue depth | Static to start — it is observable and debuggable; make it adaptive only after measuring |
| Notification collapsing | One Notification per Event | Aggregation group with counter | Group always for social Events, never for transactional ones |
| Counter idempotency | `eventId` dedup table | Unique `(group, actor)` | Business key; it also handles re-like and needs no retention window |
| Unread badge | `count(*)` on read | Maintained counter row | Counter; the badge is read on every app open by every user |
| Feed read state | Per-entry `read_at` | Per-Recipient watermark | Watermark for the feed, per-entry for the Notification inbox — different products, different needs |
| Unfollow / delete | Purge materialised rows | Read-time filter plus lazy purge | Filter; synchronous purge turns one user action into millions of writes |
| Push cadence | Every new actor | First actor plus cooldown, reset on read | Cooldown with read-reset; both extremes are product failures |
| Feed retention | Unbounded | 5 000 entries or 30 days | Bounded; the tail is never read and dominates storage |

Scaling follows the widest table. `feed_entries` is hash-partitioned by `recipient_id` and is the first candidate to move to a dedicated cluster or a wide-column store, since it is written by Fan-out and read by a single-key range scan — no cross-Recipient query exists. Feed pages for active users are cached as ID lists in Redis with the payloads hydrated separately, so a post edit invalidates one payload key rather than millions of feed caches. Aggregation and Fan-out scale independently because they are separate consumer groups: a viral post that saturates the notification path does not delay feed materialisation.

Extensions that fit without restructuring: ranked feeds (replace `ORDER BY seq` with a score computed by a separate scoring consumer group, keeping `seq` as the pagination cursor for stability); "seen" state distinct from "read" for impression-based ranking; cross-device read synchronisation by making the watermark a server-side monotonic value, which it already is; and per-Recipient quiet hours deferring push to the digest path, which requires only a scheduling decision in the push dispatcher since the group is already durable.

## Interview Angle

- The strongest opening is separating the feed problem from the Notification problem. Candidates who model both as "insert a notification row per Event" never reach either the hot-key or the collapsing discussion.
- Aggregation is the differentiating detail. Naming the aggregation key, the bounded actor sample, the cooldown, and the read-reset rule describes a shippable product; "we group notifications" does not.
- Expect the celebrity question. The answer is a per-author policy switch plus a bounded read-time merge, not a bigger Fan-out worker pool.
- Expect "how is the unread badge computed?" A maintained counter with an idempotent guarded update is correct; `count(*)` per app open is the wrong answer at any real scale.
- Common wrong answer: incrementing `actor_count` unconditionally on Delivery. At-least-once Delivery inflates it, and the fix — a unique actor set — is more elegant than an `eventId` dedup table because it also handles re-likes.

## Key Takeaways

- One activity Event stream feeds two different products: a wide-Fan-out feed and a Fan-out-of-one Notification inbox, with different write paths, retention, and read models.
- Feed Fan-out is hybrid by necessity: materialise for ordinary authors, read-time merge for authors above a follower threshold, activity-gate the dormant tail, and trim aggressively.
- Notification collapsing is driven by an aggregation key plus a bounded actor sample; the counter, the cooldown, and the read-reset rule together define the product behaviour.
- A unique `(group, actor)` constraint gives Deduplication, correct counting under at-least-once Delivery, and re-like handling in one mechanism.
- Unread badges need a maintained counter; feed position needs a monotonic watermark; inbox items need per-item read state. They are three different problems.
- Deletes and unfollows are read-time filters with lazy purge — never synchronous Fan-out-scale writes.
- Pagination cursors must ride a monotonic `seq`, never a wall-clock timestamp or a row offset.
