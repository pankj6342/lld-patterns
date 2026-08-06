# How to Think in the Interview

> The final chapter: not what to design, but how to run the forty-five minutes — pacing, depth, recovery from a wrong start, and using the causal chain as live scaffolding while talking.

**Depends on:** all of Parts I–VI, and especially [Decision Tree](../01-decision-tree/README.md), [Follow-up Questions](../03-follow-up-questions/README.md), [Interview Checklist](../05-interview-checklist/README.md)

## Core Idea

Most design interviews are lost to sequencing, not to knowledge. A candidate who knows every chapter of this book can still fail by drawing boxes before naming the Event, or by spending twenty minutes on REST endpoints in a problem whose difficulty is entirely in Delivery semantics.

The book's causal chain — Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency — is not only a knowledge graph. It is a *speaking* structure. It gives a next sentence at every point, which is what prevents the drift that interviewers read as disorganization.

## Concept

### The forty-five minutes

```mermaid
gantt
    title 45-minute event/notification design interview
    dateFormat mm
    axisFormat %M
    section Frame
    Clarify scope and constraints        :a1, 00, 5m
    Classify on the five axes            :a2, after a1, 3m
    section Model
    Name the Event, Topic, Subscription  :b1, after a2, 6m
    Draw entities and the pipeline       :b2, after b1, 6m
    section Deliver
    Delivery, ack timing, guarantee      :c1, after b2, 6m
    Retry budgets, breaker, DLQ          :c2, after c1, 5m
    Ordering scope and Idempotency       :c3, after c2, 6m
    section Close
    Backpressure and observability       :d1, after c3, 5m
    Recap decisions and out-of-scope     :d2, after d1, 3m
```

The allocation encodes a position: **half the time goes to the second half of the chain.** Anyone can draw a Publisher, a Topic, and a Subscriber in five minutes. Delivery semantics, retry budgets, Ordering scope, Idempotency, and Backpressure are where the differentiating signal lives, and they are also where candidates most often run out of clock.

Two hard checkpoints:

- **By minute 10** the Event is named in the past tense, the Topic scope is stated, and it is settled whether Subscribers must survive being offline.
- **By minute 25** a Delivery Guarantee is named with its ack timing. If not, the remaining follow-ups have nothing to attach to.

### Go deep where the prompt is hard, not where you are comfortable

Depth is a resource to allocate, and the prompt tells you where. Each of the seed problems has exactly one genuinely hard region, and the rest is standard:

| Prompt | Spend depth on | Move fast through |
|---|---|---|
| Logging framework | Async handoff, bounded buffer, drop-by-level policy, formatter/handler composition | Persistence, brokers, Idempotency — none of it applies |
| In-process pub-sub library | Failure isolation per Subscriber, slow-Subscriber isolation, sync vs async dispatch, unsubscribe under concurrent publish | Durability machinery, unless the interviewer escalates |
| Waitlist / back-in-stock notifier | FIFO fairness per item, response-timeout advancing the queue, Idempotency of a double-fired availability Event | Broker selection — the waitlist table *is* the durable queue |
| Multi-channel notification service | Dedup scope `(eventId, channel, recipientId)`, Preferences and quiet hours, per-Channel rate limits and breakers, Template rendering | Generic CRUD API design |
| Distributed event bus | Partitioning, replication and ISR, consumer-group rebalance, offset commit semantics, retention | Template and Preference modelling — no human Recipients exist |

The mirror-image failure matters as much: adding an outbox, DLQ, and dedup table to a logging library is over-engineering, and interviewers score it as a failure to read requirements. Saying "this system doesn't need Retry or a DLQ because a dropped DEBUG line is self-superseding, and I'd spend the complexity budget on the bounded buffer instead" is a stronger answer than building machinery.

### Using the chain as live scaffolding

The chain's practical value is that it always supplies the next sentence. When the conversation stalls, or an interviewer says "keep going," walk one link forward:

```mermaid
flowchart TD
    E["Event<br/>'The fact is OrderShipped,<br/>delta payload, envelope with<br/>eventId and partitionKey.'"]
    T["Topic / Channel<br/>'It goes on the orders Topic;<br/>the notification service is one<br/>Subscriber, and it fans out<br/>to Email, SMS, Push.'"]
    S["Subscription<br/>'Subscriptions are rows, with a<br/>filter and a retry policy; per-user<br/>Preferences decide Channels.'"]
    D["Delivery<br/>'Pull internally, push on the<br/>provider hop. Each Delivery Attempt<br/>is recorded.'"]
    A["Acknowledgment<br/>'Ack after the side effect is<br/>durable — that choice is what<br/>makes it at-least-once.'"]
    R["Retry / DLQ<br/>'Transient vs permanent, backoff<br/>with jitter, three budgets,<br/>then the DLQ with a replay tool.'"]
    O["Ordering / Idempotency<br/>'Ordered per userId; dedup keyed<br/>(eventId, channel, recipientId),<br/>window sized to DLQ retention.'"]
    B["Backpressure + observability<br/>'Bounded queue, shed P3 first,<br/>lag per Subscription, correlationId<br/>end to end.'"]
    E --> T --> S --> D --> A --> R --> O --> B
```

Three habits make this work in practice.

**Announce the link before entering it.** "That covers Subscriptions — next is Delivery, where I need to decide push versus pull per hop." The interviewer now knows where the conversation is and stops steering.

**Never skip backwards without saying so.** If a follow-up drags the conversation back to the Event shape, say "that's a change to the Event contract, so let me revise link one and then re-check the guarantee" — the design stays coherent instead of accumulating contradictions.

