# Fan-out Strategies

> When one Event concerns a million Recipients, is the work done once at write time or a million times at read time?

**Depends on:** [Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Subscription](../../part-2-domain-model/04-subscription/README.md), [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Layered Architecture](../01-layered-architecture/README.md), [Push vs Pull Delivery](../03-push-vs-pull-delivery/README.md)
**Used by:** [Event-Driven Architecture and CQRS](../05-event-driven-architecture-and-cqrs/README.md), [Background Workers and Scaling](../10-background-workers-and-scaling/README.md), [Real-Time Chat Fan-out](../../part-6-case-studies/06-real-time-chat-fan-out/README.md), [Social Feed and Activity Notifications](../../part-6-case-studies/08-social-feed-and-activity-notifications/README.md)

## Core Idea

Fan-out is the multiplication step: one Event becomes N Deliveries. The work is unavoidable, but *when* it happens is a design choice. Fan-out-on-write pays at publish time and makes reads trivial; fan-out-on-read pays at every read and makes writes trivial. The correct answer is decided by the read:write ratio and by the width of the widest Subscriber set — and for any system with both celebrities and ordinary users, the answer is both.

## Concept

### The multiplication is the cost

A Topic with 10 Subscriptions and an Event rate of 1 000/s produces 10 000 Deliveries/s. A Topic representing a celebrity's activity, with 50 million followers, produces 50 million Deliveries from one Event. The [routing layer](../01-layered-architecture/README.md) is where this multiplication occurs, and it is the single place in an event system where a constant-factor design decision changes cost by four orders of magnitude.

```mermaid
flowchart TD
    E[Event: user 42 posted] --> R{Fan-out strategy}
    R -->|on write| W["Write one row per follower<br/>into their feed/inbox<br/>N writes now, 1 read later"]
    R -->|on read| RD["Store the Event once<br/>1 write now, N-way<br/>merge on every read"]
    W --> F1[(Per-recipient inbox)]
    RD --> F2[(Per-author timeline)]
```

### Fan-out-on-write (push model, precomputed inbox)

At publish time, the system materialises one row per Recipient into that Recipient's own inbox or feed table. Reads become a single indexed range scan.

Properties:

- **Read cost: O(page size).** One query, one partition, no merge. This is why every high-traffic feed and notification centre uses it as the default.
- **Write cost: O(N) rows per Event.** With batching this is manageable up to tens of thousands of Recipients per Event.
- **Storage: O(Events × average fan-out).** The same Event body is referenced N times, so store the body once and the inbox rows carry only `(recipient_id, event_id, seq)`.
- **Latency of the write is unbounded in N**, so fan-out must be asynchronous and *resumable* — 50 million inserts cannot happen in a request, or even in one worker's lifetime.
- **Retroactive changes are expensive.** A new follower gets no history unless a backfill runs; a deleted post requires N deletes or a read-time filter.

Fan-out-on-write is mandatory when Deliveries leave the system — an Email or SMS has no "read time," so the Notification must be materialised. For push Channels, fan-out-on-write is not a choice.

### Fan-out-on-read (pull model, query-time merge)

The Event is stored once against its source (author, Topic, device). A read merges the sources the reader cares about, sorted by time or score.

Properties:

- **Write cost: O(1).** One row per Event regardless of audience size. Publishing to 50 million followers costs the same as publishing to 5.
- **Read cost: O(sources × page size)** plus a merge. A reader following 2 000 accounts performs a 2 000-way merge per page.
- **Consistency is free.** Deletes, edits, and visibility rules apply at read time because there is no duplicated state to reconcile.
- **Unbounded read tail latency.** The reader with the most sources determines p99, and that reader is exactly the power user the product cares about.

Fan-out-on-read is right when reads are rare relative to writes: audit trails, admin activity views, low-engagement notification histories, and any Subscriber that pulls on its own schedule ([pull delivery](../03-push-vs-pull-delivery/README.md)).

### The comparison that actually decides it

| | Fan-out-on-write | Fan-out-on-read |
|---|---|---|
| Write amplification | N | 1 |
| Read amplification | 1 | Number of sources |
| Storage | O(Events × fan-out) | O(Events) |
| Best when | Reads ≫ writes | Writes ≫ reads |
| Hot Topic behaviour | Write storm | Unaffected |
| Inactive Recipient cost | Wasted rows | Zero |
| Delete/edit propagation | N updates or read filter | Immediate |
| Suits push Channels | Yes, required | No |

