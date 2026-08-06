# Concurrency Checklist

Concurrency checklist for event systems: the races that occur when many workers claim, deliver, retry, and acknowledge the same Messages, and the guarantees each fix actually buys.

Consolidated from [Part IV](../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md). The domain's concurrency problems cluster into five families — **ordering**, **duplicate processing**, **claim and lease races**, **overload**, and **time** — and every item below belongs to one of them.

## Symptom triage

Start from the observed symptom; the tree names the family and therefore which section to work.

```mermaid
flowchart TD
    A["Observed symptom"] --> B{"Wrong final state,<br/>or wrong number of sends?"}
    B -->|"wrong final state<br/>(stale value won)"| C{"Do Events carry a<br/>version or sequence?"}
    C -->|no| D["Ordering family:<br/>partition by key, or add<br/>a version to the Event"]
    C -->|yes| E["Time family:<br/>ordering was derived from<br/>wall clocks across nodes"]
    B -->|"two identical sends"| F{"Both sends from the<br/>same worker or different?"}
    F -->|different| G["Claim / lease family:<br/>lease shorter than p99,<br/>or a non-atomic claim"]
    F -->|same| H["Duplicate-processing family:<br/>dedup key too narrow,<br/>or scoped wrongly"]
    B -->|"nothing sent, no failure recorded"| I["Claim / lease family:<br/>existence-only dedup row<br/>swallowed the Event"]
    B -->|"memory growth then collapse,<br/>or growing lag"| J["Overload family:<br/>unbounded buffer,<br/>no shed policy"]
    B -->|"provider re-breaks<br/>on every recovery"| K["Overload family:<br/>missing jitter, per-instance<br/>Circuit Breakers"]
```

---

## Ordering

- [ ] Ordering requirement stated explicitly: none / per partition key / per Topic. "Ordered" with no scope is not an answer — [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md)
- [ ] Global ordering **not** assumed or promised; it is essentially never provided and costs all parallelism
- [ ] Partition key is the narrowest meaningful entity id (`orderId`, `userId`, `deviceId`), so parallelism scales with entity count
- [ ] One ordering scope processed **serially** — one in-flight Message per key, not per partition-with-concurrent-workers
- [ ] The Ordering-versus-throughput conflict resolved by partitioning, not by hoping concurrency and ordering coexist: 32 workers on one ordered stream is not ordered — [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md)
- [ ] Retry-versus-Ordering tension addressed — a Message that fails and retries later is out of order by construction, so either the key pauses or the handler tolerates reordering — [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
- [ ] Considered **version-guarded writes** (`UPDATE ... WHERE version < :v`) as the cheaper alternative: one predicate makes redelivery *and* reordering both safe with no dedup store — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Per-key sequence numbers on Events, so a Subscriber can detect and discard stale arrivals without transport-level ordering — [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md)
- [ ] Cross-Channel ordering explicitly **not** guaranteed and documented as such; SMS and email race by nature — [III.6](../part-3-architecture/06-multi-channel-routing/README.md)
- [ ] Consumer-group rebalancing accounted for: partition reassignment can hand a key to a new worker while the old one is still processing — [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md)

## Idempotent consumption

- [ ] Side effect classified first: naturally idempotent, version-guarded, or requires a dedup store — most handlers need no dedup table at all — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Idempotency key identifies the **fact** (publisher-assigned `eventId`), never the transmission (broker message id, receipt handle, arrival timestamp)
- [ ] Key scope composite: `(eventId, consumerGroup)` for Subscribers, `(eventId, channel, recipientId)` for Notifications. Dropping `channel` means sending the SMS suppresses the email
- [ ] Claim implemented as a **single atomic statement** — a conditional upsert or a unique-constraint insert. `SELECT` then `INSERT` is the canonical wrong answer: two workers both read "absent" and both process
- [ ] Dedup record carries `status` and a lease, not existence alone; existence-only records permanently lose Events when a worker crashes after claiming
- [ ] The four claim outcomes handled distinctly: `CLAIMED`, `ALREADY_COMPLETED`, `IN_PROGRESS_ELSEWHERE`, `STORE_UNAVAILABLE`
- [ ] `STORE_UNAVAILABLE` **fails closed** (do not ack, do not process) — the outage causing the retry surge is exactly when duplicates spike
- [ ] Permanent failures marked complete rather than released, so a DLQ replay does not re-attempt a Notification that can never succeed
- [ ] Transient failures **release** the claim immediately rather than waiting out the lease, keeping retry latency equal to the backoff schedule
- [ ] Idempotency key **forwarded to the external provider**; the last hazard window lives outside the system and has no internal fix
- [ ] Dedup retention derived from the DLQ replay horizon, not from a round number — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)

