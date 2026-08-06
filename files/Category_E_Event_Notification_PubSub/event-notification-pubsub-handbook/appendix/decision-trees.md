# Decision Trees

The recurring branching decisions in event, notification, and pub-sub design, each reduced to a tree that can be walked in under a minute.

These are zoom-ins on the ten-question framework in [Part I, Chapter 9](../part-1-foundations/09-glossary-and-decision-framework/README.md). That framework says *which* questions to ask and in what order; these trees answer the four or five questions that have real branching structure rather than a single defensible default. Every leaf names the choice and the chapter that justifies it.

---

## Tree 1: Which Delivery Guarantee?

The entry point, because the answer constrains ack timing, retry design, and whether a dedup store is needed at all. Two questions decide it: **is loss a defect**, and **is a duplicate effect a defect**.

```mermaid
flowchart TD
    A["Is losing this Message<br/>a defect the business would notice?"] -->|"no — the next Message<br/>supersedes it"| B["At-most-once.<br/>Ack before processing.<br/>Metrics, presence, price ticks, log lines"]
    A -->|yes| C{"Is a duplicate effect<br/>a defect?"}
    C -->|"no — the effect is<br/>naturally idempotent"| D["At-least-once, no dedup store.<br/>Ack after processing"]
    C -->|yes| E{"Is the side effect<br/>inside one transactional<br/>boundary?"}
    E -->|"yes — same DB,<br/>or Kafka-to-Kafka"| F["Transactional consumption.<br/>The only honest 'exactly-once'"]
    E -->|"no — external provider,<br/>HTTP, SMS, email"| G{"Can the effect be made<br/>conditional on a version?"}
    G -->|yes| H["Version-guarded write:<br/>conditional UPDATE on version.<br/>Safe against redelivery AND reordering"]
    G -->|no| I["At-least-once + Deduplication.<br/>Composite key, status + lease,<br/>window from DLQ horizon"]
    I --> J["Forward the idempotency key<br/>to the provider — the last<br/>window is outside the system"]
```

Two things this tree deliberately refuses to offer. There is no leaf labelled "exactly-once delivery" for an external Channel, because none exists; the honest answer is at-least-once Delivery with an idempotent effect. And the version-guard leaf is placed *before* the dedup-store leaf on purpose — it is the cheaper answer and it is skipped far too often.

Reference: [I.6](../part-1-foundations/06-delivery-guarantees/README.md), [IV.1](../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md), [IV.2](../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md), [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md).

**The per-hop rule.** Walk this tree once per hop, not once per system. The end-to-end guarantee is the **weakest** hop, and duplicate counts multiply across hops: an at-least-once ingestion feeding an at-least-once fan-out feeding an at-least-once provider call can produce 8 Notifications from one Event if every hop retries twice.

---

## Tree 2: Push or pull?

Answered per hop. A pull-internally, push-on-the-last-hop system is the normal shape, not a compromise.

```mermaid
flowchart TD
    A{"Is the Subscriber a process<br/>you operate?"} -->|"no — third-party endpoint,<br/>mobile device, browser"| B["Push is forced.<br/>Add explicit Backpressure:<br/>bounded queue + rate limit + breaker"]
    A -->|yes| C{"Latency requirement?"}
    C -->|"sub-second, human-facing"| D{"Is the Subscriber<br/>addressable and always up?"}
    D -->|yes| E["Push, with a bounded<br/>queue per Subscriber"]
    D -->|"no — may be down,<br/>behind NAT, or bursty"| F["Pull with long polling:<br/>push-like latency,<br/>pull's Backpressure"]
    C -->|"seconds to minutes<br/>is acceptable"| G["Pull. Intrinsically<br/>backpressured, replayable,<br/>scales by adding Consumers"]
    B --> H{"Many heterogeneous<br/>Subscribers with different<br/>speeds?"}
    E --> H
    H -->|yes| I["Per-Subscriber isolation:<br/>separate queue, concurrency cap,<br/>and Circuit Breaker"]
    H -->|no| J["Shared worker pool<br/>is sufficient"]
```

The decisive question is the first one, and it is about ownership rather than latency: if the Subscriber cannot be asked to fetch, push is not a preference but a constraint, and the entire Backpressure burden moves onto the sender.

Reference: [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md), [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md), [I.3](../part-1-foundations/03-classification-framework/README.md).

---

## Tree 3: In-process broker, external broker, or third-party gateway?

Three tiers, not two. Most designs need more than one simultaneously — an in-process bus inside the service, an external broker between services, and a gateway on the last hop to a human.

