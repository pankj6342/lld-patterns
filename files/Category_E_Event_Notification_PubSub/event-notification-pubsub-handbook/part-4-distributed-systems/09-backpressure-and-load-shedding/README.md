# Backpressure and Load Shedding

> When Publishers outpace Subscribers, something must give: latency, memory, or Events. Backpressure chooses which — and choosing nothing means the process dies with a heap dump.

**Depends on:** [Retries, Backoff, and DLQ](../08-retries-backoff-and-dead-letter-queues/README.md), [Kafka, SQS, and Redis Pub-Sub Mechanics](../03-kafka-sqs-and-redis-pubsub-mechanics/README.md), [Rate Limiting and Throttling](../../part-3-architecture/08-rate-limiting-and-throttling/README.md), [Background Workers and Scaling](../../part-3-architecture/10-background-workers-and-scaling/README.md)
**Used by:** [Clock Drift and Event Ordering](../10-clock-drift-and-event-ordering/README.md), [IoT Sensor Event Pipeline](../../part-6-case-studies/10-iot-sensor-event-pipeline/README.md), [Real-Time Chat Fan-out](../../part-6-case-studies/06-real-time-chat-fan-out/README.md)

## Core Idea

Every queue between a Publisher and a Subscriber is a buffer, and every buffer is finite. When arrival rate exceeds service rate for long enough, the buffer fills, and the system must either slow the Publisher (backpressure), discard Events (load shedding), or run out of memory. Backpressure is the mechanism for propagating "slow down" upstream; load shedding is the policy for deciding what to drop when slowing down is impossible.

## Concept

### Why an unbounded buffer is a bug, not a safety margin

Little's Law makes the arithmetic unavoidable: `L = λ × W`. If arrival rate λ exceeds service rate μ, queue length grows without bound and waiting time grows with it. There is no arrival rate at which an under-provisioned consumer "catches up" — the deficit accumulates.

Three consequences follow, and all three are worse than dropping Events:

- **`new LinkedBlockingQueue<>()` with no capacity** grows until the heap is exhausted. The process dies, and every buffered Event dies with it — an unbounded buffer converts a throughput problem into total, unbounded loss.
- **Latency becomes meaningless.** A Notification sitting 40 minutes deep in a queue is delivered *and* useless. Delivering a stale "your code is 123456" OTP is worse than not delivering it.
- **Recovery is impossible without shedding.** Once a large backlog exists, draining it requires capacity above steady-state, which is exactly what is unavailable.

The correct default for every in-memory queue in a delivery pipeline is a **bounded** queue with an explicit rejection policy.

### The four responses to overload

```mermaid
flowchart TD
    O[Arrival rate > service rate] --> B{Can the Publisher<br/>be slowed?}
    B -->|yes, synchronous caller| BP[Backpressure:<br/>block, or return 429]
    B -->|no, Events are facts<br/>already produced| Q{Is the buffer durable<br/>and large?}
    Q -->|yes: broker log| BUF[Buffer and accept latency.<br/>Scale consumers]
    Q -->|no| LS[Load shed:<br/>drop by priority]
    BP --> SC[Scale consumers]
    BUF --> SC
    LS --> SC
```

Each is correct in a different place:

| Response | Mechanism | Correct when |
|---|---|---|
| Backpressure | Blocking write, `429 Too Many Requests`, credit exhaustion | The Publisher is a caller that can retry — an API client, an in-process producer |
| Buffer | Durable broker log absorbing the burst | The burst is bounded and Events are latency-tolerant |
| Shed | Drop by priority, sample, or expire | The Publisher cannot be slowed and the buffer is finite |
| Scale | Add consumers/partitions | Always, in parallel — but scaling takes minutes and overload arrives in seconds |

Scaling is never the *immediate* answer. Autoscaling latency is 30 seconds to several minutes; a traffic spike fills a buffer in seconds. Backpressure and shedding are what keep the system alive until scaling takes effect.

### Backpressure mechanisms, from crude to precise

**Blocking (implicit backpressure).** A bounded queue whose `put` blocks propagates slowness up the call stack automatically. This is the simplest correct mechanism for in-process pub-sub, and it is what the naive in-process broker from the seed material gets wrong: dispatching to a thread pool with an unbounded queue silently converts a slow Subscriber into a memory leak. It fails when the Publisher must not block — an HTTP request thread, or a Kafka consumer that will be evicted for missing `max.poll.interval.ms`.

**Rejection.** The bounded queue rejects on full, and the Publisher receives an error. For an HTTP ingestion endpoint this is `429` with `Retry-After`. This is honest and cheap, and it moves the buffering decision to the client — where, for a client-generated Event, it belongs.

