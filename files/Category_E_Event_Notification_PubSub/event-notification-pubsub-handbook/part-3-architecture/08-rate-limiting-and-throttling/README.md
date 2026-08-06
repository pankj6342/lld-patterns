# Rate Limiting and Throttling

> How does a system protect three different victims — the Recipient, the provider, and itself — with one mechanism?

**Depends on:** [Preference](../../part-2-domain-model/10-preference/README.md), [Notification](../../part-2-domain-model/08-notification/README.md), [Multi-Channel Routing](../06-multi-channel-routing/README.md), [Broker Architectures](../02-broker-architectures/README.md)
**Used by:** [Caching](../09-caching/README.md), [Background Workers and Scaling](../10-background-workers-and-scaling/README.md), [Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)

## Core Idea

Three distinct limits get conflated under one word. **Recipient throttling** protects humans from notification fatigue and is a product decision. **Provider throttling** protects the system from a gateway's quota and is a capacity decision. **Tenant/API rate limiting** protects the system from a noisy Publisher and is a fairness decision. They have different keys, different windows, and — crucially — different behaviour on rejection: one defers, one queues, one returns `429`.

## Concept

### The three limits

| | Recipient throttle | Provider throttle | API rate limit |
|---|---|---|---|
| Protects | The human | The system's quota with a gateway | The system from one tenant |
| Key | `(recipient, category)` or `(recipient, channel)` | `(provider, region)` | `(tenant, endpoint)` |
| Window | Minutes to days | Seconds | Seconds |
| Typical limit | 5 marketing/day, 1 digest/day | 100 SMS/sec | 1 000 publishes/sec |
| On exceed | **Defer, batch, or drop with recorded reason** | **Slow down — never drop** | **Reject with `429` + `Retry-After`** |
| Enforced in | Routing layer | Delivery layer | API gateway / ingestion |

The rejection behaviour is the entire distinction. A provider throttle that drops Notifications is a data-loss bug; a Recipient throttle that queues indefinitely produces a 3 a.m. flood of yesterday's Notifications; an API limit that queues instead of rejecting removes the Publisher's only signal that it is misbehaving.

```mermaid
flowchart TD
    P[Publisher] -->|"429 if exceeded"| API["API rate limit<br/>(tenant, endpoint)"]
    API --> ING[Ingestion]
    ING --> ROU[Routing]
    ROU --> RT{"Recipient throttle<br/>(recipient, category)"}
    RT -->|within budget| DQ[Delivery queue]
    RT -->|"over budget,<br/>digestible"| DIG[(Digest buffer)]
    RT -->|"over budget,<br/>not digestible"| SUP["SUPPRESSED<br/>+ recorded reason"]
    DIG -->|scheduled roll-up| DQ
    DQ --> PT{"Provider throttle<br/>(provider, region)"}
    PT -->|token available| SEND[Gateway]
    PT -->|no token| WAIT["Stay queued,<br/>retry shortly"]
```

### Notification fatigue is the real failure mode

A system that sends too much does not get complaints; it gets silent unsubscribes, push permissions revoked at the OS level, and email routed to spam by reputation scoring. Those are permanent, per-Recipient losses of the Channel itself — the SMS that actually mattered is now undeliverable because of the forty that did not.

Four mechanisms, in order of effectiveness:

- **Aggregation.** Collapse Events by `(target, category)` inside a window: "12 people liked your photo," not twelve Notifications. This reduces volume without reducing information, which is why it beats every other mechanism.
- **Digests.** Batch low-urgency Notifications to a fixed schedule per Recipient. A digest is aggregation across categories rather than within one.
- **Caps.** A hard ceiling per `(recipient, category, window)`. Necessary as a backstop, but a cap that is hit means information was destroyed, so caps are the last line, not the first.
- **Quiet hours.** Defer by Recipient timezone. This is deferral, not suppression, and it needs a jitter or a spread on release — otherwise every deferred Notification in a timezone fires at 08:00:00 and the provider throttle immediately becomes the bottleneck.