## Claim and lease races

- [ ] Claim mechanism named: `FOR UPDATE SKIP LOCKED`, broker visibility timeout, or consumer-group assignment — [II.7](../part-2-domain-model/07-delivery-attempt/README.md), [III.10](../part-3-architecture/10-background-workers-and-scaling/README.md)
- [ ] Lease duration **exceeds p99 handler latency including provider timeouts**. A 5-second lease with a 10-second provider timeout guarantees two workers process every slow Delivery — the same arithmetic error as an under-sized SQS visibility timeout — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Lease renewal (heartbeat) available for genuinely long handlers, instead of one enormous lease that delays all recovery
- [ ] `UNIQUE (target_type, target_id, attempt_number)` present, so a double-claiming worker fails **before** the provider call rather than after — [II.7](../part-2-domain-model/07-delivery-attempt/README.md)
- [ ] Lease reclaim is conditional on expiry (`WHERE status = 'CLAIMED' AND lease_expires_at < now()`), never an unconditional steal
- [ ] Abandoned-claim sweeper exists, and its output count is monitored — a sustained nonzero value means workers are dying mid-Delivery
- [ ] Accepted and documented: reclaiming after a crash may duplicate an external side effect if the dead worker already called the provider. Only a provider-honored idempotency key closes that window
- [ ] The provider call is **outside** any open database transaction; holding a row lock across a network call to a gateway converts provider latency into lock contention
- [ ] Status transitions are conditional (`UPDATE ... WHERE status = :expected`), never blind `SET` — [II.12](../part-2-domain-model/12-state-machines/README.md)
- [ ] Outbox relay claims rows by status, never by a sequence watermark: `BIGSERIAL` values commit out of order and a watermark relay skips rows — [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)
- [ ] Redis or other distributed locks are not the sole correctness mechanism — a database constraint remains authoritative

## Backpressure and overload

- [ ] **Every** queue and buffer is bounded, with an explicit overflow policy. An unbounded buffer is a bug, not a safety margin — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] Overload response chosen per component from backpressure / buffer / shed / scale, knowing autoscaling takes minutes while a buffer fills in seconds
- [ ] Credit-based flow control (prefetch, `max.poll.records`, `request(n)`) preferred over blocking, because outstanding credit is observable
- [ ] Prefetch sized as `concurrency × (1 + processingTime / roundTripTime)`, capped so `prefetch × p99Latency < visibilityTimeout` — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] In-process dispatch never uses an unbounded executor queue — that converts a slow Subscriber into a memory leak — [V.2](../part-5-design-patterns/02-publish-subscribe-pattern/README.md)
- [ ] Blocking chosen only where the Publisher may block; not on an HTTP request thread, and not on a Kafka consumer thread that will be evicted for missing `max.poll.interval.ms`
- [ ] **What sheds first is named**, by urgency class. If nothing is named, something arbitrary will be dropped — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] Coalescing used where Messages supersede each other (price ticks, presence), so shedding loses no current information
- [ ] Bulkheads per Channel and per provider: separate thread pools, queues, and connection pools, so one slow gateway cannot starve the rest — [V.10](../part-5-design-patterns/10-circuit-breaker-pattern/README.md)
- [ ] Concurrency limits set alongside rate limits — 100 SMS/sec at 2 s latency means 200 in flight, and a rate limiter without a concurrency cap is decorative — [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md)
- [ ] Consumer lag exported **per partition and per Subscription**, since an aggregate average hides a single stuck partition — [II.6](../part-2-domain-model/06-subscriber-and-consumer/README.md)

## Retry storm prevention