**Credit-based flow control.** The Subscriber grants the Publisher a *credit* of N Messages; the Publisher may send at most N unacknowledged Messages and receives fresh credit as Deliveries are acknowledged. The buffer size is set by the receiver, which is the only party that knows its own capacity.

```mermaid
sequenceDiagram
    participant P as Publisher
    participant S as Subscriber
    S->>P: grant credit = 100
    P->>S: 100 Messages
    Note over P: credit exhausted — Publisher stops
    S->>S: process 40
    S->>P: grant credit = 40
    P->>S: 40 Messages
```

Credit-based control is what RabbitMQ's `prefetch`/QoS, Kafka's `max.poll.records`, gRPC's HTTP/2 flow-control windows, and Reactive Streams' `request(n)` all implement. It is strictly better than blocking because it is *explicit and observable*: outstanding credit is a metric, and credit starvation is a directly measurable signal that the Subscriber is the bottleneck. Pull-based consumption (Kafka, SQS long-polling) is inherently credit-based — the Subscriber only ever fetches what it asked for, which is the main structural reason pull models tolerate overload better than push models ([Part III, Chapter 3](../../part-3-architecture/03-push-vs-pull-delivery/README.md)).

**Prefetch sizing** is the practical form of this decision. Too small and throughput suffers from round-trip latency; too large and one consumer hoards Messages it cannot process while its peers idle, and in-flight Messages exceed the visibility timeout. A workable rule: `prefetch ≈ concurrency × (1 + processingTime / roundTripTime)`, capped so that `prefetch × p99Latency < visibilityTimeout`.

### Load shedding: what to drop and how to decide

When shedding is unavoidable, the decision must be made by *value*, not arrival order. A notification system has a natural priority ordering that makes shedding far less painful than it sounds:

| Class | Examples | Shed policy |
|---|---|---|
| P0 — Critical | OTP, password reset, security alert, payment failure | Never shed. Reserve dedicated capacity. |
| P1 — Transactional | Order confirmed, shipped, booking changed | Shed only under extreme load; prefer to delay. |
| P2 — Social/activity | Likes, comments, follows, feed updates | Coalesce aggressively; shed the middle of a burst. |
| P3 — Marketing/digest | Promotions, weekly digest, re-engagement | Shed first, and shed generously. |

Four shedding techniques, each better than random dropping:

- **Priority-based rejection.** Reject P3 at 70% queue depth, P2 at 85%, P1 at 95%, never P0. Graded thresholds mean degradation is gradual, and the load that survives is the load that matters.
- **Coalescing (the best technique).** Ten "someone liked your post" Events for one Recipient become one "10 people liked your post" Notification. This reduces work *without losing information* — the correct first response for P2 traffic, and the mechanism behind every social platform's digest behavior.
- **Deadline-based dropping.** Every Notification carries `expires_at` ([Chapter 8](../08-retries-backoff-and-dead-letter-queues/README.md)); a worker dequeuing an expired item discards it without processing. Under backlog this drains the queue faster than it fills, because expired work is skipped at near-zero cost. This is *self-correcting* shedding and requires no threshold tuning.
- **Sampling.** For telemetry and DEBUG logs, keep 1-in-N. Correct where aggregate statistics matter and individual Events do not.

Deadline-based dropping deserves emphasis because it is the only technique that is automatically correct: it drops exactly the work whose value has already gone to zero.

### Isolation: preventing one slow Channel from starving the rest

Shared capacity means a slow dependency consumes all of it. If SMS, email, and push share a worker pool, an SMS provider degrading to 30-second timeouts converts the entire pool into SMS-waiting threads, and email stops even though its provider is healthy.

```mermaid
flowchart LR
    subgraph Bad["Shared pool"]
        Q1[all channels] --> P1[pool of 50]
        P1 -.->|SMS provider slow| X[all 50 threads blocked]
    end
    subgraph Good["Bulkheads"]
        QE[email queue] --> PE[pool 20]
        QS[sms queue] --> PS[pool 15]
        QP[push queue] --> PP[pool 15]
        PS -.->|slow| Y[only SMS degrades]
    end
```

The bulkhead pattern — a separate bounded pool and queue per Channel provider — is not optional in a multi-Channel service. Combined with a [circuit breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md) per provider, a failing dependency degrades exactly one Channel. A dedicated P0 pool that no other traffic can enter is the same idea applied to priority rather than Channel.

### Making overload observable

The signals that matter, in order of usefulness:

- **Consumer lag** (Kafka) or **approximate age of oldest message** (SQS). This is the primary health metric of any event pipeline: it measures the gap between arrival and service directly. Alarm on the *derivative* — lag growing steadily for 5 minutes — not on an absolute threshold, because absolute thresholds either fire on every harmless burst or never fire.
- **Queue depth against capacity**, as a ratio.
- **Shed rate per priority class.** A nonzero P1 shed rate is an incident; a nonzero P3 shed rate during peak is the system working as designed.
- **Outstanding credit / prefetch utilization**, which localizes the bottleneck to the Subscriber.

