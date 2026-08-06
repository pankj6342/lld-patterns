# Optimization and Tradeoffs

> Every consequential tradeoff in the book, consolidated into one place with a stated position and the criterion that decides it.

**Depends on:** [Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Push vs Pull Delivery](../../part-3-architecture/03-push-vs-pull-delivery/README.md), [Broker Architectures](../../part-3-architecture/02-broker-architectures/README.md), [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md), [Follow-up Questions](../03-follow-up-questions/README.md)
**Used by:** [Interview Checklist](../05-interview-checklist/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)

## Core Idea

A tradeoff answer is only worth points if the *criterion* is stated. "I'd use pull" is a preference; "I'd use pull because the Subscriber owns its own rate and I don't have to build credit-based flow control" is judgment. This chapter is the criterion for each decision, in the order the decisions arise.

Optimization in event systems is also unusually asymmetric: the expensive resource is almost never CPU. It is Deliveries (the Fan-out multiplier), durable writes per Event, and human time spent debugging an unobservable pipeline.

## Concept

### The five decisions that dominate cost

```mermaid
flowchart TD
    D1{"Durable, or transient?"} -->|Transient| C1["Cost: near zero.<br/>Risk: silent loss"]
    D1 -->|Durable| D2{"In-process, DB table,<br/>or external broker?"}
    D2 -->|"DB table"| C2["Cost: one table + a claim query.<br/>Ceiling ~ low thousands/sec"]
    D2 -->|Broker| C3["Cost: infrastructure + ops.<br/>Ceiling: partitions × per-partition rate"]
    C2 --> D3{"Fan-out multiplier?"}
    C3 --> D3
    D3 -->|"1:few"| C4["Deliveries ≈ Events.<br/>Per-attempt records affordable"]
    D3 -->|"1:millions"| C5["Deliveries dominate everything.<br/>Coalesce, or fan out on read"]
    C4 --> D4{"Exactly-once effect required?"}
    C5 --> D4
    D4 -->|No| C6["No dedup store"]
    D4 -->|Yes| C7["One durable dedup write per<br/>(Event × Subscriber × Channel)"]
    C6 --> D5{"Per-attempt Delivery records?"}
    C7 --> D5
    D5 -->|Yes| C8["Debuggable. Storage ∝ Deliveries.<br/>Partition by time, DROP old"]
    D5 -->|No| C9["Cheap and blind"]
```

Read the leaves as a bill. A design that is durable, broker-backed, fanning out 1:200, exactly-once, with per-attempt records, writes roughly `200 × (1 broker append + 1 dedup row + 1 attempt row)` per published Event. That arithmetic — not CPU — is what makes or breaks the design at volume, and stating it out loud is what makes an optimization discussion concrete.

### Push vs pull

**Position: pull between services, push on the last hop.**

The criterion is who absorbs the mismatch. Pull is intrinsically credit-based — the Subscriber fetches only what it asked for — so Backpressure requires no additional machinery. Push requires explicit flow control, per-target rate limits, and a circuit breaker per destination, all of which must be built.

Push is nonetheless mandatory where the Subscriber cannot poll: a browser, a mobile device, a third-party webhook endpoint, an SMS gateway. So the practical shape of almost every real system is pull internally, push on the final hop, and the guarantee is computed per hop.

The hybrid worth naming: **notify-then-pull**. Push a tiny "something changed" signal and let the Subscriber pull the payload at its own rate. This gets push latency with pull Backpressure, and it is the right answer when payloads are large or Subscribers are heterogeneous.

### Synchronous vs asynchronous

**Position: synchronous only when the caller's correctness depends on the outcome.**

Synchronous Delivery couples the Publisher's latency and availability to every Subscriber's — three handlers at 50 ms each means the publish call takes 150 ms and fails if any one of them is down. That is acceptable inside a process for in-memory projections, and unacceptable across a network.

The subtle version of this mistake is *async by thread pool without durability*, which converts a latency problem into a data-loss problem. Asynchronous means "durable now, processed later," not "handed to a thread and forgotten."

### In-process bus vs DB-table queue vs external broker

**Position: do not skip the middle option.**

| Option | Correct when | Ceiling | Real cost |
|---|---|---|---|
| In-process bus | Same process, transient, self-superseding, no replay | Process lifetime | Zero infra, zero durability |
| Postgres table as queue | Durable needed, throughput ≤ low thousands/sec, already running Postgres | Row-lock contention on the claim query | One table, `SELECT ... FOR UPDATE SKIP LOCKED`, a worker |
| External broker | Multi-consumer Fan-out, replay, cross-service, high throughput | Partitions × per-partition rate | New infrastructure, ops burden, an extra failure domain |

