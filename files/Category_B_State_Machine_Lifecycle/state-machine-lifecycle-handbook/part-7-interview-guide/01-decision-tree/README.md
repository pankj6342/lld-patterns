# Decision Tree

> The ten-question framework from Part I, turned into a branch-by-branch tree that can be narrated aloud, top to bottom, in any vending-machine, ATM, traffic-light, or order-lifecycle interview.

**Depends on:** [Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md), [Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md), [State Machines Consolidated](../../part-2-domain-model/12-state-machines-consolidated/README.md)
**Used by:** [Common Mistakes](../02-common-mistakes/README.md), [Interview Checklist](../05-interview-checklist/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)

## Core Idea

This chapter is an index, not a lesson. Every branch resolves to a decision some earlier chapter already justified; the value here is the *order*, because each answer narrows the next one. Walked in sequence, the tree converts a one-line prompt — "design a vending machine" — into a specified design with no guesses about technology and no States invented on impulse.

The branch numbering matches the ten questions of [Part I, Chapter 9](../../part-1-foundations/09-glossary-and-decision-framework/README.md) exactly, with two sub-branches added (Q1b, terminality; Q2b, Trigger source per Trigger) because they are the two most frequently skipped and the two that cost the most when skipped.

## Concept

### How to use it live

The tree is walked out loud, as questions to the interviewer where the prompt is genuinely ambiguous and as answers-then-confirmations where it is not. In a typical prompt, Q1, Q2, and Q6 are ambiguous and must be *asked*; Q3, Q4, Q5, Q7, Q8, Q9, Q10 can be answered by the candidate and confirmed.

Three rules separate using the tree from reciting it.

**Do not skip to Q7.** Deciding "flat enum versus hierarchy" before the State set exists is deciding the representation of something unnamed. The single most common opening failure is drawing four boxes in the first ninety seconds without asking what makes a State a State.

**Answer Q2 per Trigger, not per system.** A machine with three command Triggers, one event Trigger, and one timer Trigger has three different API/consumer/scheduler concerns. Collapsing them into "it's event-driven" loses the timer, and the lost timer is the [stuck State](../../part-1-foundations/09-glossary-and-decision-framework/README.md) bug.

**Stop early when the answer is "this is not a state machine."** If Q1 yields three mutually reachable values, Q3 yields no Guards, and Q4 yields no Actions, the correct design is an enum column and nothing else — see [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md). Recognizing that is a scoring signal, not a dodge.

### The tree

