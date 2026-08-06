# Understanding Event-Driven and Notification Systems

> What actually makes a system "event-driven," underneath the domain vocabulary of logs, webhooks, alerts, and push notifications?

**Depends on:** none (starting point)
**Used by:** every later chapter, directly or indirectly

## Core Idea

An event-driven system exists to solve a **coordination problem**: something happened in one place, and some unknown set of other places need to know about it — but the place where it happened must not be forced to know who they are, whether they are online, or how long they take to react.

Every logging framework, pub-sub library, webhook dispatcher, and notification service is a machine for propagating facts across that gap. The gap has three dimensions — *who* (identity decoupling), *when* (temporal decoupling), and *how fast* (rate decoupling) — and almost every design decision in this book is a choice about which dimension to decouple and at what cost.

## Concept

### The coordination problem

Consider the simplest possible version of the problem. An order is paid. Six things must now happen: a receipt email is sent, the warehouse is told to pick the item, the loyalty balance is credited, the fraud model gets a new data point, the analytics warehouse records revenue, and a partner's webhook endpoint is called.

The naive design puts all six calls inside `PaymentService.markPaid()`:

```mermaid
flowchart LR
    P[PaymentService.markPaid] --> E[EmailService]
    P --> W[WarehouseService]
    P --> L[LoyaltyService]
    P --> F[FraudService]
    P --> A[AnalyticsService]
    P --> H[PartnerWebhook]
```

This is not wrong because it is ugly. It is wrong because of four concrete, measurable failures:

| Failure | Concrete symptom |
|---|---|
| **Identity coupling** | Adding a seventh consumer requires editing, reviewing, and redeploying the payment service — the most safety-critical code in the system — for a reason unrelated to payments |
| **Temporal coupling** | If the loyalty service is down, `markPaid()` fails, and a payment that genuinely succeeded is reported to the customer as failed |
| **Rate coupling** | The partner webhook takes 4 seconds at p99; every payment now takes 4+ seconds |
| **Failure-domain coupling** | A bug in analytics code can roll back a payment transaction |

An event-driven design replaces the six direct calls with a single act of *publication*. The payment service asserts a fact — `OrderPaid` — and stops caring:

```mermaid
flowchart LR
    P[PaymentService] -->|publishes Event| T[Topic: order.paid]
    T --> S1[Subscription: receipts]
    T --> S2[Subscription: warehouse]
    T --> S3[Subscription: loyalty]
    T --> S4[Subscription: fraud]
    T --> S5[Subscription: analytics]
    T --> S6[Subscription: partner-webhook]
```

The Publisher now has exactly one dependency (the Topic) instead of six. Consumers are added and removed by creating and deleting Subscriptions — a configuration change, not a code change in the Publisher. This inversion is the whole point; everything else in this handbook is the engineering required to make that inversion safe.

### What is *actually* being decoupled

"Decoupling" is used so loosely that it stops meaning anything. Precisely, publication decouples three independent things, and a given system may decouple some but not others:

- **Identity decoupling.** The Publisher does not reference any Subscriber. This is the minimum bar; an in-process Observer registry achieves it with no infrastructure at all.
- **Temporal decoupling.** The Subscriber need not be running when the Event is published. This requires the Event to be *durable* — stored somewhere until consumed. An in-memory Observer registry does **not** achieve this: if no listener is registered, the fact is lost forever.
- **Rate decoupling.** The Publisher's throughput is not bounded by the slowest Subscriber. This requires a buffer, and a buffer is finite, which is why [Backpressure](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) becomes unavoidable at scale.

A useful diagnostic: given any messaging design, ask which of the three it provides. A synchronous in-process event bus provides identity decoupling only. A Kafka topic provides all three. An email gateway call wrapped in a retry loop provides temporal decoupling for the caller but not identity decoupling. Systems get designed badly when engineers assume the word "event" bought them all three.

### The cost side of the ledger