The table-as-queue option is chronically overlooked, and it is the correct answer more often than interview folklore suggests. A waitlist notifier is durable *without a broker* because the waitlist table already is the queue; adding Kafka to it buys nothing and costs an operational dependency. Every outbox implementation is this same pattern.

Migrate to a broker when a specific need appears: independent Fan-out to several consumer groups, replay from history, throughput beyond a single database's claim-query capacity, or a hard requirement to decouple deployment lifecycles.

### At-least-once vs exactly-once: what exactly-once costs

**Position: at-least-once transport plus an idempotent effect. Never claim exactly-once from the transport.**

The transport cost of at-least-once is trivial — a retry loop. The real bill for an exactly-once *effect* is:

- One durable dedup write per `(eventId, consumerGroup, channel, recipientId)`, on the hot path, before the side effect.
- A dedup store retained for the DLQ replay horizon, with partitioned retention so cleanup is a `DROP TABLE` rather than a mass `DELETE`.
- Latency: the claim write sits in front of every Delivery.
- Complexity: the claim needs a status and a lease, because a crash between claim and completion otherwise loses the Event permanently.
- A provider that honours an idempotency key, or the final window stays open regardless.

Which is why the highest-leverage optimization is to *avoid needing the store*: a version-guarded `UPDATE ... WHERE version < :v` is safe against redelivery and reordering simultaneously, with no extra storage and no extra latency.

```sql
-- Exactly-once effect with zero dedup infrastructure:
-- stale redeliveries and out-of-order arrivals both update 0 rows.
UPDATE recipient_state
   SET status = :status, version = :version, updated_at = now()
 WHERE id = :id AND version < :version;
```

### Fan-out on write vs on read

**Position: fan out on write by default; switch to read-time merge only for the heavy tail.**

Write-time Fan-out precomputes a Recipient's inbox: expensive at publish, trivial at read, and it makes Delivery individually trackable and retryable — which is why notification systems, where each Delivery has its own retry and Acknowledgment state, are write-time by nature. Read-time merge is cheap at publish and expensive at read, and it cannot express per-Recipient Delivery state at all.

The hybrid is the actual production answer for skewed audiences: write-time for ordinary Recipients, read-time for the celebrity account with 40 million followers whose write-time Fan-out would be a 40-million-row insert per post.

The cheapest optimization in this whole area is not a strategy choice — it is **coalescing**. Ten "someone liked your post" Events becoming one "10 people liked your post" Notification reduces Deliveries by an order of magnitude *without losing information*, which no shedding technique can claim.

### DLQ vs log-and-drop

**Position: a DLQ when the Event is recoverable and someone will act on it; log-and-drop when the data is self-superseding.**

The honest test is a question: *if this lands in the DLQ, what will a human do with it?* If the answer is "nothing," the DLQ is a landfill with monitoring overhead, and a counter plus a sampled log line is the correct design. Concretely:

| Situation | Choice |
|---|---|
| Payment webhook to a merchant fails 5× | DLQ. A human replays it after the merchant's endpoint is fixed. |
| An OTP SMS is 20 minutes stale | Drop with a reason, and count it. Replay is harmful. |
| One 10 Hz temperature reading fails | Drop. The next arrives in 100 ms. |
| A malformed Event fails schema validation | DLQ — but as a *bug report*, alerted on, not replayed. |
| DEBUG log line lost under buffer pressure | Drop, and increment a dropped-count metric. |

A DLQ without depth alerting, retained envelope plus failure classification, a replay tool, and a dedup window that outlives its retention is not a DLQ — it is a queue nobody reads.

### Observability cost

**Position: keep per-attempt Delivery records for Notification-scale traffic, aggregate for telemetry-scale.**

Per-attempt rows are the only thing that answers "why didn't it arrive?", and they are the difference between a 10-minute investigation and an unanswerable ticket. At thousands of Deliveries per second this is affordable with time-range partitioning, short retention on success rows, and long retention on failures. At millions per second it is not, and the answer becomes counters plus sampled traces plus a `correlationId` that survives across hops.

## Model / Design

The consolidated decision table. Each row is a position, not a menu.

