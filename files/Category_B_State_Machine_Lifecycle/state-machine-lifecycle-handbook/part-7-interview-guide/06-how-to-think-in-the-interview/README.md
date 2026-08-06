# How to Think in the Interview

> How to spend forty-five minutes, when to go deep versus broad, how to recover after opening with the wrong State model, and how to use the causal chain as scaffolding while talking.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Common Mistakes](../02-common-mistakes/README.md), [Follow-up Questions](../03-follow-up-questions/README.md), [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md), [Interview Checklist](../05-interview-checklist/README.md)

## Core Idea

Everything else in Part VII is content. This chapter is process: how to allocate the time, what to say while thinking, and what to do when the first model turns out to be wrong. The single technique that carries all of it is using the book's causal chain — State → Transition → Guard → Trigger/Event → Action/Side Effect → Invalid Transition Handling → Persistence & Recovery — as an out-loud scaffold, because it produces a design in a defensible order and it makes forgetting a link visible to the candidate before it becomes visible to the interviewer.

## Concept

### The interview is itself a state machine

Which is convenient, because it can be drawn with the same notation and it makes the recovery paths explicit.

```mermaid
stateDiagram-v2
    [*] --> Scoping : promptGiven

    Scoping --> Modelling : statesAgreed [behavior differs per State and terminality named]
    Scoping --> Descoped : notAMachine [values mutually reachable, no rules]

    Modelling --> Mechanising : lifecycleDrawn [every edge has a Trigger and a Guard]
    Modelling --> Modelling : interviewerAddsRequirement [attach to an existing State]
    Modelling --> Rebuilding : modelIsWrong [a required move has no home in this State set]

    Rebuilding --> Modelling : reframed [named the flaw out loud, kept the vocabulary]

    Mechanising --> Deepening : safetyMechanismsStated [concurrency, idempotency, invalid-transition typing]
    Mechanising --> Rebuilding : mechanismExposesModelFlaw [no State to hold the in-flight window]

    Deepening --> Deepening : followUpAsked [answer, then return to the diagram]
    Deepening --> Closing : timeRemaining <= 5min

    Closing --> [*] : summariseTradeoffsAndGaps
    Descoped --> [*] : proposeEnumColumnAndStop

    note right of Rebuilding
        Rebuilding is a normal State,
        not a failure State. It has an
        outgoing edge. What makes it
        terminal is refusing to enter it.
    end note
```

Two observations about this machine are worth internalizing. `Rebuilding` is reachable from two places and exits cleanly — being wrong at minute eighteen is recoverable, and interviewers grade the recovery. And `Deepening` has a self-loop rather than a forward-only path: answering a follow-up and then *returning to the diagram* is what keeps the conversation anchored, instead of drifting into a sequence of disconnected trivia answers.

### Time allocation for forty-five minutes

| Minutes | Phase | Output on the board | The failure mode of this phase |
|---|---|---|---|
| 0–6 | Scoping | The State list, terminality marked, out-of-scope named | Drawing boxes before asking whether behavior differs per State |
| 6–18 | Modelling | A `stateDiagram-v2` with every edge labelled Trigger + `[Guard]` | Unlabelled edges; inventing States for counters |
| 18–30 | Mechanising | The four tables, the one `sequenceDiagram`, the exception mapping | Describing mechanisms without showing where they sit in the transaction |
| 30–40 | Deepening | Two or three follow-ups answered against the existing diagram | Abandoning the diagram and answering in the abstract |
| 40–45 | Closing | Three tradeoffs taken, two known gaps named | Filling the time rather than summarizing |

The proportions matter more than the exact numbers. Roughly a quarter of the time on scoping and modelling *the domain*, a quarter on the mechanisms that make it correct, a quarter on pressure-testing, and a short honest close. A candidate who is still enumerating States at minute twenty-two has lost the second half of the interview, because the safety mechanisms — which are where seniority is actually assessed — never get discussed.

