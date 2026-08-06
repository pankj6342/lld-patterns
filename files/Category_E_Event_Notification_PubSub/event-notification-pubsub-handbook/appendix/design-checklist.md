# Design Checklist

Work through this before and during the design of any event-driven, notification, or publish-subscribe system; every item is a decision that has a defect attached to leaving it unmade.

The spine is the ten-question decision framework from [Part I, Chapter 9](../part-1-foundations/09-glossary-and-decision-framework/README.md). The questions are ordered by constraint — each answer narrows the next — so working them out of order is the most common cause of a design that has to be restarted. The additional sections after the ten questions are design-level checks the framework assumes but does not itself ask.

## Which section guards which link

Each link in the causal chain has exactly one checklist section that protects it. If a section below is skipped, the defect surfaces at that link.

```mermaid
flowchart TD
    E[Event] --> T["Topic / Channel"]
    T --> S[Subscription]
    S --> D[Delivery]
    D --> A[Acknowledgment]
    A --> R["Retry / DLQ"]
    R --> O["Ordering / Idempotency"]
    O --> B[Backpressure]
    B --> V[Observability]

    E -.->|guarded by| Q1["Q1: fact, tense,<br/>payload, envelope"]
    T -.->|guarded by| Q2["Q2: scope, broker tier,<br/>partition count"]
    S -.->|guarded by| Q3["Q3: registration,<br/>filters, verification"]
    D -.->|guarded by| Q4["Q4: push or pull,<br/>per hop"]
    A -.->|guarded by| Q5["Q5: guarantee,<br/>ack timing, outbox"]
    R -.->|guarded by| Q7["Q7: classify, budget,<br/>DLQ, replay"]
    O -.->|guarded by| Q68["Q6 + Q8: ordering scope,<br/>dedup key + window"]
    B -.->|guarded by| Q9["Q9: bounded buffers,<br/>named shed priority"]
    V -.->|guarded by| Q10["Q10: correlation, lag,<br/>stall detection"]
```

---

## Q1 — What is the Event?

- [ ] Named in the **past tense** at business-fact granularity (`order.placed`, not `SendConfirmation`) — [II.2](../part-2-domain-model/02-event/README.md)
- [ ] Confirmed it is an Event and not a **Command** in disguise; commands go on point-to-point queues, never fan-out Topics — [I.7](../part-1-foundations/07-message-vs-event-vs-notification/README.md)
- [ ] Payload thickness chosen deliberately: thin / **delta (default)** / thick, with the coupling consequence stated — [I.4](../part-1-foundations/04-event-models/README.md)
- [ ] Envelope fields fixed: `id`, `type`, `source`, `occurredAt`, `partitionKey`, `correlationId`, `causationId`, `schemaVersion` — [I.4](../part-1-foundations/04-event-models/README.md)
- [ ] `occurredAt` (when the fact happened) kept separate from `recordedAt` (when the system took custody) — never one field — [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md)
- [ ] Classified as **Domain Event** or **Integration Event**; integration events treated as a versioned public contract — [I.8](../part-1-foundations/08-domain-boundaries/README.md)
- [ ] Immutability enforced, not merely intended (no update path to the Event record) — [II.2](../part-2-domain-model/02-event/README.md)
- [ ] Schema evolution rule stated: additive-only within a version, new `type` version otherwise — [II.2](../part-2-domain-model/02-event/README.md)

## Q2 — What is the Topic/Channel, and how is it scoped?

- [ ] Topic granularity chosen with a stated reason: per Event type, per aggregate type, or per bounded context — [II.3](../part-2-domain-model/03-topic-and-channel/README.md)
- [ ] Confirmed not one Topic for the whole system with every Subscriber filtering most traffic
- [ ] Topic (logical stream) kept distinct from Channel (delivery medium) in both model and naming — [I.5](../part-1-foundations/05-channel-models/README.md)
- [ ] Channel families identified for the last hop, because they fix achievable latency and ack semantics — [I.5](../part-1-foundations/05-channel-models/README.md)
- [ ] Broker tier chosen explicitly: in-process, external broker, or third-party gateway — and the durability consequence of the choice named — [III.2](../part-3-architecture/02-broker-architectures/README.md)
- [ ] Partition count reasoned about as the ceiling on Consumer parallelism, not left at a default — [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md)

