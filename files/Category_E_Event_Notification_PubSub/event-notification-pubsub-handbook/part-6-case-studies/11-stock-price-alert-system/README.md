# Stock Price Alert System

> A million ticks a second must be matched against fifty million threshold Subscriptions, produce almost no Notifications, and never fire twice for the same crossing — because a duplicate "AAPL crossed $200" costs the user money.

**Depends on:** [Subscription](../../part-2-domain-model/04-subscription/README.md), [Rate Limiting and Throttling](../../part-3-architecture/08-rate-limiting-and-throttling/README.md), [At-Least-Once, Exactly-Once, At-Most-Once](../../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md), [Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), [State Machines](../../part-2-domain-model/12-state-machines/README.md), [IoT Sensor Event Pipeline](../10-iot-sensor-event-pipeline/README.md), [Multi-Channel Notification Service](../04-multi-channel-notification-service/README.md)
**Used by:** [Generic Notification Engine](../12-generic-notification-engine/README.md)

## Core Idea

This system inverts the usual matching direction. Normally Events are few and Subscribers are many, so the Event is broadcast. Here the Event stream is enormous and the *Subscriptions* are the indexed data — a tick is effectively a range query against a sorted set of thresholds. Two consequences drive the whole design: matching must be an in-memory index lookup rather than a database scan, and because a matched Subscription produces a financially meaningful Notification, the trigger must be idempotent on a deterministic key rather than merely at-least-once.

## Concept

### Requirements

| # | Requirement |
|---|---|
| F1 | A user creates a Subscription: notify when `symbol` price crosses above or below `threshold` |
| F2 | Percent-change and volume-spike Subscription types share the same matching machinery |
| F3 | A crossing fires exactly one Notification per Subscription per arming, across all failures |
| F4 | A one-shot Subscription disarms after firing; a recurring one re-arms only after a hysteresis band is cleared |
| F5 | Rapid oscillation around a threshold must not produce a Notification storm |
| F6 | Per-Recipient Notification rate limits apply, with overflow bundled into a digest |
| F7 | Alerts are suppressed while the price feed is stale or the symbol is halted, and the suppression is visible |
| F8 | A stock split adjusts existing thresholds rather than silently invalidating them |

Non-functional: 1 000 000 ticks/s across 12 000 symbols at market open, 50 000 000 active Subscriptions, p99 tick-to-Notification-enqueued under 400 ms, zero duplicate Notifications per arming, matcher recovery under 60 s.

### Matching is a range query, not a scan

The naive design — for each tick, query Subscriptions for that symbol and compare — reads millions of rows per second and is hopeless. Invert it. Keep, per symbol, two sorted structures: thresholds for "crosses above" and thresholds for "crosses below". A tick moving the price from `prev` to `now` fires exactly the Subscriptions whose threshold lies in the traversed interval.

```mermaid
flowchart TD
    T["Tick AAPL prev=198.40 now=200.75"] --> M{Direction}
    M -->|upward| A["ABOVE index: subMap(198.40 exclusive, 200.75 inclusive)"]
    M -->|downward| B["BELOW index: subMap(200.75 inclusive, 198.40 exclusive)"]
    A --> K["k matched Subscriptions<br/>O(log n + k)"]
    B --> K
    K --> F["Filter: ARMED, not cooling down, feed fresh"]
    F --> TRIG["Emit threshold_crossed Events"]
```

The cost is `O(log n + k)` where `k` is the number of Subscriptions actually crossed — and `k` is almost always zero. That is the entire performance story: a million ticks per second is cheap when the common case is one binary search that finds nothing. The design is the same trick as an interval index in a rules engine, applied to price.

Using `prev` from the *previous tick of the same symbol* rather than a stored last-known price is what makes this a crossing detector rather than a level detector. A level check (`now >= threshold`) fires on every tick while the price stays above the threshold; a crossing check fires once per traversal. Getting this wrong is the number-one source of alert storms, and it is a modelling error, not a rate-limiting problem.

### Architecture