### The chain as live scaffolding

The chain is useful in the interview for a reason that is not obvious: it is a *sentence*, so it can be spoken while thinking, and each link names the artifact the next link needs. Reciting it silently as a checklist is much less effective than narrating it, because narrating it forces the artifact to exist.

```mermaid
flowchart TD
    S["State<br/><i>'The distinct conditions are…'</i>"] --> T["Transition<br/><i>'The legal moves are…'</i>"]
    T --> G["Guard<br/><i>'This move is only allowed if…'</i>"]
    G --> TR["Trigger / Event<br/><i>'That move is requested by a<br/>command / an event / a timer'</i>"]
    TR --> A["Action / Side Effect<br/><i>'On success, this visibly happens<br/>outside the process'</i>"]
    A --> IT["Invalid Transition Handling<br/><i>'If it is not allowed, the caller gets…'</i>"]
    IT --> PR["Persistence and Recovery<br/><i>'This is stored as… and if we crash here…'</i>"]
    PR --> LOOP["Return to State:<br/><i>'…which needs an intermediate<br/>State I have not drawn yet'</i>"]
    LOOP -.-> S
```

The dashed edge back to State is the part that makes it a working tool rather than a mnemonic. Reaching the Persistence & Recovery link almost always reveals a missing State — the unnamed window between "charged the card" and "marked complete" — and walking the chain is how that gets found in minute twenty-four instead of in the interviewer's next question. When the chain loops, say so out loud: "working through recovery, I notice there's no State that represents 'charge in flight', so I'm adding `Settling`." That sentence is a strong signal precisely because it shows the model being *derived* rather than recalled.

### Deep versus broad

The rule is simple and it is about ownership: **go broad on the domain, deep on whatever the interviewer touches twice.**

Breadth first, because a complete-but-shallow lifecycle is a shared artifact both people can point at, while a deeply-specified fragment of a lifecycle is a monologue. Get all States, all edges, all Triggers, all Guards on the board before optimizing any of them.

Then depth, chosen by signal rather than preference. If the interviewer asks a second question in the same area, that area is what they are assessing — an interviewer who asks "and what if two drivers accept at once?" after already asking about concurrency has told the candidate exactly where the remaining time should go. Following that signal is more valuable than covering an area the candidate happens to know better.

Three areas are worth pre-emptive depth even unprompted, because they are where the score is decided and because they are cheap to state in one sentence each: concurrency control on the write, idempotency of the Trigger plus durability of the Action, and the crash window between State change and external effect. One sentence each while presenting the mechanisms buys the right to stay broad elsewhere.

Two areas are worth deliberately *refusing* depth on unless asked: the internals of the payment or hardware participant, and the framework-versus-homegrown debate. Both are time sinks that produce no signal about state-machine design.

### Recovering from the wrong State model

This happens to strong candidates, usually in one of three shapes. The recovery differs by shape, and knowing which one is happening is most of the work.

**Shape 1: a missing State.** The interviewer describes a requirement that has no home — "what if the driver accepts but then the payment pre-auth fails?" — and there is no State between `Requested` and `DriverAssigned` to hold it. This is the cheap case. Do not redraw: name the gap, insert the State, and attach its edges. "That needs a State between these two; I'll call it `PendingAuthorization`, entered on `assignDriver` and exited on `authorizationResult`, with the matching timeout still running." Insertion is a local edit, and treating it as one demonstrates that the model is data rather than a picture.

**Shape 2: States that are actually data.** The board has `PIN_ATTEMPT_1..3`, or `PARTIALLY_SHIPPED_ONE_LINE` and `PARTIALLY_SHIPPED_TWO_LINES`. The recovery is a collapse, and it should be narrated as a correction: "these three are the same State with a different counter — I'll collapse them into `Authenticating` with an `attempts` column and put the threshold in the Guard." Collapsing States mid-interview reads as judgment, not as error, because the resulting model is strictly better and the reasoning is explicit.

