# Retries, Backoff, and Dead Letter Queues

> A retry is a bet that the failure was transient; a DLQ is the admission that the bet lost. Both need explicit budgets, or the retry mechanism becomes the outage.

**Depends on:** [Failure Recovery and Idempotency](../07-failure-recovery-and-idempotency/README.md), [Kafka, SQS, and Redis Pub-Sub Mechanics](../03-kafka-sqs-and-redis-pubsub-mechanics/README.md), [Dead Letter](../../part-2-domain-model/11-dead-letter/README.md), [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md)
**Used by:** [Backpressure and Load Shedding](../09-backpressure-and-load-shedding/README.md), [Circuit Breaker Pattern](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md), [Webhook Delivery System](../../part-6-case-studies/03-webhook-delivery-system/README.md)

## Core Idea

Retrying is only correct for failures that are both transient and idempotent-safe. Everything else — a malformed payload, a nonexistent Recipient, a 400 from a Channel provider — must go straight to the DLQ, because retrying it consumes capacity to produce the same failure. Retries must be spaced with exponential backoff *and jitter*, bounded by a per-Message attempt cap *and* a fleet-wide retry budget, because unbounded retries during a provider outage are indistinguishable from a self-inflicted denial of service.

## Concept

### Classify the failure before choosing a policy

The single most consequential decision is made before any backoff arithmetic:

| Class | Examples | Policy |
|---|---|---|
| Transient | Connection reset, 503, 429, provider timeout, DB deadlock | Retry with backoff |
| Permanent | 400 malformed payload, 404 unknown Recipient, unsubscribed, invalid phone number, deserialization failure | DLQ immediately, zero retries |
| Ambiguous | Read timeout after the request was sent | Retry *only if* the operation is idempotent (it is, given [Chapter 7](../07-failure-recovery-and-idempotency/README.md)) |
| Rate-limited | HTTP 429 with `Retry-After` | Retry, but honor the server's delay and reduce concurrency — this is [Backpressure](../09-backpressure-and-load-shedding/README.md), not failure |

Treating every exception as retryable is the most common defect in delivery workers. A batch of 100,000 Notifications with malformed templates, retried five times each, is 500,000 wasted provider calls and a five-hour delay for every valid Notification behind them.

The exception hierarchy should make the classification structural rather than a matter of per-call-site judgement:

```mermaid
classDiagram
    EventException <|-- DeliveryFailedException
    DeliveryFailedException <|-- TransientDeliveryException
    DeliveryFailedException <|-- PermanentDeliveryException
    TransientDeliveryException <|-- ProviderThrottledException
    class ProviderThrottledException {
        +Duration retryAfter
    }
```

A `ProviderThrottledException` carrying `retryAfter` lets the scheduler obey the provider rather than guess.

### Why exponential backoff, and why jitter is not optional

Fixed-interval retries have two failures: they are too aggressive for a struggling dependency (hammering it prevents recovery) and too slow for a momentary blip. Exponential backoff — `base × 2^attempt`, capped — addresses both.

Jitter addresses a different problem entirely. Without it, all Messages that failed during the same outage retry at exactly the same instants, producing synchronized thundering herds that re-break the dependency the moment it recovers.

```mermaid
flowchart LR
    subgraph "No jitter"
        A1[1000 failures at T] --> A2[1000 retries at T+1s] --> A3[1000 retries at T+2s] --> A4[provider re-fails]
    end
    subgraph "Full jitter"
        B1[1000 failures at T] --> B2[retries spread over 0-1s] --> B3[spread over 0-2s] --> B4[provider drains]
    end
```

Four jitter strategies, with the correct default:

| Strategy | Formula | Behavior |
|---|---|---|
| None | `base × 2^n` | Synchronized herds; never use in a fleet |
| Full jitter | `random(0, base × 2^n)` | Best spread; **the default choice** |
| Equal jitter | `d/2 + random(0, d/2)` where `d = base × 2^n` | Spread with a latency floor; use when a minimum delay is required |
| Decorrelated | `random(base, prev × 3)` | Slightly better tail than full jitter, harder to reason about |