```mermaid
flowchart TD
    A{"Do Publisher and Subscriber<br/>live in the same process?"} -->|yes| B{"Is losing the Event<br/>on restart acceptable?"}
    B -->|yes| C["Tier 1: in-process broker.<br/>Bounded queue mandatory.<br/>Logging, in-app hooks, cache invalidation"]
    B -->|no| D["Tier 1 is wrong:<br/>durability requires a store.<br/>Go to Tier 2 — or use the<br/>database as the broker"]
    A -->|no| E{"Is the final Recipient<br/>a human on Email, SMS,<br/>or Push?"}
    E -->|yes| F["Tier 3: third-party gateway.<br/>Two-phase ack, provider quotas,<br/>provider error taxonomy,<br/>Circuit Breaker per provider"]
    E -->|no| G{"Volume, and does replay<br/>or Ordering matter?"}
    G -->|"low volume, no replay,<br/>Postgres already present"| H["Database as broker:<br/>outbox + SKIP LOCKED workers.<br/>One fewer system to operate"]
    G -->|"high volume, replay,<br/>per-key Ordering, many Subscribers"| I["Tier 2: external log broker<br/>(Kafka / Redis Streams)"]
    G -->|"point-to-point work queue,<br/>no replay needed"| J["Tier 2: managed queue (SQS).<br/>Leases and redrive built in"]
    D --> H
```

The `H` leaf is the one most often skipped for reasons of fashion. A Postgres outbox drained by `SKIP LOCKED` workers handles a genuinely large volume of Deliveries, and it removes a whole distributed system from the operational surface. Reach for Tier 2 when replay, per-key Ordering across many Subscribers, or throughput beyond what a single database can absorb becomes a real requirement — not before.

Reference: [III.2](../part-3-architecture/02-broker-architectures/README.md), [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md), [I.5](../part-1-foundations/05-channel-models/README.md).

---

## Tree 4: Retry, DLQ, drop, or suppress?

The most consequential tree in the book, because three of these four outcomes look like "it didn't arrive" from the outside and they mean entirely different things. Classify the failure **before** choosing a policy.

```mermaid
flowchart TD
    A["Delivery did not succeed"] --> B{"Was it a failure at all?"}
    B -->|"no — Preference, quiet hours,<br/>or a Recipient cap"| C["SUPPRESSED:<br/>terminal SUCCESS with a reason.<br/>Never retried, never alerted"]
    B -->|"no — TTL elapsed,<br/>value has decayed"| D["EXPIRED:<br/>terminal, distinct from FAILED.<br/>Counted, not retried"]
    B -->|yes| E{"Transient or permanent?"}
    E -->|"permanent: 400, invalid address,<br/>hard bounce, template error,<br/>unsubscribed token"| F["Short-circuit to DLQ.<br/>Do NOT consume the retry budget"]
    E -->|"transient: timeout, 429,<br/>5xx, connection reset"| G{"Retry budget remaining?<br/>attempts AND elapsed AND TTL"}
    G -->|yes| H["Schedule retry:<br/>exponential backoff + jitter"]
    G -->|"no — budget exhausted"| I["DLQ with full payload<br/>and failure history"]
    F --> J{"Does the failure invalidate<br/>the Recipient's address?"}
    J -->|"yes — hard bounce,<br/>unregistered push token"| K["Disable the address<br/>via the Preference<br/>feedback loop"]
    J -->|no| I
    H --> L{"Same failure on every<br/>attempt, content-driven?"}
    L -->|"yes — Poison Message"| F
    L -->|no| M["Keep retrying<br/>within budget"]
    I --> N{"Is loss of this Message<br/>acceptable at all?"}
    N -->|"no — transactional<br/>or critical"| O["Alert on DLQ arrival.<br/>Replay after a fix"]
    N -->|"yes — marketing,<br/>metrics, presence"| P["Record and drop.<br/>Count it; do not page anyone"]
```

Four rules encoded here that are worth reading off explicitly:

- **Suppression is not failure.** A Notification withheld because the Recipient opted out is a correct outcome with a reason code, and treating it as a failure produces both false alerts and, worse, retries that violate consent.
- **Permanent failures skip the retry budget.** Retrying a `400` five times wastes the budget and delays the DLQ arrival that would have told an operator something is broken.
- **Poison Messages are detected by the pattern, not the status.** Identical failure on every attempt with a content-shaped cause means the retry budget will be spent for nothing; divert early.
- **"Drop" is a legitimate leaf, but only when named in advance.** Dropping marketing Notifications under overload is a policy; discovering later that something was dropped is an incident.

Reference: [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), [II.11](../part-2-domain-model/11-dead-letter/README.md), [II.12](../part-2-domain-model/12-state-machines/README.md), [II.10](../part-2-domain-model/10-preference/README.md).

---