```mermaid
flowchart TD
    START["Prompt: design a vending machine /<br/>ATM / traffic light / order lifecycle"] --> Q1{"Q1. What is the finite set of States,<br/>and is it truly finite?"}

    Q1 -->|"Values are mutually reachable,<br/>no rules attached"| LABEL["Not a state machine.<br/>Enum column + CHECK constraint.<br/>Stop here — say so out loud"]
    Q1 -->|"Behavior differs per value"| Q1B{"Q1b. Which States are Terminal,<br/>and of what kind?"}
    Q1B --> REACH["Run two checks aloud:<br/>every State reachable from initial,<br/>every State reaches a Terminal.<br/>terminal_kind: SUCCESS / CANCELLED / FAILED"]

    REACH --> Q2{"Q2. What Triggers a Transition?"}
    Q2 -->|Command| CMD["POST /contexts/id/transitions<br/>or a verb sub-resource.<br/>Needs an Idempotency-Key"]
    Q2 -->|"Domain event"| EVT["Intake layer interprets<br/>the event into a Trigger.<br/>Needs dedup + DLQ"]
    Q2 -->|Timer| TMR["Scheduler arms it,<br/>AND a reconciliation sweep<br/>recomputes what should have fired"]
    CMD --> Q2B{"Q2b. For each State: does at least<br/>one Trigger escape it?"}
    EVT --> Q2B
    TMR --> Q2B
    Q2B -->|No| STUCK["Stuck State found.<br/>Add a timeout edge<br/>before continuing"]
    Q2B -->|Yes| Q3

    Q3{"Q3. What Guard must hold<br/>per Transition?"} --> GUARD["Name each Guard clause.<br/>Mark retryable vs permanent.<br/>Guard facts arrive on the Trigger payload<br/>so Guards stay pure"]

    GUARD --> Q4{"Q4. What Actions fire —<br/>on exit, on the edge, on entry?"}
    Q4 --> ACT{"Is any Action externally visible?"}
    ACT -->|"Internal only"| ACTIN["Commit with the Transition"]
    ACT -->|"Cash, charge, email, publish"| ACTEX["Outbox row in the same transaction,<br/>dispatched after commit,<br/>with a derived idempotency key"]

    ACTIN --> Q5{"Q5. Is each Transition idempotent?"}
    ACTEX --> Q5
    Q5 -->|"Trigger occurs at most once<br/>per lifecycle"| K1["Natural key (contextId, triggerType).<br/>e.g. complete, dispenseComplete"]
    Q5 -->|"Trigger can repeat<br/>or self-loop"| K2["Client-supplied key required.<br/>e.g. insertCoin, assignDriver"]
    K1 --> DEDUP["Dedup row written INSIDE<br/>the Transition's transaction.<br/>Duplicate → return stored result, 200"]
    K2 --> DEDUP

    DEDUP --> Q6{"Q6. What happens on an<br/>Invalid Transition?"}
    Q6 --> MATRIX["Fill the State x Trigger matrix.<br/>No cell left blank"]
    MATRIX --> CLASS{"Classify each blank cell"}
    CLASS -->|"Legal later"| C409["409 ConcurrentTransitionException<br/>or retryable GuardFailedException"]
    CLASS -->|"Never legal from here"| C422["422 InvalidTransitionException"]
    CLASS -->|"Already applied"| C200["200 — idempotent absorb"]

    C409 --> Q7{"Q7. Flat enum, or hierarchy?"}
    C422 --> Q7
    C200 --> Q7
    Q7 -->|"Fewer than 4 shared<br/>edges/obligations"| FLAT["Flat. Duplication is cheaper<br/>than a resolution algorithm"]
    Q7 -->|"4+ States share an abort edge<br/>or entry/exit obligation"| NEST["Composite State.<br/>Persist status + substatus,<br/>declare history semantics explicitly"]

    FLAT --> Q8{"Q8. Who owns the<br/>authoritative State?"}
    NEST --> Q8
    Q8 --> OWN["Exactly one named writer per Context.<br/>Every other service emits events<br/>and never writes the status column.<br/>Readers accept staleness explicitly"]

    OWN --> Q9{"Q9. Snapshot, Transition Log,<br/>or both?"}
    Q9 -->|"Business lifecycle"| BOTH["Both. status column + append-only<br/>transition_log, one transaction,<br/>version aligned with sequence_no"]
    Q9 -->|"Ephemeral in-memory Context"| SNAP["Snapshot only — and say why<br/>history has no business meaning"]

    BOTH --> Q10{"Q10. How does it recover from<br/>a crash mid-Transition?"}
    SNAP --> Q10
    Q10 --> REC["Intermediate State per long Action,<br/>transition_deadline_at column,<br/>reaper with FOR UPDATE SKIP LOCKED,<br/>bounded attempts then MANUAL_REVIEW"]
```

### Narrating it in ninety seconds

A strong verbal walkthrough compresses the tree without losing a branch:

"First, what is the finite set of States — and is behavior actually different in each one, or is this a label? If it's a label, it's an enum column and there's no machine to design. Assuming it's a machine, I mark which States are Terminal and of what kind — success, cancelled, failed — then check two things out loud: is every State reachable from the initial State, and does every State reach some Terminal State. Second, what Triggers each Transition: a command, a domain event, or a timer — answered per Trigger, because commands shape the API, events shape the consumer and its dead-letter path, and timers need a scheduler *and* a sweep that recomputes what should have fired. Then, for every State, does at least one Trigger get out of it — that's the stuck-State check. Third, what Guard must hold on each edge, named, marked retryable or permanent, with its facts carried on the Trigger so the Guard stays pure and replayable. Fourth, what Actions fire, and which of them are externally visible — those go through an outbox, not a direct call. Fifth, is each Transition idempotent: which Triggers can fire at most once per lifecycle and therefore get a natural key, and which can repeat and therefore need a client-supplied key. Sixth, what happens when someone attempts a Transition that isn't defined — I fill the whole State × Trigger matrix and map each blank to 409, 422, or an idempotent 200. Seventh, flat or hierarchical, decided by counting shared edges, not by whether the domain 'feels' hierarchical. Eighth, who is the single authoritative writer of the status column. Ninth, snapshot plus Transition Log, essentially always both. Tenth, what happens if we die between committing the State change and dispensing the cash."

### The three branches that decide the most

Everything downstream of these three is largely mechanical.

| Branch | If left | If right | Downstream consequence |
|---|---|---|---|
| Q1 — machine or label | Enum column, done | Full State set with terminality | Decides whether any of Parts II–IV applies at all ([Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md)) |
| Q2 — Trigger source per Trigger | Command → API surface | Event → consumer + DLQ; Timer → scheduler + sweep | Decides API design, [event intake](../../part-3-architecture/04-event-driven-state-transitions/README.md), and whether stuck States are possible |
| Q4 — externally visible Action | Commit inline | Outbox + derived key | Decides whether Q5 and Q10 have answers at all; retrofitting an outbox is a rewrite of every Action |

