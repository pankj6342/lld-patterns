# Decision Trees

The recurring branching decisions in state-machine and lifecycle design, each reduced to a tree that can be walked in under a minute.

These are zoom-ins on the ten-question framework in [Part I, Chapter 9](../part-1-foundations/09-glossary-and-decision-framework/README.md). That framework says *which* questions to ask and in what order; these trees answer the five questions that have real branching structure rather than a single defensible default. Every leaf names the choice and the chapter that justifies it.

The trees are ordered by when they arise. Tree 1 decides whether the rest of the book applies. Trees 2 through 5 assume it does.

---

## Tree 1: How much apparatus does this entity need?

The entry point, and the one most often skipped. "Is this a state machine?" is not a yes/no question — it is a question about how much of the apparatus is justified, and the middle answers are the common ones. → [I.8](../part-1-foundations/08-domain-boundaries/README.md)

```mermaid
flowchart TD
    A["Entity has a status column"] --> B{"Is reachability restricted?<br/>Are some value pairs illegal?"}
    B -->|no| CRUD["<b>Level 0.</b> Labeled CRUD entity.<br/>Validated enum column, done.<br/>No Guards, no Log, no apparatus"]
    B -->|yes| C{"Does legality depend on the<br/>current value PLUS other data,<br/>in a rule someone can state?"}
    C -->|"no — only 'the caller<br/>may edit this record'"| ENUM["<b>Level 1.</b> Ordered enum +<br/>an advance check.<br/>That is authorization, not a Guard"]
    C -->|yes| D{"Does anything HAPPEN<br/>because the value changed?"}
    D -->|"no — only the row's<br/>appearance changes"| LIGHT["<b>Level 2.</b> Transition table only.<br/>Named Guards, typed rejections,<br/>no Actions, no outbox"]
    D -->|yes| E{"Are any consequences<br/>visible outside the process?"}
    E -->|"no — all effects commit<br/>and roll back with the TX"| MID["<b>Level 3.</b> Transition table +<br/>Actions + Transition Log"]
    E -->|yes| FULL["<b>Level 4.</b> Full apparatus:<br/>Guards, Actions, Transition Log,<br/>outbox, idempotency keys,<br/>in-flight States, reaper"]
    FULL --> F{"Does the lifecycle span<br/>several services?"}
    F -->|yes| SAGA["Level 4 + orchestrated saga:<br/>coordinator is itself a Context"]
    F -->|no| DONE["Level 4 is complete"]
```

The three failure modes this tree prevents, in order of how often they occur:

**Level 4 applied to a level-0 entity.** A `Product.visibility` toggle with a transition table, a Transition Log, and an outbox. Symptom: six of the ten framework questions have no content. This is a real negative in design review and in interviews, not a safe default. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md)

**Level 0 applied to a level-4 entity.** An `Order` whose `status` is set by whichever service happens to hold the row, with no Guards and no history. Symptom: nobody can answer "how did this get to `CANCELLED`", permanently, because history was never captured. → [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md)

**Level jumped without noticing.** An entity that was correctly level 1 when it had one Trigger source, and silently became level 3 when a queue consumer and a timer were added. Symptom: the same legality rule implemented three times, one copy missing a condition. The trigger for re-walking this tree is **a second Trigger source appearing**. → [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md)

Reference: [I.8](../part-1-foundations/08-domain-boundaries/README.md), [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md), [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md).

---

## Tree 2: State Pattern, transition table, framework, or hybrid?

Walked only after Tree 1 returns level 2 or higher. The order of the questions matters: the first two are hard constraints, the last two are judgement. → [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)

```mermaid
flowchart TD
    Q1{"Must non-engineers edit the<br/>machine at runtime?"}
    Q1 -->|yes| FW["<b>Framework or DB-backed engine.</b><br/>The machine must BE data.<br/>Accept the debuggability cost"]
    Q1 -->|no| Q2{"Hierarchical states with parallel<br/>regions, or cross-service<br/>compensation?"}
    Q2 -->|yes| FW
    Q2 -->|no| Q3{"Do States carry substantially<br/>different data?"}
    Q3 -->|"no — uniform fields,<br/>differ only in name<br/>and legal edges"| TT["<b>Transition Table.</b><br/>enum State + Map of<br/>(Status, Trigger) to definition"]
    Q3 -->|yes| Q4{"More than ~8 States,<br/>or does the API need the<br/>machine inspectable?"}
    Q4 -->|yes| HY["<b>Hybrid.</b> Topology is data,<br/>behavior is polymorphic:<br/>table + sealed State records"]
    Q4 -->|no| SP["<b>State Pattern.</b><br/>One class per State,<br/>behavior by delegation"]
    TT --> LVL{"Fewer than ~6 States,<br/>ONE Trigger source,<br/>no per-State data?"}
    LVL -->|yes| SETTERS["Guarded setters on the entity<br/>are sufficient — but accept that<br/>the rules are not enumerable"]
    LVL -->|no| TT2["Keep the table:<br/>a second Trigger source is<br/>exactly when setters duplicate"]
```