The heuristic: if the average Recipient reads their inbox more often than Events arrive for them, precompute. If most materialised rows would never be read, do not create them.

### Hybrid: the hot-topic exception

Neither strategy survives a mixed population. Ordinary users have 200 followers (fan-out-on-write is cheap); a celebrity has 50 million (fan-out-on-write is a write storm that also delays every other Event in the queue). The standard resolution is a per-Topic policy switch:

```mermaid
flowchart TD
    E[Event published on Topic] --> C{"Subscriber count ><br/>hot threshold?"}
    C -->|No| W["Fan-out-on-write:<br/>enqueue batched inbox inserts"]
    C -->|Yes| H["Mark Topic hot:<br/>store Event once only"]
    H --> M["Reader's feed =<br/>merge(precomputed inbox, hot Topics followed)"]
    W --> M
```

A reader's feed becomes the merge of a small precomputed inbox and a handful of hot Topics read live. Because the number of hot Topics any one user follows is small (tens, not thousands), the read-time merge stays bounded. This is the design behind every large-scale social feed, and it is the reason "fan-out-on-write vs fan-out-on-read" is a false dichotomy in interviews for systems at that scale.

Two further refinements matter in practice:

- **Activity-gated fan-out.** Skip materialisation for Recipients dormant beyond some window; rebuild their inbox lazily on next login. On most consumer products this removes the majority of fan-out writes.
- **Aggregation before fan-out.** For notification centres, "12 people liked your photo" is one Notification, not twelve. Collapsing by `(target, event_type)` inside a time window reduces fan-out volume *and* [notification fatigue](../08-rate-limiting-and-throttling/README.md) simultaneously.

### Fan-out and delivery guarantees

Fan-out is a loop over N durable writes and is therefore not atomic. Two rules keep it correct:

1. **Idempotent per-Recipient writes.** A unique key on `(event_id, recipient_id)` makes a resumed or replayed fan-out a no-op for Recipients already processed. This is what allows a crashed fan-out worker to restart from the beginning without duplicating Notifications.
2. **A checkpoint per batch.** Store the last processed Subscriber cursor so restart resumes rather than restarts, which matters when N is in the millions.

Partial fan-out is a normal, expected state, not an error. The system's correctness claim is "every Subscriber eventually gets exactly one row," not "all Subscribers get their row at the same instant."

## Model / Design

### Fan-out as a two-stage pipeline

A single worker cannot own a 50-million-Recipient fan-out. The routing layer splits it into an **expansion** stage that emits bounded chunks and a **materialisation** stage that processes chunks in parallel.

```mermaid
sequenceDiagram
    participant R as Routing worker
    participant Q as Chunk queue
    participant M as Materialiser pool
    participant DB as Inbox store
    R->>R: count Subscriptions on Topic
    loop every 5 000 subscribers
        R->>Q: FanoutChunk(eventId, cursorFrom, cursorTo)
    end
    par parallel workers
        Q->>M: chunk
        M->>DB: batch insert (ON CONFLICT DO NOTHING)
        M->>DB: checkpoint chunk complete
    end
```

Chunking converts an unbounded task into bounded, retryable, parallelisable units — and makes fan-out throughput a function of pool size rather than of a single worker's speed.

## Code

```java
@Service
public class FanoutService {

    private static final int CHUNK = 5_000;

    private final SubscriptionRepository subscriptions;
    private final ChunkQueue chunks;
    private final InboxRepository inboxes;

    // Stage 1: expansion — cheap, produces bounded work units.
    public void expand(EventEnvelope event, TopicPolicy policy) {
        if (policy.isHot()) {
            return;  // hot Topic: no materialisation, readers merge live
        }
        long count = subscriptions.countActive(event.topic());
        for (long from = 0; from < count; from += CHUNK) {
            chunks.enqueue(new FanoutChunk(event.eventId(), event.topic(), from, from + CHUNK));
        }
    }

    // Stage 2: materialisation — idempotent, retryable, parallel.
    @Transactional
    public void materialise(FanoutChunk chunk) {
        List<UUID> recipients = subscriptions.activeRecipientSlice(
                chunk.topic(), chunk.from(), chunk.to());
        inboxes.insertIgnoringConflicts(chunk.eventId(), recipients);
        chunks.markComplete(chunk);
    }
}
```

`insertIgnoringConflicts` is doing the real work: it is what makes stage 2 safe to run twice, which is what makes the whole pipeline crash-tolerant without coordination.