Getting Q4 wrong is the expensive one. A design that calls the payment gateway inline from the transition service cannot be made crash-safe by adding a retry — the missing half of a crashed Transition is undiscoverable from the database, which is exactly the failure [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md) exists to prevent.

## Model / Design

### Fast classification lookup

Prompts cluster. Recognizing the cluster yields a defensible starting configuration in seconds, which buys time for the part that is actually hard in that prompt.

| If the prompt mentions… | Lifecycle shape | Dominant concern | Hard part to spend time on | Nearest case study |
|---|---|---|---|---|
| Coins, product selection, change, restock | Cyclic, single-Context, device | Externally visible Action (cash) | Two irreversible effects — dispense and change — split by an intermediate State | [Vending Machine](../../part-6-case-studies/01-vending-machine/README.md) |
| Red/amber/green, intersections, pedestrian phase | Cyclic, Timer-driven | Timers and coordination | Every entry Action arms the next timer; sibling-State Guards need multi-row concurrency control | [Traffic Light Controller](../../part-6-case-studies/02-traffic-light-controller/README.md) |
| Card, PIN, attempts, dispense, receipt | Hierarchical, session-scoped | Composite State + hardware faults | Shared abort edge, PIN-attempt counters as data not States, mid-dispense crash | [ATM System](../../part-6-case-studies/03-atm-system/README.md) |
| Rider, driver, pickup, dropoff, cancellation fee | Linear with reassignment loop | Distributed ownership + races | Two writers (matching service, rider app) racing on one Trip row | [Ride and Trip Status Lifecycle](../../part-6-case-studies/04-ride-and-trip-status-lifecycle/README.md) |
| Placed, paid, picked, shipped, returned, refunded | Linear, many Terminal States | Guard complexity | Cancel meaning five different Transitions with different Actions per origin State | [Order Lifecycle](../../part-6-case-studies/05-order-lifecycle-ecommerce/README.md) |
| Draft, review, approvers, rejection, resubmit | Linear with cycles, configurable | Runtime-configurable topology | The machine definition itself must be data and versioned per Context | [Document and Approval Workflow](../../part-6-case-studies/06-document-and-approval-workflow/README.md) |
| Floors, doors, direction, requests queue | Hierarchical + orthogonal | Two Contexts mistaken for one | Door State and Motion State are separate machines that must not share a `version` | [Elevator Control System](../../part-6-case-studies/07-elevator-control-system/README.md) |
| Play, pause, buffer, seek, resume | Hierarchical with history | History semantics | Resuming `Playing` must not re-enter `Buffering` | [Media Player Session](../../part-6-case-studies/08-media-player-session/README.md) |
| Trial, active, past due, dunning, cancelled | Linear with a retry loop | Timer + money | Dunning retries as Guarded self-loops, not as new States | [Subscription and Billing Lifecycle](../../part-6-case-studies/09-subscription-and-billing-lifecycle/README.md) |
| SYN, established, half-close, timeout | Cyclic + Timer, protocol-defined | Simultaneous-close races | Both peers transitioning at once; the spec, not the domain, defines legality | [Connection and Session State Machine](../../part-6-case-studies/10-connection-and-session-state-machine/README.md) |
| Idle, run, jump, attack, animation blending | Cyclic, high frequency | No persistence at all | This is the one legitimate snapshot-only, no-log answer | [Game Character State Machine](../../part-6-case-studies/11-game-character-state-machine/README.md) |
| "Build the framework, not one machine" | Meta | Definition as data, versioned | Definition versioning while 40k Contexts are mid-flight | [Generic State Machine Engine](../../part-6-case-studies/12-generic-state-machine-engine/README.md) |

### The Q1 test, made mechanical

"Is this truly finite" is the question candidates answer with a shrug. It has a mechanical test, worth stating in the interview because it converts intuition into a check:

```mermaid
stateDiagram-v2
    [*] --> Candidate : proposeState [name is a noun phrase]
    Candidate --> Accepted : behaviorDiffers [some Trigger legal here and illegal elsewhere]
    Candidate --> Rejected : isDataNotState [differs only by a counter or amount]
    Candidate --> Rejected : isProduct [value is a combination of 2+ independent flags]
    Accepted --> Terminal : hasNoOutgoingEdge [terminal_kind assigned]
    Accepted --> Stuck : hasNoOutgoingEdge [no terminal_kind — this is a bug]
    Stuck --> Accepted : addTimeoutEdge [sweep recovers it]
    Rejected --> [*]
    Terminal --> [*]
```

