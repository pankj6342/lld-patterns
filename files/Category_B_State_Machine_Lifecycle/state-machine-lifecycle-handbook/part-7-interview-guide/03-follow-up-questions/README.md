# Follow-up Questions

> The eight escalations interviewers hold in reserve once the base machine is drawn, and the shape of an answer that survives each one.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Common Mistakes](../02-common-mistakes/README.md), [Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md), [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md), [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md)
**Used by:** [Interview Checklist](../05-interview-checklist/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)

## Core Idea

A state-machine interview has a predictable second half. The candidate draws a lifecycle; the interviewer then applies pressure at the five or six places where a naive lifecycle breaks. Those places are not arbitrary — each corresponds to one link late in the causal chain, which is why they are the same questions in every such interview regardless of domain.

Each entry below gives the question, the *question behind the question*, a one-sentence answer that resolves most of it, the expansion, and the trap that catches otherwise-strong candidates.

## Concept

```mermaid
stateDiagram-v2
    [*] --> BaseModel : drawLifecycle [States and Transitions labelled]
    BaseModel --> Concurrency : askTwoRequestsAtOnce
    Concurrency --> Recovery : askCrashMidTransition [answered concurrency correctly]
    Recovery --> Evolution : askAddNewStateInProd
    Evolution --> Rollback : askTransitionMustUndo
    Rollback --> Audit : askProveWhatHappened
    Audit --> Ordering : askEventArrivesTwiceOrLate
    Ordering --> Timers : askTimerNeverFired
    Timers --> Scale : askFiftyThousandPerSecond
    Scale --> [*]
    Concurrency --> BaseModel : answerWasReadCheckWrite [interviewer rewinds]
    note right of BaseModel
        The escalation order is stable.
        Each question probes one late link
        of the chain, so pre-empting them
        in order collapses the second half
        of the interview into the first.
    end note
```

### 1. "Two requests try to transition the same Context at the same instant. What happens?"

**Behind the question.** Whether the candidate understands that a Transition is a read-modify-write and that a passed Guard is a *stale premise* by the time the write lands.

**One sentence.** Both requests read the same current State, both Guards pass, and unless the write is conditional on the State it read, a Transition the machine forbids commits — so the Guard's premise must be re-asserted in the `UPDATE` itself, via a `WHERE status = ? AND version = ?` predicate.

**The expansion.** Name the damage precisely: an arbitrary final Status depending on commit order, a non-sequential Transition Log, and — the expensive one — *both Actions firing*, which is why row-level correctness must gate the outbox write rather than follow it. Then choose a mechanism and justify it: optimistic locking on `version` as the default for request-driven lifecycles, a conditional `UPDATE ... WHERE status = ?` when the Guard is SQL-expressible and the row is hot, pessimistic `SELECT ... FOR UPDATE` when contention per Context is high and Guard evaluation is local and fast. Add the retry semantics: on conflict, re-read and re-evaluate, because the rival may have already performed the same Transition (return success) or made it newly forbidden (return `409`). Three attempts, then a `409` to the client.

**The trap.** Saying `@Transactional` solves it. At `READ COMMITTED` both reads see the same stale State, so the transaction gives atomicity of the write and says nothing about validity of the read. A second trap is gathering Guard facts *inside* the lock — a remote call for the driver's location while holding `FOR UPDATE` converts latency into a lock convoy and then into connection-pool exhaustion. Gather facts once, before the transaction, and reuse them across retries.

### 2. "The process crashes mid-Transition. What happens?"

**Behind the question.** Whether the candidate can enumerate the windows rather than reciting "we use a transaction" — the whole difficulty is that the State change and the external effect live in different systems, so no single transaction spans them.

**One sentence.** Commit the State change and the Transition Log row and an outbox row in one local transaction, dispatch the external Action from the outbox after commit with a key derived from the Trigger's idempotency key, so the missing half of a crashed Transition is always discoverable from the database alone.

**The expansion.** Enumerate the three windows and say where each is detected: a Context past its `transition_deadline_at` (the reaper's primary query), an outbox row past `next_attempt_at` (the dispatcher's), and a dedup claim with no committed Transition (the in-flight detector). Then give the resolution procedure: establish facts first by probing the participant with the original derived key, then resume forward, complete, compensate, or escalate — with bounded attempts and `MANUAL_REVIEW` as the terminus. Add the modelling point that makes it all queryable: every long or externally-effecting Transition gets its own intermediate State, so `DISPENSING` and `SETTLING` are names rather than gaps.