```mermaid
flowchart TD
    FEED[Market data feeds] --> NORM[Normalizer<br/>dedupe, currency, halt flags]
    NORM --> TICKS[(Topic market.ticks<br/>partition key = symbol)]
    CTRL[Subscription API] --> CDB[(alert_subscriptions)]
    CDB --> CSTREAM[(Topic alert.control<br/>partition key = symbol)]
    TICKS --> SH1[Matcher shard 1<br/>symbols A-F, in-memory index]
    TICKS --> SH2[Matcher shard 2<br/>symbols G-M]
    TICKS --> SH3[Matcher shard N]
    CSTREAM --> SH1
    CSTREAM --> SH2
    CSTREAM --> SH3
    SH1 --> TRG[(Topic alert.triggers)]
    SH2 --> TRG
    SH3 --> TRG
    TRG --> DISP[Alert dispatcher<br/>dedup, cooldown, preferences, rate limit]
    DISP --> NE[Notification engine<br/>push / SMS / email]
    DISP --> DIG[Digest bundler]
    DISP -.->|exhausted| DLQ[(dead_letters)]
```

Subscription changes reach the matcher through a **control stream partitioned by the same key as ticks**, not through a database poll or a cache invalidation. That single decision removes all shared mutable state: a matcher shard's in-memory index is a deterministic fold over `(control stream, tick stream)` for its symbols, which makes recovery a replay and makes the shard single-threaded per symbol with no locks.

The dispatcher is a separate service from the matcher for a reason worth stating: matching must never block on Delivery. A slow SMS provider must not delay the detection of the next crossing.

### The arming state machine and storm suppression

```mermaid
stateDiagram-v2
    [*] --> ARMED : subscription created
    ARMED --> TRIGGERED : threshold crossed, feed fresh
    TRIGGERED --> COMPLETED : one-shot
    TRIGGERED --> COOLING_DOWN : recurring
    COOLING_DOWN --> WAITING_HYSTERESIS : cooldown elapsed
    WAITING_HYSTERESIS --> ARMED : price cleared hysteresis band, generation++
    ARMED --> SUSPENDED : feed stale or symbol halted
    SUSPENDED --> ARMED : feed fresh again, prev reset
    ARMED --> PAUSED : user paused
    PAUSED --> ARMED : user resumed, generation++
    COMPLETED --> [*]
    ARMED --> [*] : deleted
```

Three independent suppression mechanisms exist, and each covers a case the others do not:

| Mechanism | Scope | Prevents |
|---|---|---|
| Crossing detection | Per tick | Repeated firing while the price simply stays past the threshold |
| Hysteresis band | Per Subscription | Re-arming and re-firing as the price oscillates within cents of the threshold |
| Cooldown | Per Subscription | Re-firing on a genuine large round trip inside a short interval |
| Per-Recipient rate limit + digest | Per Recipient | A user with 400 Subscriptions on a crashing market receiving 400 pushes |

A concrete illustration of why hysteresis is not optional: a threshold at $200.00 with a price oscillating between $199.98 and $200.02 crosses upward dozens of times a second. Crossing detection fires on every one of those — correctly, by its own definition. A hysteresis band of 0.5% means the Subscription re-arms only once the price falls back below $199.00, which converts dozens of Notifications into one. The band is a percentage rather than an absolute so it behaves the same on a $3 stock and a $3 000 stock.

Per-Recipient rate limiting is the last line and works differently: rather than dropping alerts, it switches the Recipient's Channel from per-alert push to a bundled digest ("14 of your alerts triggered in the last 5 minutes"), which preserves information while collapsing Delivery. Dropping a financially relevant alert to satisfy a rate limit would be the wrong tradeoff; degrading its Channel and latency is acceptable. The general mechanics are in [Rate Limiting and Throttling](../../part-3-architecture/08-rate-limiting-and-throttling/README.md).

### Making a trigger fire exactly once

True exactly-once Delivery to a phone is impossible, as [At-Least-Once, Exactly-Once, At-Most-Once](../../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md) establishes. What is achievable — and what users actually perceive as exactly-once — is a deterministic trigger identity plus idempotent Delivery on it.

```
trigger_id = uuidv5(subscription_id, arm_generation)
```

`arm_generation` is an integer incremented every time the Subscription transitions into `ARMED`. Within one arming, the crossing can be detected any number of times by any number of matcher replicas after a crash and replay, and every detection computes the *same* `trigger_id`. A unique constraint on `alert_triggers(subscription_id, arm_generation)` then admits exactly one, and everything downstream carries `trigger_id` as the idempotency key — including as the provider-level idempotency key on the push or SMS call, closing the last hazard window outside the system.