## Tree 5: Which Ordering scope?

```mermaid
flowchart TD
    A{"Do two Messages for the<br/>same entity conflict if<br/>applied out of order?"} -->|no| B["No Ordering guarantee.<br/>Maximum parallelism.<br/>Independent Notifications,<br/>metrics, log lines"]
    A -->|yes| C{"Can the handler detect<br/>staleness itself?"}
    C -->|"yes — Event carries a<br/>version or sequence number"| D["Version-guarded write.<br/>No transport Ordering needed;<br/>keep full parallelism"]
    C -->|no| E{"What is the smallest scope<br/>that contains the conflict?"}
    E -->|"one entity"| F["Partition by entity id.<br/>Serial per key,<br/>parallel across keys"]
    E -->|"a set of entities<br/>(an account, a tenant)"| G["Partition by the containing id.<br/>Accept coarser serialization<br/>and watch for hot keys"]
    E -->|"the whole Topic"| H["Reconsider. Global Ordering<br/>means single-threaded.<br/>Usually the model is wrong,<br/>not the requirement"]
    F --> I{"Retries in play?"}
    G --> I
    I -->|yes| J["Decide: pause the key<br/>on failure, or accept<br/>reordering and add a<br/>version guard anyway"]
```

The `D` leaf is the answer most designs should reach and most do not: a sequence number on the Event plus a version-guarded write buys ordering-correct outcomes without giving up parallelism, and it stays correct across retries, which transport-level ordering does not.

Reference: [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md), [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md), [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md).

---

## Tree 6: Which fan-out strategy?

```mermaid
flowchart TD
    A{"Read rate vs write rate<br/>for this Event class?"} -->|"reads far exceed writes"| B["Fan-out-on-write:<br/>precompute a per-Recipient inbox"]
    A -->|"writes far exceed reads"| C["Fan-out-on-read:<br/>merge at query time"]
    A -->|comparable| D{"Is the audience size<br/>bounded and stable?"}
    D -->|"yes, small (tens)"| B
    D -->|"no — power-law<br/>distribution"| E["Hybrid: fan-out-on-write for<br/>the median publisher,<br/>fan-out-on-read for hot topics"]
    B --> F{"Does one Event fan out to<br/>more than ~10k Recipients?"}
    F -->|yes| G["Two-stage pipeline:<br/>one Event to a batch job,<br/>batch job emits per-Recipient work.<br/>Never one synchronous loop"]
    F -->|no| H["Single-stage fan-out<br/>is fine"]
    E --> G
    G --> I{"Must every branch be<br/>independently retryable?"}
    I -->|"yes — Notifications"| J["One Delivery Attempt row<br/>per branch. Fan-out, not Broadcast"]
    I -->|"no — ephemeral,<br/>presence or chat"| K["Best-effort Broadcast;<br/>reconnect-and-resync<br/>covers the gaps"]
```

The `G` leaf is where fan-out systems actually fail. A single worker looping over a million Recipients holds one lease for hours, cannot be parallelized, and loses all its progress on a crash. Splitting into a fan-out stage that *creates work* and a delivery stage that *consumes work* makes progress durable and the pipeline scalable.

Reference: [III.4](../part-3-architecture/04-fan-out-strategies/README.md), [II.7](../part-2-domain-model/07-delivery-attempt/README.md), [III.10](../part-3-architecture/10-background-workers-and-scaling/README.md).

---

## How the trees relate

Tree 1 is the entry point after the Event and Topic have been defined; the others are invoked when a specific branch demands detail.

```mermaid
flowchart LR
    Q["Ten-question framework<br/>(Part I, Ch. 9)"] --> T1["Tree 1<br/>Delivery Guarantee"]
    Q --> T2["Tree 2<br/>Push vs pull"]
    Q --> T3["Tree 3<br/>Broker tier"]
    Q --> T5["Tree 5<br/>Ordering scope"]
    Q --> T6["Tree 6<br/>Fan-out strategy"]
    T1 --> T4["Tree 4<br/>Retry / DLQ / drop"]
    T2 --> T4
    T5 --> T4
    T6 --> T4
    T4 --> OBS["Observability:<br/>what do you check<br/>at 3 a.m.?"]
```

Tree 4 sits downstream of everything because retry and terminal-state policy depends on the guarantee (Tree 1), on whether the Subscriber can be slowed (Tree 2), on whether a failed Message blocks a key (Tree 5), and on how many branches one Event produced (Tree 6). Designing retry policy first — the common instinct — means redesigning it once any of those four answers is settled.

Reference for the framework these hang off: [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md). Related: [Design Checklist](design-checklist.md), [Concurrency Checklist](concurrency-checklist.md), [Glossary](glossary.md).