**The trap.** Treating a timed-out Action as a failed Action. Unknown is not failed: assuming failure double-pays, assuming success under-delivers. If the participant cannot be probed and the effect cannot be compensated, the honest answer is escalation to a human, not a guess.

### 3. "How do you add a new State to a system with 40,000 Contexts already in flight?"

**Behind the question.** Whether the candidate has deployed a lifecycle change, as opposed to designed one on a whiteboard.

**One sentence.** Deploy the new State in a sequence where no version of the code can encounter a Status it cannot parse: widen the `CHECK` constraint first, deploy readers that tolerate the new value, then deploy the writer that produces it, and only then backfill or migrate in-flight Contexts.

**The expansion.** Walk the ordering explicitly, because the ordering *is* the answer:

```sql
-- Step 1 (deploy N-1): widen the constraint. Nothing writes the value yet.
ALTER TABLE orders DROP CONSTRAINT orders_status_valid;
ALTER TABLE orders ADD CONSTRAINT orders_status_valid CHECK (
    status IN ('PLACED','PAYMENT_AUTHORIZED','FULFILLING','AWAITING_RESTOCK',
               'SHIPPED','DELIVERED','RETURNED','REFUNDED','CANCELLED')
);
```

Then: readers deployed with an exhaustive `switch` that already handles `AWAITING_RESTOCK` (Java 21's exhaustiveness check over a sealed State set is what makes this a compile error rather than a runtime surprise), then the writer, then the in-flight question. In-flight Contexts are the interesting part. Three cases, and naming which applies is the signal: **additive** new States (a new branch off an existing State) need no migration, since nothing is currently in the new State; **inserted** States that split an existing one need a decision per in-flight Context and usually a migration Transition recorded in the Transition Log so the history stays truthful; **removed** States need a drain period during which no new Contexts enter the doomed State while existing ones exit naturally.

If the machine definition lives in the database, add versioning: each Context pins the definition version it started under, and the engine loads that version — otherwise a topology change silently redefines the legality of moves for Contexts mid-flight. [State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) covers the pinning mechanics.

**The trap.** Backfilling in-flight Contexts with a bare `UPDATE orders SET status = ...`. That bypasses every Guard, writes no Transition Log row, and makes the history lie about how the Context arrived. Migrations that move Contexts between States must go through the transition service as real Transitions with a distinguishable Trigger (`migration.v7-split-fulfilling`), for exactly the reason the reaper does.

### 4. "What if a Transition needs to roll back?"

**Behind the question.** Whether "rollback" is understood as a *forward* Transition rather than an undo.

**One sentence.** There is no undo — a rollback is a new, explicitly modelled backward Transition with its own Trigger, its own Guard, its own compensating Actions, and its own Transition Log entry.

**The expansion.** Distinguish the three things people mean. A *database* rollback is free and uninteresting: the transaction aborts, nothing was applied, no log row exists. A *compensation* is a modelled Transition — `SHIPPED → RETURNED → REFUNDED` — where each backward step has real business meaning and real Actions (issue an RMA, credit the customer) that are not the inverse of the forward Actions but their commercial counterpart. A *saga* rollback is compensation across services, where the orchestrating machine has an explicit `COMPENSATING` State and each participant exposes a compensating operation; see [Saga as a Distributed State Machine](../../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md).

Then state the invariant: a side effect that has left the process cannot be un-executed. Cash dispensed is dispensed. The machine's only options are to record the fact and move forward into a State that represents the discrepancy.

**The trap.** `UPDATE orders SET status = 'PAID' WHERE id = 42` to "put it back." That erases the only evidence that the fault occurred, skips the Guards that would have refused the move, and leaves the compensating Actions unfired. A rollback that is invisible in the Transition Log is indistinguishable from a bug.

### 5. "How would you audit every state change a Context has ever gone through?"

**Behind the question.** Whether the Transition Log was in the design from the beginning, because history that was not captured cannot be reconstructed later.

**One sentence.** An append-only `transition_log`, one row per applied Transition, written in the same transaction as the `status` update, carrying source and target Status, the business-named Transition, the Trigger identity, the actor, and a gapless per-Context `sequence_no`.

**The expansion.** Show the shape and the two properties that make it trustworthy — the `UNIQUE (context_type, context_id, sequence_no)` that makes gaps detectable, and the `version = sequence_no` alignment that turns snapshot/log divergence detection into one query:

```sql
SELECT sequence_no, transition_name, from_status, to_status, actor, occurred_at
FROM transition_log
WHERE context_type = 'Order' AND context_id = $1
ORDER BY sequence_no;
```

Then add the three things that separate a designed log from an afterthought log: business-named Transitions rather than derived `FROM→TO` labels (because `order.cancel-after-pick` and `order.abandon-unpaid` both read `FULFILLING → CANCELLED` and must not be counted together), append-only enforced by permissions rather than convention, and retention by dropping time partitions rather than `DELETE` on a hot table. Mention that reconciliation between the log and the snapshot is a scheduled job that *alerts* rather than auto-repairs — divergence means either a bug or a manual `UPDATE`, and both deserve a human.

**The trap.** Offering the log as the *only* store (log-only event sourcing) without costing the operational queries. "How many orders are currently in `FULFILLING`?" answered by folding every order's log is not an answer. Both, per [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md).

### 6. "The same event is delivered twice, and sometimes out of order. What happens?"

**Behind the question.** Whether duplication and invalidity are distinguished — they produce opposite correct responses.

**One sentence.** A duplicate is a success to be echoed, detected by a unique index on `(context_id, trigger_id)`; an out-of-order event is either behind the current State (discard, having recorded it) or ahead of it (buffer or reject), decided by consulting the machine topology rather than a timestamp.

**The expansion.** The three-way split matters: a **retry** of the same intent must be satisfied from the stored result, a **replay** of an already-applied Trigger must be discarded — never re-applied, or a Terminal State gets resurrected by a three-day-old message — and a **stale never-applied** Trigger must be rejected as an Invalid Transition and recorded. Add that Guard facts must travel on the event payload, because a Guard that queries a remote service live reaches a different verdict on redelivery, making the whole pipeline non-deterministic. Ordering is obtained by partitioning the topic on `context_id`, which gives per-Context ordering — what the machine actually needs — and costs a per-Context throughput ceiling.

**The trap.** Nacking a permanent rejection. Nack means "retry", so nacking an `InvalidTransitionException` produces a poison message that never drains and eventually a consumer outage. Permanent rejections are acked, recorded, and dead-lettered.

### 7. "The timer that was supposed to fire never fired. Now what?"

**Behind the question.** Whether the candidate's correctness argument rests on a scheduler being alive.

**One sentence.** A timer is an optimization for latency, not a correctness mechanism: the machine's correctness rests on a periodic sweep that recomputes which deadlines *should* have fired, from a stored deadline column, and applies the overdue Transitions through the normal transition service.

**The expansion.** Store the deadline as data on the Context (`matching_deadline_at`, `transition_deadline_at`), index it partially on live Contexts, and have the sweep claim work with `FOR UPDATE SKIP LOCKED` so many instances can run. Then note the two failure directions: a lost timer produces a stuck State, which the sweep fixes; a *duplicated* timer produces a double Trigger, which the idempotency key absorbs. Both are covered by the same two mechanisms, which is the reason to volunteer them together.

**The trap.** Relying on in-memory `ScheduledExecutorService` state for anything that must survive a restart or must be shared across replicas. Also: firing the timer Trigger with a fresh idempotency key each sweep, which turns a benign duplicate into a real double Action.

### 8. "This needs to handle 50,000 transitions per second. What changes?"

**Behind the question.** Whether the candidate knows that state-machine load is per-Context, not global.

**One sentence.** Almost nothing changes structurally, because contention is per aggregate: 50,000 Transitions per second across 50 million Contexts is trivially shardable, while 50,000 per second on *one* Context is a fundamentally different problem requiring a single-writer partition and in-memory folding.

**The expansion.** Ask for the distribution before answering — that question is itself the signal. For the fan-out case: shard by `context_id`, keep the transition service stateless, and note that the Transition Log becomes the hot table, so time-partition it and archive Contexts on reaching a Terminal State (safe precisely because Terminal States have no outgoing Transitions). For the single-hot-Context case: route all Triggers for that Context to one owner via consistent hashing, fold Transitions in memory, and persist periodically — accepting a bounded recovery window, which is the trade [Scaling Stateful Services](../../part-3-architecture/10-scaling-stateful-services/README.md) analyses.

**The trap.** Reaching for a cache. Caching current State is safe only for readers that explicitly accept staleness; a Guard that reads a cached Status is a Guard evaluating a fact that may already be false, which is mistake 3 from [Common Mistakes](../02-common-mistakes/README.md) wearing a performance costume.

## Model / Design

Each escalation maps to one late link of the chain, which is why answering them in chain order feels natural to the interviewer:

| Follow-up | Chain link | Owning chapter |
|---|---|---|
| Two concurrent requests | Guard (premise validity) | [Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md) |
| Crash mid-Transition | Action + Persistence | [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) |
| Add a new State in production | State (set evolution) | [State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md) |
| Rollback | Transition (backward, modelled) | [Saga as a Distributed State Machine](../../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md) |
| Audit every change | Persistence | [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md) |
| Duplicate / out-of-order events | Trigger + Invalid Transition Handling | [Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md) |
| Timer never fired | Trigger (timer source) | [Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md) |
| 50k transitions/sec | Persistence + ownership | [Scaling Stateful Services](../../part-3-architecture/10-scaling-stateful-services/README.md) |

## Tradeoffs

| Follow-up | Weak answer | Strong answer |
|---|---|---|
| Concurrency | "Wrap it in a transaction" | Conditional write on `(status, version)`; re-read and re-evaluate on conflict; 3 attempts then 409 |
| Crash | "Retry the whole thing" | State first, Action from outbox, deadline column, reaper, unknown ≠ failed |
| New State | "Add it to the enum and deploy" | Constraint first, readers next, writer last, in-flight migration as a recorded Transition |
| Rollback | "Set the status back" | Modelled backward Transition with compensating Actions and a Log entry |
| Audit | "We log to a file" | Append-only `transition_log` in the same transaction, gapless `sequence_no`, business-named Transitions |
| Duplicates | "Make it idempotent" | Distinguish retry / replay / stale; unique index on `(context_id, trigger_id)`; ack + DLQ for permanent rejections |
| Lost timer | "The scheduler retries" | Deadline as data, recomputing sweep with `SKIP LOCKED`, stable idempotency key per deadline |
| Scale | "Add a cache and more pods" | Ask for the per-Context distribution first; shard for fan-out, single-writer fold for a hot Context |

## Interview Angle

- These eight arrive in roughly the order listed. Pre-empting the first three while presenting the base model — one sentence each — usually converts the second half of the interview from interrogation into discussion.
- The highest-value sentence in the whole set is the crash answer, because "State first, Action from an outbox, with a derived idempotency key so re-firing is safe" resolves questions 2, 6, and part of 7 simultaneously and demonstrates that idempotency and recovery are one design rather than two features.
- Question 3 is the one senior candidates most often fumble, because it is operational rather than architectural. The ordering — constraint, readers, writer, migration — is worth having memorized.
- Question 8 is a trap if answered immediately. Asking "50,000 across how many distinct Contexts?" before answering is the correct first move and is scored as such.
- When an answer is genuinely unknown, the recoverable move is to name the *window* precisely and say what fact would decide it. "I don't know whether the dispenser can be probed; if it can, we resolve forward, and if it cannot, this escalates to a human" is a passing answer to a hard question.

## Key Takeaways

- The escalation set is stable across domains because each question probes one late link of the causal chain.
- Concurrency: both Guards pass on a stale read, so the Guard's premise must be re-asserted in the conditional `UPDATE`; retry means re-read and re-evaluate.
- Crash: one local transaction for State + Log + outbox, Actions dispatched after commit with derived keys, intermediate States to make the window queryable, and unknown never treated as failed.
- Adding a State is an ordering problem: widen the constraint, deploy tolerant readers, deploy the writer, then migrate in-flight Contexts through the transition service as recorded Transitions.
- Rollback is a forward-recorded backward Transition with compensating Actions — never an `UPDATE` that restores an old Status.
- Audit means an append-only Transition Log written in the Transition's transaction, with business-named Transitions and a gapless `sequence_no`.
- Duplicate, replayed, and stale Triggers have three different correct responses; conflating them either loses successes or resurrects Terminal States.
- Timers are latency optimizations; a recomputing sweep over stored deadlines is the correctness mechanism.
- Throughput questions must be answered per Context, not globally — the two cases have entirely different designs.
- Next: [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md) consolidates the positions these answers depend on into one decision surface.
