# Optimization and Tradeoffs

> The five decisions that account for nearly every architectural disagreement about a state machine, each reduced to the one measurable property that should decide it.

**Depends on:** [State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md), [Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md), [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md), [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [Event-Driven State Transitions](../../part-3-architecture/04-event-driven-state-transitions/README.md)
**Used by:** [Interview Checklist](../05-interview-checklist/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)

## Core Idea

Five axes carry the weight: how the machine is represented, how it is persisted, how concurrent Transitions are serialized, whether States nest, and whether Triggers arrive synchronously or as events. Everything else — caching, sharding, retry budgets — is downstream of these. Each axis has a *deciding property* that is countable or checkable rather than a matter of taste, and naming that property is what turns a tradeoff discussion into a decision.

## Concept

### Axis 1 — Representation: enum, State pattern, transition table, framework

**Deciding property:** how many States, and whether States carry different data.

```mermaid
flowchart TD
    Q0{"Does behavior differ<br/>by value at all?"} -->|No| E["Plain enum column + CHECK.<br/>No machine. No transition table"]
    Q0 -->|Yes| Q1{"Do States carry<br/>different data?"}
    Q1 -->|"No — uniform fields"| Q2{"How many States?"}
    Q1 -->|"Yes — Dispensing holds a<br/>change plan, Idle holds nothing"| HY["Hybrid: transition table for topology,<br/>sealed interface of records for<br/>per-State data and behavior"]
    Q2 -->|"<= 8, behavior-heavy"| SP["State pattern.<br/>Compile-time exhaustiveness,<br/>rich per-State methods"]
    Q2 -->|"9+ or topology-heavy"| TT["Transition table.<br/>The machine IS data:<br/>printable, diffable, graph-testable"]
    HY --> Q3{"Need hierarchy + parallel regions +<br/>durable cross-service orchestration +<br/>runtime reconfiguration by non-engineers?"}
    TT --> Q3
    SP --> Q3
    Q3 -->|"3 or more of those, as<br/>stated requirements"| FW["Framework (Spring Statemachine,<br/>Temporal, Step Functions)"]
    Q3 -->|"Fewer, or merely anticipated"| KEEP["Keep the homegrown table.<br/>~300 lines you understand at 3am"]
```

The property that flips the decision at 8-ish States is not complexity, it is **inspectability**. A twenty-State workflow needs to answer "which Transitions are legal from here?" at runtime for an API response, and a table answers that in one line while the State pattern requires a method on every class. Below that size, the State pattern's compile-time exhaustiveness over a sealed set is worth more than inspectability, because the machine is small enough to hold in one's head anyway.

The framework threshold is deliberately high, and the reason is operational rather than aesthetic: a homegrown table plus an outbox is a few hundred lines fully understood, and a framework is tens of thousands that will be debugged during an incident. Three or more framework-only features, stated as requirements rather than anticipated, is the bar.

### Axis 2 — Persistence: snapshot, log, or both

**Deciding property:** whether anyone will ever ask how a Context reached its current Status.

| | Snapshot only | Log only | Both |
|---|---|---|---|
| Read current State | O(1) | O(rows since checkpoint) | O(1) |
| "How many are stuck in `FULFILLING`?" | trivial | impractical | trivial |
| "Who cancelled this, and when?" | impossible | perfect | perfect |
| Storage | O(Contexts) | O(Transitions) | O(Contexts + Transitions) |
| Writes per Transition | 1 | 1 | 2 (+1 outbox), one transaction |
| New projection from old history | impossible | native | native |
| Detects a past forbidden Transition | no | yes | yes |

The position is **both**, for every business lifecycle, without hedging. The second write is cheap and the questions it answers are guaranteed to be asked; history not captured cannot be reconstructed later, which makes this the one decision on this page that is genuinely irreversible.

Snapshot-only is correct in exactly one situation: an ephemeral in-memory Context whose history has no business meaning — a game character's animation State, a per-frame controller. It is not correct merely because the log is inconvenient.

Log-only should be rejected for operational systems. The first "how many are in State X" requirement forces a projection, and a projection plus a log *is* the both-model with extra ceremony. The optimization worth naming here is aligning `version` with the newest `sequence_no`, which turns divergence detection into a single query rather than a reconciliation job with its own state.

### Axis 3 — Concurrency control

**Deciding property:** contention per Context (not per system), and whether the Guard is SQL-expressible.

| Mechanism | Correct? | Guard expressiveness | Cost | Choose when |
|---|---|---|---|---|
| Read-check-write, unprotected | **No** | any | none | Never — this is the bug |
| Conditional `UPDATE ... WHERE status = ?` | Yes | SQL-expressible only | one round trip | Device controllers, hot rows, simple Guards |
| Optimistic locking on `version` | Yes | any | one retry on conflict | **Default** for request-driven lifecycles |
| Pessimistic `SELECT ... FOR UPDATE` | Yes | any | lock held during evaluation | High per-Context contention, fast local Guards |
| `SERIALIZABLE` | Yes, multi-row | any | retries, throughput cost | Guards that read rows they do not write |
| Single-writer partition per Context | Yes, by construction | any | per-Context throughput ceiling | Coordinated groups: intersections, elevator banks |

Two optimizations matter more than the choice itself. **Gather Guard facts before opening the transaction** — a remote call inside a lock converts latency into a lock convoy and then into connection-pool exhaustion, and it makes the retry a semantically different attempt rather than a concurrency retry. And **bound the retries in the application**: three attempts, then a `409`, because an unbounded retry loop under contention is a throughput collapse disguised as resilience.

The single case row-level versioning cannot cover is a Guard that reads a *sibling* Context — a traffic light checking that the cross-street signal is red. That is the `SERIALIZABLE`-or-single-writer row, and recognizing it is what separates a considered answer from a memorized one.

### Axis 4 — Flat versus hierarchical State

**Deciding property:** count the shared declarations. Four or more States sharing an edge or an entry/exit obligation justifies a Composite State; below that, duplication is cheaper than a resolution algorithm.

```mermaid
stateDiagram-v2
    [*] --> Idle : powerOn [selfTestPass]
    Idle --> SessionActive : insertCard [cardReadable]

    state SessionActive {
        [*] --> CardInserted
        CardInserted --> Authenticated : enterPin [pinValid]
        Authenticated --> Dispensing : selectWithdrawal [sufficientFunds and cashAvailable]
        Dispensing --> Authenticated : dispenseComplete [wantsAnotherTransaction]
    }

    SessionActive --> Idle : abort [always]
    SessionActive --> Idle : sessionTimeout [deadline passed]
    SessionActive --> OutOfService : hardwareFault [always]
    OutOfService --> Idle : technicianReset [diagnosticsPass]
    note right of SessionActive
        Nesting pays here: 4 substates share
        abort, sessionTimeout, hardwareFault
        AND the ejectCard exit obligation.
        12 duplicated edges become 3.
    end note
```

The cost of nesting is a resolution algorithm — innermost-first with upward fallthrough when a child's Guard fails — plus explicit entry semantics (initial substate versus history) that must be *declared*, because a silent default re-prompts for PINs and re-buffers video. Hierarchy is also where an implicit self-transition on the parent quietly ejects the card, so the INTERNAL/EXTERNAL distinction must be declared per self-loop.

Three cheaper alternatives are usually overlooked and often correct. A **set-valued `from`** in the transition table removes duplicated edges without introducing any nesting paths, and is the right answer when States share edges but not obligations. A **`Status` grouping** handles taxonomy — if the parent declares no behavior, it is a reporting label, not a Composite State. And **two Contexts** handles what people model as orthogonal regions: door State and motion State in an elevator share nothing but a device, and forcing them into one row makes them share a `version` and interleave two unrelated histories.

Cap nesting at two levels. A third level is a missed aggregate boundary.

### Axis 5 — Synchronous commands versus event-driven Triggers

**Deciding property:** whether the Trigger's originator needs the Transition's outcome in its own response.

| | Synchronous command | Event-driven Trigger |
|---|---|---|
| Caller learns the outcome | In the response | Not at all, or via a later event |
| Invalid Transition response | `422` / `409` to the caller | ack + record + dead-letter |
| Duplicate handling | Idempotency-Key header | Unique index on `(context_id, trigger_id)` |
| Ordering | Caller-imposed | Partition by `context_id` |
| Guard facts | Read at request time | Must travel on the payload |
| Coupling | Caller waits for the owner | Producer never knows the owner |
| Failure of the owner | Caller sees an error | Backlog grows, nothing is lost |

The rule that resolves most of it: **user intent is a command, cross-service fact is an event, deadline is a timer** — and a single machine routinely has all three, which is why Q2 of the [decision tree](../01-decision-tree/README.md) is answered per Trigger.

The non-negotiable constraint on the event path is Guard purity. A Guard that queries a remote service live will reach a different verdict on redelivery, which makes the whole pipeline non-deterministic and makes replay unsafe. Guard facts travel on the event payload, and this is a real design cost of the event-driven path, not a detail.

The optimization that looks free and is not: making a command asynchronous by returning `202 Accepted` with a status URL. That is right for a genuinely long-running Transition with a Saga behind it, and wrong for a fast database Transition, because it converts one round trip into a polling loop and moves Invalid Transition handling out of the response where the caller can act on it.

## Model / Design

### The five axes as one configuration

Every mature backend lifecycle in this book lands on roughly the same point, and knowing that default lets the interview spend its time on the deviations:

| Axis | Default | Deviate when |
|---|---|---|
| Representation | Transition table, hybrid with sealed States once States carry different data | ≤ 8 behavior-heavy States (State pattern); 3+ framework-only requirements (framework) |
| Persistence | Snapshot + Transition Log, one transaction, `version` aligned to `sequence_no` | Ephemeral in-memory Context with no audit meaning |
| Concurrency | Optimistic locking on `version`, 3 retries, then `409` | SQL-expressible Guard on a hot row (conditional `UPDATE`); sibling-reading Guard (`SERIALIZABLE` or single writer) |
| Hierarchy | Flat | 4+ States share an edge *and* an obligation |
| Triggers | Commands for intent, events for cross-service facts, timers for deadlines | — this is not a single choice; answer per Trigger |

### The optimizations that are actually worth doing

Ranked by benefit per unit of risk, which is the ordering an interviewer is implicitly asking for when they say "how would you optimize this":

**Partial indexes on live Contexts.** `CREATE INDEX ... WHERE terminal_kind IS NULL` keeps the operational index proportional to in-flight work rather than to all history. In a lifecycle table where 98% of rows are terminal, this is the single largest win available and costs nothing.

**Archive on reaching a Terminal State.** Safe precisely because Terminal States have no outgoing Transitions, so the row will never be read by the transition path again. This is the only unbounded-growth fix that does not lose information.

**Time-partition the Transition Log, drop partitions for retention.** `DROP TABLE` on a partition is instant; `DELETE FROM` on a hot table with a unique index is an operational event.

**Batch the reaper with `FOR UPDATE SKIP LOCKED`.** Turns recovery from a singleton bottleneck into horizontally scalable work, and removes a single point of failure.

**Cache the machine *definition*, never the current State for Guard purposes.** The definition is immutable per version and read on every Transition — an ideal cache. The current State is the thing being contended over; a Guard reading a cached Status is evaluating a fact that may already be false.

**Shard by `context_id`.** Because contention is per aggregate, this scales the fan-out case linearly and does nothing for the single-hot-Context case, which needs a single-writer fold instead.

## Tradeoffs

Consolidated positions, stated without hedging.

| Decision | Position |
|---|---|
| Default representation | Transition table; promote to the sealed hybrid the moment States carry different data |
| Framework adoption | Only for 3+ stated framework-only requirements; size alone never justifies it |
| Definition in the database | Requires versioning, with each Context pinning the version it started under |
| Persistence | Both, always, for business lifecycles; the log is the irreversible decision |
| `version` and `sequence_no` | Aligned, so divergence detection is one query |
| Reconciliation | Alerts, never auto-repairs — divergence means a bug or a manual `UPDATE` |
| Concurrency default | Optimistic on `version`; conditional `UPDATE` when the Guard is SQL-expressible |
| Guard fact gathering | Before the transaction, reused across retries; never inside a lock |
| Retry bound | Three attempts in the application, then `409` to the client |
| Hierarchy | Flat until 4+ shared declarations; cap at two levels |
| Orthogonal regions | Two Contexts, unless they genuinely share identity, row, and lock |
| Entry semantics | Always declared explicitly; never left to a default |
| Trigger source | Per Trigger: command for intent, event for cross-service fact, timer for deadline |
| Guard purity on event paths | Mandatory — facts on the payload, or replay is unsafe |
| Async command responses | `202` only for genuinely long-running Transitions with a Saga behind them |
| Caching | Definition yes, current State for reads-that-accept-staleness only, never for Guards |
| Growth control | Partial indexes on live rows, archive on Terminal State, partition-drop the log |

## Interview Angle

- "How would you optimize this?" is usually a request for the *deciding property*, not a list. Answering "at twenty States the property that matters is inspectability, so the table wins" is worth more than enumerating four options evenhandedly.
- The framework question is a judgment probe. Naming the specific framework-only features and observing their absence in the stated problem is the pass; "I'd use Spring Statemachine" as an opener is the fail.
- The persistence question has an asymmetry worth stating out loud: every other decision on this page can be revisited later, and the log cannot, because history not written cannot be recovered. Interviewers notice candidates who rank decisions by reversibility.
- On concurrency, the sibling-Context Guard is the good senior escalation — it is the one case optimistic locking on a single row cannot cover, and volunteering it demonstrates the mechanism is understood rather than memorized.
- On hierarchy, pushing *back* toward flat is the stronger move in most interviews, because over-application of statecharts is a common negative signal. "Only two States share that edge, which is below the threshold where a resolution algorithm pays for itself" is a complete answer.
- The partial-index-on-live-Contexts optimization is a fast credibility signal, because it is what someone who has operated a large lifecycle table reaches for first.

## Key Takeaways

- Five axes decide almost everything: representation, persistence, concurrency control, hierarchy, and Trigger source. Each has a countable deciding property.
- Representation is decided by State count and whether States carry different data; the crossover property at scale is inspectability, not complexity.
- Persistence is snapshot *plus* Transition Log for any business lifecycle, and it is the one irreversible decision on the list.
- Concurrency default is optimistic locking on `version`; gather Guard facts before the transaction and bound retries in the application.
- Nest States only when four or more share an edge and an obligation; prefer set-valued `from`, a `Status` grouping, or two Contexts before reaching for hierarchy.
- Trigger source is answered per Trigger, and Guards on event-driven paths must be pure or replay becomes unsafe.
- The highest-value optimizations are partial indexes on live Contexts, archival on Terminal State, partition-dropping the log, `SKIP LOCKED` reapers, and caching the machine definition rather than the current State.
- Next: [Interview Checklist](../05-interview-checklist/README.md) compresses these positions into a scannable pre-flight list.