| Decision | Options | Position | Deciding criterion |
|---|---|---|---|
| Delivery direction | Push / pull / notify-then-pull | Pull internally, push on last hop | Who can absorb rate mismatch without new machinery |
| Sync vs async | Sync / async-durable / async-in-memory | Async-durable unless the caller's correctness depends on the result | Whether loss on restart is acceptable |
| Transport | In-process / DB table / broker | Cheapest option that meets durability + Fan-out + replay needs | Replay and multi-consumer Fan-out force a broker; nothing else does |
| Topic granularity | One global / per context / per Event type | Per bounded context or aggregate type | Subscriber selectivity vs provisioning friction |
| Guarantee | At-most / at-least / exactly-once effect | At-least-once + idempotent effect | Is loss a defect; is a duplicate effect a defect |
| Dedup mechanism | None / version guard / dedup store | Version guard where the effect is a write; store only for external effects | Shape of the side effect |
| Dedup window | Round number / derived | Derived from DLQ retention | Longest possible gap between two Deliveries of one fact |
| Ordering scope | None / per key / global | Per key, or none plus version guards | Narrowest scope that satisfies the domain |
| Fan-out | On write / on read / hybrid | On write, hybrid for skewed audiences | Read:write ratio and audience skew |
| Overload response | Backpressure / buffer / shed / scale | All four, applied by situation; never scaling alone | Can the Publisher be slowed; is the buffer durable |
| Shed policy | Arbitrary / priority / coalesce / deadline | Deadline-based first, then coalesce, then priority | Deadline dropping is automatically correct — expired work has zero value |
| Retry timing | Fixed / exponential / exponential + jitter | Exponential with jitter, always | Synchronized retries are a self-inflicted thundering herd |
| Failure terminal | DLQ / drop | DLQ when a human will act; drop when self-superseding | What happens to the row after it lands |
| Delivery records | Per attempt / counters only | Per attempt at Notification scale; counters at telemetry scale | Deliveries per second vs debuggability |
| Breaker granularity | Global / per provider / per endpoint | Per provider, per endpoint for webhooks | Blast radius of one bad destination |

### The optimizations ranked by leverage

1. **Coalesce.** Order-of-magnitude Delivery reduction, no information lost. Nothing else comes close.
2. **Split Topics by guarantee class.** Telemetry at at-most-once and business Events at at-least-once, rather than paying durability and Deduplication for everything.
3. **Version-guarded writes instead of a dedup store.** Removes a hot-path durable write and makes reordering safe for free.
4. **Batch produce, fetch, and commit.** Order-of-magnitude throughput, purely mechanical.
5. **Deadline-based dropping.** Under backlog the queue drains faster than it fills, with no threshold tuning.
6. **Cache Templates and Preferences.** Both are read on every Delivery and change rarely — the highest hit-rate cache in the system ([Caching](../../part-3-architecture/09-caching/README.md)).
7. **Partition-and-DROP retention** for `delivery_attempts` and `processed_events`, instead of bulk `DELETE`, which floods WAL exactly when the system is busiest.

## Interview Angle

- Lead with the criterion, then the choice. Interviewers are grading the decision function, not the decision.
- Naming the DB-table-as-queue option before reaching for Kafka signals real experience, because it is the choice a cost-conscious engineer actually makes at low throughput.
- Quantifying the exactly-once bill — one durable write per Event per Subscriber per Channel, plus retention, plus latency, plus a provider that honours the key — separates a candidate who has implemented it from one who has read about it.
- Coalescing is under-mentioned and disproportionately impressive: it is the only load-reduction technique that loses no information, and it is what every social platform actually does.
- Refuse false symmetry. Some tradeoffs are not tradeoffs: jitter on retries, bounded queues, and acking after processing have no legitimate opposing side. Presenting them as balanced options reads as uncertainty.

## Key Takeaways

- The expensive resources are Deliveries, durable writes per Event, and debugging time — not CPU. Do the multiplication out loud.
- Pull internally, push on the last hop, and compute the Delivery Guarantee per hop.
- Between an in-process bus and a broker sits a Postgres table with a claim query, and it is frequently the right answer.
- Exactly-once is a bill: a durable dedup write per `(Event, Subscriber, Channel)`, retention sized to DLQ replay, added latency, a lease, and a provider that honours the key. Avoid the bill with version-guarded writes where possible.
- Add a DLQ only where a human will act on its contents; otherwise drop with a counter and a reason.
- Coalescing is the highest-leverage optimization in the domain, and deadline-based dropping is the only self-correcting shed policy.
- Next: [Interview Checklist](../05-interview-checklist/README.md) compresses all of this into a scannable pre-flight list.
