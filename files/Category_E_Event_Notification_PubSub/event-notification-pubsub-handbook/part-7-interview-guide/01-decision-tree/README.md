# Decision Tree

> The ten-question framework from Part I turned into a branch-by-branch tree that can be narrated out loud, top to bottom, in any event, notification, or pub-sub design interview.

**Depends on:** [Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md), [Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md)
**Used by:** [Common Mistakes](../02-common-mistakes/README.md), [Interview Checklist](../05-interview-checklist/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)

## Core Idea

This chapter is an index, not a lesson. Every branch below resolves to a decision that some earlier chapter already justified; the value here is the *order*, because each answer narrows the next. Walked in sequence, the tree converts a one-line prompt ("design a notification system") into a specified design without a single guess about technology.

The tree follows the book's causal chain — Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency — and its numbering matches the ten questions of [Part I, Chapter 9](../../part-1-foundations/09-glossary-and-decision-framework/README.md) exactly, with one sub-branch added (Q2b, durability) because it is the branch that decides the most and is easiest to skip.

## Concept

### How to use it live

Narrate the branches as questions to the interviewer, not as a monologue. Three of the ten questions (2, 3, 5) are genuinely ambiguous in almost every prompt, so asking them is not stalling — it is the work. The remaining seven can usually be answered by the candidate and confirmed.

Two rules make the difference between using the tree and reciting it:

- **Do not jump to Q5.** Choosing at-least-once before the Event and the Topic are named produces a Delivery Guarantee attached to nothing. The most common interview failure mode is naming a broker in the first two minutes.
- **Answer per hop.** A notification pipeline has at least two hops — Publisher→broker and worker→provider — and Q4, Q5, and Q6 have different answers on each. The end-to-end guarantee is the weakest hop.

### The tree

```mermaid
flowchart TD
    START["Prompt: design an event /<br/>notification / pub-sub system"] --> Q1{"Q1. What is the Event?<br/>Past-tense fact, or an<br/>addressed instruction?"}

    Q1 -->|"Imperative: SendEmail, ProcessOrder"| CMD["It is a Command.<br/>Point-to-point queue, one consumer,<br/>no fan-out Topic"]
    Q1 -->|"Past tense: OrderPaid, StockReplenished"| Q1B{"Payload thickness?"}
    Q1B --> THIN["thin id / delta / thick<br/>Default: delta + envelope<br/>(eventId, type, occurredAt, partitionKey)"]

    THIN --> Q2{"Q2. Topic or Channel —<br/>do systems consume it,<br/>or humans?"}
    Q2 -->|Systems| TOPIC["Topic: logical stream.<br/>Scope per bounded context<br/>or aggregate type"]
    Q2 -->|Humans| CHAN["Channel: Email / SMS / Push / In-App.<br/>Needs Notification, Template,<br/>Preference, audience resolution"]
    Q2 -->|Both| BOTH["Topic for systems;<br/>one Subscriber on that Topic<br/>is the notification service"]

    TOPIC --> Q2D{"Q2b. Must a Subscriber<br/>survive being offline?"}
    CHAN --> Q2D
    BOTH --> Q2D
    Q2D -->|"No — data self-supersedes"| TRANS["Transient: in-process bus<br/>or Redis Pub/Sub.<br/>At-most-once, no Retry, no DLQ"]
    Q2D -->|Yes| DUR["Durable: retained log, queue,<br/>or an outbox/queue table in Postgres.<br/>Replay needs a retained log"]

    DUR --> Q3{"Q3. How is interest registered?"}
    TRANS --> Q3
    Q3 -->|"Fixed at build time"| SUB1["Static handler registry<br/>(in-process bus, log appenders)"]
    Q3 -->|"Runtime, self-service"| SUB2["Subscription table:<br/>topic + subscriber + filter<br/>+ retry policy"]
    Q3 -->|"Per end user"| SUB3["Preference rows per<br/>(recipient, category, channel)"]

    SUB1 --> Q4{"Q4. Push or pull,<br/>per hop?"}
    SUB2 --> Q4
    SUB3 --> Q4
    Q4 -->|"Subscriber addressable,<br/>external, heterogeneous"| PUSH["Push: webhook / provider API.<br/>Needs rate limits, breaker,<br/>explicit Backpressure"]
    Q4 -->|"Subscriber owns its rate"| PULL["Pull: consumer group /<br/>long-poll. Backpressure intrinsic"]

    PUSH --> Q5{"Q5. Is loss a defect?"}
    PULL --> Q5
    Q5 -->|No| ALMOST["At-most-once.<br/>Ack before processing"]
    Q5 -->|Yes| Q5B{"Is a duplicate<br/>effect a defect?"}
    Q5B -->|No| ALO["At-least-once.<br/>Ack after processing"]
    Q5B -->|Yes| EO["At-least-once transport<br/>+ Deduplication or<br/>idempotent write = exactly-once effect"]

    ALO --> Q6{"Q6. Ordering scope?"}
    EO --> Q6
    ALMOST --> Q6
    Q6 -->|None| O0["Parallelism unconstrained"]
    Q6 -->|"Per entity"| O1["partitionKey = orderId /<br/>userId / deviceId.<br/>One worker per key"]
    Q6 -->|"Claimed global"| O2["Push back: global Ordering<br/>means one partition,<br/>one consumer. Almost never required"]

    O0 --> Q7{"Q7. Retry budget and<br/>terminal state?"}
    O1 --> Q7
    O2 --> Q7
    Q7 --> RET["Classify transient vs permanent.<br/>Exponential backoff + jitter,<br/>capped attempts + elapsed time + TTL,<br/>then DLQ"]

    RET --> Q8{"Q8. How is a duplicate<br/>Delivery made safe?"}
    Q8 --> DED["Version-guarded write, or dedup key<br/>(eventId, consumerGroup, channel, recipientId)<br/>retained past the DLQ replay horizon"]

    DED --> Q9{"Q9. What gets dropped first<br/>when saturated?"}
    Q9 --> BP["Bounded buffers, priority shedding,<br/>coalescing, deadline drops.<br/>P0 OTP never shed, P3 marketing shed first"]

    BP --> Q10{"Q10. How is a lost Notification<br/>investigated at 3 a.m.?"}
    Q10 --> OBS["Per-attempt Delivery records,<br/>correlationId end to end,<br/>consumer lag + DLQ depth,<br/>stall detector, replay tool"]
```