This is stronger than a dedup table keyed on a tick's event id would be, for a subtle reason: after a matcher replay, the crossing might be detected from a *different* tick than the first time (a coarser replay granularity), so a tick-derived key would differ while the trigger identity must not.

### Feed freshness as a first-class guard

An alert derived from a stale price is worse than no alert. The matcher tracks per-symbol tick recency and enters `SUSPENDED` for a symbol whose last tick is older than a staleness bound (2 seconds during market hours), and for symbols flagged halted by the normalizer.

Two rules make suspension safe:

1. **No firing while suspended.** A crossing computed against a price from 40 seconds ago is not a crossing.
2. **`prev` is reset on resume, not carried across the gap.** Carrying it would compute a phantom crossing spanning the outage — the price "moved" from $198 to $215 in one step, firing every threshold in between, none of which the user could have acted on. Resetting `prev` deliberately misses crossings that happened during the blackout, and that is the correct choice: the alternative fires a burst of unactionable Notifications at the worst possible moment.

Suspension is recorded and surfaced through the API, because a user must be able to learn that their alert was suppressed rather than assume the price never moved.

### Happy path

```mermaid
sequenceDiagram
    participant F as Market feed
    participant N as Normalizer
    participant T as Topic market.ticks
    participant M as Matcher shard (AAPL)
    participant TR as Topic alert.triggers
    participant D as Alert dispatcher
    participant PG as alert_triggers
    participant U as Recipient

    F->>N: AAPL 200.75
    N->>N: freshness ok, not halted, currency normalised
    N->>T: append tick (key = AAPL)
    T->>M: deliver in sequence
    M->>M: prev=198.40 now=200.75, direction=UP
    M->>M: aboveIndex.subMap(198.40, false, 200.75, true) -> 3 subscriptions
    M->>M: filter ARMED and not cooling down -> 2 remain
    M->>TR: threshold_crossed x2 {triggerId, subscriptionId, armGeneration, price}
    M->>M: mark local state TRIGGERED, prev=200.75
    TR->>D: deliver trigger
    D->>PG: INSERT alert_triggers ON CONFLICT DO NOTHING
    PG-->>D: 1 row - first observation
    D->>D: check preferences, per-recipient rate limit - allowed
    D->>U: push "AAPL crossed above $200.00 (now $200.75)"<br/>Idempotency-Key = triggerId
    D->>PG: UPDATE trigger SET notified_at = now()
```

The matcher writes nothing to the database on the hot path. It emits trigger Events and mutates in-memory state; durability comes from the trigger Topic and the dispatcher's insert. A synchronous database write per match would put PostgreSQL in the path of a million ticks per second.

### Failure paths

Matcher crash and replay is the failure the trigger key exists for:

```mermaid
sequenceDiagram
    participant T as Topic market.ticks
    participant M1 as Matcher shard (crashes)
    participant M2 as Matcher shard (restarted)
    participant SNAP as Shard snapshot store
    participant TR as Topic alert.triggers
    participant D as Dispatcher
    participant PG as alert_triggers

    M1->>TR: threshold_crossed {triggerId=X, gen=7}
    M1--xM1: crash before committing tick offset
    M2->>SNAP: load snapshot (subscription index, prev prices, offset 90 100)
    M2->>T: replay ticks from offset 90 100
    T->>M2: same tick sequence
    M2->>M2: recompute crossing - same subscription, same gen=7
    M2->>TR: threshold_crossed {triggerId=X, gen=7}
    TR->>D: deliver duplicate
    D->>PG: INSERT ON CONFLICT DO NOTHING
    PG-->>D: 0 rows - already recorded and notified
    D->>D: discard, ack - no second push
```

The duplicate is absorbed by a unique constraint rather than by a timing window, which is what makes the guarantee hold for an arbitrarily long replay delay.

The remaining catalogue:

- **Market open storm.** Tick volume rises 20× and thousands of overnight-gap crossings fire simultaneously. Matching absorbs this (it is a binary search per tick), but the dispatcher would flood users. The dispatcher applies per-Recipient rate limits and switches overflow to digest, and it processes triggers in priority order — one-shot Subscriptions before recurring ones, on the reasoning that a one-shot alert is a user's explicit single decision point.
- **Duplicate ticks from redundant feeds.** Two exchanges' feeds report the same trade. The normalizer deduplicates on `(symbol, exchange_seq)` before publishing, because a duplicate tick with a *lower* price after a higher one manufactures a downward crossing that never happened. Deduplication belongs upstream of matching, not downstream.
- **Out-of-order ticks.** Ticks are sequenced per symbol by the normalizer and any tick with a sequence lower than the last processed is discarded by the matcher. Reordering here is not a lateness problem to reconcile (as in the [IoT pipeline](../10-iot-sensor-event-pipeline/README.md)) but a correctness hazard to reject, because a stale price fabricates crossings.
- **Stock split.** A 4:1 split makes a $200 threshold meaningless. A corporate-action Event on the control stream rewrites every affected threshold by the split ratio, in one transaction, and increments `arm_generation` so any in-flight trigger from the pre-split index is fenced out by the unique constraint. Silently leaving thresholds unadjusted would fire every "below" Subscription at the open.
- **Push provider outage.** Triggers are already durable in `alert_triggers` with `notified_at IS NULL`, so nothing is lost. The dispatcher retries with backoff behind a [circuit breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md), and after the budget is exhausted the trigger goes to the DLQ. Because the Notification is time-sensitive, the DLQ entry carries an expiry: replaying a price alert eight hours late is worse than not sending it, so expired entries are archived with an in-app record instead of being pushed.
- **Shard rebalance.** Symbol ownership moves between matcher instances. The new owner loads the latest snapshot and replays both streams; the old owner stops at a fenced generation. Duplicate triggers during the handover are absorbed by the same unique constraint, so the rebalance needs no distributed lock.

### APIs

| Endpoint | Behaviour |
|---|---|
| `POST /v1/alerts` | Creates a Subscription. Body `{symbol, type, direction, threshold, hysteresisPct, cooldownSeconds, oneShot, channels}`. `201`; `409` on an identical active Subscription; `422` if the threshold is already crossed at the current price and `oneShot` is true |
| `GET /v1/alerts?symbol=&status=` | Lists Subscriptions with `status`, `armGeneration`, `lastTriggeredAt`, `suppressedReason` |
| `PATCH /v1/alerts/{id}` | Updates threshold or pauses. Any change to threshold or direction increments `armGeneration` |
| `DELETE /v1/alerts/{id}` | Soft delete; the control stream carries the removal to the owning shard |
| `GET /v1/alerts/{id}/triggers` | Trigger history with `triggerId`, price, `notifiedAt`, Channel outcomes — the audit trail a financially sensitive alert requires |
| `GET /v1/symbols/{symbol}/status` | Feed freshness, halt flag, last tick time; explains suppression to the user |

The `422` on creating a one-shot alert that is already satisfied is a real product decision: a user setting "notify when AAPL goes above $150" while it trades at $200 wants to be told the alert is meaningless, not to receive an immediate notification or silent nothing.

## Model / Design

```mermaid
classDiagram
    class AlertSubscription {
        +UUID id
        +UUID recipientId
        +String symbol
        +AlertType type
        +Direction direction
        +BigDecimal threshold
        +BigDecimal hysteresisPct
        +Duration cooldown
        +boolean oneShot
        +AlertStatus status
        +int armGeneration
        +Instant lastTriggeredAt
        +UUID triggerId()
    }
    class Tick {
        +String symbol
        +long exchangeSeq
        +BigDecimal price
        +long volume
        +boolean halted
        +Instant exchangeTime
        +Instant receivedAt
    }
    class ThresholdIndex {
        +NavigableMap~BigDecimal, UUIDSet~ above
        +NavigableMap~BigDecimal, UUIDSet~ below
        +add(AlertSubscription)
        +remove(UUID)
        +crossed(BigDecimal prev, BigDecimal now) List~UUID~
    }
    class SymbolMatcher {
        +String symbol
        +BigDecimal prevPrice
        +Instant lastTickAt
        +boolean suspended
        +onTick(Tick) List~TriggerEvent~
        +onControl(ControlEvent)
    }
    class TriggerEvent {
        +UUID triggerId
        +UUID subscriptionId
        +int armGeneration
        +BigDecimal price
        +Instant detectedAt
    }
    class AlertDispatcher {
        +dispatch(TriggerEvent) DispatchOutcome
    }
    SymbolMatcher --> ThresholdIndex
    SymbolMatcher --> Tick
    SymbolMatcher --> TriggerEvent
    AlertDispatcher --> TriggerEvent
    ThresholdIndex --> AlertSubscription
```