The inversion is not free, and pretending otherwise produces the classic second-year-of-microservices disaster. Publication buys decoupling and pays for it in:

- **Loss of a call stack.** In the direct-call design, a failure is a stack trace. In the published design, the failure is *somewhere else, later*, in a process the Publisher has never heard of. Tracing and correlation IDs move from nice-to-have to mandatory.
- **Loss of transactional atomicity.** `markPaid()` and "the Event was published" are two operations. If the database commits and the publish fails, the fact happened but nobody will ever know — the problem solved by the outbox pattern in [Saga and Outbox for Reliable Publishing](../../part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md).
- **Duplicate work.** Any system that retries a failed Delivery will sometimes deliver twice. Subscribers must therefore be built to tolerate it, which is why [Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) is a first-class concern rather than an optimization.
- **Eventual consistency by default.** Immediately after `markPaid()` returns, the loyalty balance is still stale. Product and API contracts must be written to accept that.

### The four questions

Strip the domain nouns off any event-driven or notification system — a logger, an SMS service, an IoT telemetry pipeline — and the same four questions determine its design:

```mermaid
flowchart TD
    Q1["1. What is the Event?<br/>(what fact, at what granularity)"] --> Q2["2. Who cares about it?<br/>(Topic scoping + Subscription)"]
    Q2 --> Q3["3. How does it get there?<br/>(push/pull, Channel, guarantee)"]
    Q3 --> Q4["4. What happens when that fails?<br/>(retry, DLQ, dedup, ordering)"]
```

1. **What is the Event?** A fact, immutable, named in the past tense, produced once. Getting granularity wrong here poisons everything downstream: `UserUpdated` forces every Subscriber to diff state to figure out what actually changed, while `UserEmailChanged` tells them directly. Chapter 4 formalizes Event shapes.
2. **Who cares about it?** Answered in two layers: a Topic defines a named stream of related Events, and a Subscription registers a specific Subscriber's interest in that stream, optionally filtered. Chapters 3 and 5 cover the scoping decision.
3. **How does it get there?** Push or pull, in-process or brokered, over which Channel, under which Delivery Guarantee. Chapters 5 and 6.
4. **What happens when it fails?** Not *if*. Retries, backoff, Dead Letter Queue, Deduplication, and Ordering. Introduced in Chapter 2, made rigorous in Part IV.

An engineer who answers these four out loud, in order, before drawing a single box, will produce a coherent design. An engineer who starts with "we'll use Kafka" has answered question three and skipped the other three.

### Why the notification case looks different (and isn't)

A multi-channel notification service — email, SMS, push, in-app — feels like a different kind of system from a Kafka pipeline. The vocabulary shifts: not Subscribers but *Recipients*; not Topics but *Channels*; not Events but human-readable *Notifications* with templates, localization, and quiet hours.

It is the same chain with two extra links inserted. The Event (`OrderShipped`) is still published. A Subscription still routes it. But before Delivery, two transformations happen: **audience resolution** (which Recipients care, per their Preferences) and **rendering** (turn the fact into a Notification via a Template for a specific Channel). Then Delivery, Acknowledgment (a provider `messageId`, a webhook delivery receipt), retry, and DLQ proceed exactly as before.

```mermaid
flowchart LR
    E[Event: OrderShipped] --> R[Audience resolution<br/>Preferences]
    R --> N[Render Notification<br/>Template per Channel]
    N --> D[Delivery over Channel]
    D --> A[Acknowledgment<br/>provider receipt]
    A -.->|failure| RT[Retry / DLQ]
```

The distinction between the Event and the Notification derived from it is the single most consequential vocabulary point in this book, and Chapter 7 is devoted entirely to it.

## Model / Design

The invariant chain, which every subsequent part of the book elaborates:

```mermaid
flowchart TD
    A[Event<br/>a fact that happened] --> B[Topic / Channel<br/>where it is published]
    B --> C[Subscription<br/>registered interest]
    C --> D[Delivery<br/>one concrete attempt]
    D --> E{Acknowledgment?}
    E -->|ack| OK[Terminal: delivered]
    E -->|nack / timeout| F[Retry with backoff]
    F --> D
    F -->|budget exhausted| G[Dead Letter Queue]
```

Reading the same chain across four superficially unrelated systems shows how little varies:

| Link | Logging framework | In-process pub-sub | Multi-channel notifier | Kafka event bus |
|---|---|---|---|---|
| Event | `LogMessage` (level, text, timestamp) | published object | business Event (`OrderPaid`) | record on a partition |
| Topic / Channel | logger name / category | topic string key | Email / SMS / Push | topic + partition |
| Subscription | appender attached to a logger | listener in a registry | user Preference row | consumer group offset |
| Delivery | write to console/file/socket | synchronous method call | provider API call | fetch by consumer |
| Acknowledgment | fsync / write returns | method returns without throwing | provider `messageId` / receipt | offset commit |
| Retry / DLQ | usually none — dropped | usually none — logged | backoff queue, then DLQ | redelivery, then DLQ topic |
| Ordering | per-thread, best effort | per-publisher call order | irrelevant per Recipient | strict per partition |

The rightmost column is a superset of the others. This is why "design a logging framework" and "design Kafka" are the same interview question at different points on a difficulty dial: they differ in which links are degenerate, not in which links exist.

## Tradeoffs

| Decision | Choose direct call when | Choose publication when |
|---|---|---|
| Coupling | The caller genuinely needs the result to proceed (authorization, price quote) | The caller only needs to record that something happened |
| Consistency | A strongly consistent read-after-write is contractual | Eventual consistency is acceptable to the product |
| Failure semantics | The whole operation should fail if the downstream fails | The downstream failing must not invalidate the primary action |
| Observability cost | You want stack traces and simple debugging | You are prepared to invest in tracing, correlation IDs, and DLQ tooling |
| Consumer churn | Consumers are stable and few | Consumers are added, removed, and owned by other teams |

The most common architectural mistake is publishing an Event where a command was needed. "Charge this card" is a request that must succeed and must not be duplicated; modeling it as a fire-and-forget Event delegates the correctness problem to a Subscriber that cannot report failure to the user. Chapter 4 draws the Event/command line precisely.

## Interview Angle

- Opening with "what is the Event, who cares, how is it delivered, what happens on failure" reframes the problem as a design problem rather than a technology-selection problem. Opening with "I'd use Kafka and SNS" signals pattern-matching.
- The highest-signal question an interviewer can ask is *"what happens if the Subscriber is down for an hour?"* It forces the candidate to reveal whether they understood temporal decoupling or just drew arrows. A design with no durable store and no retry has answered "the fact is lost."
- Interviewers frequently swap the domain mid-interview — logging framework becomes notification service becomes event bus — specifically to test whether the model was abstraction-based. If the design collapses when the noun changes, it was domain-coupled.
- Naming the *costs* of decoupling unprompted (lost call stack, lost atomicity, duplicates, eventual consistency) distinguishes senior from mid-level answers. Advocating events with no acknowledgment of their cost reads as inexperience.

## Key Takeaways

- Event-driven systems exist to decouple the producer of a fact from its consumers along three independent axes: identity, time, and rate. Not every design buys all three.
- Publication trades a call stack, transactional atomicity, and exactly-once simplicity for that decoupling. The trade is deliberate, not free.
- Every such system answers the same four questions: what is the Event, who cares, how is it delivered, what happens on failure.
- Notification services are the same chain with audience resolution and rendering inserted before Delivery — a Notification is derived from an Event, never the same thing as one.
- The invariant chain — Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency — structures the entire handbook; superficially different systems differ only in which links are degenerate.
- Next: [Universal Event Lifecycle](../02-universal-event-lifecycle/README.md) formalizes the states an Event moves through from occurrence to terminal outcome.