## Q3 — Who are the Subscribers, and how do they register interest?

- [ ] Subscription modeled as a first-class, durable entity — not a hard-coded list inside the Publisher — [II.4](../part-2-domain-model/04-subscription/README.md)
- [ ] Filter capability decided (none / attribute match / JSONPath) and evaluated broker-side where possible — [II.4](../part-2-domain-model/04-subscription/README.md)
- [ ] Workload shape identified: fan-out, point-to-point, or a composition of both — [I.3](../part-1-foundations/03-classification-framework/README.md)
- [ ] For notification systems: Subscriptions (systems) and **audience resolution via Preferences** (users) treated as two separate mechanisms — [II.8](../part-2-domain-model/08-notification/README.md), [II.10](../part-2-domain-model/10-preference/README.md)
- [ ] Consumer-group semantics settled: does each member get every Message, or a disjoint share? — [II.6](../part-2-domain-model/06-subscriber-and-consumer/README.md)
- [ ] Webhook Subscriptions require **endpoint verification** before any Delivery, plus SSRF validation at delivery time — [III.7](../part-3-architecture/07-api-design/README.md)

## Q4 — Push or pull delivery?

- [ ] Decided per hop, not for the system as a whole (pull internally, push on the last hop is normal) — [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md)
- [ ] Justified by latency requirement, Subscriber addressability, and Subscriber heterogeneity — [III.3](../part-3-architecture/03-push-vs-pull-delivery/README.md)
- [ ] If push: an explicit Backpressure mechanism exists, because push provides none for free — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] If pull: prefetch and lease/visibility timeout sized against p99 processing time — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] Per-Channel timeouts differentiated; a uniform timeout across in-process and webhook Channels means the Channel families were never distinguished — [I.5](../part-1-foundations/05-channel-models/README.md)

## Q5 — Which Delivery Guarantee is required?

- [ ] Answered from two questions: is **loss** a defect, and is a **duplicate effect** a defect — [I.6](../part-1-foundations/06-delivery-guarantees/README.md)
- [ ] Determined **per hop**; end-to-end guarantee stated as the weakest hop — [IV.1](../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md)
- [ ] At-least-once chosen unless the data is self-superseding (metrics, presence, price ticks) — [IV.2](../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md)
- [ ] No claim of exactly-once outside a single transactional boundary; described as at-least-once plus idempotent processing — [IV.2](../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md)
- [ ] Ack timing fixed relative to processing, since that is what actually decides the guarantee — [IV.1](../part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md)
- [ ] Two-phase Acknowledgment modeled for gateway Channels: acceptance ≠ delivery — [I.6](../part-1-foundations/06-delivery-guarantees/README.md)
- [ ] Publication made atomic with the state change via an **Outbox**; no dual write anywhere — [IV.5](../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)

## Q6 — Must Ordering be preserved, and at what granularity?

- [ ] Ordering scope named explicitly: none / per partition key / per Topic — never assumed global — [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md)
- [ ] Partition key chosen as the narrowest meaningful entity id, so parallelism scales with entity count — [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md)
- [ ] The Ordering-versus-throughput conflict resolved explicitly, not left to a future concurrency bump — [IV.4](../part-4-distributed-systems/04-ordering-guarantees/README.md)
- [ ] Considered whether a **per-key sequence number** plus subscriber-side discard is cheaper than transport-guaranteed order — usually it is — [IV.10](../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md)
- [ ] Retry-versus-Ordering tension addressed: a retried Message is out of order by construction — [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)

## Q7 — How is a failed Delivery retried, and when does it go to the DLQ?