Concurrency. One thread per symbol partition owns that symbol's `SymbolMatcher` and `ThresholdIndex`, so the `NavigableMap` needs no synchronisation and no concurrent collection. Control Events and ticks arrive on the same partition key and are therefore interleaved deterministically — which is why a Subscription created at 10:00:01.500 reliably sees ticks from 10:00:01.501 onward and no earlier, without any locking. The dispatcher is embarrassingly parallel and stateless apart from the rate-limiter buckets in Redis. The only database contention is the `alert_triggers` insert, which is a single-row insert on a unique key and scales with partition count.

## Code

```java
package com.handbook.events.alerts;

public final class ThresholdIndex {

    private final NavigableMap<BigDecimal, Set<UUID>> above = new TreeMap<>();
    private final NavigableMap<BigDecimal, Set<UUID>> below = new TreeMap<>();

    public void add(AlertSubscription sub) {
        target(sub.direction()).computeIfAbsent(sub.threshold(), k -> new HashSet<>()).add(sub.id());
    }

    /** Subscriptions whose threshold lies in the interval traversed by this tick. */
    public List<UUID> crossed(BigDecimal prev, BigDecimal now) {
        if (prev == null || prev.compareTo(now) == 0) return List.of();
        return prev.compareTo(now) < 0
                ? flatten(above.subMap(prev, false, now, true))     // upward traversal
                : flatten(below.subMap(now, true, prev, false));    // downward traversal
    }

    private NavigableMap<BigDecimal, Set<UUID>> target(Direction d) {
        return d == Direction.ABOVE ? above : below;
    }
}
```

The matcher, single-threaded per symbol, holding the freshness and hysteresis rules:

```java
public final class SymbolMatcher {

    private static final Duration STALE_AFTER = Duration.ofSeconds(2);

    private final String symbol;
    private final ThresholdIndex index = new ThresholdIndex();
    private final Map<UUID, AlertSubscription> subs = new HashMap<>();
    private BigDecimal prevPrice;
    private long lastSeq = -1;
    private boolean suspended = true;

    public List<TriggerEvent> onTick(Tick tick) {
        if (tick.exchangeSeq() <= lastSeq) return List.of();      // stale/reordered: reject
        lastSeq = tick.exchangeSeq();

        boolean fresh = !tick.halted()
                && Duration.between(tick.receivedAt(), Instant.now()).compareTo(STALE_AFTER) < 0;
        if (!fresh) {
            suspended = true;
            prevPrice = null;                                     // no phantom crossing on resume
            return List.of();
        }
        if (suspended) {                                          // first fresh tick after a gap
            suspended = false;
            prevPrice = tick.price();
            return List.of();
        }

        List<TriggerEvent> triggers = new ArrayList<>();
        for (UUID id : index.crossed(prevPrice, tick.price())) {
            AlertSubscription sub = subs.get(id);
            if (sub != null && sub.canFire(tick.receivedAt())) {   // ARMED + cooldown elapsed
                triggers.add(TriggerEvent.of(sub, tick));
                sub.markTriggered(tick.receivedAt());
                if (sub.oneShot()) index.remove(id);
            }
        }
        prevPrice = tick.price();
        return triggers;
    }
}
```

Re-arming with hysteresis, evaluated on every tick for cooling-down Subscriptions:

```java
public boolean tryRearm(BigDecimal currentPrice, Instant now) {
    if (status != AlertStatus.COOLING_DOWN) return false;
    if (lastTriggeredAt.plus(cooldown).isAfter(now)) return false;

    BigDecimal band = threshold.multiply(hysteresisPct).divide(HUNDRED, MC);
    boolean cleared = direction == Direction.ABOVE
            ? currentPrice.compareTo(threshold.subtract(band)) < 0   // fell back below the band
            : currentPrice.compareTo(threshold.add(band)) > 0;
    if (!cleared) return false;

    this.armGeneration++;          // new generation = new deterministic triggerId
    this.status = AlertStatus.ARMED;
    return true;
}
```