## Model / Design

```mermaid
flowchart TD
    A[Ingest] --> B{Priority}
    B -->|P0| C0[Dedicated queue + reserved pool]
    B -->|P1..P3| C1[Shared durable queue per Channel]
    C1 --> D{Queue depth ratio}
    D -->|"< 0.7"| E[Normal delivery]
    D -->|"0.7 - 0.85"| F[Shed P3, coalesce P2]
    D -->|"0.85 - 0.95"| G[Shed P2 as well]
    D -->|"> 0.95"| H[Shed P1; P0 unaffected]
    E --> I[Worker: drop if past deadline]
    F --> I
    G --> I
    H --> I
    I --> J[Channel bulkhead pool + circuit breaker]
```

Two structural commitments make this work. P0 traffic never shares a queue or a pool with anything else — reserved capacity is the only reliable way to guarantee an OTP is delivered during a marketing-campaign spike. And the deadline check happens at *dequeue* time, after all threshold-based shedding, so it catches items that were admitted and then aged.

## Code

A bounded, priority-aware admission gate. The rejection is explicit and metered rather than an exception from a queue implementation:

```java
package com.handbook.events.flow;

@Component
public class AdmissionController {

    private final int capacity;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final MeterRegistry metrics;

    // shed thresholds as a fraction of capacity, by priority
    private static final Map<Priority, Double> ADMIT_UP_TO = Map.of(
            Priority.P0, 1.00,
            Priority.P1, 0.95,
            Priority.P2, 0.85,
            Priority.P3, 0.70);

    public boolean admit(Notification notification) {
        double load = inFlight.get() / (double) capacity;
        if (load >= ADMIT_UP_TO.get(notification.priority())) {
            metrics.counter("notifications.shed", "priority", notification.priority().name())
                   .increment();
            return false;
        }
        inFlight.incrementAndGet();
        return true;
    }

    public void release() { inFlight.decrementAndGet(); }
}
```

The metric tagged by priority is what turns shedding from a silent behavior into an operable one: a dashboard showing P3 shed climbing while P0 stays at zero is a system degrading correctly.

Coalescing, which reduces load without losing information:

```java
@Service
public class CoalescingBuffer {

    private final Duration window = Duration.ofSeconds(30);
    private final Map<CoalesceKey, List<Event>> pending = new ConcurrentHashMap<>();

    /** Key on (recipient, notificationType) — never on eventId, which is unique per Event. */
    public void offer(Event event) {
        pending.computeIfAbsent(
                new CoalesceKey(event.recipientId(), event.type()),
                k -> Collections.synchronizedList(new ArrayList<>())).add(event);
    }

    @Scheduled(fixedDelay = 30_000)
    public void flush() {
        for (var entry : Set.copyOf(pending.keySet())) {
            List<Event> batch = pending.remove(entry);
            if (batch == null || batch.isEmpty()) continue;
            notificationService.sendDigest(entry.recipientId(), entry.type(), batch);
        }
    }
}
```

Coalescing is a shedding technique in effect and an enrichment in appearance: 50 Events become one Notification, cutting Channel provider calls by 98% while arguably improving the Recipient's experience. It applies only where Events are *summarizable* — never to OTPs or payment alerts.

Bulkheads, expressed as per-Channel bounded executors with an explicit rejection policy:

```java
@Bean
Map<Channel, ExecutorService> channelPools(MeterRegistry metrics) {
    return Map.of(
        Channel.EMAIL, boundedPool("email", 20, 500, metrics),
        Channel.SMS,   boundedPool("sms",   15, 300, metrics),
        Channel.PUSH,  boundedPool("push",  15, 500, metrics));
}

private ExecutorService boundedPool(String name, int threads, int queueDepth, MeterRegistry m) {
    var executor = new ThreadPoolExecutor(
            threads, threads, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(queueDepth),                     // BOUNDED, always
            Thread.ofPlatform().name(name + "-", 0).factory(),
            (task, ex) -> m.counter("pool.rejected", "pool", name).increment());
    return executor;
}
```

`ArrayBlockingQueue` with an explicit depth and a metering rejection handler is the entire lesson of this chapter in four lines. The default `AbortPolicy` throwing `RejectedExecutionException` is also acceptable — what is not acceptable is an unbounded queue, which trades a visible rejection for an invisible OOM.

## Database

Shedding and coalescing decisions need durable state when they span workers:

```sql
CREATE TABLE notification_queue (
    id           UUID PRIMARY KEY,
    event_id     UUID        NOT NULL,
    recipient_id UUID        NOT NULL,
    channel      VARCHAR(16) NOT NULL,
    priority     SMALLINT    NOT NULL,   -- 0 = P0 .. 3 = P3
    status       VARCHAR(16) NOT NULL,   -- QUEUED | IN_FLIGHT | SENT | SHED | EXPIRED
    enqueued_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ NOT NULL,
    coalesce_key VARCHAR(160)            -- recipient:type; NULL if not coalescable
);

-- priority-then-age claim order, restricted to unexpired work
CREATE INDEX idx_queue_claim ON notification_queue(priority, enqueued_at)
    WHERE status = 'QUEUED';

CREATE INDEX idx_queue_coalesce ON notification_queue(coalesce_key)
    WHERE status = 'QUEUED' AND coalesce_key IS NOT NULL;
```

```sql
-- workers claim highest priority first, skipping already-expired work for free
UPDATE notification_queue
   SET status = 'IN_FLIGHT'
 WHERE id IN (
    SELECT id FROM notification_queue
     WHERE status = 'QUEUED' AND expires_at > now()
     ORDER BY priority, enqueued_at
     LIMIT 100 FOR UPDATE SKIP LOCKED)
RETURNING *;

-- self-correcting shedding: expired work is retired in bulk, cheaply
UPDATE notification_queue
   SET status = 'EXPIRED'
 WHERE status = 'QUEUED' AND expires_at <= now();

-- backlog health, per priority: the query an on-call engineer runs first
SELECT priority, count(*),
       now() - min(enqueued_at) AS oldest_age
  FROM notification_queue
 WHERE status = 'QUEUED'
 GROUP BY priority ORDER BY priority;
```

`ORDER BY priority, enqueued_at` is what makes the queue a priority queue, and `expires_at > now()` in the claim predicate is deadline-based shedding implemented for free inside the claim.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| In-memory queue capacity | Unbounded | Bounded with rejection | Bounded, always. Unbounded queues trade a visible rejection for an OOM that loses everything. |
| Overload response | Buffer indefinitely | Shed by priority | Shed. A Notification delivered after its deadline consumed capacity and delivered no value. |
| Flow control | Blocking `put` | Credit/prefetch | Credit-based: it is explicit, observable, and sized by the party that knows its own capacity. |
| Worker pools | One shared pool | Bulkhead per Channel | Bulkheads. A shared pool converts one slow provider into total unavailability. |
| Shedding basis | Random / oldest-first | Priority + deadline | Priority for admission, deadline at dequeue; the two catch different cases. |
| P2 burst handling | Shed | Coalesce | Coalesce first — it reduces load without losing information, and improves the Recipient experience. |
| P0 capacity | Shared with priority ordering | Dedicated queue and pool | Dedicated. Priority ordering still queues behind in-flight work; reserved capacity does not. |
| Lag alerting | Absolute threshold | Rate of change | Rate of change. Absolute thresholds either fire on every burst or never fire at all. |

## Interview Angle

- The single highest-signal statement is "the queue must be bounded." Candidates who draw an in-memory queue without capacity have designed an OOM.
- Distinguish backpressure (slow the Publisher) from load shedding (drop Events) explicitly. Conflating them is the most common vocabulary error here.
- Expect "what if the Publisher can't be slowed down?" — IoT sensors and third-party webhooks cannot be. That is precisely when shedding is the only remaining option.
- Proposing coalescing for social/activity Notifications is a strong domain-aware answer: it reduces load and improves the product simultaneously.
- Naming bulkheads per Channel provider, and explaining that a shared pool means one slow provider blocks all Channels, is what separates a design from a diagram.
- Common wrong answer: "autoscale the consumers." Correct but insufficient — scaling takes minutes, overload arrives in seconds, and Kafka consumers cannot scale past the partition count at all.

## Key Takeaways

- Arrival rate above service rate makes queue length grow without bound; every buffer must therefore be bounded with an explicit rejection policy.
- Backpressure slows the Publisher; load shedding discards Events. They are different mechanisms for the same overload and both are needed.
- Credit-based flow control (prefetch, `request(n)`, pull consumption) is the best mechanism because the receiver sizes its own buffer and outstanding credit is directly observable.
- Shed by priority with graded thresholds, never shed P0, and give P0 dedicated capacity rather than merely higher priority.
- Deadline-based dropping at dequeue time is self-correcting shedding: it discards exactly the work whose value already reached zero.
- Coalesce summarizable Notifications before shedding them — the load reduction is larger and no information is lost.
- Bulkhead per Channel provider, and alarm on the rate of change of consumer lag rather than an absolute depth.

## Further Reading

- Reactive Streams specification — the canonical `request(n)` credit protocol.
- Google SRE Book, Ch. 21–22 — graceful degradation, criticality-based shedding, and cascading failure.
- Jeff Dean & Luiz Barroso, "The Tail at Scale" — why latency, not throughput, is the binding constraint at scale.
