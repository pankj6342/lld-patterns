# Common Mistakes

> Every recurring wrong turn in event-driven design interviews, stated as a concrete decision, the failure it produces in production, and the correction.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Message vs Event vs Notification](../../part-1-foundations/07-message-vs-event-vs-notification/README.md), [Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md), [Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
**Used by:** [Follow-up Questions](../03-follow-up-questions/README.md), [Interview Checklist](../05-interview-checklist/README.md)

## Core Idea

Mistakes in this domain are not random. Each is a collapsed distinction — Event with Notification, Topic with Channel, at-least-once with exactly-once, Ordering with Delivery Guarantee — and each produces a specific, predictable defect. Naming the defect is what separates a candidate who memorized vocabulary from one who understands why it exists. The mistakes below are ordered along the causal chain, because that is where they surface.

## Concept

```mermaid
flowchart TD
    E["Event"] -->|"M1, M2, M3"| T["Topic / Channel"]
    T -->|"M4, M5"| S["Subscription"]
    S -->|"M6, M7"| D["Delivery"]
    D -->|"M8, M9"| A["Acknowledgment"]
    A -->|"M10, M11"| R["Retry / DLQ"]
    R -->|"M12, M13"| O["Ordering / Idempotency"]
    O -->|"M14, M15, M16"| X["Design fails review"]
```

Each link carries the mistakes made at it: Event shape (M1–M3), Topic scoping (M4–M5), Subscription modelling (M6–M7), durability (M8–M9), ack semantics (M10–M11), retry policy (M12–M13), and correctness under redelivery and overload (M14–M16).

### M1 — Treating Event and Notification as the same object

**The wrong decision.** A single `Notification` entity carries `userId`, `title`, `body`, `channel`, and `sentAt`, and the order service creates it directly when payment succeeds.

**What it breaks.** The Publisher now owns rendering, Channel selection, and audience resolution, so a second Recipient class, a second Channel, or a Template change all require deploying the order service. Worse, the fact becomes unrecoverable: if the SMS fails permanently there is no record that "payment succeeded" independent of the failed send, so replay is impossible.

**The correction.** The Event is `PaymentCaptured`, produced once and immutable. Notifications are derived artifacts with N:M cardinality to Events — one Event may yield three Notifications, and a digest Notification may derive from forty Events ([Notification](../../part-2-domain-model/08-notification/README.md)).

### M2 — Modelling a Command as an Event

**The wrong decision.** Publishing `SendWelcomeEmail` to a Topic.

**What it breaks.** Fan-out semantics applied to an addressed instruction. If two Subscribers exist — a legacy mailer and a new one — the email is sent twice, and neither can be blamed. The name also forecloses reuse: nothing else can subscribe to "a user signed up" because that fact was never published.

**The correction.** Past-tense facts go on Topics; imperative instructions go on point-to-point queues with exactly one consumer. `UserRegistered` on the Topic; the notification service decides an email is warranted.

### M3 — Thick payloads as the public contract

**The wrong decision.** The Event carries the entire aggregate, thirty fields deep, serialized from the JPA entity.

**What it breaks.** Every Subscriber becomes coupled to the Publisher's internal schema, so a harmless column rename is a breaking change across four teams. Payload size also multiplies through Fan-out: a 40 KB Event to 200 Subscriptions is 8 MB of Delivery per publish.

**The correction.** Delta payload plus a stable envelope; narrowed and versioned as an Integration Event when it crosses a bounded context ([Event Models](../../part-1-foundations/04-event-models/README.md), [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md)).

### M4 — One Topic for the whole system

**The wrong decision.** Everything publishes to `events`, and every Subscriber filters on `type`.

**What it breaks.** Every Subscriber reads 100% of traffic to use 2% of it, so cost and consumer lag scale with total system volume rather than with relevant volume. Ordering becomes global by accident, and one hot Event type starves everything else in the same partitions.

**The correction.** Topic per bounded context or aggregate type, with Subscription-level filters for the remaining selectivity ([Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md)).

### M5 — Using "channel" to mean both Topic and transport

**The wrong decision.** A `channel` column holding values like `orders`, `email`, and `websocket`.

**What it breaks.** Routing logic cannot distinguish "which stream is this" from "how does it reach the Recipient," so per-Channel concerns — provider rate limits, bounce handling, two-phase Acknowledgment, per-provider breakers — have nowhere to live.

**The correction.** Topic is logical and system-designed; Channel is physical transport with provider-dictated semantics. A Notification has a Channel; an Event has a Topic.

### M6 — Publisher holds direct references to Subscribers

**The wrong decision.** `orderService.addListener(inventoryListener)` at wiring time, in a system with independently deployed consumers.

**What it breaks.** Adding a Subscriber means redeploying the Publisher, which defeats the only reason to use events. There is also no durable record of interest, so a restarted Subscriber cannot learn what it missed.

**The correction.** A Subscription is a first-class durable entity — Topic, subscriber, filter, retry policy, Delivery configuration ([Subscription](../../part-2-domain-model/04-subscription/README.md)). This is precisely the one structural change from Observer to Pub-Sub ([Publish-Subscribe Pattern](../../part-5-design-patterns/02-publish-subscribe-pattern/README.md)).

### M7 — No Preference model for human Recipients

**The wrong decision.** Send to every Channel the user has configured, always.

**What it breaks.** Over-notification, the top cause of push opt-outs and SMS complaints; no quiet hours; no per-category granularity, so a user who wants shipping updates but not marketing has one lever — off. It also makes suppression indistinguishable from failure in the metrics.

**The correction.** Preference rows per `(recipient, category, channel)`, and suppression as a *terminal success state* rather than a failure ([Preference](../../part-2-domain-model/10-preference/README.md)).

### M8 — Reaching for Observer when durability is required

**The wrong decision.** An in-process `EventBus` with a `Map<Topic, List<Handler>>` and a thread pool, presented as the answer to "notify users when their order ships."

**What it breaks.** Everything that matters. A restart loses in-flight work; a handler exception loses the Event; a Subscriber deployed five minutes later never sees what was published; there is no Retry, no DLQ, and no Delivery record, so "why didn't the SMS arrive?" has no answer. This is the highest-cost mistake in the chapter because the fix is architectural, not incremental.

**The correction.** Q2b of the [Decision Tree](../01-decision-tree/README.md) — must a Subscriber survive being offline? If yes, the Event must be durable before the Publisher is told "accepted." Observer is correct for in-process, transient, self-superseding notifications and nothing else ([Observer Pattern](../../part-5-design-patterns/01-observer-pattern/README.md)).

### M9 — Publishing inside the transaction, or after it

**The wrong decision.** `repository.save(order); broker.publish(event);` in one method.

**What it breaks.** A dual write with no atomicity. If the publish fails, the order is paid and nobody knows. If the publish succeeds and the transaction rolls back, Subscribers act on a fact that never happened — and refunds get issued for orders that do not exist.

**The correction.** Write the Event to an outbox table in the same transaction as the state change and drain it asynchronously ([Saga and Outbox for Reliable Publishing](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)). Volunteering this before being asked is a strong signal.

### M10 — Acknowledging before processing

**The wrong decision.** Auto-ack on receipt, then hand the Message to a thread pool.

**What it breaks.** The Delivery Guarantee silently degrades to at-most-once while the design claims at-least-once. A crash or a full thread-pool queue loses Events with no trace anywhere — not in the broker, not in a DLQ. This is the worst failure class in the book because it is invisible; only a source replay from the outbox can reconstruct what was lost.

**The correction.** Acknowledge after the side effect is durable. Ack timing *is* the Delivery Guarantee.

### M11 — Claiming exactly-once from the transport

**The wrong decision.** "I'll use exactly-once delivery so duplicates aren't a problem."

**What it breaks.** The claim is unachievable end-to-end: a sender cannot distinguish a lost Message from a lost Acknowledgment, so it either does not resend (losing Messages) or resends (duplicating them). Believing the transport solved it means no Deduplication gets built, and the first provider timeout sends a second SMS.

**The correction.** State the mechanism: at-least-once transport plus Deduplication or an idempotent write yields an exactly-once *effect*. Kafka's transactions give exactly-once only Kafka-to-Kafka; once a Twilio call is involved it is at-least-once plus a provider-honored idempotency key ([At-Least-Once, Exactly-Once, At-Most-Once](../../part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md)).

### M12 — Retry without a budget

**The wrong decision.** "Retry until it succeeds."

**What it breaks.** Two distinct failures. A poison Message — malformed payload, deleted Recipient — retries forever, pinning a worker permanently. And a merely-overloaded downstream receives *more* traffic from immediate retries, converting a slow dependency into an outage; synchronized retries across a fleet produce the thundering herd that keeps a recovering provider down.

**The correction.** Three independent budgets — max attempts, max elapsed time, Message TTL — plus exponential backoff with jitter, permanent failures short-circuited to the DLQ, and a circuit breaker per provider ([Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), [Circuit Breaker Pattern](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md)).

### M13 — A DLQ with no consumer, alarm, or replay path

**The wrong decision.** Route exhausted Messages to `dlq` and stop designing.

**What it breaks.** The DLQ becomes a landfill. Nobody notices 40,000 failed Deliveries for six days, and when someone does there is no replay tool and no dedup window long enough to make replay safe ([Dead Letter](../../part-2-domain-model/11-dead-letter/README.md)).

**The correction.** A DLQ needs four things beyond the queue: depth alerting, the original envelope plus failure classification retained, a replay tool that re-drives through the normal path, and a dedup retention window sized to the DLQ retention — not to a round 24 hours.

### M14 — Designing global Ordering when per-key Ordering is required

**The wrong decision.** "Events must be processed in order," implemented as a single partition or a single-threaded consumer.

**What it breaks.** Throughput collapses to one stream's serial capacity, and the system can no longer be scaled by adding consumers — the one lever that was supposed to exist. It also fails to deliver what was wanted, since nobody cares whether user A's Events interleave with user B's.

**The correction.** Ask what the Ordering *scope* is. Almost always per entity: `partitionKey = userId`, one worker per key, parallelism scaling with key count. Often cheaper still is no transport Ordering plus a version-guarded write at the Subscriber, safe against both redelivery and reordering ([Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md)).

### M15 — Idempotency deferred until the interviewer asks

**The wrong decision.** Presenting at-least-once Delivery, then discussing Deduplication only after "what if it's delivered twice?"

**What it breaks.** Nothing technically — if the follow-up is handled well. But it reverses the burden of proof, and usually reveals that the dedup key was never designed. Three decisions must be stated: the key (publisher-assigned `eventId`, never a broker message id), the scope (`(eventId, consumerGroup, channel, recipientId)`), and the window (≥ the DLQ replay horizon).

```mermaid
sequenceDiagram
    participant W as Worker
    participant P as SMS provider
    participant U as Recipient
    W->>P: send(SMS) [attempt 1]
    P->>U: SMS delivered
    P--xW: ack lost (timeout)
    W->>P: send(SMS) [attempt 2 — no idempotency key]
    P->>U: SMS delivered again
    Note over U: Two identical OTPs.<br/>Support ticket, not an outage —<br/>which is why it ships unnoticed.
```

**The correction.** State Idempotency as part of choosing at-least-once, in the same breath, and pass the key through to the provider — the last hazard window lives outside the system entirely.

### M16 — No Backpressure story

**The wrong decision.** An unbounded queue between ingestion and workers, described as a buffer.

**What it breaks.** An unbounded buffer converts a slow Subscriber into an `OutOfMemoryError`, at the worst possible moment. It also hides the bottleneck: with no rejection and no credit signal, nothing reports that the Subscriber cannot keep up until the heap dump.

**The correction.** Bounded queues with an explicit overflow policy, and a stated answer to "what gets dropped first?" — P0 OTP never, P3 marketing first, coalescing for social traffic, deadline drops for expired work ([Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)). A design with no shed policy still sheds; it just sheds arbitrarily.

## Model / Design

The fastest self-check: each symptom below maps to exactly one skipped decision.

| Symptom in the design | Mistake | Skipped question |
|---|---|---|
| Event named `SendEmail` | M2 | Q1 |
| Publisher renders templates | M1 | Q1/Q2 |
| Event carries the whole aggregate, thirty fields | M3 | Q1 |
| Every Subscriber filters 98% of traffic | M4 | Q2 |
| `channel` column holds `orders` and `email` | M5 | Q2 |
| New Subscriber requires Publisher deploy | M6 | Q3 |
| "Users can turn notifications off" is the only control | M7 | Q3 |
| `Map<Topic, List<Handler>>` for a durable requirement | M8 | Q2b |
| `save()` then `publish()` | M9 | Q2b |
| Auto-ack plus async handoff | M10 | Q5 |
| "The broker gives exactly-once" | M11 | Q5 |
| "Retry until it works" | M12 | Q7 |
| DLQ drawn but never discussed again | M13 | Q7 |
| One partition, one consumer, "for ordering" | M14 | Q6 |
| Dedup mentioned only after prompting | M15 | Q8 |
| No answer to "publisher is 10× faster than consumers" | M16 | Q9 |
| No answer to "user says the SMS never arrived" | — | Q10 |

## Interview Angle

- M8 and M10 are the two that end interviews. Both are invisible in a diagram and both mean silent data loss, so interviewers probe for them specifically.
- Volunteering M9's fix (outbox) and M15's fix (dedup key, scope, window) unprompted is the clearest staff-level signal available, because both are decisions rather than components.
- When corrected, engage the tradeoff instead of swapping designs: "if Subscribers must survive downtime, the in-process bus is wrong — the handler code doesn't change, only the transport and the ack point."
- M14 has a reliable tell: a candidate who says "ordered" without a scope will be asked "ordered with respect to what?" Having `partitionKey = userId` ready converts the probe into a strength.
- Do not over-correct. Adding an outbox, DLQ, and dedup table to an in-process logging library is the mirror-image mistake, and unjustified machinery is as visible as missing machinery.

## Key Takeaways

- Every mistake here is a collapsed distinction producing one predictable defect — name the defect, not just the rule.
- The expensive mistakes are architectural and all cause silent loss: Observer where durability is required (M8), dual writes (M9), acking before processing (M10).
- Exactly-once is never a transport property; it is at-least-once plus Deduplication or an idempotent write, and it stops at the provider boundary.
- Retry and DLQ are budgets and processes, not queues — no budget means a poison Message pins a worker forever, and an unread DLQ is a landfill.
- Ordering needs a scope; global Ordering is almost never the requirement and removes the ability to scale by adding consumers.
- Mention Idempotency, retries, Ordering scope, and Backpressure before being asked. Next: [Follow-up Questions](../03-follow-up-questions/README.md).
