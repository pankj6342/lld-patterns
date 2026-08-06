# Follow-up Questions

> The standard escalation probes that arrive once the initial design is on the whiteboard, and the shape of an answer that survives them.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Common Mistakes](../02-common-mistakes/README.md), [Delivery Guarantees Deep Dive](../../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md), [Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
**Used by:** [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)

## Core Idea

Follow-ups are not random stress tests. Each one attacks a specific link in the chain, and interviewers reach for them in a predictable order: first durability, then duplicates, then scale, then Ordering, then operations. A candidate who recognizes which link is under attack answers in one sentence and then extends; a candidate who does not starts redesigning.

Each entry below gives the probe, what is actually being tested, and the shape of a strong answer — the claim first, then the mechanism, then the residual risk.

## Concept

```mermaid
flowchart LR
    subgraph L1["Durability probes"]
        A1["Subscriber down an hour"]
        A2["Broker restarts"]
        A3["Publisher crashes mid-publish"]
    end
    subgraph L2["Correctness probes"]
        B1["Delivered twice"]
        B2["Ordering within a user"]
        B3["Out-of-order arrival"]
    end
    subgraph L3["Scale probes"]
        C1["1M Events/sec"]
        C2["Fan-out to 10M Recipients"]
        C3["One slow Subscriber"]
    end
    subgraph L4["Operational probes"]
        D1["Provider down for hours"]
        D2["User never got the SMS"]
        D3["Bad code acked everything"]
    end
    L1 --> L2 --> L3 --> L4
```

### "What if a Subscriber is down for an hour?"

**Probed:** whether durability was a decision or an accident, and whether the answer distinguishes buffering from replay.

**Strong answer.** "Nothing is lost, because the Event is durable independent of Delivery. Which mechanism depends on the broker model: with a retained log the Subscription resumes from its committed offset and burns down consumer lag; with a delete-on-ack queue the Messages stay until acked or until retention/TTL expires. Two things then matter. Capacity: an hour of backlog at 5k Events/sec is 18M Messages, so the Subscriber must consume *faster* than the arrival rate — if it can only match it, it never catches up, so I'd add partitions and consumer instances to drain it. And staleness: some Notifications should not be sent an hour late, so an `expires_at` on the Message lets the worker discard expired work at near-zero cost instead of sending a stale 'your driver is arriving' push."

The residual risk to name: retention. If the outage exceeds broker retention, data *is* lost, and the only recovery is source replay from the outbox.

### "What if the same Event is delivered twice?"

**Probed:** whether at-least-once was chosen deliberately, and whether the three dedup decisions exist.

**Strong answer.** "It will be — I chose at-least-once, so redelivery is certain and the question is only whether the second Delivery is harmless. First I classify the side effect. A `SET status = 'PAID'` write is naturally idempotent and needs nothing; a version-guarded `UPDATE ... WHERE version < :v` is safe against redelivery *and* reordering with one clause; only non-idempotent effects — an `INSERT`, a webhook POST, an SMS — need a dedup store. For those, the key is the publisher-assigned `eventId`, never a broker message id, because SQS assigns a new id on republish and Kafka offsets change on replay. The scope is `(eventId, consumerGroup, channel, recipientId)` — dropping `channel` means sending the SMS suppresses the email. The window is derived from the DLQ replay horizon, so a 14-day DLQ implies at least 14 days of dedup records. And for the SMS itself I pass the same key to the provider, because the last gap — provider received it, our ack timed out — cannot be closed from inside our system."

Full mechanics in [Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md).

### "How do you scale to 1M Events per second?"

**Probed:** whether scaling is reasoned from partitioning and batching, or from "add more servers."

**Strong answer, in the order that matters:**

1. **Partition count sets the ceiling.** Throughput is `partitions × per-partition throughput`, and consumer parallelism cannot exceed partition count within a group. 1M/sec at ~10k/sec per partition is ~100 partitions minimum, sized with headroom because repartitioning a keyed Topic is disruptive.
2. **Batch everywhere.** Batched produce with compression, batched fetch, batched database writes. Per-batch versus per-Event commits is an order of magnitude, not a percentage.
3. **Do not persist per-attempt rows for every Event at this volume.** Delivery records are essential for Notifications (thousands/sec) and unaffordable for telemetry (millions/sec), where the answer is aggregate counters plus sampled traces.
4. **Push the Fan-out decision.** 1M Events/sec consumed 1:1 is a throughput problem; 1M/sec with 200 Subscriptions is 200M Deliveries/sec and something is wrong — that is where fan-out-on-read or coalescing enters ([Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md)).
5. **Ask whether every Event needs the same guarantee.** Telemetry at 1M/sec is usually at-most-once and self-superseding; the 500/sec of business Events inside it need at-least-once and Deduplication. Splitting Topics by guarantee class is the cheapest single optimization available.

### "What if Ordering matters within a user but not globally?"

**Probed:** whether Ordering scope is understood as a partitioning decision with a throughput price.

**Strong answer.** "That is per-key Ordering, the normal case. I set `partitionKey = userId`, so all Events for one user land in one partition and are consumed serially by one consumer in the group. Parallelism then scales with the number of users rather than worker count — 100 partitions gives 100-way parallelism while preserving per-user order. Three things break it: retries with backoff reorder a stream by construction, so a failed Message must park its whole key rather than being retried independently; concurrent handlers inside one consumer silently undo partition Ordering, so it is one thread per key; and a rebalance can hand a partition to a new owner while the old one is still processing, so the handler must still tolerate reordering. If per-user volume is skewed — one user generating 40% of Events — that partition is hot, and the fix is a composite key or accepting the skew, not more partitions."

The cheaper alternative worth volunteering: carry a version or sequence number in the Event and have the Subscriber discard stale writes. That gives per-entity correctness without buying transport Ordering at all ([Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md)).

### "What if one Subscriber is much slower than the others?"

**Probed:** isolation, and whether Fan-out was designed as independent Deliveries.

**Strong answer.** "Each Subscription has its own Delivery tracking, its own retry state, and its own consumption position, so a slow Subscriber accrues its own consumer lag and does not affect its peers — that is the structural difference from an in-process Observer bus, where a slow handler blocks the publishing thread. Within one worker fleet I isolate per Channel with a bounded queue and its own concurrency cap, so a stalled SMS provider cannot consume all threads and starve email. And I'd alert on per-Subscription lag rather than global throughput, because global throughput looks healthy while one Subscription falls a day behind."

### "What if the SMS provider is down for two hours?"

**Probed:** whether Retry, breaker, and DLQ interact coherently rather than each existing in isolation.

**Strong answer.** "Retrying 80,000 pending Notifications against a dead provider is self-harm — it burns workers and hammers the provider while it recovers. A circuit breaker per provider trips on failure rate, and while open, Deliveries are *parked, not failed*: they keep their retry budget and are rescheduled rather than counted as attempts, otherwise a two-hour outage exhausts every budget and dumps everything in the DLQ. Half-open probes test recovery. Meanwhile I'd fail over by Channel where the Notification allows it — an OTP can go to push if SMS is down — and shed P3 marketing so the drain-down prioritizes P0. The residual decision is TTL: a two-hour-old 'your code is 123456' should expire, not be delivered."

See [Circuit Breaker Pattern](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md) and [Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md).

### "A user says they never received the notification. What do you check?"

**Probed:** Q10, the question skipped most often, and the one that decides whether the system is operable.

**Strong answer, as a lookup path:**

```mermaid
flowchart TD
    U["Recipient reports non-delivery"] --> E{"Does the Event exist?"}
    E -->|No| P["Publisher bug or outbox never drained.<br/>Check outbox rows unpublished"]
    E -->|Yes| N{"Was a Notification created<br/>for this Recipient?"}
    N -->|No| A["Audience resolution or Preference<br/>suppressed it — check suppression reason"]
    N -->|Yes| D{"Delivery Attempt rows?"}
    D -->|None| S["Stalled: non-terminal and not progressing.<br/>Stall detector should have caught it"]
    D -->|"All FAILED_*"| F["Read error_class;<br/>check DLQ for the terminal row"]
    D -->|"SUCCEEDED, no receipt"| R["Two-phase ack: provider accepted<br/>but never confirmed. Query provider_message_id"]
    D -->|"Notification DELIVERED"| C["Delivered on our side.<br/>Carrier filtering / device settings"]
```

"The artifacts that make this possible are decided at design time, not incident time: per-attempt Delivery rows with `error_class` and `provider_message_id`, a `correlationId` propagated from the Publisher through to the provider call, suppression recorded as a terminal state with a reason, and a stall detector for non-terminal Messages that stopped progressing."

### "What if a bug caused your consumer to ack Events without processing them?"

**Probed:** whether recovery has a third mode beyond broker redelivery and DLQ replay.

**Strong answer.** "This is the worst class, because neither the broker nor the DLQ has any record — the Events were acked. Redelivery cannot help and there is nothing in the DLQ to replay. Recovery has to come from the source: republish from the outbox for the affected window, or reset the consumer-group offset to before the deploy. Both work only if two things were done in advance — outbox rows retained for a window rather than deleted on publish, and Subscribers idempotent so a bulk replay does not double-send. That is the second reason to keep published outbox rows, after audit."

### "A new Subscriber needs the last 30 days of Events."

**Probed:** whether the difference between a retained log and a delete-on-ack queue was understood at Q2b.

**Strong answer.** "This is a replay requirement, and it decides the broker model rather than being bolted on. A retained log lets a new consumer group start at the earliest offset and read history; a delete-on-ack queue physically cannot, because acked Messages are gone. If the current design is queue-based, the replay source is the Event store or outbox, driven through the normal publish path so filters, dedup, and retries all apply. The thing to be careful about: replaying 30 days at full speed will trip rate limits and, if the Subscriber sends Notifications, mail 30 days of stale content to real users. Replay should be throttled, and Notification-producing Subscribers should be excluded or run against a suppressed sink."

### "How do you evolve the Event schema without breaking Subscribers?"

**Probed:** contract thinking.

**Strong answer.** "Additive-only changes on the payload, `schemaVersion` in the envelope, consumers ignoring unknown fields, and no removal or type change of a field without publishing a new Event version alongside the old one until Subscribers migrate. Integration Events get a narrowed, deliberately versioned shape precisely so internal refactors do not leak. Where a schema registry is available, compatibility checks belong in CI, not in review."

### "How do you test this?"

**Probed:** whether the failure paths are treated as first-class behaviour.

**Strong answer.** "Three layers. Unit tests on the handler with an injected `IdempotencyToken`, asserting that the same envelope processed twice produces one side effect. Integration tests against a real broker in Testcontainers, covering redelivery after a nack, budget exhaustion routing to the DLQ, and per-key Ordering across a rebalance. And fault injection: fail the provider, fill the bounded queue, expire the lease mid-processing. Those three paths hold the defects, and happy-path tests exercise none of them."

## Model / Design

Which probe attacks which link, and what a weak answer sounds like:

| Probe | Link under attack | Weak answer |
|---|---|---|
| Subscriber down an hour | Durability, Subscription position | "It'll retry" |
| Delivered twice | Idempotency | "The broker handles it" |
| 1M Events/sec | Topic partitioning, batching | "Add more consumers" |
| Ordering within a user | Ordering scope | "Use a single queue" |
| One slow Subscriber | Fan-out isolation | "Increase the thread pool" |
| Provider down two hours | Retry budget + breaker | "Keep retrying until it's back" |
| Never received | Observability | "Check the logs" |
| Consumer acked without processing | Source replay | "Restore from backup" |
| Needs 30 days of history | Broker model | "Read from the queue again" |
| Schema change | Contract versioning | "Update all consumers together" |

## Interview Angle

- Answer with the claim first ("it will be delivered twice — that's the guarantee I chose"), then the mechanism, then the residual risk. Naming the residual risk is what makes the answer sound experienced rather than rehearsed.
- The strongest answers reference a decision made earlier in the interview. "As I said when I chose at-least-once…" demonstrates that the design is coherent rather than assembled per question.
- Several probes are traps testing whether an earlier claim holds. "Ordering within a user, and 32 workers?" is checking whether per-key serialization was understood. Answer the arithmetic, not the sentiment.
- Volunteer the residual gap at the provider boundary. Every candidate can describe internal Deduplication; far fewer say "the provider must honour the idempotency key, otherwise the last window stays open."
- When a probe reveals a genuine gap, say so and state the fix in terms of what changes: "I don't have replay in this design because I chose a delete-on-ack queue at Q2b. If replay is a requirement, that decision flips to a retained log and the Subscriber code is unaffected."

## Key Takeaways

- Follow-ups escalate in a fixed order — durability, duplicates, scale, Ordering, operations — and each attacks a known link in the chain.
- "Down for an hour" is a capacity and staleness question, not just a durability one: drain rate must exceed arrival rate, and stale Notifications should expire.
- Scale answers start with partition count and batching; "more consumers" without more partitions changes nothing.
- Per-key Ordering is the real requirement; retries, in-consumer concurrency, and rebalances are the three things that break it.
- A provider outage requires parking Deliveries without consuming retry budget, or the outage empties everything into the DLQ.
- The observability answer must be a concrete lookup path over Delivery records, suppression reasons, and `correlationId` — not "check the logs."
- Next: [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md) consolidates the decisions these probes keep landing on.