## Database

```sql
-- Event body stored once.
CREATE TABLE feed_events (
    id         UUID PRIMARY KEY,
    topic      VARCHAR(128) NOT NULL,
    author_id  UUID NOT NULL,
    payload    JSONB NOT NULL,
    seq        BIGSERIAL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Fan-out-on-write target: narrow rows, one per (recipient, event).
CREATE TABLE recipient_inbox (
    recipient_id UUID   NOT NULL,
    event_id     UUID   NOT NULL REFERENCES feed_events(id),
    seq          BIGINT NOT NULL,
    read_at      TIMESTAMPTZ,
    PRIMARY KEY (recipient_id, seq)
) PARTITION BY HASH (recipient_id);

CREATE UNIQUE INDEX uq_inbox_once ON recipient_inbox(recipient_id, event_id);

-- Hot-topic registry consulted by the expansion stage.
CREATE TABLE topic_policies (
    topic            VARCHAR(128) PRIMARY KEY,
    subscriber_count BIGINT NOT NULL DEFAULT 0,
    is_hot           BOOLEAN NOT NULL DEFAULT false,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

Two schema decisions carry the design. `PRIMARY KEY (recipient_id, seq)` makes the feed read a single-partition, index-ordered scan — the reason fan-out-on-write reads are fast. `PARTITION BY HASH (recipient_id)` keeps the largest table in the system horizontally divisible, which matters because `recipient_inbox` grows as Events × fan-out and is the first table to exceed comfortable single-node size.

The hybrid read:

```sql
-- Precomputed portion.
SELECT e.* FROM recipient_inbox i
  JOIN feed_events e ON e.id = i.event_id
 WHERE i.recipient_id = :me AND i.seq < :cursor
 ORDER BY i.seq DESC LIMIT 50;

-- Hot portion, merged in the application by seq.
SELECT * FROM feed_events
 WHERE topic = ANY(:hotTopicsIFollow) AND seq < :cursor
 ORDER BY seq DESC LIMIT 50;
```

## Tradeoffs

| Decision | Choice A | Choice B | Position |
|---|---|---|---|
| Default strategy | Fan-out-on-write | Fan-out-on-read | On-write, because read latency is user-visible and write latency is not |
| Hot Topic handling | Raise the write budget | Switch that Topic to read-time merge | Switch; no write budget survives a 50M-follower Event |
| Inbox retention | Keep everything | Trim to last N or last 30 days | Trim — unbounded inbox growth dominates storage cost and nobody reads page 400 |
| Dormant Recipients | Materialise anyway | Skip, backfill on login | Skip; typically eliminates most fan-out writes |
| Aggregation | One Notification per Event | Collapse by (target, type, window) | Collapse for social/activity Channels, never for transactional Events |
| Chunk size | Large (fewer units) | Small (more parallelism) | A few thousand — big enough to batch inserts, small enough to retry cheaply |

## Interview Angle

- Fan-out is the question where interviewers separate memorised answers from reasoned ones. Ask for the read:write ratio and the follower-count distribution *before* choosing; the distribution's tail is what forces the hybrid.
- The complete answer to "design a news feed" is: fan-out-on-write by default, hot-topic threshold switching those Topics to read-time merge, activity-gated materialisation, and cursor-based pagination over a monotonic `seq`.
- Expect "the fan-out worker died at recipient 3 000 000 of 50 000 000." The answer is chunked work units, a unique constraint for idempotent inserts, and per-chunk checkpoints — not a transaction.
- A frequent wrong answer is claiming fan-out-on-read scales better because writes are cheap. It shifts cost to the read path, where it is both user-visible and multiplied by traffic.
- Noting that push Channels (Email/SMS/Push) *must* fan out on write, because there is no read-time merge opportunity, shows the candidate is tracking Channel semantics and not just feed mechanics.

## Key Takeaways

- Fan-out multiplies one Event into N Deliveries; the only decision is whether that cost lands on the write path or the read path.
- Fan-out-on-write gives O(1) reads and O(N) writes; fan-out-on-read gives O(1) writes and O(sources) reads.
- Real systems are hybrid: precompute for ordinary Topics, read-time merge for hot Topics above a subscriber-count threshold.
- Fan-out is never atomic — correctness comes from idempotent per-Recipient writes plus per-chunk checkpoints, making partial fan-out a normal state.
- Activity gating and aggregation reduce fan-out volume more than any micro-optimisation of the write path.