**Shape 3: the wrong Context.** The board models the *device* when the thing with a lifecycle is the *session* — an ATM machine rather than an ATM session, a vending machine rather than a purchase, a media player rather than a playback session. This is the expensive case, and it is worth naming as such: "I've been modelling the machine, but the lifecycle here belongs to the session — the machine is long-lived and mostly `Idle`, while the session is what has States, Guards, and a Transition Log. Let me re-anchor on `Session`; most of these edges carry over." The tell that this is happening is an unbounded Transition Log, which is almost always the symptom of a missing Context.

```mermaid
stateDiagram-v2
    [*] --> WrongContext : modelledTheDevice
    WrongContext --> Diagnosed : logGrowsForever [no natural Terminal State]
    WrongContext --> Diagnosed : interviewerAsksAboutConcurrentUsers [device has one row, users have many]
    Diagnosed --> ReAnchored : nameTheSession [session has an initial and a Terminal State]
    ReAnchored --> Carried : reuseEdges [most Triggers and Guards transfer unchanged]
    Carried --> [*]
    note right of Diagnosed
        Two reliable tells:
        an unbounded Transition Log,
        and a Context that must serve
        concurrent independent users.
    end note
```

The meta-rule across all three shapes: **fix forward, out loud, without apology.** Erasing the board and starting over spends five minutes and signals that the first model was a guess. Editing the model in place, naming what was wrong and why the edit is correct, spends one minute and signals that the model was derived from rules that are still being applied.

### What to say while thinking

Silence reads as being stuck; narration reads as reasoning. Four phrases do most of the work, and each of them is a chain link spoken aloud:

- "Before I draw anything — does behavior actually differ between these values, or is this a label?" (State, and the descope check.)
- "That's the same Trigger name but a different Transition, because the Guard and the Actions differ by origin State." (Transition, and it pre-empts the cancel-path question.)
- "This Action is externally visible, so it can't be inside the transaction — it needs an outbox row and a State to sit in while it's in flight." (Action + Persistence, and it creates the intermediate State.)
- "If this move isn't allowed, the caller gets a `422` with the current Status, not a `200`." (Invalid Transition Handling, and it closes the most common gap in the book.)

### Closing the interview

Five minutes, three things, in this order. **Tradeoffs taken**, not options listed — "transition table rather than the State pattern, because the API needs to publish the legal moves at runtime." **Gaps named honestly** — "I haven't covered how the machine definition is versioned when it's reconfigurable; the mechanism is pinning a definition version per Context." And **one question that shows domain interest**, ideally about the operational reality: what does the on-call runbook for stuck Contexts actually look like in their system.

Naming a gap is not a confession. An unnamed gap the interviewer noticed costs more than a named one, and naming the mechanism that would close it converts the gap into evidence of knowing the landscape.

## Model / Design

### The one-page mental sequence

Compressed to what can be held under pressure:

1. **Descope check** — is this a machine or a label?
2. **States + terminality** — with `terminal_kind`, and both reachability checks run out loud.
3. **Edges** — every one labelled Trigger + `[Guard]`; counters are columns, thresholds are Guards.
4. **Trigger sources per Trigger** — command / event / timer, and timers get a sweep.
5. **Actions** — classify internal versus externally visible; external means outbox plus an intermediate State.
6. **Invalid Transition matrix** — every blank cell mapped to 422 / 409 / idempotent 200.
7. **Concurrency** — conditional write on `(status, version)`; facts gathered before the transaction.
8. **Ownership** — one named writer.
9. **Persistence** — `status` + `transition_log`, one transaction, `version` aligned to `sequence_no`.
10. **Recovery** — deadline column, `SKIP LOCKED` reaper, bounded attempts, `MANUAL_REVIEW`.

Steps 1–3 are the first six minutes. Steps 4–6 complete the model. Steps 7–10 are the mechanisms, and they are the half of the interview most candidates never reach because they overspend on step 2.

### Register: what "senior" sounds like here

