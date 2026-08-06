# Interview Checklist

> A scannable pre-flight list: the vocabulary to use precisely, the questions to ask, the model to draw, and the things to say before being asked.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Common Mistakes](../02-common-mistakes/README.md), [Follow-up Questions](../03-follow-up-questions/README.md), [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md)
**Used by:** [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)

## Core Idea

This chapter is deliberately dense. It is meant to be read in the ten minutes before an interview and used as a coverage check during one — not to be reasoned from. Every line links to the chapter that justifies it.

## Vocabulary: use these precisely

Misusing any of these pairs reads as not having built one of these systems. The right-hand column is the misuse to avoid.

| Say | Do not say |
|---|---|
| **Event** — a past-tense fact, immutable, addressed to nobody | "event" for the email that gets sent |
| **Message** — the envelope carrying an Event or Command | "message" when the point is the fact, not the transport |
| **Notification** — a user-facing artifact rendered from Events via a Template | "notification" for the domain Event |
| **Topic** — a named logical stream | "channel" for a Topic |
| **Channel** — the delivery medium (Email/SMS/Push/Webhook/In-App) | "topic" for SMS |
| **Publisher** / **Subscriber** — Topic-side roles | "sender"/"receiver" when discussing Subscriptions |
| **Recipient** — the end user a Notification reaches | "subscriber" for a human |
| **Subscription** — the durable registration of interest | "listener" in a distributed design |
| **Delivery Attempt** — one concrete try | "delivery" when there have been four attempts |
| **Acknowledgment** — received *and processed successfully* | "ack" for "received" |
| **Delivery Guarantee** — multiplicity: at-most/at-least/exactly-once | mixing it with Ordering |
| **Ordering** — sequence within a scope | "ordering" without naming the scope |
| **Idempotency** — the property of the effect | using it interchangeably with Deduplication |
| **Deduplication** — the mechanism providing it | "idempotency table" when meaning a dedup store |
| **Fan-out** — one Event to many Subscribers, each individually tracked | "broadcast" |
| **Backpressure** — consumer-driven slowdown of the Publisher | "rate limiting", which is a policy cap |
| **DLQ** — retry budget exhausted, awaiting human action | "retry queue", which expects success |
| **Suppression** — deliberate non-delivery (Preference, quiet hours, cap) | calling it a failure |

Canonical definitions: [Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md).

## Questions to ask the interviewer

Ask the first four always; the rest as the design takes shape.

- **What is the triggering fact, and who cares about it — systems, end users, or both?** Decides whether Topic/Subscription or Channel/Notification/Preference dominates the model.
- **Must a Subscriber that is offline for an hour still get the Event?** The single highest-leverage question in the interview; it decides durability, Retry, and DLQ existence.
- **Is losing an Event a defect? Is a duplicate effect a defect?** These two answers pick the Delivery Guarantee.
- **Does order matter, and with respect to what — per user, per device, per order, globally?** Never accept "ordered" without a scope.
- **Volume and shape:** Events/sec, Subscribers per Topic, Recipients per Event, burst-to-steady ratio.
- **Latency expectation per Channel** — sub-second push, seconds for SMS, minutes acceptable for a digest.
- **Do Subscribers need historical Events (replay), or only what arrives after they subscribe?** Decides retained log vs delete-on-ack.
- **Who owns the Channels — in-house senders or external providers?** Decides rate limits, two-phase Acknowledgment, breaker granularity.
- **Are there user-facing preferences, categories, or quiet hours?**
- **What is explicitly out of scope** — Template authoring UI, analytics, billing.

## The model to draw

Draw this, once, and refer back to it for the rest of the interview.

```mermaid
erDiagram
    EVENT ||--o{ NOTIFICATION : "derives (N:M via events)"
    TOPIC ||--o{ EVENT : "carries"
    TOPIC ||--o{ SUBSCRIPTION : "has"
    SUBSCRIBER ||--o{ SUBSCRIPTION : "holds"
    SUBSCRIPTION ||--o{ DELIVERY_ATTEMPT : "produces"
    NOTIFICATION ||--o{ DELIVERY_ATTEMPT : "produces"
    RECIPIENT ||--o{ NOTIFICATION : "receives"
    RECIPIENT ||--o{ PREFERENCE : "configures"
    TEMPLATE ||--o{ NOTIFICATION : "renders"
    DELIVERY_ATTEMPT ||--o| DEAD_LETTER : "escalates to"
```

