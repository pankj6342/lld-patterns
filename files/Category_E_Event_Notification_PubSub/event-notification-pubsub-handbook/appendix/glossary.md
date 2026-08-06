# Glossary

The complete, authoritative vocabulary of this handbook — every canonical term plus every supporting term introduced anywhere in Parts I–VII, alphabetically, with a link to the chapter that owns the full treatment.

This supersedes and extends the Part I glossary in [Glossary and Decision Framework](../part-1-foundations/09-glossary-and-decision-framework/README.md), which covers only the Part I subset. The canonical definitions in [BOOK_STYLE_GUIDE.md](../BOOK_STYLE_GUIDE.md) section 3 are reproduced here verbatim in meaning; where a term has a "not to be confused with" pairing, that pairing is the content — collapsing the distinction produces a specific class of defect, named in the row.

**Reference labels:** `I.6` = Part I, Chapter 6. `II.7` = Part II, Chapter 7. And so on.

## The vocabulary in one map

How the nouns relate structurally. The two horizontal lanes are the two distinct paths an Event can take — machine-to-machine Delivery through a Subscription, and human-facing Notification through a Channel — and conflating them is the single most common modelling error this glossary exists to prevent.

```mermaid
flowchart LR
    PUB[Publisher] -->|produces| EV[Event]
    EV -->|"wrapped in an<br/>Envelope + Payload"| MSG[Message]
    MSG -->|published to| TOP[Topic]
    TOP -->|matched by| SUB[Subscription]
    SUB -->|held by| SUBR["Subscriber /<br/>Consumer"]
    EV -->|"rendered via<br/>Template + Preference"| NOT[Notification]
    NOT -->|sent over| CH[Channel]
    CH -->|addressed to| REC[Recipient]
    SUB --> DEL[Delivery Attempt]
    CH --> DEL
    DEL -->|success| ACK[Acknowledgment]
    DEL -->|"transient failure"| RET["Retry<br/>(backoff + jitter)"]
    RET --> DEL
    DEL -->|"budget exhausted or<br/>permanent failure"| DLQ[Dead Letter Queue]
    DEL -->|"Preference / quiet hours / cap"| SUP[Suppressed]
```

---

## A