Three rejections do most of the work. `PIN_ATTEMPT_1`, `PIN_ATTEMPT_2`, `PIN_ATTEMPT_3` are data — one `Authenticating` State with an `attempts` column and a `[attempts >= 3]` Guard. `PAID_BUT_NOT_SHIPPED` is a product of two independent flags and belongs in the Guard, not the State set. And a State with no outgoing edge and no `terminal_kind` is the stuck State the sweep exists to find.

## Tradeoffs

| Decision point | Default answer | Override when |
|---|---|---|
| Q1 — machine or enum | Machine, if any Trigger is legal in one value and illegal in another | Values are mutually reachable with no rules — then enum column only |
| Q2 — Trigger source | Command for user intent, event for cross-service facts, timer for deadlines | Never model a deadline as "the client will call us" — that is a stuck State waiting to happen |
| Q3 — Guard purity | Facts on the Trigger payload | Never look up remote data inside a Guard; redelivery would reach a different verdict |
| Q4 — Action dispatch | Outbox for anything externally visible | Inline only for effects that roll back with the transaction |
| Q5 — idempotency key | `(contextId, triggerType)` when the Trigger fires at most once per lifecycle | Client-supplied key whenever the Trigger can repeat, self-loops included |
| Q6 — Invalid Transition | 422 permanent, 409 retryable, 200 idempotent absorb | Event-driven paths ack and dead-letter instead of returning HTTP |
| Q7 — hierarchy | Flat | Four or more States share an edge or an entry/exit obligation |
| Q8 — ownership | One named writer per Context | Never two services writing one `status` column — optimistic locking detects it and resolves nothing |
| Q9 — persistence | Snapshot + Transition Log | Snapshot-only for in-memory Contexts with no audit requirement (a game character, a per-frame animation State) |
| Q10 — recovery | Intermediate State + deadline column + reaper | Skip only when no Transition has an externally visible Action, which is rare enough to be suspicious |

The `SNAP` branch at Q9 deserves emphasis because candidates take it for the wrong reason. Snapshot-only is correct for a Context whose history has no business meaning — not for a Context whose history is merely inconvenient to store. "How did this order get to `CANCELLED`?" will be asked, and a log that was never written cannot be reconstructed later. [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md) makes the full argument.

## Interview Angle

- Walking the tree from Q1 rather than drawing boxes immediately is the strongest available opening. It signals derivation over recall, and it hands the interviewer three or four places to steer, which is what they want.
- Q1's "is it truly finite" is a real trap. `PIN_ATTEMPT_1..3` and `PAID_BUT_NOT_SHIPPED` are the two canonical wrong States; catching them unprompted is a fast senior signal.
- Q2 answered per Trigger, with the observation that timers need both a scheduler and a reconciliation sweep, pre-empts the "what if the scheduler node dies holding the only reference to that timeout" follow-up entirely.
- Q6 is the branch most often skipped, and the one interviewers reserve. Filling the State × Trigger matrix explicitly — and naming the three outcomes 409 / 422 / idempotent 200 — is worth doing out loud even if unasked.
- Reaching Q7 and answering "flat, because only two States share that edge, which is below the threshold where a resolution algorithm pays for itself" is far stronger than nesting reflexively. Over-application of hierarchy is scored as a negative.
- If the prompt is genuinely a label problem — "how do you model product visibility" — stopping at Q1 and saying so is the correct answer. Building a transition table for a display toggle demonstrates the opposite of judgment.

## Key Takeaways

- The tree is the ten-question framework with the branches drawn; its value is the ordering, because each answer constrains the next.
- Q1 has a mechanical test: a State is a State only if some Trigger is legal there and illegal elsewhere. Counters and flag-products are data, not States.
- Q2 is answered per Trigger, not per system, and timer Triggers always require both a scheduler and a recomputing sweep.
- Q4 is the expensive branch: externally visible Actions must be outbox-dispatched from the start, because retrofitting that is a rewrite.
- Q6 is the most-skipped branch and the one interviewers hold in reserve; fill the State × Trigger matrix and map every blank cell to 409, 422, or an idempotent 200.
- Prompts cluster into recognizable shapes — cyclic device, hierarchical session, linear business process — and each shape predicts where the difficulty will be.
- Stopping the tree at Q1 with "this is a label, not a machine" is a scoring signal, not an evasion.
- Next: [Common Mistakes](../02-common-mistakes/README.md) covers the wrong turns taken at each of these branches, and what each one breaks in production.
