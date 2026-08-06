# Background Workers and Scaling

> How is delivery work divided among workers so that adding machines adds throughput without breaking Ordering or duplicating Notifications?

**Depends on:** [Layered Architecture](../01-layered-architecture/README.md), [Broker Architectures](../02-broker-architectures/README.md), [Fan-out Strategies](../04-fan-out-strategies/README.md), [Rate Limiting and Throttling](../08-rate-limiting-and-throttling/README.md), [Caching](../09-caching/README.md)
**Used by:** [Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md), [Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md), [Generic Notification Engine](../../part-6-case-studies/12-generic-notification-engine/README.md)

## Core Idea

Scaling an event system is the problem of partitioning work such that two workers never process the same unit, order is preserved where it must be, and one slow [Channel](../../part-2-domain-model/03-topic-and-channel/README.md) cannot starve the others. Three decisions carry it: what the partition key is, whether pools are shared or dedicated per Channel, and what signal drives autoscaling. Everything else is tuning.

## Concept

### Pool topology: never one pool

A single worker pool draining a single queue fails the moment Channels have different latencies. Twilio at 3 seconds per Message and an in-app write at 2 milliseconds in the same pool means SMS work occupies the pool and in-app Notifications queue behind it — head-of-line blocking across unrelated Channels.

```mermaid
flowchart TD
    R[Routing workers] --> Q1[(email queue)] & Q2[(sms queue)] & Q3[(push queue)] & Q4[(webhook queue)]
    Q1 --> P1["Email pool<br/>concurrency 200"]
    Q2 --> P2["SMS pool<br/>concurrency 40"]
    Q3 --> P3["Push pool<br/>concurrency 500"]
    Q4 --> P4["Webhook pool<br/>concurrency 300<br/>+ per-endpoint caps"]
    P1 & P2 & P3 & P4 --> L[(Delivery ledger)]
    P2 -.->|"circuit open"| CB["SMS degraded;<br/>other Channels unaffected"]
```

Concurrency per pool is not guessed. Little's Law gives it directly: to sustain λ Messages/sec with mean service time W, in-flight work must be λ × W. 100 SMS/sec at 2 s latency requires 200 concurrent slots. Sizing below that caps throughput regardless of how many workers exist; sizing far above it just queues inside the provider and inflates observed latency.

Because delivery is IO-bound, virtual threads (Java 21) change the arithmetic: 200 concurrent blocking HTTP calls no longer means 200 platform threads. The concurrency cap remains necessary — it is now enforced by a semaphore rather than by pool size — because the real constraint is the provider's quota, not the JVM's.

```java
@Bean
ExecutorService deliveryExecutor() {
    return Executors.newVirtualThreadPerTaskExecutor();
}

@Bean
Map<ChannelType, Semaphore> channelConcurrency() {
    return Map.of(
        ChannelType.EMAIL,   new Semaphore(200),
        ChannelType.SMS,     new Semaphore(40),
        ChannelType.PUSH,    new Semaphore(500),
        ChannelType.WEBHOOK, new Semaphore(300));
}
```

### Partitioning: what the key must be

Partitioning divides work so that each unit has exactly one owner. The key choice determines both parallelism and the Ordering scope, and those pull in opposite directions.

| Partition key | Parallelism | Ordering guaranteed for | Hot-spot risk | Right for |
|---|---|---|---|---|
| Recipient ID | High (many recipients) | All Notifications to one Recipient | Low | Notification delivery |
| Topic | Limited by topic count | All Events on one Topic | High (one busy Topic) | Small numbers of balanced Topics |
| Aggregate/entity ID | Very high | All Events about one entity | Low | Domain Event pipelines |
| Channel + provider | Very low | Nothing | Extreme | Concurrency isolation only, not partitioning |
| Random / round-robin | Maximum | Nothing | None | Order-independent work only |