### Narrating it in one paragraph

A strong verbal walkthrough compresses the tree into roughly ninety seconds:

"First, what is the Event — is it a past-tense fact with no addressee, or an instruction addressed to one consumer? If it is an instruction, it belongs on a point-to-point queue and there is no fan-out problem to solve. Assuming it is a fact, I fix the envelope and default to a delta payload. Second, is the destination a Topic or a Channel — do systems consume this, or humans? Systems mean Topics and Subscriptions; humans mean Channels, Templates, Preferences, and audience resolution. Still on that question: must a Subscriber survive being offline? That single sub-question decides whether I need durability at all, and therefore whether Retry and a DLQ exist. Third, how is interest registered: compiled-in handlers, a Subscription table, or per-user Preference rows. Fourth, push or pull, per hop, because that decides who absorbs overload. Fifth, the Delivery Guarantee, from two questions: is loss a defect, and is a duplicate effect a defect. Sixth, Ordering scope — per entity if anything, never global. Seventh, the retry budget and what terminal failure looks like. Eighth, how a duplicate Delivery is made safe. Ninth, what gets shed first under load. Tenth, how I debug a Notification that never arrived."

### The three branches that decide the most

Everything downstream of these three is largely mechanical:

| Branch | If left | If right | Downstream consequence |
|---|---|---|---|
| Q2 — systems or humans | Topic, Subscription, Consumer | Channel, Notification, Template, Preference | Determines whether half the [Part II](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) domain model exists at all |
| Q2b — survive offline | Transient dispatch | Durable log/queue/table | Determines whether Retry, DLQ, and Deduplication exist |
| Q5 — loss vs duplicates | At-most-once | At-least-once + idempotent Subscriber | Determines whether every handler needs an idempotency key |

The rest of the tree is reachable by mechanical reasoning once these three are pinned. Getting Q2b wrong is the expensive mistake: retro-fitting durability onto a design built around an in-process Observer bus is a rewrite, not an addition ([Observer Pattern](../../part-5-design-patterns/01-observer-pattern/README.md) is explicit that it provides none of it).

## Model / Design

### Fast classification lookup

Prompts cluster. Recognizing the cluster gives a defensible starting configuration in seconds, which buys time for the parts that are actually hard.