| Term | Definition | Defined in |
|---|---|---|
| **Acknowledgment** (ack) | The Subscriber's signal that a Delivery was received *and processed successfully*. Not to be confused with Delivery — the gap between the two is where every duplicate originates. | [I.6](../part-1-foundations/06-delivery-guarantees/README.md), [II.7](../part-2-domain-model/07-delivery-attempt/README.md) |
| **Aggregation** | Collapsing many Events into one Notification within a window — "12 people liked your photo" instead of twelve Deliveries. The only fatigue mechanism that reduces volume without destroying information. | [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |
| **Aggregate root** | The single entity through which all external access to a cluster of related entities must flow; here, `Event`, `Subscription`, and `Notification` are roots and `DeliveryAttempt` is not. | [II.1](../part-2-domain-model/01-entities-aggregates-relationships/README.md) |
| **APNs / FCM** | Apple Push Notification service and Firebase Cloud Messaging — the two Push gateway providers whose token-invalidation semantics drive the Preference feedback loop. | [I.5](../part-1-foundations/05-channel-models/README.md), [II.10](../part-2-domain-model/10-preference/README.md) |
| **Append-only ledger** | The Delivery-attempt table: rows are inserted, never mutated, so history survives and pagination must be cursor-based. | [II.7](../part-2-domain-model/07-delivery-attempt/README.md), [III.7](../part-3-architecture/07-api-design/README.md) |
| **Appender** | A logging framework's Subscriber: a bound output sink (console, file, network) for log Events. The Tier-1, at-most-once configuration of the Delivery link. | [I.5](../part-1-foundations/05-channel-models/README.md), [V.3](../part-5-design-patterns/03-chain-of-responsibility/README.md) |
| **At-least-once** | Delivery Guarantee under which a Message is delivered one or more times; loss is prevented, duplicates are possible. The correct default for almost everything. | [IV.2](../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md) |
| **At-most-once** | Delivery Guarantee under which a Message is delivered zero or one times; duplicates are prevented, loss is possible. Correct only when the data is self-superseding (metrics, presence, log lines). | [IV.2](../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md) |
| **Attempt number** | The monotonic counter on a Delivery Attempt; unique per `(target, attempt_number)`, which is what makes a double-claiming worker fail *before* the provider call. | [II.7](../part-2-domain-model/07-delivery-attempt/README.md) |
| **Audience resolution** | Expanding an Event into the set of Recipients who should be told, by applying Subscriptions and Preferences. The step that turns a fact into an addressed set of Notifications. | [I.7](../part-1-foundations/07-message-vs-event-vs-notification/README.md), [II.8](../part-2-domain-model/08-notification/README.md) |
| **Audit surface** | The read API over the Delivery ledger (`GET /v1/deliveries`) that answers "why didn't the user get it?" without a database session. | [III.7](../part-3-architecture/07-api-design/README.md) |

## B

| Term | Definition | Defined in |
|---|---|---|
| **Backoff** | The growing delay between successive Delivery Attempts, normally exponential (`initial × multiplier^attempt`, capped). Prevents a struggling downstream from being retried into total failure. | [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |
| **Backpressure** | A signal or mechanism that slows a Publisher when Subscribers cannot keep up with the Delivery rate. Not to be confused with Rate Limiting — backpressure is reactive and driven by consumer lag; rate limiting is a policy cap applied regardless of consumer state. | [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) |
| **Batch publish** | `POST /v1/events:batch` returning `207 Multi-Status` with per-item results, because partial success is the normal outcome. | [III.7](../part-3-architecture/07-api-design/README.md) |
| **Bounce** (hard / soft) | A Channel-level Delivery failure reported by the provider. A hard bounce is permanent (address does not exist) and must disable the address; a soft bounce is transient (mailbox full) and is retryable. | [II.7](../part-2-domain-model/07-delivery-attempt/README.md), [II.10](../part-2-domain-model/10-preference/README.md) |
| **Bounded context** | A module or service boundary that owns exclusive write access to its own data; the unit at which Domain Events become Integration Events. | [I.8](../part-1-foundations/08-domain-boundaries/README.md) |
| **Broadcast** | Sending one Message to all listeners with no per-listener tracking. Not to be confused with Fan-out — a Fan-out is per-Subscription and each branch is individually tracked, retried, and acknowledged. | [III.4](../part-3-architecture/04-fan-out-strategies/README.md) |
| **Broker** | The component that accepts published Events and makes them available to Subscriptions. Exists in three tiers: in-process, external, and third-party channel gateway. | [III.2](../part-3-architecture/02-broker-architectures/README.md) |
| **Bulkhead** | Resource isolation (separate thread pools, queues, connection pools) per Channel or provider, so one slow dependency cannot starve the others. | [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md), [V.10](../part-5-design-patterns/10-circuit-breaker-pattern/README.md) |

## C

| Term | Definition | Defined in |
|---|---|---|
| **Cap** | A hard ceiling on Notifications per `(recipient, category, window)`. A backstop, not a first-line mechanism: a cap that is hit means information was destroyed. | [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |
| **CAP theorem** | Under a network partition a distributed system must choose between consistency and availability; for event systems the choice is made per component, and ingestion usually chooses differently from Delivery. | [IV.6](../part-4-distributed-systems/06-cap-theorem-and-consistency/README.md) |
| **Category** | The business classification of a Notification (`TRANSACTIONAL`, `OPERATIONAL`, `MARKETING`, …) — the key that Preferences, caps, and load shedding are all scoped by. | [II.8](../part-2-domain-model/08-notification/README.md), [II.10](../part-2-domain-model/10-preference/README.md) |
| **Causation id** | Envelope field naming the immediate Event or command that caused this Event. Distinct from `correlationId`, which spans a whole flow. | [I.4](../part-1-foundations/04-event-models/README.md), [II.2](../part-2-domain-model/02-event/README.md) |
| **CDC** (change data capture) | Reading the database's replication log to publish Events, an alternative to a polling Outbox relay (e.g. Debezium). | [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) |
| **Chain of Responsibility** | Pattern in which a Message is passed along a chain of handlers, each deciding to handle, transform, or forward — the shape of a logging pipeline and of a Channel fallback ladder. | [V.3](../part-5-design-patterns/03-chain-of-responsibility/README.md) |
| **Channel** | The delivery medium a Message or Notification travels over: Email, SMS, Push, Webhook, In-App, a broker partition, an in-process call. Not to be confused with Topic — a Topic is logical and system-designed, a Channel is physical transport whose semantics are usually dictated by an external provider. | [I.5](../part-1-foundations/05-channel-models/README.md), [II.3](../part-2-domain-model/03-topic-and-channel/README.md) |
| **ChannelSender** | The Strategy interface with one implementation per Channel; the seam where provider-specific error mapping, rate limiting, and Circuit Breakers attach. | [V.4](../part-5-design-patterns/04-strategy-pattern/README.md), [V.5](../part-5-design-patterns/05-factory-pattern/README.md) |
| **Circuit breaker** | A state machine (`CLOSED` → `OPEN` → `HALF_OPEN`) that fails fast against a struggling dependency after a failure-rate threshold, instead of continuing to retry into it. | [V.10](../part-5-design-patterns/10-circuit-breaker-pattern/README.md) |
| **Claim** | A worker taking exclusive ownership of a pending Delivery, via `FOR UPDATE SKIP LOCKED` or a conditional upsert on the dedup row. The claim, not the send, is what must be atomic. | [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), [III.10](../part-3-architecture/10-background-workers-and-scaling/README.md) |
| **Clock drift** | Divergence between wall clocks on different nodes, which makes cross-node timestamp comparison an invalid basis for Ordering. | [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md) |
| **Coalescing** | Discarding superseded Messages for the same key while they are still queued — keeping only the latest price tick or presence update. A shedding technique that loses no *current* information. | [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) |
| **Collapsing** | The Notification-level form of coalescing: replacing a pending Notification for the same `(recipient, category, target)` rather than adding another. | [II.8](../part-2-domain-model/08-notification/README.md) |
| **Command** | An addressed instruction that may be rejected or fail. Belongs on a point-to-point queue, never on a fan-out Topic. An Event named imperatively (`SendEmail`) is a Command in disguise. | [I.7](../part-1-foundations/07-message-vs-event-vs-notification/README.md) |
| **Command pattern** | Representing a Delivery or replay as a reified, persistable object so it can be queued, retried, audited, and undone. | [V.8](../part-5-design-patterns/08-command-pattern/README.md) |
| **Consumer** | See **Subscriber**. | [II.6](../part-2-domain-model/06-subscriber-and-consumer/README.md) |
| **Consumer group** | A named set of Consumer instances that share a Subscription's partitions, so each Message is processed by exactly one member — the mechanism that turns a fan-out Topic into a load-balanced work queue. | [II.6](../part-2-domain-model/06-subscriber-and-consumer/README.md), [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) |
| **Consumer lag** | `highWatermark − committedOffset` per partition: the number of Messages a Consumer is behind. The single most important Backpressure metric, and the only one that distinguishes "slow" from "stopped". | [II.6](../part-2-domain-model/06-subscriber-and-consumer/README.md), [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) |
| **Correlation id** | Envelope field propagated unchanged across every hop of a flow, so a lost or delayed Notification can be traced end to end. The concrete answer to decision-framework question 10. | [I.4](../part-1-foundations/04-event-models/README.md), [II.2](../part-2-domain-model/02-event/README.md) |
| **CQRS** | Command Query Responsibility Segregation — separating the write model that records Events from the read model (inbox, feed, digest) that serves queries. | [III.5](../part-3-architecture/05-event-driven-architecture-and-cqrs/README.md) |
| **Credit-based flow control** | Backpressure in which the Subscriber grants the Publisher a credit of N unacknowledged Messages. Explicit and observable, which is why it beats blocking; it is what RabbitMQ prefetch, `max.poll.records`, and Reactive Streams `request(n)` all implement. | [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) |
| **Cursor pagination** | Paginating an append-only ledger by an opaque encoding of the last row key, never by `OFFSET`, which both drifts under concurrent inserts and degrades linearly. | [III.7](../part-3-architecture/07-api-design/README.md) |

## D

| Term | Definition | Defined in |
|---|---|---|
| **Dead letter** | A single record of a Message that reached a terminal failure: the original payload, the failure history, and enough context to replay it after a fix. | [II.11](../part-2-domain-model/11-dead-letter/README.md) |
| **Dead Letter Queue** (DLQ) | The holding area for Messages that exhausted their retry budget, or failed permanently, without a successful Acknowledgment. Not to be confused with a Retry Queue — a Retry Queue expects eventual success; a DLQ has given up and awaits human or tooling intervention. Despite the name it is a table to be queried, not a queue to be consumed. | [II.11](../part-2-domain-model/11-dead-letter/README.md), [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |
| **Debounce** | Suppressing Delivery until a quiet interval has elapsed with no further Events for the same key, so a rapidly-flapping source produces one Notification instead of dozens. The aggregation window's trailing-edge variant; contrast with a fixed digest schedule. | [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |
| **Deduplication** | The mechanism — an idempotency key plus a durable store — used to detect and discard redundant Deliveries before they are processed. Not to be confused with Idempotency, which is the property this mechanism provides. | [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| **Dedup window** | The retention period of dedup records. Must exceed the *maximum* possible delay between two Deliveries of the same Event, which is normally the DLQ replay horizon — not the broker's redelivery timeout. | [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| **Delivery** / **Delivery Attempt** | One concrete attempt to hand a Message or Notification to a Subscriber or Recipient over a Channel. Not to be confused with Acknowledgment — the attempt is the send, the ack is the confirmation. | [II.7](../part-2-domain-model/07-delivery-attempt/README.md) |
| **Delivery Guarantee** | The contract about how many times a Message may be delivered: at-most-once, at-least-once, exactly-once. Decided *per hop*; the end-to-end guarantee is the weakest hop. Not to be confused with Ordering. | [I.6](../part-1-foundations/06-delivery-guarantees/README.md), [IV.1](../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md) |
| **Delta payload** | Event payload carrying what changed plus identifiers — the default choice between a thin payload (id only, forcing a callback) and a thick payload (full state, coupling consumers to the producer's schema). | [I.4](../part-1-foundations/04-event-models/README.md) |
| **Decorator** | Pattern that wraps a `ChannelSender` to add signing, retry, metrics, or logging without modifying it; the composition order is semantically significant. | [V.7](../part-5-design-patterns/07-decorator-pattern/README.md) |
| **Digest** | A batched roll-up of low-urgency Notifications delivered on a fixed per-Recipient schedule. Aggregation across categories, where plain Aggregation is within one. | [II.10](../part-2-domain-model/10-preference/README.md), [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |
| **Domain Event** | An Event owned and consumed within one bounded context; its schema may be rich and may change with the owning code. | [I.4](../part-1-foundations/04-event-models/README.md), [I.8](../part-1-foundations/08-domain-boundaries/README.md) |
| **Dual write** | Writing a database row and publishing an Event as two independent operations. Not a pattern but a bug: either can succeed alone. The Outbox exists to eliminate it. | [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) |

## E

| Term | Definition | Defined in |
|---|---|---|
| **Envelope** | The infrastructure metadata layer of a Message: `id`, `type`, `source`, `occurredAt`, `publishedAt`, `partitionKey`, `correlationId`, `causationId`, `schemaVersion`. Stable across all Event types; the payload is not. | [I.4](../part-1-foundations/04-event-models/README.md) |
| **Escalation** | Sequential Channel fallback driven by non-acknowledgment: Push, then SMS if unread after N minutes, then a phone call. Distinct from parallel fan-out across Channels. | [III.6](../part-3-architecture/06-multi-channel-routing/README.md), [V.3](../part-5-design-patterns/03-chain-of-responsibility/README.md) |
| **Event** | A fact that something happened. Produced once, immutable after creation, addressed to no one, named in the past tense. Not to be confused with Notification (rendered content derived from it) or Message (the envelope carrying it). | [II.2](../part-2-domain-model/02-event/README.md) |
| **Event bus** | An in-process or in-cluster Mediator that decouples Publishers from Subscribers behind a single dispatch point. | [V.9](../part-5-design-patterns/09-mediator-and-event-bus/README.md) |
| **Event lifecycle** | The invariant sequence Occurrence → Publication → Routing → Delivery → Acknowledgment → Terminal state, through which every event system's behaviour can be located. | [I.2](../part-1-foundations/02-universal-event-lifecycle/README.md) |
| **Exactly-once** | Delivery Guarantee under which a Message's *effect* occurs precisely once. Achievable end-to-end only inside a single transactional boundary; everywhere else it is at-least-once Delivery plus idempotent processing. | [IV.2](../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md) |
| **Expiry** / **TTL** | A Message-level deadline after which Delivery is pointless, producing a terminal `EXPIRED` state distinct from `FAILED`. A "your ride is arriving" Notification delivered an hour late is a defect, not a success. | [II.12](../part-2-domain-model/12-state-machines/README.md), [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |

## F

| Term | Definition | Defined in |
|---|---|---|
| **Factory** | Pattern that resolves a `ChannelSender` for a Channel from a registry of shared, pre-configured instances — not by constructing one per Delivery, which resets rate limiters and Circuit Breakers. | [V.5](../part-5-design-patterns/05-factory-pattern/README.md) |
| **Failure classification** | Splitting Delivery failures into transient (retry: timeout, 429, 5xx) and permanent (short-circuit to DLQ: 400, invalid address, template error). The decision that must precede any retry policy. | [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |
| **Fan-out** | Delivering a single Event to many Subscribers or Recipients, amplifying one publish into N Deliveries. Not to be confused with Broadcast: each fan-out branch is separately tracked, retried, and acknowledged. | [III.4](../part-3-architecture/04-fan-out-strategies/README.md) |
| **Fan-out-on-write** | Precomputing a per-Recipient inbox at publish time. Fast reads, expensive writes, unbounded write amplification for high-follower publishers. | [III.4](../part-3-architecture/04-fan-out-strategies/README.md) |
| **Fan-out-on-read** | Merging Events from followed sources at query time. Cheap writes, expensive reads, and read cost grows with the size of the followed set. | [III.4](../part-3-architecture/04-fan-out-strategies/README.md) |
| **Filter** | The optional predicate on a Subscription (attribute match, JSONPath) that narrows which Events on a Topic produce a Delivery. Evaluated broker-side where possible, because subscriber-side filtering still pays the transport cost. | [II.4](../part-2-domain-model/04-subscription/README.md) |

## G

| Term | Definition | Defined in |
|---|---|---|
| **Gateway Channel** | A Channel whose last hop is owned by a third party (Twilio, SendGrid, APNs). Characterised by two-phase Acknowledgment, provider-defined error taxonomies, and quotas the system does not control. | [I.5](../part-1-foundations/05-channel-models/README.md), [III.2](../part-3-architecture/02-broker-architectures/README.md) |

## H

| Term | Definition | Defined in |
|---|---|---|
| **Half-open** | The Circuit Breaker state that admits a limited number of trial requests to test recovery, gated by a concurrency limit so recovery is not met with the full retry backlog. | [V.10](../part-5-design-patterns/10-circuit-breaker-pattern/README.md) |
| **High watermark** | The offset of the last Message durably available on a partition; the upper bound in the consumer-lag calculation. | [II.3](../part-2-domain-model/03-topic-and-channel/README.md), [II.6](../part-2-domain-model/06-subscriber-and-consumer/README.md) |
| **HMAC signature** | The keyed hash over the raw request body (plus timestamp and version prefix) that lets a Webhook Recipient verify authenticity and reject replays. Signed over bytes, never over re-serialized JSON. | [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md), [V.7](../part-5-design-patterns/07-decorator-pattern/README.md) |
| **Hot topic** | A Topic or publisher whose fan-out is orders of magnitude larger than the median, requiring a hybrid fan-out strategy rather than uniform treatment. | [III.4](../part-3-architecture/04-fan-out-strategies/README.md) |
| **Hybrid logical clock** | A timestamp combining physical time with a logical counter, giving values that are both causally correct and human-readable. | [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md) |

## I

| Term | Definition | Defined in |
|---|---|---|
| **Idempotency** | The property that processing the same Event or Message more than once produces the same effect as processing it once. A property of the *effect*, not of the Event. Not to be confused with Deduplication, the mechanism that provides it. | [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| **Idempotency key** | The identifier used for Deduplication. Must identify the *fact* (a publisher-assigned `eventId`), never the transmission (broker message id, receipt handle, arrival timestamp). | [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| **`Idempotency-Key` header** | The client-supplied request key on mutating endpoints. A repeated key with the same body replays the stored response; a repeated key with a different body is rejected `422`. | [III.7](../part-3-architecture/07-api-design/README.md) |
| **Idempotent consumer** | The handler shape `claim → process → complete`, where the claim is a conditional upsert carrying a status and a lease, so a crash between claim and completion neither loses the Event nor duplicates it silently. | [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| **In-process broker** | Tier 1 broker: dispatch inside one JVM. No durability across restart, nanosecond latency, and the tier where an unbounded queue silently becomes a memory leak. | [III.2](../part-3-architecture/02-broker-architectures/README.md) |
| **Inbox** | The per-Recipient read model materialized by fan-out-on-write; the query-side projection that makes feed and in-app Notification reads a single indexed lookup. | [III.4](../part-3-architecture/04-fan-out-strategies/README.md), [III.5](../part-3-architecture/05-event-driven-architecture-and-cqrs/README.md) |
| **Integration Event** | A versioned, deliberately narrowed Event published as a public contract across bounded-context boundaries. Changing one is a breaking API change; changing a Domain Event is not. | [I.4](../part-1-foundations/04-event-models/README.md), [I.8](../part-1-foundations/08-domain-boundaries/README.md) |

## J

| Term | Definition | Defined in |
|---|---|---|
| **Jitter** | Randomization added to a backoff delay so Deliveries that failed during the same outage do not retry in lockstep. Not decoration: without it, recovery is met with a synchronized thundering herd that re-breaks the dependency. Deterministic jitter keyed on recipient id is preferred for scheduled sends, because it is stable across restarts. | [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |

## K

| Term | Definition | Defined in |
|---|---|---|
| **Kafka** | A partitioned, append-only, replicated log. Ordering per partition, replay by offset reset, `acks=all` for durable publish, and consumer-group rebalancing as the availability cost. | [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) |

## L

| Term | Definition | Defined in |
|---|---|---|
| **Lag** | See **Consumer lag**. | [II.6](../part-2-domain-model/06-subscriber-and-consumer/README.md) |
| **Lamport clock** | A monotonic counter advanced on send and on receive, giving a causal ordering that never contradicts causality but cannot distinguish concurrent Events. | [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md) |
| **Layered architecture** | The API → application → domain → infrastructure separation in which routing and delivery policy live in the domain and provider SDKs live at the edge. | [III.1](../part-3-architecture/01-layered-architecture/README.md) |
| **Lease** | A time-bounded claim on a Message or dedup record. Its duration must exceed p99 handler latency including provider timeouts, or two workers process every slow Delivery. Expiry is what allows a dead worker's work to be reclaimed. | [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), [II.7](../part-2-domain-model/07-delivery-attempt/README.md) |
| **Load shedding** | Deliberately dropping low-value traffic by priority when the arrival rate exceeds the service rate and the buffer is finite. A system with no shedding policy still sheds — arbitrarily. | [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) |
| **Log-based broker** | A broker that retains Messages after consumption, making replay a matter of moving a cursor rather than resending. Contrast with a queue, where consumption removes. | [III.2](../part-3-architecture/02-broker-architectures/README.md), [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) |
| **Long polling** | A pull mechanism in which the fetch call waits server-side for Messages to arrive, giving push-like latency without an inbound connection to the Subscriber. | [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md), [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) |

## M

| Term | Definition | Defined in |
|---|---|---|
| **Mediator** | Pattern in which components communicate only through a central dispatcher instead of referencing each other; the structural basis of an in-process Event bus. | [V.9](../part-5-design-patterns/09-mediator-and-event-bus/README.md) |
| **Message** | The envelope (headers + payload) that carries an Event or a command across a Channel. One Event yields many Messages. Not to be confused with Event — the Message is transport, the Event is the fact inside it. | [I.7](../part-1-foundations/07-message-vs-event-vs-notification/README.md) |
| **Multi-Status** (`207`) | The batch-publish response code carrying a per-item outcome, so a single bad item does not fail the batch and force clients to bisect. | [III.7](../part-3-architecture/07-api-design/README.md) |

## N

| Term | Definition | Defined in |
|---|---|---|
| **Notification** | A user-facing artifact derived from one or more Events, rendered through a Template for a specific Channel and Recipient. Not to be confused with Event: the cardinality is N:M, and a Notification may be suppressed, collapsed, or deferred. | [II.8](../part-2-domain-model/08-notification/README.md) |
| **Notification fatigue** | The failure mode in which over-sending causes silent unsubscribes, revoked push permissions, and spam-folder routing — permanently losing the Channel for that Recipient. The real reason caps and digests exist. | [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |

## O

| Term | Definition | Defined in |
|---|---|---|
| **Observer** | Pattern in which a subject holds direct references to its observers and calls them synchronously. The in-process, same-transaction ancestor of Publish-Subscribe. | [V.1](../part-5-design-patterns/01-observer-pattern/README.md) |
| **`occurredAt` vs `recordedAt` vs `publishedAt`** | Three timestamps with three purposes: when the fact happened, when the system took custody, when it was released to the Topic. Collapsing them into one field makes ordering analysis and retention impossible. | [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md), [II.2](../part-2-domain-model/02-event/README.md) |
| **Offset** | A Subscriber's position in a partition's log. Committing an offset is the ack; *when* it is committed relative to processing is what decides between at-most-once and at-least-once. | [II.6](../part-2-domain-model/06-subscriber-and-consumer/README.md), [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) |
| **Opt-in / opt-out** | The two default postures for a Preference. Marketing categories must be opt-in; transactional categories are opt-out-resistant by design. The tri-state (`unset`) matters because "never chosen" is not "chose false". | [II.10](../part-2-domain-model/10-preference/README.md) |
| **Ordering** | A guarantee about the sequence in which Events within some scope (a partition key) are delivered. Global ordering is essentially never provided. Not to be confused with Delivery Guarantee — ordering is about sequence, guarantees are about multiplicity. | [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md) |
| **Outbox** | A table written in the same transaction as a domain state change and drained asynchronously by a relay, closing the dual-write gap between Occurrence and Publication. Relay by status, never by a sequence watermark. | [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) |

## P

| Term | Definition | Defined in |
|---|---|---|
| **Partition** | A shard of a Topic that is the unit of both Ordering and parallelism. Partition count bounds Consumer parallelism for a group. | [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md), [II.3](../part-2-domain-model/03-topic-and-channel/README.md) |
| **Partition key** | The value that defines the Ordering scope, normally an entity id. A domain decision that cannot be inferred by the broker, which is why it belongs in the publish request. | [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md) |
| **Payload** | The domain-specific body of a Message, opaque to infrastructure. Stored as `JSONB` because its shape varies per Event `type`. | [I.4](../part-1-foundations/04-event-models/README.md), [II.2](../part-2-domain-model/02-event/README.md) |
| **Poison Message** | A Message that fails deterministically on every attempt because of its own content, not because of an infrastructure fault. Distinguishing it from an infrastructure failure is what prevents an infinite retry livelock. | [II.11](../part-2-domain-model/11-dead-letter/README.md), [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |
| **Preference** | The Recipient's per-`(category, channel)` consent, quiet hours, locale, timezone, addresses, and rate caps — resolved in layers from system default to explicit user choice. | [II.10](../part-2-domain-model/10-preference/README.md) |
| **Prefetch** | The number of Messages a Consumer fetches ahead of processing. Sized as `concurrency × (1 + processingTime / roundTripTime)`, capped so `prefetch × p99Latency < visibilityTimeout`. | [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) |
| **Provider receipt** | The asynchronous callback from a gateway reporting true Delivery, arriving after the synchronous acceptance response. The second phase of two-phase Acknowledgment. | [I.6](../part-1-foundations/06-delivery-guarantees/README.md), [II.7](../part-2-domain-model/07-delivery-attempt/README.md) |
| **Provider throttle** | A rate and concurrency limit keyed by `(provider, region)` protecting the system's quota with a gateway. On exceed it must slow down, never drop — dropping here is a data-loss bug. | [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |
| **Publisher** | The party that produces an Event and writes it to a Topic, with no knowledge of who consumes it. Not to be confused with a Sender, which pushes over a specific Channel to a known target. | [II.5](../part-2-domain-model/05-publisher/README.md) |
| **Publish-Subscribe** | The pattern in which Publishers write to a named Topic and Subscribers register durable interest in it, with no mutual references. Observer with the subject replaced by infrastructure. | [V.2](../part-5-design-patterns/02-publish-subscribe-pattern/README.md) |
| **Pull delivery** | The Subscriber fetches Messages when ready. Intrinsically backpressured; requires the Subscriber to be a running process. | [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md) |
| **Push delivery** | The system initiates the Delivery to the Subscriber or Recipient. Lower latency, needs an addressable endpoint, and needs explicit Backpressure because there is none for free. | [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md) |

## Q

| Term | Definition | Defined in |
|---|---|---|
| **Quiet hours** | A per-Recipient window, in the Recipient's own timezone, during which non-critical Notifications are deferred rather than suppressed. Release must be jittered or the whole timezone fires at 08:00:00. | [II.10](../part-2-domain-model/10-preference/README.md), [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |

## R

| Term | Definition | Defined in |
|---|---|---|
| **Rate limiting** | A policy cap on throughput, applied regardless of consumer state. Exists in three distinct forms — API limit per tenant, Recipient throttle per category, provider throttle per gateway — whose *rejection behaviours* are what distinguish them. Not to be confused with Backpressure. | [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |
| **Rebalance** | Reassignment of partitions among a consumer group's members when membership changes; a brief unavailability window that makes over-frequent scaling counterproductive. | [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md), [III.10](../part-3-architecture/10-background-workers-and-scaling/README.md) |
| **Recipient** | The end user or system a Notification is ultimately delivered to on a Channel. Not to be confused with Subscriber — a Subscriber is a system holding a Subscription, a Recipient is the addressee. | [II.8](../part-2-domain-model/08-notification/README.md) |
| **Redis Pub/Sub** | A fire-and-forget router with no retention: at-most-once, no replay, no consumer groups. Correct for presence and ephemeral fan-out, wrong for anything whose loss is a defect. | [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) |
| **Redis Streams** | A durable, log-shaped Redis structure with consumer groups and pending-entry tracking — the middle ground between Redis Pub/Sub and Kafka. | [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) |
| **Rendering** | Applying a Template and variables to produce Channel-specific content. Eager rendering fixes content at creation and survives Template changes; lazy rendering saves storage but makes historical Notifications mutable. | [II.9](../part-2-domain-model/09-template/README.md), [II.8](../part-2-domain-model/08-notification/README.md) |
| **Replay** | Re-driving Events through processing: broker redelivery, DLQ replay after a fix, or source republish from the Outbox. A mature system has all three, and each must be marked as a replay so it is auditable. | [II.11](../part-2-domain-model/11-dead-letter/README.md), [V.8](../part-5-design-patterns/08-command-pattern/README.md) |
| **Retry budget** | The bound on retrying, expressed as three independent limits: maximum attempts, maximum elapsed time, and Message TTL. Whichever binds first is what terminates the Delivery. | [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |
| **Retry Queue** | A queue of Deliveries awaiting their next scheduled attempt, expecting eventual success. Distinct from the DLQ, which expects intervention. | [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |
| **Retry storm** | Synchronized retries overwhelming a dependency at the moment it recovers, or a per-Delivery Circuit Breaker that can never trip because every attempt is the first for a freshly-constructed sender. Prevented by jitter, shared breaker state, and a retry budget. | [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), [V.5](../part-5-design-patterns/05-factory-pattern/README.md) |
| **RoutingStrategy** | The pluggable decision that maps a Notification plus Preferences plus urgency onto an ordered set of Channels. | [III.6](../part-3-architecture/06-multi-channel-routing/README.md) |

## S

| Term | Definition | Defined in |
|---|---|---|
| **Saga** | A sequence of local transactions across aggregates or services, coordinated with explicit compensating actions on failure. In event systems, the pattern that makes multi-step reactions to an Event recoverable. | [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) |
| **Schema registry** | A central store of Event schemas with compatibility rules, so a producer cannot ship a breaking payload change to an Integration Event. | [I.4](../part-1-foundations/04-event-models/README.md), [II.2](../part-2-domain-model/02-event/README.md) |
| **Schema version** | The Event-type-scoped version (`order.placed.v1`), versioned independently of the API path version because payloads and transport contracts change on different schedules. | [II.2](../part-2-domain-model/02-event/README.md), [III.7](../part-3-architecture/07-api-design/README.md) |
| **Sequence number** | A per-key monotonic counter on the Event, letting a Subscriber detect and discard out-of-order arrivals without requiring the transport to guarantee Ordering. Usually cheaper than strict transport ordering. | [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md), [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md) |
| **`SKIP LOCKED`** | The PostgreSQL clause that lets N workers claim disjoint batches from one pending table without blocking each other — the database-as-broker claim primitive. | [II.7](../part-2-domain-model/07-delivery-attempt/README.md), [III.10](../part-3-architecture/10-background-workers-and-scaling/README.md) |
| **SQS** | A queue of leased Messages: visibility timeout, receive count, redrive policy to a DLQ, and no replay after deletion. FIFO queues add per-message-group Ordering at reduced throughput. | [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) |
| **SSE** (Server-Sent Events) | A unidirectional streaming Channel over HTTP with built-in reconnect and last-event-id resume; cheaper than WebSocket when the client only receives. | [I.5](../part-1-foundations/05-channel-models/README.md), [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md) |
| **State machine** | The explicit, guarded set of legal transitions for an entity. Every entity in this domain has one, and the interesting states are the terminal ones: `SUPPRESSED`, `EXPIRED`, `DEAD_LETTERED`. | [II.12](../part-2-domain-model/12-state-machines/README.md) |
| **Strategy** | Pattern that isolates per-Channel or per-provider behaviour behind one interface, so adding a Channel is adding a class rather than editing a switch. | [V.4](../part-5-design-patterns/04-strategy-pattern/README.md) |
| **Subscriber** / **Consumer** | The party that registers a Subscription against a Topic and receives Deliveries. Not to be confused with Recipient. | [II.6](../part-2-domain-model/06-subscriber-and-consumer/README.md) |
| **Subscription** | The durable registration of a Subscriber's interest in a Topic, optionally filtered. Owns the Delivery configuration: transport, guarantee, retry policy, ordering scope. Not to be confused with Delivery — the Subscription is the standing registration, a Delivery is one attempt against it. | [II.4](../part-2-domain-model/04-subscription/README.md) |
| **Suppression** | Deliberate non-delivery due to Preference, quiet hours, or a rate cap. A terminal *success* state with a recorded reason, categorically distinct from failure. | [II.8](../part-2-domain-model/08-notification/README.md), [II.10](../part-2-domain-model/10-preference/README.md) |

## T

| Term | Definition | Defined in |
|---|---|---|
| **Template** | The versioned, per-`(key, channel, locale)` definition from which Notification content is rendered. Versions are immutable; the "active" pointer is mutable. | [II.9](../part-2-domain-model/09-template/README.md) |
| **Template injection** | The vulnerability created by rendering user-controlled data as template *source* rather than as data. A real remote-code-execution class in expression-language template engines. | [II.9](../part-2-domain-model/09-template/README.md) |
| **Template Method** | Pattern that fixes the invariant Delivery skeleton — claim, render, throttle, send, record — while leaving Channel-specific steps to subclasses. | [V.6](../part-5-design-patterns/06-template-method-pattern/README.md) |
| **Thick / thin payload** | Full-state versus id-only Event payloads. Thick couples consumers to the producer's schema; thin forces a synchronous callback that recreates the coupling it avoided. Delta is the default. | [I.4](../part-1-foundations/04-event-models/README.md) |
| **Third-party channel gateway** | Tier 3 broker: the last hop is a provider the system neither operates nor can retry indefinitely against. | [III.2](../part-3-architecture/02-broker-architectures/README.md) |
| **Token bucket** | A rate-limiting algorithm allowing a sustained rate plus a bounded burst. The default for provider throttles, because a gateway's real contract is "N per second with some tolerance". | [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md) |
| **Topic** | A named, logical stream that Events are published to, decoupled from any specific subscriber. System-designed; its granularity (per Event type, per aggregate, per bounded context) is a scoping decision. Not to be confused with Channel. | [II.3](../part-2-domain-model/03-topic-and-channel/README.md) |
| **Transient vs permanent failure** | See **Failure classification**. | [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |
| **Two-phase Acknowledgment** | Gateway Channels acknowledge *acceptance* synchronously and true *delivery* asynchronously via a provider receipt. Treating acceptance as delivery is the most common source of overstated success rates. | [I.6](../part-1-foundations/06-delivery-guarantees/README.md) |

## U

| Term | Definition | Defined in |
|---|---|---|
| **Unsubscribe** | The Recipient-initiated Preference change that must take effect for every future Notification in that category, including ones already queued. A queued Notification that ignores it makes the opt-out button a lie. | [II.10](../part-2-domain-model/10-preference/README.md) |
| **Urgency class** | The routing input (`CRITICAL`, `TRANSACTIONAL`, `OPERATIONAL`, `MARKETING`) that determines which fatigue mechanisms apply, which Channels are eligible, and what gets shed first under overload. | [III.6](../part-3-architecture/06-multi-channel-routing/README.md), [II.8](../part-2-domain-model/08-notification/README.md) |

## V

| Term | Definition | Defined in |
|---|---|---|
| **Vector clock** | A per-node counter vector that can distinguish causal ordering from genuine concurrency, at the cost of size proportional to the number of nodes. | [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md) |
| **Version guard** | The `UPDATE ... WHERE version < :v` clause that makes a handler safe against both redelivery *and* reordering with one predicate and no dedup store. The highest-leverage form of idempotency. | [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md), [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) |
| **Visibility timeout** | The lease duration on a queue Message during which it is hidden from other Consumers. Shorter than p99 processing time means guaranteed duplicate processing. | [IV.3](../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md) |

## W

| Term | Definition | Defined in |
|---|---|---|
| **Webhook** | A push Channel whose Recipient is an HTTP endpoint owned by a third party. Requires endpoint verification at registration, HMAC signing per request, SSRF defence at delivery time, and per-endpoint Circuit Breakers. | [I.5](../part-1-foundations/05-channel-models/README.md), [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md) |
| **WebSocket** | A bidirectional persistent Channel; the delivery medium for real-time in-app fan-out, and the reason presence and connection routing become part of the design. | [I.5](../part-1-foundations/05-channel-models/README.md), [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md) |

---

## Terms deliberately not used in this handbook

| Avoided term | Why | Use instead |
|---|---|---|
| "Message" for a business fact | Conflates envelope with fact, and breaks the exactly-once discussion in Part IV | **Event** |
| "Notification" for an internal Event | Implies a Recipient and rendered content that do not exist | **Event** |
| "Channel" for a Kafka topic | Collapses the logical/physical distinction | **Topic** |
| "State" as a DB column name | Clashes with state-machine prose | `status` ([style guide](../BOOK_STYLE_GUIDE.md) §4) |
| "Guaranteed delivery" | No system guarantees delivery; systems guarantee *multiplicity* given eventual reachability | **Delivery Guarantee**, named explicitly |

## Where to go next

- The ten-question decision framework that uses this vocabulary: [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md).
- The checklists that operationalize it: [Design Checklist](design-checklist.md), [Database Checklist](database-checklist.md), [API Checklist](api-checklist.md), [Concurrency Checklist](concurrency-checklist.md).
- The branching decisions these terms feed into: [Decision Trees](decision-trees.md).