Urgency classes from [Multi-Channel Routing](../06-multi-channel-routing/README.md) determine which mechanism applies: transactional and critical Notifications are never aggregated, digested, or capped; operational and marketing ones always are.

### Algorithms, briefly

The mechanics of rate limiters are a topic of their own; what matters here is which shape fits which limit.

| Algorithm | Behaviour | Right for |
|---|---|---|
| Fixed window | Counter per bucket; allows 2× burst at the boundary | Coarse Recipient caps ("5/day") where boundary burst is harmless |
| Sliding window log | Exact; stores a timestamp per event | Small-N Recipient caps where exactness is required |
| Sliding window counter | Approximates the log with two adjacent buckets | Tenant API limits at scale — cheap and accurate enough |
| Token bucket | Sustained rate plus a bounded burst | Provider throttles; the burst allowance matches how gateways actually behave |
| Leaky bucket / queue | Perfectly smooth output rate | Provider throttles where the gateway punishes bursts |

Token bucket is the default for provider throttling because a gateway's real contract is "N per second with some tolerance," which is exactly a bucket with capacity greater than one. For Recipient caps, a fixed window keyed by local date is usually sufficient and vastly cheaper than a log — "no more than 5 marketing messages today" does not need microsecond precision.

Provider throttling additionally needs a **concurrency** limit, not just a rate limit: 100 SMS/sec at 2 s latency means 200 requests in flight, and the connection pool and thread budget must accommodate that or the rate limiter becomes decorative.

### Distributed enforcement

Limits are per-Recipient and per-provider, but workers are many. Three options:

- **Centralised counter (Redis).** `INCR` with `EXPIRE`, or a Lua script for atomic token-bucket refill-and-take. Accurate, adds a network hop per decision, and creates a hard dependency: if Redis is down, the fail-open/fail-closed choice must be explicit — fail *open* for critical Notifications, fail *closed* for marketing.
- **Local buckets with a divided budget.** Each of K workers gets `limit/K`. No coordination, but under-utilises when load is uneven and breaks on scale changes.
- **Hybrid: local buckets, periodically reconciled.** Workers hold a lease on a slice of the budget and refresh it from a central store every few hundred milliseconds. This is what high-throughput systems use; it trades a small overshoot for removing the per-decision hop.

For Recipient caps, the centralised counter is correct — the decision rate per Recipient is low and accuracy is user-visible. For provider throttles at thousands per second, the hybrid is correct.

## Model / Design

### Where each check sits

Recipient throttling must run in the **routing** layer, before a Delivery Attempt is created. Throttling after creation means the ledger fills with rows that were never intended to be sent, and the retry sweeper will keep re-examining them.

Provider throttling must run in the **delivery** layer, at claim time. A worker that claims work it cannot send holds it in `IN_FLIGHT` uselessly; better to claim only what the bucket permits.

```mermaid
sequenceDiagram
    participant R as Routing worker
    participant TH as Throttle store (Redis)
    participant D as Delivery worker
    participant G as Gateway
    R->>TH: tryConsume(recipient:c-88:MARKETING, 1)
    TH-->>R: denied (5/5 used today)
    R->>R: record SUPPRESSED(RECIPIENT_CAP)
    Note over R: no Delivery Attempt created
    D->>TH: acquire(provider:twilio:in, permits=25)
    TH-->>D: granted 25
    D->>G: send 25 messages
```

### Digest buffering

Deferred Notifications need a home that is not the delivery queue. A separate buffer table keyed by `(recipient, digest_schedule)` accumulates entries; a scheduled job per schedule window renders one Notification from many buffered entries and enqueues it.

The subtlety is that a digest is rendered from *entries*, not from re-read Events, so the buffer must carry enough rendered content to compose the roll-up. Otherwise the digest job fans back out into the Event store and becomes the slowest job in the system.