Full jitter is the right default: AWS's own analysis found it minimizes both total work and completion time in the common case. The delay must also be **capped** (`min(cap, ...)`), or attempt 12 schedules a retry four days out and the Notification arrives long after it is meaningful.

### Bounding the retry: three independent budgets

A per-Message attempt cap is necessary but insufficient. Three budgets, all required:

1. **Attempt cap per Message** — typically 5–8 for external Channels. Prevents one poison Message cycling forever.
2. **Deadline per Message** — an absolute `expires_at`. A "your ride is arriving" push Notification is worthless after 10 minutes; retrying it for 6 hours is pure waste. Time-sensitivity is a property of the Notification type, and expiring is a legitimate terminal state distinct from dead-lettering.
3. **Fleet-wide retry budget** — a cap on the *ratio* of retries to first-attempts, typically 10–20%. When exceeded, retries are dropped or deferred rather than issued.

The third is the one that prevents retry-amplification outages and is almost always missing. During a provider brownout, every Message fails, every failure produces retries, and offered load multiplies by the attempt cap exactly when the dependency is weakest. A retry budget converts that multiplication into a bounded overhead:

```mermaid
flowchart TD
    F[Delivery failed, transient] --> B{Retry budget<br/>available?}
    B -->|yes: retries/attempts < 20%| S[Schedule with full jitter]
    B -->|no| C{Circuit breaker<br/>open for this Channel?}
    C -->|yes| D[Defer: park until the breaker closes]
    C -->|no| D
    S --> R[Retry]
```

Coupling the retry budget to a [circuit breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md) per Channel provider is the complete solution: the breaker stops issuing calls, and the budget stops issuing retries. Neither alone suffices — a closed breaker with unbounded retries still amplifies, and an open breaker without a parking area drops Notifications.

### Retries and Ordering are in tension

A delayed retry reorders that Message relative to later Messages for the same key, as shown in [Chapter 4](../04-ordering-guarantees/README.md). Three resolutions, in preference order:

- **Accept reordering** and rely on version guards in the handler. Correct for state-replacement Events.
- **Block the key** — park subsequent Messages for that key until the failed one resolves. Preserves Ordering at the cost of per-key head-of-line blocking. Necessary for cumulative Events.
- **Retry in place** — do not ack, let the broker redeliver the same position (Kafka's natural behavior). Preserves Ordering but blocks the entire partition, not just the key.

Retry-in-place is what happens by default in Kafka if a handler simply throws, and it is why Kafka delivery workers need a deliberate retry-topic design rather than a retry loop.

### Delay implementation

The retry schedule needs somewhere to hold a Message until its due time:

| Mechanism | Max delay | Notes |
|---|---|---|
| SQS `ChangeMessageVisibility` | 12 hours | Simplest; the Message stays in the queue, invisible |
| SQS delay queues | 15 minutes | Too short for multi-hour schedules |
| Kafka tiered retry topics (`retry.5s`, `retry.1m`, `retry.15m`) | Unbounded | Standard Kafka pattern; each topic has a consumer that sleeps to the due time |
| Database `next_attempt_at` + poller | Unbounded | Full control, queryable, supports operator intervention; adds DB load |
| Redis sorted set scored by due time | Unbounded | Fast; needs care to survive Redis restarts |

For notification systems where operators must be able to inspect and manipulate pending retries, the database-backed schedule wins despite the extra load — the ability to answer "why hasn't this user's SMS gone out?" with a single `SELECT` is worth more than the saved writes.

### DLQ design

A DLQ is not a queue that is consumed; it is a **triage store**. Design it accordingly:

- **Preserve the original Message verbatim** — payload, headers, and the original `eventId` — so replay produces the same idempotency key rather than a new one.
- **Record why it died**: failure class, last error code, provider response body, attempt count, first and last attempt timestamps.
- **Never make the DLQ itself lossy.** A DLQ with a short retention and no alarm is a delete with extra steps.
- **Alarm on arrival rate, not on depth.** Depth is a lagging indicator; a nonzero arrival rate for a Channel that normally has none is the signal.
- **One DLQ per Subscription/Channel**, not one global DLQ. Triage is per-failure-mode, and a global DLQ mixes malformed templates with provider outages.

Replay tooling is the part most teams skip and most need. Minimum viable capability: select DLQ entries by filter (Channel, error code, time range), dry-run to count, replay a bounded batch at a controlled rate, and record that the replay happened. Replaying 200,000 entries at full speed into the same provider that just recovered is the third-most-common self-inflicted outage in this space.

```mermaid
sequenceDiagram
    participant Op as Operator
    participant T as Replay tool
    participant DLQ as DLQ store
    participant Q as Source queue
    Op->>T: replay --channel=sms --error=TEMPLATE_MISSING --since=24h --dry-run
    T->>DLQ: SELECT ... COUNT
    T-->>Op: 12,430 entries match
    Op->>T: replay --rate=200/s --limit=12430
    loop rate-limited
        T->>DLQ: claim batch
        T->>Q: republish with original eventId
        T->>DLQ: mark REPLAYED
    end
```

Republishing with the original `eventId` is what makes replay safe: entries whose Notification actually succeeded before the DLQ write are discarded by the dedup check instead of re-sent.

## Model / Design

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> IN_FLIGHT : worker claims
    IN_FLIGHT --> DELIVERED : ack from provider
    IN_FLIGHT --> SCHEDULED : transient failure, budget ok
    SCHEDULED --> IN_FLIGHT : next_attempt_at reached
    IN_FLIGHT --> DEAD_LETTERED : permanent failure
    IN_FLIGHT --> DEAD_LETTERED : attempt cap reached
    IN_FLIGHT --> EXPIRED : deadline passed
    IN_FLIGHT --> PARKED : circuit open / budget exhausted
    PARKED --> SCHEDULED : circuit closes
    DEAD_LETTERED --> PENDING : operator replay
    DELIVERED --> [*]
    EXPIRED --> [*]
```

Five terminal-ish states rather than two is the point. `EXPIRED` (deadline passed) is distinct from `DEAD_LETTERED` (needs human attention) which is distinct from `PARKED` (waiting on a dependency, no human needed). Collapsing them makes the DLQ unusable for triage, because genuine defects hide among thousands of Notifications that merely became irrelevant.

A concrete policy table per Channel, since the correct parameters differ substantially:

| Channel | Attempts | Base delay | Cap | Deadline | Rationale |
|---|---|---|---|---|---|
| In-app / WebSocket | 1 | — | — | 30 s | Superseded by the next state push; retry is pointless |
| Push (FCM/APNs) | 3 | 2 s | 1 min | 15 min | Device may be offline; provider queues it anyway |
| Email | 5 | 30 s | 30 min | 24 h | Latency-tolerant; provider outages are often minutes-long |
| SMS | 4 | 10 s | 5 min | 1 h | Costly per attempt; usually time-sensitive |
| Webhook | 8 | 5 s | 1 h | 72 h | Receiver may be down for a long deploy; long tail is expected |

Webhooks earn the longest schedule because the failure is on someone else's infrastructure and they expect the sender to persist — this is why Stripe and GitHub retry webhooks for days.

## Code

The policy, expressed as an interface so it is configurable per Channel:

```java
package com.handbook.events.retry;

public interface RetryPolicy {
    /** Empty means: stop retrying. */
    Optional<Duration> nextDelay(int attemptNo, FailureClass failureClass);
}

public record ExponentialBackoffWithJitter(
        int maxAttempts, Duration base, Duration cap, Jitter jitter) implements RetryPolicy {

    @Override
    public Optional<Duration> nextDelay(int attemptNo, FailureClass failureClass) {
        if (failureClass == FailureClass.PERMANENT) return Optional.empty();
        if (attemptNo >= maxAttempts) return Optional.empty();

        long exponentialMillis = Math.min(
                cap.toMillis(),
                base.toMillis() * (1L << Math.min(attemptNo, 30)));   // guard shift overflow
        return Optional.of(Duration.ofMillis(jitter.apply(exponentialMillis)));
    }
}

public enum Jitter {
    NONE      { long apply(long d) { return d; } },
    FULL      { long apply(long d) { return ThreadLocalRandom.current().nextLong(1, d + 1); } },
    EQUAL     { long apply(long d) { return d / 2 + ThreadLocalRandom.current().nextLong(1, d / 2 + 1); } };
    abstract long apply(long delayMillis);
}
```

`1L << Math.min(attemptNo, 30)` is not decoration — an unbounded shift silently wraps and produces a negative or tiny delay at high attempt counts, converting exponential backoff into a hot loop.

The scheduler applying the policy, with the budget and provider hint honored:

```java
@Service
public class DeliveryRetryScheduler {

    private final Map<Channel, RetryPolicy> policies;
    private final RetryBudget budget;                 // sliding-window retries/attempts ratio
    private final DeliveryAttemptRepository attempts;

    @Transactional
    public RetryDecision onFailure(DeliveryAttempt attempt, DeliveryFailedException failure) {
        if (attempt.isPastDeadline()) {
            attempts.markExpired(attempt.id());
            return RetryDecision.expired();
        }
        var delay = policies.get(attempt.channel())
                .nextDelay(attempt.attemptNo(), failure.failureClass());
        if (delay.isEmpty()) {
            attempts.markDeadLettered(attempt.id(), failure);
            return RetryDecision.deadLetter();
        }
        if (!budget.tryConsume(attempt.channel())) {
            attempts.park(attempt.id(), failure);     // resumed when the breaker closes
            return RetryDecision.parked();
        }
        // a provider's Retry-After always overrides our computed backoff
        Duration effective = failure instanceof ProviderThrottledException t
                ? t.retryAfter().plus(delay.get()) : delay.get();
        attempts.schedule(attempt.id(), Instant.now().plus(effective), failure);
        return RetryDecision.scheduled(effective);
    }
}
```

Adding the computed jittered delay *on top of* the provider's `Retry-After` (rather than using `Retry-After` alone) matters: every throttled Message receives the same `Retry-After` value, so obeying it literally reconstructs the synchronized herd that jitter exists to prevent.

## Database

```sql
CREATE TABLE delivery_attempts (
    id              UUID PRIMARY KEY,
    event_id        UUID        NOT NULL,
    subscription_id UUID        NOT NULL,
    channel         VARCHAR(16) NOT NULL,
    recipient_id    UUID        NOT NULL,
    status          VARCHAR(20) NOT NULL,  -- PENDING|IN_FLIGHT|SCHEDULED|PARKED|DELIVERED|DEAD_LETTERED|EXPIRED
    attempt_no      INT         NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    deadline_at     TIMESTAMPTZ NOT NULL,
    failure_class   VARCHAR(16),
    last_error_code VARCHAR(64),
    last_error_body TEXT,
    provider_ref    VARCHAR(128),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- the worker's only hot query
CREATE INDEX idx_attempts_due ON delivery_attempts(next_attempt_at)
    WHERE status = 'SCHEDULED';

CREATE INDEX idx_attempts_parked ON delivery_attempts(channel)
    WHERE status = 'PARKED';

CREATE TABLE dead_letters (
    id              UUID PRIMARY KEY,
    event_id        UUID        NOT NULL,
    subscription_id UUID        NOT NULL,
    channel         VARCHAR(16) NOT NULL,
    envelope        JSONB       NOT NULL,   -- verbatim original Message
    failure_class   VARCHAR(16) NOT NULL,
    last_error_code VARCHAR(64) NOT NULL,
    attempt_count   INT         NOT NULL,
    first_failed_at TIMESTAMPTZ NOT NULL,
    dead_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    replayed_at     TIMESTAMPTZ,
    replay_batch_id UUID
);

-- triage index: the shape every replay filter uses
CREATE INDEX idx_dead_letters_triage
    ON dead_letters(channel, last_error_code, dead_at)
 WHERE replayed_at IS NULL;
```

```sql
-- worker claim: SKIP LOCKED so N workers never contend on the same attempt
UPDATE delivery_attempts
   SET status = 'IN_FLIGHT', attempt_no = attempt_no + 1, updated_at = now()
 WHERE id IN (
     SELECT id FROM delivery_attempts
      WHERE status = 'SCHEDULED' AND next_attempt_at <= now()
      ORDER BY next_attempt_at
      LIMIT 100
      FOR UPDATE SKIP LOCKED)
RETURNING *;

-- triage: the top failure modes, which is where operator effort should go
SELECT channel, last_error_code, count(*) AS n, min(dead_at), max(dead_at)
  FROM dead_letters
 WHERE replayed_at IS NULL AND dead_at > now() - INTERVAL '24 hours'
 GROUP BY channel, last_error_code
 ORDER BY n DESC;
```

Storing `envelope` as verbatim JSONB rather than reconstructing it at replay time is what makes replay produce the original `eventId`, and therefore the original idempotency key.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Jitter | None or equal | Full jitter | Full jitter by default; equal only when a latency floor is required. |
| Retry state | Broker-native (visibility timeout) | DB `next_attempt_at` | DB when operators must inspect and manipulate; broker-native for simple, short schedules. |
| Retry budget | Per-Message cap only | Cap + fleet-wide ratio | Both. The per-Message cap does not prevent fleet-level amplification. |
| Terminal states | `DELIVERED` / `FAILED` | Separate `EXPIRED`, `PARKED`, `DEAD_LETTERED` | Separate. Collapsing them buries real defects under irrelevant Notifications. |
| DLQ granularity | One global DLQ | One per Channel/Subscription | Per Channel. Triage is per-failure-mode. |
| DLQ replay rate | Full speed | Rate-limited with dry-run | Rate-limited. Full-speed replay re-breaks the just-recovered provider. |
| Kafka retries | In-place (throw and redeliver) | Tiered retry topics | Tiered topics; in-place retry blocks the whole partition. |
| Permanent failures | Retry anyway "just in case" | Zero retries, straight to DLQ | Zero retries. Retrying a 400 burns capacity to reproduce a known result. |

## Interview Angle

- Saying "exponential backoff" is table stakes. Saying "exponential backoff with full jitter, capped, plus a fleet-wide retry budget" is the differentiated answer.
- Volunteering the transient/permanent classification before discussing backoff shows the right ordering of concerns.
- Expect "what stops your retries from taking down the provider?" The complete answer names the circuit breaker *and* the retry budget, and explains that neither alone is sufficient.
- The `EXPIRED` versus `DEAD_LETTERED` distinction is a strong, rarely-offered point — it demonstrates thinking about operator workflow, not just correctness.
- Common wrong answer: "we replay the DLQ automatically." Automatic replay of an unfixed defect is an infinite loop; replay is operator-initiated after a fix, rate-limited, and idempotency-key-preserving.

## Key Takeaways

- Classify failures before configuring backoff: permanent failures go straight to the DLQ with zero retries.
- Exponential backoff needs full jitter and a cap; without jitter, a fleet re-breaks the dependency the moment it recovers.
- Three budgets are required: per-Message attempt cap, per-Message deadline, and a fleet-wide retry-to-attempt ratio.
- Honor a provider's `Retry-After` but add jitter on top, or every throttled Message retries in lockstep.
- Retries reorder Messages; resolve it deliberately with version guards, key blocking, or in-place retry — never by accident.
- A DLQ is a triage store: verbatim envelope, failure classification, per-Channel separation, arrival-rate alarms, and rate-limited operator-initiated replay that preserves the original `eventId`.

## Further Reading

- Marc Brooker, "Exponential Backoff And Jitter" (AWS Architecture Blog) — the empirical comparison of jitter strategies.
- Google SRE Book, Ch. 22 ("Addressing Cascading Failures") — retry amplification and budgets.
- Stripe and GitHub webhook documentation — published retry schedules for receiver-side failures.