- [ ] Exponential backoff with **jitter** everywhere; without jitter, everything that failed during an outage retries in lockstep and re-breaks the dependency the moment it recovers — [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
- [ ] Deferred and scheduled sends jittered **deterministically** from the recipient id, so the spread is stable across restarts and retries — [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md)
- [ ] Quiet-hours release spread across a window; otherwise every deferred Notification in a timezone fires at 08:00:00 and the provider throttle becomes the bottleneck — [II.10](../part-2-domain-model/10-preference/README.md)
- [ ] Retry budget bounded on all three axes — max attempts, max elapsed time, Message TTL — so nothing retries forever
- [ ] `429` responses respected: `Retry-After` honoured, and the retry counted against the budget rather than treated as free
- [ ] Circuit Breaker state **shared across workers** (Redis or a shared store), not per-instance — per-instance breakers in a 50-pod fleet trip 50 times independently — [V.10](../part-5-design-patterns/10-circuit-breaker-pattern/README.md)
- [ ] `ChannelSender` instances are shared singletons from a Factory. A sender constructed per Delivery gets a fresh breaker whose every attempt is the first, so it can never trip — producing the maximum possible retry storm while reporting healthy — [V.5](../part-5-design-patterns/05-factory-pattern/README.md)
- [ ] Half-open probing concurrency-limited, so recovery is tested by a trickle rather than met with the whole backlog
- [ ] Poison Messages detected and diverted, so a deterministically failing Message cannot livelock a partition — [II.11](../part-2-domain-model/11-dead-letter/README.md)
- [ ] DLQ replay is rate-limited; replaying 200 000 dead letters at full speed is a self-inflicted outage
- [ ] Nested retries audited: a retrying HTTP client inside a retrying handler inside a redelivering broker multiplies into hundreds of provider calls per Event

## Time and clocks

- [ ] All authoritative timestamps (lease expiry, `next_attempt_at`, TTL) computed **server-side**, never trusted from a client or a worker's local clock — [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md)
- [ ] Ordering never derived from comparing wall-clock timestamps across nodes; broker sequence, per-key sequence numbers, or database transaction order used instead
- [ ] Three timestamps kept separate: `occurredAt`, `recordedAt`, `publishedAt` — collapsing them makes drift undiagnosable
- [ ] Lease and TTL arithmetic done against a single clock source (the database's `now()`), not against each worker's clock
- [ ] Monotonic clocks used for measuring durations; wall clocks can jump backwards under NTP correction
- [ ] Quiet hours evaluated in the **Recipient's** timezone, using the stored zone id, and re-evaluated at send time rather than at enqueue time — [II.10](../part-2-domain-model/10-preference/README.md)
- [ ] Logical clocks (Lamport, vector, or hybrid logical) reserved for where causality genuinely matters, not applied by default — [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md)
- [ ] Webhook signature timestamp tolerance chosen with clock skew in mind: too tight rejects legitimate requests, too loose permits replay — [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md)

## Publication atomicity

- [ ] No dual write anywhere: a state change and its Event publication are one transaction via the **Outbox** — [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)
- [ ] `eventId` assigned inside the business transaction and written into the outbox row, so it survives republish, replay, and DLQ recovery
- [ ] Outbox relay is at-least-once and its duplicates are expected; downstream Deduplication is the counterpart, not an optional extra
- [ ] Multi-step reactions to an Event have an explicit Saga with compensating actions, and Saga progress is durably tracked so a crash mid-flow is recoverable — [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)
- [ ] Consistency model stated **per component**, not for the system as a whole: ingestion and Delivery normally sit on opposite sides of the CAP choice — [IV.6](../part-4-distributed-systems/06-cap-theorem-and-consistency/README.md)

## Verification

- [ ] Each race has a **test that fails without the fix**: concurrent claims, redelivery after ack loss, crash between claim and completion, reordered arrival, lease expiry mid-Delivery
- [ ] Duplicate-Delivery rate and abandoned-claim count are metrics, not assumptions
- [ ] A chaos exercise has been run: kill a worker mid-Delivery, and confirm the Message is neither lost nor double-sent beyond the documented window
- [ ] Load test at a rate above the provider's throttle, confirming the system slows rather than drops — [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md)

---

## The five failure families, compressed

| Family | Symptom | Primary fix | Chapter |
|---|---|---|---|
| Ordering | State converges to the wrong value | Partition by key + serial per key, or version guard | [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md) |
| Duplicate processing | Two identical Notifications | Composite idempotency key + atomic claim | [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| Claim / lease race | Double send, or Event silently lost | Conditional upsert with status + lease, sized > p99 | [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| Overload | Memory growth, then a hard collapse | Bounded buffers, credit-based flow, named shed priority | [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) |
| Time | Ordering wrong, leases expiring early | Server-side clock, sequence numbers, three timestamps | [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md) |

Full reasoning: [Part IV, Chapters 1–10](../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md). Related: [Design Checklist](design-checklist.md), [Database Checklist](database-checklist.md), [Decision Trees](decision-trees.md), [Glossary](glossary.md).