The hybrid branch deserves its name because it is a design, not a compromise: **the topology is data, the behavior is polymorphic.** A `Map<(Status, TriggerType), TransitionDefinition>` answers "is this move legal and what Guard applies"; a `sealed interface` hierarchy answers "what does this State hold and what does entering it do." Neither duplicates the other, and most mature backend systems land here. → [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)

The seed domains distribute across the leaves predictably:

| System | Leaf | Why |
|---|---|---|
| Traffic light | Transition Table | three States, one Trigger source, no per-State data |
| Vending machine | State Pattern | four States, four Triggers, distinct per-State data |
| ATM | Hybrid trending framework | hierarchical `SESSION_ACTIVE` composite |
| Trip / Order | Hybrid | flat States, distinct data, API needs inspectability |
| Workflow engine | Framework | business users edit the machine at runtime |

A note on the framework leaf that the tree encodes deliberately: **State count is never a reason to reach for a framework.** Twenty States in a transition table is a data structure; twenty States in an external engine is a data structure plus an operational dependency plus a debugging indirection. Only runtime editability, parallel regions, or cross-service compensation justify it. → [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)

Reference: [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md), [III.3](../part-3-architecture/03-explicit-vs-implicit-modeling/README.md), [I.4](../part-1-foundations/04-state-models/README.md), [V.1](../part-5-design-patterns/01-state-pattern/README.md).

---

## Tree 3: Flat or hierarchical?

The default is flat, and the burden of proof is on nesting. Hierarchy earns its cost when it **eliminates duplication**, never when it merely groups names. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)

```mermaid
flowchart TD
    A{"Do three or more States share<br/>an identical outgoing edge?<br/>(e.g. abort from all of them)"} -->|yes| C["Nesting is justified.<br/>Continue below"]
    A -->|no| B{"Do three or more States share<br/>an entry or exit obligation?<br/>(start/stop a timer, hold a lock)"}
    B -->|yes| C
    B -->|no| FLAT["<b>Stay flat.</b><br/>A composite declaring neither is<br/>pure indirection — express the<br/>grouping as a reporting Status instead"]
    C --> D{"How many nesting levels<br/>does the duplication require?"}
    D -->|"one level"| ONE["<b>status + substatus columns</b><br/>+ a CHECK enforcing the pairing.<br/>Dotted path in the Transition Log"]
    D -->|"two levels"| TWO["Still two columns, but the<br/>second holds a dotted sub-path.<br/>This is the practical ceiling"]
    D -->|"three or more"| DEEP["Reconsider the model.<br/>Deep nesting almost always means<br/>orthogonal dimensions, not depth"]
    ONE --> E{"On re-entry, resume where<br/>it left off, or restart?"}
    TWO --> E
    E -->|"resume the immediate child"| SH["<b>Shallow history.</b><br/>Persist last_substatus —<br/>in-memory history dies on restart"]
    E -->|"resume the exact leaf<br/>at every level"| DH["<b>Deep history.</b><br/>Persist the full path.<br/>Rarely needed; say so explicitly"]
    E -->|"always restart at the<br/>composite's initial child"| INIT["<b>Initial substate entry.</b><br/>Declare it — never leave it implicit"]
    DEEP --> F{"Are the dimensions genuinely<br/>concurrent, both active at once?"}
    F -->|"yes, and they share identity,<br/>row, and lock"| ORTH["<b>Orthogonal regions.</b><br/>Two current States in one Context.<br/>Cap at two regions"]
    F -->|"yes, but they have independent<br/>identity or lifetime"| SPLIT["<b>Two Contexts.</b> This is the<br/>usual answer — orthogonal regions<br/>are usually two Contexts in disguise"]
```

Three things the tree encodes that are worth stating outright:

**A combinatorial state explosion is a modelling signal, not a scaling limit.** Twelve States that are really 3 × 4 means two orthogonal dimensions were multiplied together. Splitting them gives seven States, not twelve. → [I.3](../part-1-foundations/03-classification-framework/README.md)

**The current State is always a leaf.** A composite is never occupied on its own, and the schema must enforce the `status`/`substatus` pairing with an equality-form `CHECK` so both directions hold. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [Database Checklist](database-checklist.md)

**History must be persisted or it is not history.** Shallow history held only in memory silently degrades to initial-substate entry after every deploy, which is a behavior change nobody wrote down. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)

Reference: [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [I.3](../part-1-foundations/03-classification-framework/README.md), [II.12](../part-2-domain-model/12-state-machines-consolidated/README.md).

---

## Tree 4: Which concurrency control?

Walked per Context type, not per system, because contention is a property of an aggregate. The first question is the cheapest and most often skipped. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)

```mermaid
flowchart TD
    A{"Is the Guard fully expressible<br/>as SQL over the Context's<br/>OWN row?"} -->|yes| B["<b>Conditional UPDATE only.</b><br/>UPDATE ... WHERE id = ? AND status = ?<br/>AND version = ? AND guard-clauses.<br/>Zero rows = conflict. No read needed"]
    A -->|no| C{"Does the Guard read another<br/>aggregate that others write?"}
    C -->|yes| D{"Can that check be written as a<br/>conditional write on THAT row?"}
    D -->|"yes — a conditional<br/>decrement, a reservation"| E["<b>Two conditional writes.</b><br/>The remote one is both Guard<br/>and Action in one statement"]
    D -->|no| F{"Are the rows in the<br/>same database?"}
    F -->|yes| G["<b>Pessimistic: SELECT ... FOR UPDATE</b><br/>on all rows, in a globally fixed<br/>lock order. Never wrap a network call"]
    F -->|no| H["<b>Not a locking problem.</b><br/>Convert to a remote claim<br/>(saga step + semantic lock)"]
    C -->|no| I{"Measured conflict rate<br/>on this Context type?"}
    I -->|"low — contention partitions<br/>by Context id"| J["<b>Optimistic on (status, version).</b><br/>Bounded, jittered retry loop.<br/>The default"]
    I -->|"high — many operations<br/>funnel through one row"| K{"Is the hot row hot because<br/>the model is wrong?"}
    K -->|"yes — one aggregate is<br/>doing several jobs"| L["<b>Reshape the model.</b><br/>Enlarging or splitting the aggregate<br/>beats any lock"]
    K -->|"no — genuinely one<br/>contended resource"| M["<b>Pessimistic</b>, or serialize<br/>per Context in one process<br/>(device controllers, elevators)"]
    J --> N{"Is expensive computation done<br/>between the read and the write?"}
    N -->|yes| G
    N -->|no| J2["Optimistic stands"]
```

Two placements in this tree are deliberate.

**The conditional-`UPDATE`-only leaf comes first** because it is the cheapest correct answer and the most frequently skipped. When the Guard is `status = 'DRIVER_ASSIGNED' AND reassign_attempts < 3`, there is no need to read the row at all: put the whole Guard in the `WHERE` clause and let zero-rows-affected be the rejection. → [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md)

**"Reshape the model" is a real leaf, not a platitude.** A traffic-light design in which conflicting greens have no State cannot exhibit them, and needs no cross-Context lock at all. Enlarging the aggregate is stronger than locking, because it removes the forbidden configuration from the state space rather than defending against reaching it. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)

What this tree deliberately does **not** offer: a leaf where `@Transactional` alone is the answer. At `READ COMMITTED` a transaction gives atomicity of the write, never validity of the read, and every leaf above contains an explicit predicate for that reason. → [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)

Reference: [IV.1](../part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md), [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md), [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md), [III.10](../part-3-architecture/10-scaling-stateful-services/README.md).

---

## Tree 5: Snapshot, Transition Log, or event-sourced?

The answer is almost always "both", and this tree exists mainly to identify the two cases where it is not. → [III.7](../part-3-architecture/07-persistence-strategies/README.md)