## Code

Atomic token bucket in Redis — the refill-and-take must be one round trip or two workers can both see the same tokens:

```java
@Component
public class RedisTokenBucket implements RateLimiter {

    private static final String LUA = """
        local key      = KEYS[1]
        local rate     = tonumber(ARGV[1])   -- tokens per second
        local capacity = tonumber(ARGV[2])
        local now      = tonumber(ARGV[3])   -- millis
        local want     = tonumber(ARGV[4])
        local state    = redis.call('HMGET', key, 'tokens', 'ts')
        local tokens   = tonumber(state[1]) or capacity
        local ts       = tonumber(state[2]) or now
        tokens = math.min(capacity, tokens + (now - ts) * rate / 1000)
        local granted = 0
        if tokens >= want then
          tokens = tokens - want
          granted = want
        end
        redis.call('HMSET', key, 'tokens', tokens, 'ts', now)
        redis.call('PEXPIRE', key, math.ceil(capacity / rate * 2000))
        return granted
        """;

    private final RedisScript<Long> script = RedisScript.of(LUA, Long.class);
    private final StringRedisTemplate redis;

    @Override
    public int acquire(String key, int permits, RateSpec spec) {
        Long granted = redis.execute(script, List.of(key),
                String.valueOf(spec.ratePerSecond()),
                String.valueOf(spec.burstCapacity()),
                String.valueOf(System.currentTimeMillis()),
                String.valueOf(permits));
        return granted == null ? 0 : granted.intValue();
    }
}
```

Returning the number granted rather than a boolean lets a delivery worker ask for a batch of 50 and act on the 18 it received — batch-aware throttling, which matters when each round trip costs a millisecond and the target rate is thousands per second.

The Recipient cap, deliberately simpler:

```java
@Service
public class RecipientThrottle {

    private final StringRedisTemplate redis;
    private final PreferenceService preferences;   // cached, see Ch. 9

    public ThrottleDecision check(UUID recipientId, String category, Urgency urgency, ZoneId tz) {
        if (urgency.bypassesThrottling()) {
            return ThrottleDecision.allow();       // critical/transactional are never capped
        }
        Preference pref = preferences.forRecipient(recipientId);
        int cap = pref.dailyCap(category);
        String key = "cap:%s:%s:%s".formatted(recipientId, category, LocalDate.now(tz));

        Long used = redis.opsForValue().increment(key);
        if (used != null && used == 1L) {
            redis.expire(key, Duration.ofDays(2));
        }
        if (used != null && used > cap) {
            return pref.digestible(category)
                    ? ThrottleDecision.defer(DeferReason.RECIPIENT_CAP)
                    : ThrottleDecision.suppress(SuppressionReason.RECIPIENT_CAP);
        }
        return ThrottleDecision.allow();
    }
}
```

`increment`-then-compare rather than read-then-increment is intentional: it is atomic, and over-counting by one on a denied request is harmless for a daily cap. Note the deliberate asymmetry with the provider bucket — a Recipient cap over-count costs nothing, a provider bucket over-count costs `429`s.

## Database

Redis holds counters; PostgreSQL holds the policy and the deferral buffer, because both must survive a Redis flush.