- [ ] Failures classified transient vs permanent **before** a retry policy is chosen — [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
- [ ] Permanent failures short-circuit to the DLQ without consuming the retry budget
- [ ] Backoff is exponential **with jitter**; no fixed-delay retry loops — [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
- [ ] Retry budget bounded on all three axes: max attempts, max elapsed time, Message TTL — [IV.8](../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
- [ ] `EXPIRED` modeled as a terminal state distinct from `FAILED`, for Notifications whose value decays — [II.12](../part-2-domain-model/12-state-machines/README.md)
- [ ] Dead letters store the **original payload** and the failure history, so replay is possible — [II.11](../part-2-domain-model/11-dead-letter/README.md)
- [ ] DLQ treated as a queryable table with alerting on depth and arrival rate, not a queue somebody will get to — [II.11](../part-2-domain-model/11-dead-letter/README.md)
- [ ] Replay path exists, marks replays as replays, and re-runs Deduplication — [V.8](../part-5-design-patterns/08-command-pattern/README.md)
- [ ] Poison Messages distinguished from infrastructure failures, so a deterministic failure cannot livelock the pipeline — [II.11](../part-2-domain-model/11-dead-letter/README.md)
- [ ] Circuit Breakers per Channel/provider, with shared state across workers — [V.10](../part-5-design-patterns/10-circuit-breaker-pattern/README.md)

## Q8 — How is a duplicate Delivery made safe?

- [ ] Side effect classified first: naturally idempotent / version-guarded / requires a dedup store — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Idempotency key identifies the **fact** (publisher-assigned `eventId`), never the transmission — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Key scope composite: `(eventId, consumerGroup)` for Subscribers, `(eventId, channel, recipientId)` for Notifications — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Dedup record carries **status and lease**, not existence alone, so a crash after claim does not lose the Event — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Dedup retention derived from the **DLQ replay horizon**, not from a round number — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Idempotency key forwarded to the external provider, closing the window that has no internal fix — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] Cross-Channel Deduplication decided: does a successful Push suppress the SMS for the same Event? — [III.6](../part-3-architecture/06-multi-channel-routing/README.md)

## Q9 — How is Backpressure handled?

- [ ] Every queue and buffer in the design is **bounded**, with a named overflow policy — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] Overload response chosen per component from: backpressure, buffer, shed, scale — knowing scaling is never the immediate answer — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] **What gets dropped first is named.** If the answer is "nothing", the system will drop something arbitrary under load — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] Three rate limits distinguished with their different rejection behaviours: API limit (`429`), Recipient throttle (defer/batch/suppress), provider throttle (slow, never drop) — [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md)
- [ ] Per-Channel isolation (bulkheads) so one slow provider cannot starve the others — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] Notification fatigue treated as a capacity concern: aggregation, digests, caps, quiet hours — in that order of preference — [III.8](../part-3-architecture/08-rate-limiting-and-throttling/README.md)

## Q10 — How is the system observed and debugged after loss or delay?