Three habits, all observable in transcript form.

**Decisions carry their deciding property.** "Flat, because only two States share that edge" rather than "flat, I think that's simpler." The property is what makes the answer checkable, and it invites the interviewer to change the input rather than argue the conclusion.

**Reversibility is ranked.** Saying "the Transition Log is the one decision here I can't revisit later, so I'd write it from day one even if audit isn't a stated requirement" demonstrates a way of thinking that generalizes beyond state machines.

**Failure is described in queries.** "Contexts past their `transition_deadline_at`" is a sentence someone who has been on call says; "we'd have monitoring and alerting" is a sentence someone who has read about it says. Concreteness about detection is the cheapest available seniority signal, and the [checklist's metrics section](../05-interview-checklist/README.md) is the list to draw from.

## Tradeoffs

| Situation | Weaker instinct | Better move |
|---|---|---|
| Prompt is a one-liner | Start drawing immediately | Six minutes of scoping; ask the four questions |
| Interviewer adds a requirement | Redraw the lifecycle | Attach it to an existing State; insertion is a local edit |
| Model turns out wrong | Erase and restart | Fix forward, name the flaw, keep the vocabulary |
| Wrong Context (device vs session) | Patch the device machine | Re-anchor on the session and carry the edges over |
| Interviewer probes an area twice | Answer and move on | Go deep there; the repeat is the grading signal |
| Time is short | Speed up the model | Cut breadth of States, never cut the mechanisms |
| A question is genuinely unknown | Speculate confidently | Name the window precisely and the fact that would decide it |
| Five minutes left | Keep designing | Close: tradeoffs taken, gaps named, one question asked |
| Framework question arises | Debate frameworks | Name the framework-only features required, note their absence, move on |

## Interview Angle

- The chain, narrated, is the whole technique. It produces the design in a defensible order, it makes a missing link audible before it is asked about, and its loop back to State is what discovers the intermediate State that recovery requires.
- Interviewers grade recovery more generously than most candidates expect. Entering `Rebuilding`, naming the flaw, and exiting with a better model in ninety seconds scores higher than a first model that was merely adequate.
- The single most common structural failure is overspending on State enumeration and never reaching concurrency, idempotency, and recovery — which is where seniority is assessed. Watch the clock at minute eighteen.
- Volunteering one sentence each on concurrency control, idempotency plus outbox, and the crash window buys the right to stay broad everywhere else, because it removes the interviewer's three reserve questions.
- Ranking decisions by reversibility — and identifying the Transition Log as the irreversible one — is a distinguishing habit that transfers to every other design interview.
- Describing failure detection as a specific query rather than as "monitoring" is the cheapest credibility signal available and the hardest to fake.

## Key Takeaways

- Allocate roughly six minutes to scoping, twelve to the labelled lifecycle, twelve to mechanisms, ten to follow-ups, five to closing. The common failure is overspending on States and never reaching the mechanisms.
- Narrate the causal chain out loud; each link names the artifact the next needs, and the loop from Persistence & Recovery back to State is what surfaces the missing intermediate State.
- Go broad on the domain and deep on whatever the interviewer touches twice; pre-empt depth only on concurrency, idempotency plus Action durability, and the crash window.
- Three wrong-model shapes have three recoveries: insert a missing State, collapse States that are really data, or re-anchor onto the correct Context. All are fixed forward, out loud, without restarting.
- An unbounded Transition Log is the reliable tell that the Context is wrong — the session, not the device, is what has a lifecycle.
- State decisions with their deciding property, rank them by reversibility, and describe failures as queries rather than as "monitoring."
- Close with tradeoffs taken, gaps named with the mechanism that would close them, and one question about operational reality.
- Reference material for the whole procedure: the [Design Checklist](../../appendix/design-checklist.md), [Concurrency Checklist](../../appendix/concurrency-checklist.md), and [Decision Trees](../../appendix/decision-trees.md) in the appendix.