```mermaid
flowchart TD
    A{"Will anyone ever ask<br/>'how did this get here?'"} -->|"no — genuinely a<br/>level-0 display label"| SNAP["<b>Snapshot only.</b><br/>status column, nothing else.<br/>Valid, and rarer than it looks"]
    A -->|yes| B["<b>Transition Log from day one.</b><br/>History not captured cannot be<br/>reconstructed later"]
    B --> C{"Is exact history a REQUIREMENT<br/>— legal, financial, medical,<br/>dispute-prone?"}
    C -->|no| D{"Must several materially<br/>different read models be<br/>derived from the same lifecycle?"}
    D -->|no| HYB["<b>Hybrid (the default).</b><br/>Authoritative log + inline-projected<br/>status column. No fold on the read path"]
    D -->|yes| ES
    C -->|yes| ES["<b>Event-sourced.</b><br/>Log is the only authority;<br/>status is a rebuildable projection"]
    ES --> E{"Transitions per Context<br/>bounded?"}
    E -->|"yes — tens"| ES2["Fold on load is fine"]
    E -->|"no — cyclic or long-lived"| SNAPSHOT["Add fold snapshots every N.<br/>Strictly a cache: reconstructible<br/>from zero, safe to delete"]
    HYB --> F{"Is the machine cyclic —<br/>device, traffic light, session?"}
    F -->|yes| PART["Time-partition the log.<br/>If growth is unbounded, ask whether<br/>a Context is MISSING: the session,<br/>not the device, has the lifecycle"]
    F -->|no| ARCH["Archive Terminal Contexts.<br/>Safe because Terminal States<br/>have no outgoing Transitions"]
    ES --> G{"Is GDPR erasure<br/>in scope?"}
    G -->|yes| SHRED["Design crypto-shredding in<br/>from the start. Erasure is the one<br/>requirement that genuinely<br/>complicates an append-only log"]
    G -->|no| ES3["Proceed"]
```

The hybrid leaf is the honest default and deserves its label. An authoritative append-only Transition Log, plus a `status` column projected inline in the same transaction, plus `version` defined to equal the newest `sequence_no` — that delivers the audit trail, the dwell-time analytics, the divergence detector, and the replay capability, without putting a fold on the read path or requiring the whole team to think in events. Calling it "event sourcing lite" is fair. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)

Two properties that must hold whichever leaf is reached:

- **Replay order is `sequence_no`, never `occurred_at`.** Wall clocks are not monotonic and will reorder correctly-written entries. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)
- **Any value derived from mutable external data is frozen into the log entry's metadata at write time.** Recomputing a fare during replay reproduces today's answer, not history's. → [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)

Reference: [III.7](../part-3-architecture/07-persistence-strategies/README.md), [IV.5](../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md), [II.9](../part-2-domain-model/09-transition-log-and-history/README.md), [II.8](../part-2-domain-model/08-terminal-state/README.md).

---

## Tree 6: What happens to a stalled Transition?

The operational tree. Walked by the reaper, once per stalled Context, and its shape is the reason the four resolutions must be distinguishable in data rather than guessed. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

```mermaid
flowchart TD
    S["Stalled Transition detected:<br/>transient Status past deadline"] --> A{"Is an outbox row still<br/>PENDING for this Transition?"}
    A -->|yes| R2["<b>Resume.</b> The Action never<br/>dispatched. Re-enqueue with the<br/>same derived key; idempotency<br/>makes this safe"]
    A -->|"no — it dispatched"| Q1{"Is the Action's outcome<br/>knowable by query?"}
    Q1 -->|"yes — probe the participant<br/>by idempotency key"| Q2{"Did it take effect?"}
    Q2 -->|APPLIED| R1["<b>Complete forward.</b><br/>Commit the target State,<br/>skip the Action, mark the log entry<br/>as repaired by recovery"]
    Q2 -->|NOT_APPLIED| Q4{"Compensable AND<br/>pre-pivot?"}
    Q2 -->|UNKNOWN| R4
    Q1 -->|"no — physical effect<br/>or opaque participant"| Q3{"Is there sensor or<br/>ledger evidence?"}
    Q3 -->|yes| Q2
    Q3 -->|no| Q4
    Q4 -->|yes| R3["<b>Compensate.</b> A real backward<br/>Transition with its own log entry<br/>and compensating Action"]
    Q4 -->|no| R4["<b>Escalate.</b> MANUAL_REVIEW,<br/>freeze the Context, page.<br/>Stop automating"]
    R2 --> B{"recovery_attempts >= 3?"}
    R1 --> C["Done"]
    R3 --> C
    B -->|yes| R4
    B -->|no| C
```