```sql
CREATE TABLE throttle_policies (
    id            UUID PRIMARY KEY,
    scope         VARCHAR(16) NOT NULL,       -- RECIPIENT | PROVIDER | TENANT
    subject       VARCHAR(128) NOT NULL,      -- category, provider name, or tenant id
    channel       VARCHAR(32),
    rate_per_sec  NUMERIC(10,3),              -- provider/tenant scope
    burst         INT,
    window_cap    INT,                        -- recipient scope
    window_kind   VARCHAR(16),                -- DAY | HOUR | ROLLING_24H
    digestible    BOOLEAN NOT NULL DEFAULT false,
    enabled       BOOLEAN NOT NULL DEFAULT true,
    UNIQUE (scope, subject, channel)
);

-- Deferred Notifications waiting for quiet hours to end or a digest window to fire.
CREATE TABLE digest_buffer (
    id             UUID PRIMARY KEY,
    recipient_id   UUID NOT NULL,
    category       VARCHAR(64) NOT NULL,
    schedule_key   VARCHAR(64) NOT NULL,      -- e.g. DAILY_0900, QUIET_HOURS_RELEASE
    rendered_line  TEXT NOT NULL,             -- enough to compose the roll-up
    event_id       UUID NOT NULL,
    release_at     TIMESTAMPTZ NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (recipient_id, event_id, category)
);

CREATE INDEX idx_digest_due ON digest_buffer(release_at, recipient_id);

-- Observability: throttling must be measurable per reason, or caps get tuned blind.
CREATE TABLE throttle_events (
    id           BIGSERIAL PRIMARY KEY,
    occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    scope        VARCHAR(16) NOT NULL,
    subject      VARCHAR(128) NOT NULL,
    action       VARCHAR(16) NOT NULL,        -- DEFER | SUPPRESS | REJECT | SLOW
    reason       VARCHAR(64) NOT NULL
) PARTITION BY RANGE (occurred_at);
```

`release_at` with jitter applied at insert time is what prevents the 08:00:00 thundering herd: spread deferred releases across the first ten minutes of the window, per Recipient, deterministically from the recipient ID so the spread is stable across restarts.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Recipient over-cap behaviour | Drop | Defer/digest | Digest where the category allows it; drop only with a recorded reason |
| Provider over-limit behaviour | Drop | Keep queued and slow down | Always keep queued — dropping is data loss disguised as throttling |
| Enforcement store | Centralised Redis | Local per-worker budgets | Redis for Recipient caps (accuracy is user-visible); leased-local for high-rate provider buckets |
| Redis unavailable | Fail open | Fail closed | Fail open for critical/transactional, fail closed for marketing |
| Throttle placement | Delivery layer | Routing layer | Recipient caps in routing (before ledger writes), provider caps in delivery (at claim time) |
| Cap configuration | Global constants | Per-tenant/per-category policy rows | Policy rows; caps are product parameters that change frequently |
| Quiet hours release | All at window open | Jittered spread | Jittered — synchronous release just relocates the burst |

## Interview Angle

- The distinguishing move is separating the three limits by their rejection behaviour. Candidates who describe one token bucket "for rate limiting" have not noticed that dropping a provider-throttled Notification is a correctness bug while dropping a marketing one is a feature.
- Notification fatigue is a design requirement, not a nicety. Naming aggregation first ("12 likes, not 12 Notifications") and caps last shows the right priority ordering.
- Expect "your SMS provider allows 100/sec and you have 50 delivery workers — what now?" Correct answers include a shared token bucket with batch acquisition or leased local budgets, plus a concurrency cap derived from rate × latency.
- The quiet-hours thundering herd is a favourite follow-up. Deterministic jitter keyed on recipient ID is the answer; a random delay is acceptable but loses stability across retries.
- Deep-dive rate-limiter mechanics (sliding window log memory cost, distributed clock skew in windows) can be referenced rather than derived — the interviewer is testing placement and semantics here, not the algorithm.

## Key Takeaways

- Three limits with three keys and three rejection behaviours: Recipient caps defer or suppress, provider throttles slow down, API limits return `429` with `Retry-After`.
- Aggregation and digests reduce fatigue without losing information; hard caps destroy information and belong last.
- Recipient throttling runs in routing before any Delivery Attempt exists; provider throttling runs in delivery at claim time.
- Token bucket with batch acquisition suits provider limits; a date-keyed fixed-window counter suits Recipient caps.
- Never drop a Notification because a provider is at quota — keep it queued; the quota is a pacing constraint, not a capacity limit.
- Jitter every deferred release, or quiet-hours expiry simply moves the burst to a new timestamp.