For a notification system, **Recipient ID is the correct default**. It gives high parallelism, prevents the visible anomaly of a Recipient receiving "your order shipped" before "your order was confirmed," and distributes evenly because recipient IDs are uniformly random. Ordering across Recipients is not observable by anyone and is not worth buying.

Hash the key into a fixed, generous number of virtual partitions (say 256), then assign partitions to workers. Fixed virtual partitions decouple the partition count from the worker count, so scaling from 8 to 12 workers reassigns partitions rather than rehashing keys.

```mermaid
flowchart LR
    K["hash(recipientId) mod 256"] --> V["Virtual partitions 0..255"]
    V --> A["Worker A<br/>owns 0-85"]
    V --> B["Worker B<br/>owns 86-170"]
    V --> C["Worker C<br/>owns 171-255"]
    A & B & C -.->|"membership change"| RB["Rebalance:<br/>reassign partitions,<br/>keys never rehash"]
```

### Claiming work exclusively

Two workers must never process one Delivery Attempt. The mechanism depends on the [broker](../02-broker-architectures/README.md):

- **Database queue.** `SELECT ... FOR UPDATE SKIP LOCKED` in a claim-and-mark transaction. `SKIP LOCKED` is what makes concurrent claimers non-blocking; without it, workers serialise on the same head rows.
- **Kafka.** Partition assignment via the consumer group protocol; exclusivity is structural — one partition has one consumer per group.
- **SQS.** Visibility timeout; exclusivity is temporal and therefore approximate. A worker that exceeds the timeout gets its Message delivered to a second worker while still processing it, which is precisely why [Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) is mandatory rather than optional.

Every claim needs a lease with an expiry, because a worker can die mid-flight. The recovery sweeper reclaims `IN_FLIGHT` rows whose lease expired:

```sql
UPDATE delivery_attempts
   SET status = 'FAILED', lease_expires_at = NULL,
       next_attempt_at = now() + INTERVAL '30 seconds'
 WHERE status = 'IN_FLIGHT' AND lease_expires_at < now();
```

The lease duration must exceed the delivery timeout plus a margin. Set it too short and healthy-but-slow workers get their work stolen, producing duplicate Notifications; too long and a crashed worker's Messages stall for minutes. Timeout × 3 is a reasonable starting ratio.

### Worker types

Six distinct background roles, each with its own scaling driver. Conflating them into "the worker" is the most common structural mistake:

| Worker | Trigger | Scaling driver | Failure impact |
|---|---|---|---|
| Routing worker | New Event on Topic | Events/sec × fan-out width | No Notifications created |
| Fan-out materialiser | Chunk on queue | Fan-out width | Inbox rows missing for some Recipients |
| Delivery worker (per Channel) | Due Delivery Attempt | Deliveries/sec ÷ provider concurrency | That Channel stalls |
| Retry sweeper | Schedule (seconds) | Ledger size | Failed Deliveries never retried |
| Lease recovery sweeper | Schedule (seconds) | In-flight volume | Crashed workers' Messages stall |
| Digest/scheduled sender | Cron per window | Recipients with digests | Digests skipped or duplicated |

Scheduled workers need singleton semantics — two instances running the daily digest job produces two digests. A distributed lock (`SELECT ... FOR UPDATE` on a named lock row, or `pg_try_advisory_lock`) is sufficient and far simpler than leader election.

### Autoscaling on the right signal

CPU is the wrong signal for delivery workers. A worker blocked on a 3-second SMS call uses almost no CPU while being completely saturated; scaling on CPU under-provisions exactly when it matters.

| Worker | Scale on | Not on |
|---|---|---|
| Routing | Consumer lag / queue depth | CPU (misleading during fan-out bursts) |
| Delivery | Oldest-due age + queue depth per Channel | CPU (IO-bound) |
| Fan-out materialiser | Pending chunk count | Request rate |

The best single delivery metric is **oldest-due age**: the age of the oldest Delivery Attempt whose `next_attempt_at` has passed. It directly expresses the user-visible symptom ("Notifications are late") and it is unaffected by queue-depth artefacts from a large one-off fan-out.