Two structural points to say aloud while drawing it: `DELIVERY_ATTEMPT` has two parents (a Subscription for system Deliveries, a Notification for human ones), and Event→Notification is N:M, because one Event can produce three Notifications and a digest can derive from forty Events. Details in [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) and [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md).

Then draw the pipeline, which is where the Retry/DLQ conversation happens:

```mermaid
flowchart LR
    P[Publisher] -->|"same txn"| OB[(outbox)]
    OB --> T[["Topic"]]
    T --> RS["Router:<br/>filter + audience<br/>+ Preference"]
    RS --> Q[["bounded work queue"]]
    Q --> W["Worker pool<br/>(1 per Ordering key)"]
    W --> ID{"dedup claim"}
    ID -->|"already COMPLETED"| ACK1["ack, no side effect"]
    ID -->|CLAIMED| CS["ChannelSender<br/>+ breaker"]
    CS -->|success| ACK2["ack + record attempt"]
    CS -->|transient| RT["backoff + jitter,<br/>reschedule"]
    RT --> Q
    CS -->|"permanent / budget spent"| DLQ[["DLQ"]]
```

### The state machine to name

Use the canonical names from [State Machines](../../part-2-domain-model/12-state-machines/README.md):

- **Notification:** `PENDING → SENDING → DELIVERED`, with `SCHEDULED` for deferral (quiet hours, collapse window) and terminal `SUPPRESSED`, `EXPIRED`, `FAILED`, plus optional `READ`.
- **Delivery Attempt:** `SCHEDULED → IN_FLIGHT → SUCCEEDED | FAILED_TRANSIENT | FAILED_PERMANENT | ABANDONED`.
- **Dead Letter:** `PENDING → REPLAYING`, driven by an operator or a replay tool.

Three points signal experience: `SUPPRESSED` is a terminal *success*, not a failure; `ABANDONED` exists because a worker's lease can expire mid-attempt; and attempt `SUCCEEDED` means the provider *accepted* the Notification, while true delivery arrives later as a provider receipt — two-phase Acknowledgment.

## Say these before being asked

Each one is a follow-up pre-empted.

- "I'm choosing at-least-once, so every Subscriber must be idempotent" — then give key, scope, and window.
- "The dedup key is the publisher-assigned `eventId`, scoped `(eventId, consumerGroup, channel, recipientId)`, retained at least as long as the DLQ."
- "The Event is written to an outbox in the same transaction as the state change" — closes the dual-write gap.
- "Acknowledgment happens after the side effect is durable, not on receipt" — ack timing *is* the guarantee.
- "Ordering is per `userId`, which means one worker per key; global Ordering isn't required and would cost all parallelism."
- "Retries use exponential backoff with jitter, bounded by three budgets: attempts, elapsed time, and Message TTL."
- "Permanent failures skip the retry budget and go straight to the DLQ."
- "The queue is bounded. Under saturation I shed P3 marketing first, coalesce P2 social, and never shed P0 OTP or security alerts."
- "A circuit breaker per provider parks Deliveries without consuming their retry budget during an outage."
- "A `correlationId` is propagated end to end, and per-attempt Delivery rows carry `error_class` and `provider_message_id`."
- "The last hazard window is at the provider, so I forward the idempotency key on the outbound call."

## Schema to sketch

Four tables carry the whole design. Keep it this small on a whiteboard.

```sql
CREATE TABLE events (
    id            UUID PRIMARY KEY,            -- publisher-assigned, the idempotency key
    topic         TEXT        NOT NULL,
    type          TEXT        NOT NULL,
    partition_key TEXT        NOT NULL,        -- the Ordering scope
    payload       JSONB       NOT NULL,
    occurred_at   TIMESTAMPTZ NOT NULL,
    published_at  TIMESTAMPTZ
);

CREATE TABLE subscriptions (
    id                 UUID PRIMARY KEY,
    topic              TEXT NOT NULL,
    subscriber_id      TEXT NOT NULL,
    filter_expression  JSONB,
    delivery_guarantee TEXT NOT NULL,
    max_attempts       INT  NOT NULL DEFAULT 5,
    enabled            BOOLEAN NOT NULL DEFAULT TRUE,
    UNIQUE (topic, subscriber_id)
);

CREATE TABLE delivery_attempts (
    id                  UUID        NOT NULL,
    target_type         VARCHAR(16) NOT NULL CHECK (target_type IN ('SUBSCRIPTION','NOTIFICATION')),
    target_id           UUID        NOT NULL,
    attempt_number      INT         NOT NULL CHECK (attempt_number >= 1),
    status              VARCHAR(24) NOT NULL,   -- SCHEDULED | IN_FLIGHT | SUCCEEDED
                                                -- | FAILED_TRANSIENT | FAILED_PERMANENT | ABANDONED
    channel             VARCHAR(32) NOT NULL,
    error_class         VARCHAR(32),
    provider_message_id VARCHAR(255),
    idempotency_key     VARCHAR(128) NOT NULL,
    scheduled_for       TIMESTAMPTZ NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (id, created_at),
    UNIQUE (target_type, target_id, attempt_number, created_at)
) PARTITION BY RANGE (created_at);

CREATE TABLE delivery_attempts_2026_08 PARTITION OF delivery_attempts
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

CREATE TABLE processed_events (             -- the dedup store
    key              TEXT PRIMARY KEY,      -- eventId:consumerGroup:channel:recipientId
    status           VARCHAR(16) NOT NULL,  -- CLAIMED | COMPLETED
    lease_expires_at TIMESTAMPTZ,
    first_seen_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- the only index the worker's claim query needs
CREATE INDEX idx_attempts_due ON delivery_attempts (scheduled_for)
    WHERE status = 'SCHEDULED';
```