The deterministic trigger identity and the dispatcher's guard:

```java
public UUID triggerId() {
    return UuidV5.of(NAMESPACE_ALERTS, id + ":" + armGeneration);   // stable across replays
}
```

```java
@Service
public class AlertDispatcher {

    private final AlertTriggerRepository triggers;
    private final RecipientRateLimiter rateLimiter;
    private final NotificationGateway notifications;

    @Transactional
    public DispatchOutcome dispatch(TriggerEvent event) {
        if (!triggers.insertIfAbsent(event)) {
            return DispatchOutcome.duplicate(event.triggerId());     // replay or rebalance
        }
        RateDecision decision = rateLimiter.check(event.recipientId());
        if (decision.exceeded()) {
            triggers.markBundled(event.triggerId());
            digests.add(event);                                      // degrade Channel, never drop
            return DispatchOutcome.bundled(event.triggerId());
        }
        notifications.send(NotificationCommand.builder()
                .recipient(event.recipientId())
                .template("alerts/threshold-crossed")
                .idempotencyKey(event.triggerId().toString())        // forwarded to the provider
                .model(event.renderModel())
                .build());
        triggers.markNotified(event.triggerId());
        return DispatchOutcome.sent(event.triggerId());
    }
}
```

## Database

```sql
CREATE TABLE alert_subscriptions (
    id             UUID PRIMARY KEY,
    recipient_id   UUID         NOT NULL,
    symbol         VARCHAR(16)  NOT NULL,
    alert_type     VARCHAR(24)  NOT NULL,          -- PRICE | PERCENT_CHANGE | VOLUME_SPIKE
    direction      VARCHAR(8)   NOT NULL,          -- ABOVE | BELOW
    threshold      NUMERIC(18,6) NOT NULL,
    hysteresis_pct NUMERIC(6,4) NOT NULL DEFAULT 0.5,
    cooldown_sec   INT          NOT NULL DEFAULT 300,
    one_shot       BOOLEAN      NOT NULL DEFAULT true,
    channels       VARCHAR(16)[] NOT NULL DEFAULT '{PUSH}',
    status         VARCHAR(24)  NOT NULL DEFAULT 'ARMED',
    arm_generation INT          NOT NULL DEFAULT 1,
    last_triggered_at TIMESTAMPTZ,
    suppressed_reason VARCHAR(32),                 -- STALE_FEED | HALTED | PAUSED
    version        INT          NOT NULL DEFAULT 1,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    deleted_at     TIMESTAMPTZ,
    CONSTRAINT ck_threshold_positive CHECK (threshold > 0)
);

-- The matcher's bootstrap query: load one symbol's Subscriptions in threshold order.
CREATE INDEX idx_alerts_symbol_active ON alert_subscriptions(symbol, direction, threshold)
    WHERE deleted_at IS NULL AND status IN ('ARMED', 'COOLING_DOWN');
CREATE INDEX idx_alerts_recipient ON alert_subscriptions(recipient_id) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX uq_alert_dup ON alert_subscriptions(recipient_id, symbol, direction, threshold)
    WHERE deleted_at IS NULL AND status <> 'COMPLETED';

-- One row per (subscription, arming). The uniqueness IS the exactly-once guarantee.
CREATE TABLE alert_triggers (
    trigger_id      UUID PRIMARY KEY,
    subscription_id UUID          NOT NULL REFERENCES alert_subscriptions(id),
    arm_generation  INT           NOT NULL,
    recipient_id    UUID          NOT NULL,
    symbol          VARCHAR(16)   NOT NULL,
    trigger_price   NUMERIC(18,6) NOT NULL,
    detected_at     TIMESTAMPTZ   NOT NULL,
    status          VARCHAR(16)   NOT NULL DEFAULT 'PENDING',  -- PENDING|SENT|BUNDLED|EXPIRED|DEAD_LETTERED
    notified_at     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uq_trigger_per_arming UNIQUE (subscription_id, arm_generation)
) PARTITION BY RANGE (created_at);

CREATE TABLE alert_triggers_2026_08 PARTITION OF alert_triggers
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');
CREATE INDEX idx_triggers_pending ON alert_triggers(created_at) WHERE status = 'PENDING';

CREATE TABLE symbol_shards (
    symbol        VARCHAR(16) PRIMARY KEY,
    shard_id      INT         NOT NULL,
    last_tick_at  TIMESTAMPTZ,
    last_price    NUMERIC(18,6),
    halted        BOOLEAN     NOT NULL DEFAULT false,
    snapshot_offset BIGINT    NOT NULL DEFAULT 0,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE corporate_actions (
    id          UUID PRIMARY KEY,
    symbol      VARCHAR(16)  NOT NULL,
    action_type VARCHAR(24)  NOT NULL,             -- SPLIT | REVERSE_SPLIT | SYMBOL_CHANGE
    ratio       NUMERIC(12,6),
    new_symbol  VARCHAR(16),
    effective_at TIMESTAMPTZ NOT NULL,
    applied_at  TIMESTAMPTZ
);

CREATE TABLE alert_audit (
    id              BIGSERIAL PRIMARY KEY,
    subscription_id UUID        NOT NULL,
    change_type     VARCHAR(32) NOT NULL,          -- CREATED | THRESHOLD_CHANGED | REARMED | SPLIT_ADJUSTED
    old_value       JSONB,
    new_value       JSONB,
    changed_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    changed_by      VARCHAR(64) NOT NULL
);
```