| If the prompt mentions… | Likely coordinates | Hard part to spend time on | Nearest case study |
|---|---|---|---|
| Severity levels, appenders, formatters | In-process, push, sync, fan-out, transient | Async handoff, bounded buffer, drop policy | [Logging Framework](../../part-6-case-studies/01-logging-framework/README.md) |
| `subscribe(topic, handler)`, unsubscribe | In-process, push, configurable sync, fan-out, transient | Failure isolation, slow-Subscriber isolation | [In-Process Pub-Sub Library](../../part-6-case-studies/02-in-process-pubsub-library/README.md) |
| Third-party HTTP endpoints, secrets, signatures | Broker, push on last hop, async, durable | Retry budget, breaker per endpoint, DLQ, replay | [Webhook Delivery System](../../part-6-case-studies/03-webhook-delivery-system/README.md) |
| Email + SMS + Push, user preferences, quiet hours | Broker, pull internally then push, durable | Dedup scope `(eventId, channel, recipientId)`, per-Channel rate limits | [Multi-Channel Notification Service](../../part-6-case-studies/04-multi-channel-notification-service/README.md) |
| Back in stock, waitlist, "notify me" | Durable without a broker — the table *is* the queue | FIFO fairness, response timeout advancing the queue, Idempotency of the availability Event | [Waitlist and Back-in-Stock Notifier](../../part-6-case-studies/05-waitlist-and-back-in-stock-notifier/README.md) |
| Channels with 50k members, typing indicators | Broker + long-lived connections, fan-out | Fan-out amplification, connection routing, Backpressure per socket | [Real-Time Chat Fan-out](../../part-6-case-studies/06-real-time-chat-fan-out/README.md) |
| Partitions, offsets, replication, replay | Broker, pull, async, durable retained log | Ordering per partition, ISR/replication, consumer-group rebalance | [Distributed Event Bus](../../part-6-case-studies/07-distributed-event-bus/README.md) |
| 1M sensors, 10 Hz telemetry | Broker, push ingest, at-most-once, transient | Load shedding, sampling, clock skew | [IoT Sensor Event Pipeline](../../part-6-case-studies/10-iot-sensor-event-pipeline/README.md) |
| Price crosses a threshold, alert once | Broker, pull evaluate, push notify, durable | Alert Deduplication, hysteresis, one-shot vs recurring Subscription | [Stock Price Alert System](../../part-6-case-studies/11-stock-price-alert-system/README.md) |

### The compressed sub-tree interviewers push hardest on

Q5 through Q8 is where most of the follow-up time goes, and the three answers are coupled: the guarantee determines whether Deduplication is required, and the retry policy can silently violate the Ordering answer.

```mermaid
flowchart TD
    G["At-least-once chosen"] --> D{"Side effect shape?"}
    D -->|"Naturally idempotent<br/>SET status = 'PAID'"| N["No dedup store needed"]
    D -->|"Version-guarded<br/>WHERE version < :v"| V["Guard in the write.<br/>Safe against redelivery<br/>AND reordering"]
    D -->|"INSERT, POST, send SMS"| K["Dedup store keyed on<br/>(eventId, consumerGroup,<br/>channel, recipientId)"]
    K --> W["Window ≥ DLQ replay horizon,<br/>not a round number"]
    W --> R{"Ordering required<br/>on this stream?"}
    R -->|Yes| RO["Retry must block the key,<br/>or Ordering is broken by<br/>the retry itself"]
    R -->|No| RN["Retry the single Message,<br/>keep the stream moving"]
```

The right-hand branch is the trap: a retry with backoff reorders a stream by construction, so a design that claims per-key Ordering *and* independent per-Message retries is internally inconsistent. [Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) resolves it by parking the whole key, and [Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md) explains why the alternative — version guards at the Subscriber — is usually cheaper.

## Interview Angle

- Walking the tree aloud fills the whiteboard with *decisions* rather than boxes. Interviewers grade the reasoning trail, and this is the trail.
- Q1, Q2, and Q2b should take three minutes total. If ten minutes pass without a Delivery Guarantee named, the pacing is wrong ([How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)).
- Saying "the guarantee is per hop, and end-to-end it is the weakest hop" pre-empts the standard trap where a rigorous internal pipeline ends in a fire-and-forget provider call.
- When the interviewer swaps the domain mid-interview (logging → notifications → event bus), the questions do not change, only the answers. Saying that out loud is the point of the swap.
- Never name a broker before Q2b and Q4 are answered. "Kafka" as a first sentence is the clearest available signal that the framework is absent.

## Key Takeaways

- The tree is the ten-question framework made branchable: Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency, closed by Backpressure and observability.
- Three branches carry most of the design: systems-vs-humans (Q2), survive-offline (Q2b), and loss-vs-duplicates (Q5).
- Answer push/pull, guarantee, and Ordering *per hop*; the end-to-end guarantee is the weakest hop.
- Ordering plus independent per-Message retries is an inconsistent answer set — park the key or version-guard the write.
- Use the classification lookup to place the prompt in seconds, then spend the saved time on that row's "hard part" column.
- Next: [Common Mistakes](../02-common-mistakes/README.md) catalogues the wrong turns this tree is designed to prevent.