Two guards are non-negotiable. First, scaling delivery workers **cannot** exceed the provider's throttle — more workers past that point only produce more `429`s, so the effective ceiling is the [token bucket](../08-rate-limiting-and-throttling/README.md), not the pool. Second, scale-in must drain: a worker receiving `SIGTERM` must stop claiming, finish in-flight work, release leases, and only then exit.

```java
@PreDestroy
void shutdown() {
    claiming.set(false);                                  // stop taking new work
    executor.shutdown();
    if (!executor.awaitTermination(Duration.ofSeconds(45))) {
        executor.shutdownNow();
    }
    leases.releaseAllHeldBy(workerId);                    // unclaimed work becomes due immediately
}
```

Releasing leases on shutdown turns a 30-second stall into a sub-second handover — a small amount of code with a disproportionate effect on deploy-time latency spikes.

## Model / Design

### The claim loop

```java
@Component
public class DeliveryWorker {

    private final AtomicBoolean claiming = new AtomicBoolean(true);
    private final DeliveryAttemptRepository ledger;
    private final ChannelSenderFactory senders;
    private final RateLimiter providerLimiter;
    private final Semaphore concurrency;
    private final ChannelType channel;
    private final Set<Integer> ownedPartitions;

    @Scheduled(fixedDelay = 200)
    public void tick() {
        if (!claiming.get()) return;

        int permits = providerLimiter.acquire(
                "provider:" + channel, BATCH, RateSpec.forChannel(channel));
        if (permits == 0) return;                     // provider at quota: stay queued, do not drop

        List<DeliveryAttempt> batch = ledger.claim(channel, ownedPartitions, permits, leaseDuration());

        for (DeliveryAttempt attempt : batch) {
            concurrency.acquireUninterruptibly();
            CompletableFuture
                .supplyAsync(() -> senders.forChannel(channel).send(attempt), executor)
                .whenComplete((outcome, error) -> {
                    try { ledger.record(attempt, outcome, error); }
                    finally { concurrency.release(); }
                });
        }
    }
}
```

Three things are load-bearing. Tokens are acquired *before* claiming, so a throttled provider leaves work in `PENDING` rather than in `IN_FLIGHT` where the lease sweeper must rescue it. Claims are restricted to owned partitions, so Ordering per Recipient holds. And the semaphore bounds in-flight calls independently of virtual-thread cheapness, because the real limit belongs to the provider.

### Rebalancing without a coordinator

Partition ownership can be held in the database with heartbeats, avoiding a dedicated coordination service:

```sql
CREATE TABLE worker_partitions (
    partition_no  INT PRIMARY KEY,          -- 0..255
    channel       VARCHAR(32) NOT NULL,
    worker_id     VARCHAR(64),
    heartbeat_at  TIMESTAMPTZ
);

-- Claim orphaned partitions: previous owner stopped heartbeating.
UPDATE worker_partitions
   SET worker_id = :me, heartbeat_at = now()
 WHERE channel = :channel
   AND (worker_id IS NULL OR heartbeat_at < now() - INTERVAL '30 seconds')
   AND partition_no IN (
        SELECT partition_no FROM worker_partitions
         WHERE channel = :channel
           AND (worker_id IS NULL OR heartbeat_at < now() - INTERVAL '30 seconds')
         ORDER BY partition_no
         FOR UPDATE SKIP LOCKED
         LIMIT :fairShare)
RETURNING partition_no;
```

`fairShare = ceil(256 / activeWorkerCount)` keeps distribution even without any worker knowing the full membership. Rebalancing is eventually consistent — a brief overlap during handover is possible, which is again why idempotent delivery is required rather than merely desirable.

## Database