**Answer probes in chain terms.** "What if it's delivered twice?" is a link-seven question, and answering it as one ("that's Idempotency; the key, scope, and window are…") shows the design has structure rather than a lookup table of memorized answers.

### Recovering from a wrong start

The two common wrong starts have clean recoveries, and how the recovery is handled is itself scored.

**Wrong start 1: built an in-process Observer bus, then learned Subscribers are separate services that must survive downtime.** Do not restart. Say: "The durability requirement changes link four, not the domain model. The handler interfaces stay; what changes is that the Publisher writes to an outbox in the same transaction, a broker replaces the in-memory dispatch, and the ack moves to after processing so it becomes at-least-once — which now means each handler needs Idempotency. The Subscription registry becomes a table rather than a map." That is four sentences and demonstrates exactly why the chain is worth having: a requirement change lands on a *specific* link.

**Wrong start 2: designed for global Ordering, then realized only per-user Ordering is required.** Say: "Global Ordering was over-constraining — it forces one partition and one consumer. The real scope is per `userId`, so I partition by user, run one worker per key, and parallelism scales with user count. The retry policy has to change too: a failed Message parks its key instead of being retried independently, otherwise the retry itself reorders the stream."

The general shape: **name the link that was wrong, state what changes, state what does not.** Capitulating wholesale ("you're right, let me start over") throws away the twenty minutes already invested and signals that the design was fragile.

### Narrating tradeoffs rather than conclusions

"I'll use at-least-once" is a mid-level answer. "I'll use at-least-once because losing a payment Notification is a defect while a duplicate is a support ticket — and the price is that every Subscriber needs Idempotency, which I'll get from a version-guarded write for state changes and a dedup store only for the SMS send" is the same conclusion carrying the judgment being evaluated.

The reusable template: **decision → criterion → price → who pays it.** Applied consistently, it turns a design walkthrough into a series of defended positions, which is what a staff-level interview is checking for ([Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md)).

### Handling pushback

Interviewer pushback is usually one of three things, and each deserves a different response:

| Pushback | What it means | Response |
|---|---|---|
| "Are you sure that scales?" | A specific number is wanted | Do the arithmetic aloud: Deliveries = Events × Subscriptions; partitions × per-partition throughput |
| "What if X fails?" | A path in the design is unspecified | Answer with the state the system lands in and the state it recovers to |
| "I'd do it differently" | Judgment is being tested, not correctness | Engage the tradeoff, then state the condition under which their option wins |

The third is the one candidates mishandle. "That's fair — a retained log instead of a delete-on-ack queue wins as soon as replay or late Subscribers are requirements; I chose the queue because neither was in scope, and if replay is in scope the transport changes and nothing else does" concedes nothing that matters and shows the design has an articulated boundary.

### When the question is genuinely new

No book covers every follow-up. The method to fall back on, in order: identify which link of the chain the question attacks; ask which of the five classification axes it changes; reason about the cost from Deliveries, durable writes, and observability rather than from CPU; then state the tradeoff and the position. Doing this visibly is more valuable than knowing the answer, because it is the transferable skill being purchased.

### Closing

Reserve the last three minutes. Restate, in two or three sentences: the classification (push/pull, sync/async, fan-out/point-to-point, in-process/broker, transient/durable), the Delivery Guarantee with its ack timing, the Ordering scope, and the two or three things deliberately left out and why. This gives the interviewer a clean summary to score against, and the explicit out-of-scope list converts apparent omissions into stated decisions.

## Model / Design

The pacing rule as a decision procedure, for use mid-interview when unsure whether to go deeper:

```mermaid
flowchart TD
    Q{"Is the current topic where<br/>this prompt is actually hard?"}
    Q -->|Yes| DEEP["Go deeper: numbers,<br/>failure states, code shape"]
    Q -->|No| Q2{"Has a Delivery Guarantee<br/>been named yet?"}
    Q2 -->|No| MOVE["Move to Delivery and ack timing now"]
    Q2 -->|Yes| Q3{"Are Retry/DLQ, Ordering,<br/>Idempotency, Backpressure covered?"}
    Q3 -->|No| NEXT["Walk the next chain link"]
    Q3 -->|Yes| CLOSE["Recap and offer extensions:<br/>multi-region, replay tooling,<br/>schema evolution"]
```

## Interview Angle

- Structure beats speed. Classify, then model, then deliver, then close — and say which phase you are in as you enter it.
- Half the clock belongs to the second half of the chain. Delivery semantics, Retry/DLQ, Ordering, Idempotency, and Backpressure are where the score is decided.
- When a requirement changes, name the link it lands on and what stays fixed. That is the single most convincing demonstration that the design is principled rather than memorized.
- State what the system deliberately does *not* have, and why. Absent machinery with a stated reason reads as judgment; absent machinery without one reads as an omission.
- Use the criterion → price → who-pays template on every tradeoff. It is the highest-leverage speaking habit in this entire Part.

## Key Takeaways

- Sequencing failures cost more interviews than knowledge gaps: name the Event and the durability requirement before drawing anything.
- Two checkpoints: Event, Topic scope, and durability by minute 10; Delivery Guarantee with ack timing by minute 25.
- Allocate depth to the prompt's one hard region, and explicitly decline machinery the prompt does not justify.
- The causal chain is a live speaking scaffold — it supplies the next sentence, and it lets any requirement change be localized to a single link.
- Recover from a wrong start by naming the wrong link and what changes, never by restarting.
- Close by restating the classification, the guarantee, the Ordering scope, and the deliberate exclusions.
- This is the last chapter of the handbook. Use [SUMMARY.md](../../SUMMARY.md) and the [Appendix](../../appendix/glossary.md) as reference from here on.