The asymmetry this tree exists to enforce: **an unknown outcome is not a failed outcome.** Treating a timed-out debit as failed and refunding it is how a customer ends up with both the cash and the money back. Every path from `UNKNOWN` leads to escalation, never to compensation. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

And the modelling precondition without which the tree cannot be walked at all: **the in-flight step must be a named State.** If the machine goes `AUTHENTICATED → COMPLETED` in one Transition with the debit and dispense inside it, a crash leaves the row in `AUTHENTICATED` with nothing suggesting money may have moved. There is no query to run and no decision to make — only a customer complaint, weeks later. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

Reference: [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md), [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [IV.6](../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md).

---

## The trees applied: one machine, six decisions

The Trip lifecycle is a useful calibration case because it lands on a non-obvious leaf in five of the six trees. Every edge below is labelled with its Trigger and Guard; the annotations name which tree produced which structural feature.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip [noActiveTripForRider]
    Requested --> DriverAssigned : assignDriver [driverAvailable AND acceptedWithinSla]
    Requested --> Expired : noDriverTimeout [elapsed >= 120s AND fence matches]
    Requested --> Cancelled : cancel [actor == rider]
    DriverAssigned --> InProgress : startTrip [driverWithin100mOfPickup]
    DriverAssigned --> Requested : driverCancel [reassignAttempts < 3]
    DriverAssigned --> Cancelled : driverCancel [reassignAttempts >= 3]
    DriverAssigned --> Cancelled : cancel [feeAcknowledged]
    InProgress --> Settling : completeTrip [vehicleWithin200mOfDropoff]
    Settling --> Completed : fareCaptured [gateway confirmed]
    Settling --> ManualReview : reaperTimeout [outcome unknowable OR attempts >= 3]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
    ManualReview --> [*]
```

| Tree | Leaf reached for `Trip` | Visible consequence on the diagram |
|---|---|---|
| 1 — apparatus | **Level 4** (external effects: card charge, driver push) | `Settling` exists; every edge has a named Guard |
| 2 — representation | **Hybrid** (flat States, distinct data, API needs inspectability) | topology is a table; `allowedTransitions` is derivable |
| 3 — hierarchy | **Flat** (only two States share an exit Action — below the threshold) | no `substatus`, no composites |
| 4 — concurrency | **Optimistic on `(status, version)`** (contention partitions by trip id) | two `cancel` edges from different sources are race sites |
| 5 — persistence | **Hybrid: authoritative log + inline `status`** (no regulatory requirement) | history answers "which cancel Transition was this?" |
| 6 — recovery | **Probe then resume, escalate on unknown** | `Settling → ManualReview` edge exists at all |

The two edges most designs omit are `Requested → Expired` and `Settling → ManualReview`. The first comes from Tree 1's level-4 obligation that every State waiting on an uncontrolled party has a time-driven escape; the second from Tree 6's requirement that automation which cannot establish facts must stop loudly. Their absence is what produces Contexts parked forever in `REQUESTED` and support tickets about charges with no trip. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

## Walking order under time pressure

In an interview or a 30-minute design review, the trees are walked in this order and no other:

1. **Tree 1** — establishes how much apparatus is in scope, and prevents forty minutes spent on an outbox for a display label. → [I.8](../part-1-foundations/08-domain-boundaries/README.md)
2. **Tree 3** — flat or hierarchical, because it changes the State list everything else refers to. → [II.11](../part-2-domain-model/11-composite-and-hierarchical-state/README.md)
3. **Tree 2** — representation, which follows from the State list and the number of Trigger sources. → [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)
4. **Tree 5** — persistence, because the schema is the next artifact anyone will ask to see. → [III.7](../part-3-architecture/07-persistence-strategies/README.md)
5. **Tree 4** — concurrency, which is the first follow-up question in almost every distributed variant. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
6. **Tree 6** — recovery, which is the question held in reserve and the one that most distinguishes senior answers. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)

## Related lists

- Terminology for every leaf label: [Glossary](glossary.md)
- The full question list these trees compress: [Design Checklist](design-checklist.md)
- Schema consequences of Trees 3 and 5: [Database Checklist](database-checklist.md)
- Endpoint consequences of Trees 1 and 2: [API Checklist](api-checklist.md)
- Detailed items behind Trees 4 and 6: [Concurrency Checklist](concurrency-checklist.md)