```sql
ALTER TABLE delivery_attempts
    ADD COLUMN partition_no     SMALLINT NOT NULL,   -- hash(recipient_id) % 256
    ADD COLUMN lease_expires_at TIMESTAMPTZ,
    ADD COLUMN worker_id        VARCHAR(64);

-- The single most important index in the system: the claim query's access path.
CREATE INDEX idx_claim_path ON delivery_attempts
    (channel, partition_no, next_attempt_at)
    WHERE status IN ('PENDING', 'FAILED');

CREATE INDEX idx_lease_recovery ON delivery_attempts(lease_expires_at)
    WHERE status = 'IN_FLIGHT';

-- Scaling signal, computed cheaply from the claim index.
CREATE VIEW delivery_backlog AS
SELECT channel,
       count(*) AS due,
       now() - min(next_attempt_at) AS oldest_due_age
  FROM delivery_attempts
 WHERE status IN ('PENDING', 'FAILED') AND next_attempt_at <= now()
 GROUP BY channel;
```

A high-churn `delivery_attempts` table generates substantial dead-tuple pressure in PostgreSQL — every status transition is an update, and each update writes a new row version. Two mitigations matter operationally: an aggressive per-table autovacuum scale factor, and range partitioning by `created_at` so completed partitions can be detached and archived rather than vacuumed forever.

```sql
ALTER TABLE delivery_attempts SET (autovacuum_vacuum_scale_factor = 0.02);
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Pool topology | One shared pool | One pool per Channel | Per Channel; shared pools guarantee head-of-line blocking across Channels |
| Partition key | Topic | Recipient ID | Recipient; balanced, and it preserves the only Ordering a user can observe |
| Partition count | Equals worker count | Fixed large virtual count (256) | Fixed virtual; scaling reassigns partitions instead of rehashing keys |
| Exclusivity | Visibility timeout | Row lock + lease | Lease with expiry; both still require idempotent delivery |
| Autoscale signal | CPU | Oldest-due age per Channel | Oldest-due age; delivery workers are IO-bound and CPU under-reports saturation |
| Threading | Bounded platform-thread pool | Virtual threads + semaphore | Virtual threads with an explicit semaphore — the cap belongs to the provider, not the JVM |
| Scheduled jobs | Run on every instance | Advisory-lock singleton | Singleton; duplicate digest jobs are visible to users |
| Scale-in | Terminate | Drain + release leases | Drain; releasing leases converts a stall into an instant handover |

## Interview Angle

- Per-Channel pools with independent concurrency caps is the first thing to state. Anyone proposing a single delivery pool will be asked what happens when SMS latency triples, and there is no good answer.
- Recipient ID as the partition key, justified by *observable* Ordering, is the strong answer. "Partition by Topic" invites the hot-Topic follow-up immediately.
- Little's Law applied out loud — 100/sec × 2 s = 200 in flight — converts a hand-wave about "enough workers" into a number, and interviewers notice.
- Expect "a delivery worker crashes mid-send." The full answer is lease expiry plus a recovery sweeper plus idempotency at the provider (a provider-side idempotency key), because the Message may already have been sent.
- Rejecting CPU as the autoscaling signal for IO-bound delivery work, and naming oldest-due age instead, is a distinguishing operational detail.
- The ceiling argument matters: scaling delivery workers beyond the provider's quota adds `429`s, not throughput. Recognising that the provider's token bucket is the real capacity limit shows the system is understood end to end.

## Key Takeaways

- One worker pool per Channel with per-Channel concurrency caps sized by Little's Law; shared pools guarantee cross-Channel head-of-line blocking.
- Partition by Recipient ID into a fixed number of virtual partitions, so scaling reassigns ownership without rehashing and per-Recipient Ordering survives.
- Exclusive claiming needs a lease with an expiry plus a recovery sweeper; overlap during rebalancing is unavoidable, so delivery must be idempotent.
- Six distinct worker roles with six scaling drivers; scheduled jobs need advisory-lock singleton semantics.
- Autoscale delivery on oldest-due age per Channel, never on CPU, and recognise the provider's quota as the true throughput ceiling.
- Drain on `SIGTERM` and release leases explicitly — it is the difference between a seamless deploy and a minute of delayed Notifications.