Normalization notes. `alert_triggers` carries denormalized `recipient_id` and `symbol` even though both are reachable through `subscription_id`, because the dispatcher's hot path must not join, and because a trigger is an immutable historical fact that should remain interpretable after the Subscription is deleted. `channels` is an array rather than a child table since it is always read and written as a whole and never queried by element. `NUMERIC(18,6)` rather than `DOUBLE PRECISION` for prices is non-negotiable: binary floating point makes threshold comparison ambiguous at exactly the boundary, which is precisely where this system makes its decisions. `alert_audit` exists because a financially sensitive alert needs a defensible answer to "why did I not get notified?", including the history of split adjustments.

```sql
-- Dispatcher guard: uniqueness on (subscription, arming) makes replay a no-op.
INSERT INTO alert_triggers (trigger_id, subscription_id, arm_generation, recipient_id,
                            symbol, trigger_price, detected_at)
VALUES (:triggerId, :subId, :gen, :recipient, :symbol, :price, :detectedAt)
ON CONFLICT (subscription_id, arm_generation) DO NOTHING;

-- Matcher bootstrap: one indexed scan builds the in-memory threshold index.
SELECT id, direction, threshold, hysteresis_pct, cooldown_sec, one_shot,
       status, arm_generation, last_triggered_at, recipient_id
  FROM alert_subscriptions
 WHERE symbol = :symbol AND deleted_at IS NULL
   AND status IN ('ARMED', 'COOLING_DOWN')
 ORDER BY direction, threshold;

-- Split adjustment: rewrite thresholds and fence in-flight triggers in one transaction.
UPDATE alert_subscriptions
   SET threshold      = threshold / :ratio,
       arm_generation = arm_generation + 1,
       version        = version + 1
 WHERE symbol = :symbol AND deleted_at IS NULL AND status <> 'COMPLETED';

-- Time-sensitive triggers that were never delivered: expire rather than send late.
UPDATE alert_triggers SET status = 'EXPIRED'
 WHERE status = 'PENDING' AND created_at < now() - INTERVAL '30 minutes';

-- Suppression report backing the user-facing explanation.
SELECT s.symbol, s.status, s.suppressed_reason, sh.last_tick_at, sh.halted
  FROM alert_subscriptions s
  JOIN symbol_shards sh ON sh.symbol = s.symbol
 WHERE s.recipient_id = :recipient AND s.suppressed_reason IS NOT NULL;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Matching strategy | Query Subscriptions per tick | In-memory sorted threshold index | Index; the tick rate makes any per-tick database access impossible |
| Trigger condition | Level (`price >= threshold`) | Crossing (`prev → now` interval) | Crossing; level checks fire on every tick while the condition holds |
| Subscription updates to the matcher | Poll the database / invalidate cache | Control stream on the same partition key | Control stream; it removes shared mutable state and makes recovery a replay |
| Trigger identity | Tick-derived event id | `(subscription_id, arm_generation)` | Subscription-derived; a replay may detect the crossing from a different tick |
| Storm control | Rate limit only | Crossing + hysteresis + cooldown + per-Recipient limit | All four; each covers a case the others do not |
| Rate-limit overflow | Drop the alert | Bundle into a digest | Bundle; dropping a financially relevant alert is not an acceptable degradation |
| Stale feed | Fire against the last known price | Suspend and reset `prev` | Suspend; carrying `prev` across a gap fabricates a burst of unactionable crossings |
| Price type | `DOUBLE PRECISION` | `NUMERIC(18,6)` | `NUMERIC`; boundary comparison is exactly where this system decides |
| Undeliverable trigger | Retry indefinitely | Expire after 30 minutes with an in-app record | Expire; a price alert delivered hours late is misleading |
| Matcher durability | Write each match to the database | Emit to a Topic, snapshot periodically | Topic plus snapshot; a synchronous write per match caps throughput at the database |
| Corporate actions | Ignore | Adjust thresholds and bump generation | Adjust; unadjusted thresholds fire the entire book at the next open |

Scaling. Subscriptions shard with symbols, and symbol distribution is extremely skewed — a handful of symbols hold a disproportionate share of both ticks and Subscriptions. Shards are therefore assigned by measured load rather than by hash, and a single hot symbol can be split across replicas by *threshold range* (one replica owns thresholds below the current price, another above), since a crossing only ever touches one side of the current price. Memory is the binding constraint: 50 million Subscriptions at roughly 80 bytes of index state is about 4 GB spread across shards, comfortable, but storing full Subscription records in the index instead of ids would multiply that by five. The dispatcher scales linearly and is bounded by provider rate limits rather than by its own throughput.

Extensions that fit without restructuring: technical-indicator alerts (moving-average crossovers) computed by a windowed aggregator identical in shape to the [IoT pipeline's](../10-iot-sensor-event-pipeline/README.md) and published as derived Events onto the tick stream; portfolio-level alerts ("notify when my holdings drop 5%") where the index key becomes a portfolio value recomputed on any constituent tick; options and crypto by adding index dimensions rather than new services; and backtesting a Subscription against historical ticks by replaying the tick Topic into a matcher with Delivery disabled — free, because the matcher is already a deterministic fold over its input streams.

## Interview Angle

- Inverting the problem is the entire interview. State early that Subscriptions are the indexed data and a tick is a range query; candidates who describe scanning Subscriptions per tick have not found the problem.
- Crossing versus level detection is the second differentiator, and it is a modelling insight rather than an optimisation. Volunteering that a level check produces a storm by construction shows the right instinct.
- Expect "how do you avoid duplicate alerts?" The complete answer is a deterministic `trigger_id` from `(subscription_id, arm_generation)` plus a unique constraint plus forwarding that key to the push provider — not a dedup table with a TTL.
- Expect "what about a volatile market?" Name all four suppression mechanisms and why each is necessary; naming only rate limiting suggests the storm was never analysed.
- The stale-feed answer — suspend, and reset `prev` rather than carrying it — is a detail almost nobody volunteers and it directly prevents a mass-misfire incident.
- Common wrong answer: floating-point prices. At the threshold boundary, which is the only place this system makes decisions, binary floating point is ambiguous.

## Key Takeaways

- Invert the matching direction: index Subscription thresholds per symbol in a sorted structure and treat each tick as an `O(log n + k)` range query where `k` is usually zero.
- Fire on crossings computed from the previous tick, never on levels; level checks generate storms by construction.
- Push Subscription changes to matchers through a control stream on the same partition key, making each shard a deterministic, replayable fold with no shared mutable state.
- Derive a deterministic `trigger_id` from `(subscription_id, arm_generation)` and enforce it with a unique constraint — this is what makes an unbounded replay produce exactly one Notification.
- Storm suppression needs four independent mechanisms: crossing detection, a percentage hysteresis band, a per-Subscription cooldown, and per-Recipient rate limiting that degrades to a digest rather than dropping.
- Treat feed staleness and halts as first-class suppression states, and reset the previous price on resume so no phantom crossing spans the gap.
- Use `NUMERIC` for prices, keep an audit trail of threshold changes and split adjustments, and expire undeliverable time-sensitive triggers instead of sending them late.