Three things to point out about it: `events.id` is publisher-assigned and doubles as the idempotency key; `delivery_attempts` is polymorphic over its two parents through `target_type`/`target_id`, matching [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md); and it is range-partitioned on `created_at`, so retention is `DROP TABLE` rather than a WAL-flooding `DELETE` — which is also why the primary key and unique key must include `created_at`, since PostgreSQL requires every unique constraint on a partitioned table to contain the partition column.

## Interfaces to write

Only these, and only if code is asked for.

```java
public interface EventPublisher { void publish(EventEnvelope envelope); }

public interface ChannelSender {                       // Strategy, one per Channel
    Channel channel();
    SendResult send(RenderedNotification notification, IdempotencyToken token);
}

public interface RetryStrategy { Optional<Instant> nextAttemptAt(int attemptNo, ErrorClass errorClass); }

public interface IdempotencyStore {
    ClaimOutcome claim(String key, String ownerId, Duration lease);
    void complete(String key, String providerRef);
}
```

`ChannelSender` + a `SenderFactory` is Strategy + Factory ([Strategy](../../part-5-design-patterns/04-strategy-pattern/README.md), [Factory](../../part-5-design-patterns/05-factory-pattern/README.md)); wrap it with a breaker Decorator rather than putting breaker logic inside each sender ([Decorator](../../part-5-design-patterns/07-decorator-pattern/README.md)).

## Metrics to name

- Consumer lag **per Subscription** — not global throughput, which stays healthy while one Subscription falls a day behind.
- DLQ depth and DLQ arrival rate, both alerted.
- Per-Channel send rate, failure rate by `error_class`, and provider latency p99.
- Bounce and complaint rate for Email; carrier rejection rate for SMS.
- Dropped/shed count by priority class, and expired-Message count.
- Dedup hit rate — a sudden spike means something upstream is republishing.
- Stuck claims: `status='CLAIMED' AND lease_expires_at < now() - interval '10 minutes'` is a direct count of crash-window incidents.
- Suppression count by reason, so suppression is never mistaken for failure.

## Red flags in your own answers

Catch these while speaking:

- Naming a broker before answering the durability question.
- Saying "ordered" without a scope, or "exactly-once" without naming the mechanism.
- An unbounded queue described as a buffer.
- A DLQ on the diagram that is never mentioned again.
- "Retry until it succeeds."
- Rendering Notification content inside the Publisher.
- One Topic that everything publishes to and every Subscriber filters.
- Adding an outbox, DLQ, and dedup store to an in-process logging library — unjustified machinery is as visible as missing machinery.
- Being unable to answer "a user says the SMS never arrived — what do you check?"

## Key Takeaways

- Terminology precision is a scored signal, not pedantry: Event/Notification, Topic/Channel, Subscriber/Recipient, Idempotency/Deduplication, Backpressure/rate limiting.
- Four questions cover most of the ambiguity: what is the fact, who cares, must an offline Subscriber still get it, and is loss or duplication the worse defect.
- Draw two diagrams — the entity model and the Delivery pipeline — and reason against them instead of redrawing.
- Volunteer Idempotency, ack timing, Ordering scope, retry budgets, shed policy, and `correlationId` before being asked.
- Four tables and four interfaces are enough; anything more is whiteboard noise.
- Next: [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md) covers pacing, recovery, and using the chain as live scaffolding.