- [ ] `correlationId` propagated unchanged across every hop — [II.2](../part-2-domain-model/02-event/README.md)
- [ ] Per-attempt Delivery records retained long enough to investigate, with the provider's message id and error — [II.7](../part-2-domain-model/07-delivery-attempt/README.md)
- [ ] Consumer lag and DLQ depth exported per Subscription, not aggregated system-wide — [IV.9](../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
- [ ] Silent-stall detector for non-terminal Messages that stopped progressing (no failure, no success) — [II.12](../part-2-domain-model/12-state-machines/README.md)
- [ ] Suppression reasons recorded and exposed, so "why didn't it send?" is self-service — [III.7](../part-3-architecture/07-api-design/README.md)
- [ ] Abandoned-lease count monitored as a direct measure of crash-window incidents — [IV.7](../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
- [ ] A replay tool exists and has been exercised, not just designed — [II.11](../part-2-domain-model/11-dead-letter/README.md)

---

## Domain model checks

- [ ] Event, Message, Notification kept as three distinct concepts in the model, not one table with nullable columns — [I.7](../part-1-foundations/07-message-vs-event-vs-notification/README.md)
- [ ] Aggregate boundaries drawn: what changes atomically together versus what is referenced by id — [II.1](../part-2-domain-model/01-entities-aggregates-relationships/README.md)
- [ ] Delivery Attempt modeled as an append-only child of its target, never as mutable columns on the parent — [II.7](../part-2-domain-model/07-delivery-attempt/README.md)
- [ ] Template versions immutable, with a mutable "active" pointer — [II.9](../part-2-domain-model/09-template/README.md)
- [ ] Preference resolution layered (system default → tenant → category → explicit user), with `unset` distinct from `false` — [II.10](../part-2-domain-model/10-preference/README.md)
- [ ] A state machine defined per entity, with guarded transitions and every terminal state enumerated — [II.12](../part-2-domain-model/12-state-machines/README.md)
- [ ] `SUPPRESSED` modeled as terminal **success** with a reason, not as a failure — [II.8](../part-2-domain-model/08-notification/README.md)

## Architecture checks

- [ ] Domain layer free of provider SDKs; gateway clients confined to infrastructure adapters — [III.1](../part-3-architecture/01-layered-architecture/README.md)
- [ ] Fan-out strategy chosen with the write-amplification arithmetic actually done, and a hot-topic exception designed — [III.4](../part-3-architecture/04-fan-out-strategies/README.md)
- [ ] Read path (inbox, feed, digest) separated from the write path where their consistency needs differ — [III.5](../part-3-architecture/05-event-driven-architecture-and-cqrs/README.md)
- [ ] Routing inputs and their precedence stated: urgency, Preference, Channel health, cost — [III.6](../part-3-architecture/06-multi-channel-routing/README.md)
- [ ] Parallel fan-out versus sequential escalation decided per Notification category — [III.6](../part-3-architecture/06-multi-channel-routing/README.md)
- [ ] Preferences and Templates cached with an explicit invalidation path, because a stale opt-out is a compliance event — [III.9](../part-3-architecture/09-caching/README.md)
- [ ] Worker claim mechanism defined (`SKIP LOCKED`, lease, or consumer group) and scaling unit identified — [III.10](../part-3-architecture/10-background-workers-and-scaling/README.md)
- [ ] Every time-triggered transition has an owning background job: retry sweep, quiet-hours release, digest roll-up, lease recovery, partition maintenance — [III.10](../part-3-architecture/10-background-workers-and-scaling/README.md)

## Security and compliance checks

- [ ] Webhook endpoints verified at registration and re-validated against private address ranges at delivery time — [III.7](../part-3-architecture/07-api-design/README.md)
- [ ] Outbound webhook requests signed (HMAC over raw bytes, with a timestamp to prevent replay) — [V.7](../part-5-design-patterns/07-decorator-pattern/README.md)
- [ ] Signing secrets returned exactly once, then only as a fingerprint — [III.7](../part-3-architecture/07-api-design/README.md)
- [ ] Template rendering treats user data as **data**, never as template source — [II.9](../part-2-domain-model/09-template/README.md)
- [ ] Recipient addresses and payloads classified for PII, with retention and redaction rules on the Delivery ledger — [II.7](../part-2-domain-model/07-delivery-attempt/README.md)
- [ ] Unsubscribe honoured for already-queued Notifications, not just future ones — [II.10](../part-2-domain-model/10-preference/README.md)
- [ ] Topic-level authorization on publish and subscribe; a Topic name is a capability — [III.7](../part-3-architecture/07-api-design/README.md)

## Pattern-selection sanity checks

- [ ] Observer used only where synchronous, same-process, same-transaction coupling is wanted — otherwise Publish-Subscribe — [V.1](../part-5-design-patterns/01-observer-pattern/README.md), [V.2](../part-5-design-patterns/02-publish-subscribe-pattern/README.md)
- [ ] `ChannelSender` implementations are shared singletons from a Factory, not constructed per Delivery — otherwise breakers never trip and rate limiters never enforce — [V.5](../part-5-design-patterns/05-factory-pattern/README.md)
- [ ] Decorator composition order deliberate (sign inside retry, meter outside both) — [V.7](../part-5-design-patterns/07-decorator-pattern/README.md)
- [ ] Event bus not used as a substitute for a direct call where the caller needs the result — [V.9](../part-5-design-patterns/09-mediator-and-event-bus/README.md)

## Scope closure

- [ ] Stated explicitly what the design does **not** handle, and what would change if that requirement arrived
- [ ] Every one of the ten questions has an answer written down; unanswered questions are the design's real risk register — [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md)

---

Full reasoning for every item lives in [Part I](../part-1-foundations/01-understanding-event-driven-and-notification-systems/README.md) through [Part V](../part-5-design-patterns/01-observer-pattern/README.md). For the time-boxed interview form of this checklist, see [Part VII, Chapter 5](../part-7-interview-guide/05-interview-checklist/README.md). Related: [Database Checklist](database-checklist.md), [API Checklist](api-checklist.md), [Concurrency Checklist](concurrency-checklist.md), [Decision Trees](decision-trees.md).
