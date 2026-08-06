# Composite and Hierarchical State

> When a State needs States of its own: what nesting buys, what it costs, and how a nested current State is persisted in a single column.

**Depends on:** [State](../03-state/README.md), [Transition](../04-transition/README.md), [Action](../07-action/README.md), [Terminal State](../08-terminal-state/README.md), [Timeout and Timer-Driven Transitions](../10-timeout-and-timer-driven-transitions/README.md)
**Used by:** [State Machines Consolidated](../12-state-machines-consolidated/README.md), [Part III — State Pattern vs Transition Table vs Framework](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md), [Part V — State Pattern](../../part-5-design-patterns/01-state-pattern/README.md), [Part VI — ATM System](../../part-6-case-studies/03-atm-system/README.md)

## Core Idea

A Composite State is a State that contains a nested machine. Its justification is never "the domain feels nested" — it is duplication: several States share an identical outgoing edge, or an identical entry/exit obligation, and a flat machine must repeat that edge or that Action once per State, with one chance to forget each time. Hierarchy replaces N copies with one declaration on the parent, and pays for it with a current State that is a *path* rather than a value.

## Concept

### The duplication that motivates nesting

Take the ATM. Once a card is physically captured, three things are true in `CARD_INSERTED`, `AUTHENTICATED`, and `DISPENSING`: a card must be ejected or retained on any abort, a session timeout is running, and a hardware fault must take the machine out of service. Flat, that means three `abort` edges, three `hardwareFault` edges, three arm/cancel pairs for the session timer — eighteen declarations expressing three rules.

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> CardInserted : insertCard [cardReadable]
    CardInserted --> Authenticated : enterPin [pinValid]
    Authenticated --> Dispensing : selectWithdrawal [sufficientFunds && cashAvailable]
    Dispensing --> Idle : dispenseComplete / ejectCard
    CardInserted --> Idle : abort / ejectCard
    Authenticated --> Idle : abort / ejectCard
    Dispensing --> Idle : abort / ejectCard
    CardInserted --> OutOfService : hardwareFault / retainCard
    Authenticated --> OutOfService : hardwareFault / retainCard
    Dispensing --> OutOfService : hardwareFault / retainCard
```

Six of those nine edges are copies. The maintenance hazard is not the verbosity; it is that adding a fourth session State — `SELECTING_ACCOUNT`, say — requires remembering to add two more edges and the timer pair, and the code will compile and the tests will pass if the author forgets. A card gets swallowed in production instead.

The same machine with the session States grouped:

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> SessionActive : insertCard [cardReadable]

    state SessionActive {
        [*] --> CardInserted
        CardInserted --> Authenticated : enterPin [pinValid]
        CardInserted --> CardInserted : enterPin [!pinValid && attempts < 3]
        Authenticated --> Dispensing : selectWithdrawal [sufficientFunds && cashAvailable]
        Dispensing --> Authenticated : dispenseComplete [wantsAnotherTransaction]
    }

    SessionActive --> Idle : abort
    SessionActive --> Idle : sessionTimeout (timer)
    SessionActive --> Idle : dispenseComplete [!wantsAnotherTransaction]
    SessionActive --> CardRetained : enterPin [attempts >= 3]
    SessionActive --> OutOfService : hardwareFault
    CardRetained --> [*]
```

`SessionActive` declares, once: *on entry, start the 30-second session timer; on exit, cancel it and eject the card unless it is being retained.* Its three outgoing edges apply from any substate. Adding `SELECTING_ACCOUNT` inside the composite inherits all of it automatically, which is the entire value proposition.

### The two things hierarchy is actually for

**Shared outgoing edges.** A Trigger that is legal from every substate and always goes to the same target. `abort`, `hardwareFault`, `powerFailure`, `cancel` on a Trip from any non-Terminal State. [Transition](../04-transition/README.md) mentioned two ways to express these — a wildcard source set, or a Composite State. The composite is better because the grouping becomes a named domain concept ("the session is active") that appears in the diagram, the code, and the `status` column, rather than an implicit set that has to be kept in sync.

**Shared entry/exit obligations.** A resource acquired on entering the group and released on leaving it, regardless of which substate was current: the card is captured, a lock is held, a meter is running, a timer is armed. Expressed on the parent, the release is guaranteed for every exit path including ones added later.

Hierarchy is *not* for taxonomy. Grouping `COMPLETED` and `CANCELLED` under a `FINISHED` parent because both are endings, when nothing is shared and no Trigger is common, adds a level of indirection that buys nothing. The test is mechanical: **if the parent declares no Transition and no entry/exit Action, it should not exist.** Reporting groupings belong in the `Status` mapping ([State](../03-state/README.md)), not in the machine.

### Entry, exit, and the order of Actions across levels

This is where hierarchy gets its reputation for subtlety, and the rules are short enough to memorise.

Entering a composite runs the outer entry Action, then the inner one, outermost-first. Leaving runs the inner exit Action, then the outer one, innermost-first. A Transition between two substates of the same parent does **not** run the parent's exit or entry Actions — the machine never left the parent.

```mermaid
sequenceDiagram
    participant M as Machine
    participant P as SessionActive (parent)
    participant C as CardInserted (child)
    participant A as Authenticated (child)

    M->>P: entry: captureCard, arm sessionTimeout(30s)
    M->>C: entry: promptForPin, arm pinEntryTimeout(30s)
    Note over M: enterPin [pinValid]
    M->>C: exit: cancel pinEntryTimeout
    Note over M: parent NOT exited — no card eject, timer keeps running
    M->>A: entry: showTransactionMenu
    Note over M: abort
    M->>A: exit: clearMenu
    M->>P: exit: cancel sessionTimeout, ejectCard
```

Three consequences follow that flat machines never encounter.

The parent's timer *keeps running* across substate changes, which is usually exactly right — a 30-second session budget should not reset because the user pressed a menu button — but is occasionally wrong, and then the timer belongs on the child instead. Deciding which is a modelling question, and the two-level model is what makes it expressible at all.

An outgoing edge declared on the parent still runs the *current child's* exit Action first. Forgetting this produces a leaked child-scoped resource on exactly the abort paths that are hardest to test.

A self-transition on the parent — `SessionActive --> SessionActive` — is ambiguous unless its `kind` is declared. An external self-transition exits the parent (ejecting the card!) and re-enters at the initial substate; an internal one does neither. This is the same INTERNAL/EXTERNAL distinction [Transition](../04-transition/README.md) introduced for flat self-transitions, and it bites much harder here.

### Which Transition wins: innermost first

When a Trigger is declared at two levels, the innermost declaration wins. `dispenseComplete` declared on both `Dispensing` (→ `Authenticated`, for another transaction) and `SessionActive` (→ `Idle`) resolves to the child's edge when the current State is `Dispensing`.

This is a genuine feature, not an accident: the parent declares the default behaviour for the group, and a child overrides it when it needs to. It is also the mechanism most easily misread, so the resolution algorithm should be written down and tested explicitly:

```mermaid
flowchart TD
    T["Trigger arrives"] --> C["Start at the current leaf State"]
    C --> Q{"Does this level declare<br/>an edge for the Trigger?"}
    Q -->|Yes| G{"Guard holds?"}
    G -->|Yes| W["This Transition wins"]
    G -->|No| U["Move up one level"]
    Q -->|No| U
    U --> Q2{"Reached the root?"}
    Q2 -->|No| Q
    Q2 -->|Yes| INV["Invalid Transition"]
```

Note that a failed Guard at the child level *continues* the search upward. This is the correct semantics and it is easy to get wrong. `dispenseComplete` in `Dispensing` with `wantsAnotherTransaction` false falls through the child's guarded edge and lands on the parent's edge to `Idle` — which is precisely the behaviour the diagram above intends, expressed as two edges rather than one edge with a branching Action.

### Entering a composite: initial substate or history

Every composite must declare where entry lands. Two semantics, and neither is a safe default.

**Initial substate.** Entry always starts at the declared initial child. `SessionActive` always begins at `CardInserted` — correct, because a new card means a new PIN prompt.

**History.** Entry resumes the substate that was active when the composite was last exited. Shallow history (`H`) restores the immediate child; deep history (`H*`) restores the full nested path. A media player that leaves `Playing{Streaming}` for `Paused` and comes back should resume at `Streaming`, not restart at `Buffering` — that is history semantics, and it must be declared, because the default would silently re-buffer.

```mermaid
stateDiagram-v2
    [*] --> Stopped
    Stopped --> Playing : play [mediaLoaded]

    state Playing {
        [*] --> Buffering
        Buffering --> Streaming : bufferFilled [bufferMs >= 2000]
        Streaming --> Buffering : bufferDrained [bufferMs < 500]
    }

    Playing --> Paused : pause
    Paused --> Playing : resume [bufferStillWarm]
    Paused --> Playing : resume [!bufferStillWarm]
    Playing --> Stopped : stop / releaseDecoder
    Paused --> Stopped : stop / releaseDecoder
    Stopped --> [*]
```

The two `resume` edges are the honest way to express history in Mermaid, which has no `H` notation: the Guard distinguishes them, and the target substate differs. Making the choice a Guard rather than a hidden framework feature has a real advantage — the decision becomes testable and appears in the Transition Log.

History semantics also interact badly with persistence: resuming requires knowing the previous substate *after a restart*, so the path must be durable, not just in memory. Storing only the parent and reconstructing the child is what turns a history composite into a subtle bug.

### Orthogonal regions: two current States at once

Occasionally a Context genuinely occupies two States simultaneously along independent dimensions. A coffee machine's door (`Open`/`Closed`) and its brew cycle (`Idle`/`Grinding`/`Brewing`) are independent — the door can open at any point in the cycle, and the cycle's State does not determine the door's.

```mermaid
stateDiagram-v2
    state CoffeeMachine {
        state DoorRegion {
            [*] --> DoorClosed
            DoorClosed --> DoorOpen : openDoor
            DoorOpen --> DoorClosed : closeDoor [noObstruction]
        }
        --
        state BrewRegion {
            [*] --> BrewIdle
            BrewIdle --> Grinding : startBrew [doorClosed && beansPresent]
            Grinding --> Brewing : grindComplete
            Brewing --> BrewIdle : brewComplete / dispenseCup
            Grinding --> BrewIdle : abortBrew
            Brewing --> BrewIdle : abortBrew
        }
    }
```

Two rules make regions tolerable. Regions must be genuinely independent — the moment one region's State constrains which Triggers the other accepts beyond a Guard reference, they are one dimension being modelled as two. And cross-region dependencies are expressed only as **Guards reading the other region** (`startBrew [doorClosed]`), never as a Transition in one region directly moving the other; a region that drives another is a hierarchy in disguise.

The honest position: orthogonal regions are correct roughly as often as people reach for them, which is rarely. Most apparent parallelism is two Contexts with two lifecycles — an `Order` and its `Shipment`, an `ATM` device and a `Withdrawal` transaction — and splitting them is simpler than a two-region machine, because each gets its own row, its own `version`, and its own Transition Log. Reach for regions only when the two dimensions share an identity, a row, and a lock.

### Persisting a nested current State

The `status` column holds one value, and the current State is now a path. Three representations:

**Dotted path in `status`.** `SESSION_ACTIVE.AUTHENTICATED`. One column, complete information, sortable by prefix, and `status LIKE 'SESSION_ACTIVE.%'` answers group queries. The costs are a wider column, a `CHECK` constraint that must enumerate valid paths, and every existing query filtering on `status = 'AUTHENTICATED'` breaking at once.

**Separate `status` and `substatus` columns.** `status = 'SESSION_ACTIVE'`, `substatus = 'AUTHENTICATED'`. Existing group-level queries keep working unchanged, indexes stay narrow, and the composite is visible in the schema. It needs a `CHECK` tying valid `substatus` values to each `status`, and it does not extend past two levels without a third column.

**Leaf-only `status` plus a derived parent.** `status = 'AUTHENTICATED'`, with the parent resolved in code. Cheapest migration, but the group is invisible to SQL, so "how many sessions are active" requires the application's state map — and reporting will get it wrong.

Two levels covers the overwhelming majority of real machines, so `status` + `substatus` is the recommended default. Deeper nesting is a signal to reconsider the model before reaching for a path string, because a three-level machine is usually two Contexts.

## Model / Design

### Purpose and responsibilities

A Composite State's responsibilities are exactly three: declare the Transitions shared by all its children; declare entry and exit Actions that must bracket the whole group; and declare how entry resolves (initial substate or history). It owns no data its children do not, and it is never the current State on its own — the current State is always a leaf.

That last rule is worth stating as an invariant: **a Context is never "in" a Composite State, only in one of its leaves.** A `status = 'SESSION_ACTIVE'` row with `substatus IS NULL` is a corrupt row, and the schema should forbid it.

### Fields

Composite structure is *definition*, not per-Context data, so most of it lives in code. The fields below describe the State definition; the only Context-level addition is `substatus`.

| Field | Type | Required | Notes |
|---|---|---|---|
| `name` | String | Yes | Group name; appears in `status` |
| `parent` | State | No | Null at the root; non-null for nested composites |
| `children` | List\<State\> | Yes | Non-empty by definition — a composite with no children is a leaf |
| `initialChild` | State | Yes | Where entry lands absent history |
| `historyKind` | NONE / SHALLOW / DEEP | Yes | Declared, never defaulted |
| `entryActions` | List\<Action\> | No | Run outermost-first on entry into the group |
| `exitActions` | List\<Action\> | No | Run innermost-first on exit from the group |
| `sharedTransitions` | List\<Transition\> | No | Apply from every child unless a child overrides |
| `timers` | List\<TimerSpec\> | No | Armed on group entry, cancelled on group exit ([Ch 10](../10-timeout-and-timer-driven-transitions/README.md)) |
| `terminal` | boolean | Yes | Always false; only leaves may be Terminal States |

On the Context: `substatus VARCHAR`, non-null exactly when `status` names a composite.

### Relationships

| Related concept | Cardinality | Nature |
|---|---|---|
| [State](../03-state/README.md) | 1 composite → 1..* children | Containment; children may themselves be composites |
| [Context](../02-context/README.md) | 1 Context → 1 leaf State | The current State is always a leaf, recorded as `(status, substatus)` |
| [Transition](../04-transition/README.md) | 1 composite → 0..* shared edges | Apply from all children; innermost declaration wins |
| [Action](../07-action/README.md) | 1 composite → 0..* entry/exit | Bracket the group; skipped on intra-group Transitions |
| [Terminal State](../08-terminal-state/README.md) | never the composite | Only leaves terminate a lifecycle |
| [Transition Log](../09-transition-log-and-history/README.md) | 1 Transition → 1 entry | Records full paths in `from_status`/`to_status` |

Recording full paths in the Transition Log matters more than it looks: `SESSION_ACTIVE.CARD_INSERTED → SESSION_ACTIVE.AUTHENTICATED` and `SESSION_ACTIVE.AUTHENTICATED → IDLE` are different kinds of move (intra-group versus group exit), and only the full path distinguishes them when reconstructing an incident.

### Common mistakes

**A composite that declares nothing.** No shared edge, no entry/exit Action, no timer — pure taxonomy. It adds a level to every query and every test for no behavioural benefit. Group for reporting in the `Status` mapping instead.

**Treating the composite as a current State.** `status = 'SESSION_ACTIVE'` with no `substatus` means the machine does not know which child it is in, and no Transition can be resolved. Enforce the pairing with a `CHECK`.

**Undeclared entry semantics.** Silently defaulting to the initial substate re-buffers a resumed video, restarts a partially completed approval, and re-prompts for a PIN already entered. Declare `historyKind` for every composite.

**Forgetting that a parent-declared edge still runs the child's exit Action.** Leaks child-scoped resources on abort paths.

**Ambiguous self-transitions on the parent.** An external `SessionActive --> SessionActive` ejects the card and restarts the session; almost never intended.

**Not searching upward past a failed child Guard.** Produces spurious Invalid Transitions for Triggers the parent handles perfectly well.

**Using orthogonal regions for what are two Contexts.** Two independent lifecycles sharing one row also share one `version` and one lock, so unrelated Transitions conflict — and the Transition Log becomes uninterpretable because two histories are interleaved in one sequence.

**Nesting three or more levels deep.** Almost always a missed aggregate boundary. Split the Context.

**Migrating to a dotted `status` without auditing queries.** Every `status = 'AUTHENTICATED'` filter and every dashboard silently returns zero rows.

### Alternative models

**Stay flat and accept the duplication.** Correct for small machines. Three States sharing one abort edge is three edges — irritating but honest, with no path persistence and no resolution algorithm. The threshold is roughly: flatten below four shared declarations, nest at or above it.

**Flat States plus a set-valued source in the transition table.** `from: {CARD_INSERTED, AUTHENTICATED, DISPENSING}` for the abort edge. Removes edge duplication without introducing paths, and is a genuinely good middle option. It does *not* give shared entry/exit Actions, which is the half of hierarchy that prevents leaked resources — so it fits machines with shared edges but no shared obligations.

**Two Contexts.** The ATM device and the session as separate aggregates: the device machine has `IDLE`/`IN_SESSION`/`OUT_OF_SERVICE`, and the session is its own row with its own lifecycle. More tables, more coordination, but each has an independent `version` and history, and the session becomes queryable and archivable on its own. This is the right answer whenever the "child" has an identity a user or auditor would name — which is why the ATM case study models `Withdrawal` this way.

**A state machine framework.** Spring Statemachine, XState, and workflow engines implement hierarchy, history, and regions properly, including the resolution order and Action ordering. Adopting one for hierarchy alone is heavy; adopting one when hierarchy, timers, and persistence are all needed is reasonable, and the decision belongs to [Part III](../../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md).

## Code

Two-level State as a sealed interface, with the parent relationship explicit:

```java
package com.handbook.statemachine.domain;

public sealed interface AtmState {

    String name();
    default Optional<AtmState> parent() { return Optional.empty(); }
    default boolean terminal() { return false; }

    /** Root-level leaves. */
    record Idle() implements AtmState { public String name() { return "IDLE"; } }
    record OutOfService(String faultCode) implements AtmState {
        public String name() { return "OUT_OF_SERVICE"; }
    }
    record CardRetained(String reason) implements AtmState {
        public String name() { return "CARD_RETAINED"; }
        public boolean terminal() { return true; }        // terminal for the session
    }

    /** The composite. Never a current State — only its children are. */
    record SessionActive() implements AtmState {
        public String name() { return "SESSION_ACTIVE"; }
    }

    /** Children carry State-scoped data; the parent carries none. */
    sealed interface SessionChild extends AtmState {
        default Optional<AtmState> parent() { return Optional.of(new SessionActive()); }
    }
    record CardInserted(String cardToken, int pinAttempts) implements SessionChild {
        public String name() { return "CARD_INSERTED"; }
    }
    record Authenticated(String cardToken, UUID accountId) implements SessionChild {
        public String name() { return "AUTHENTICATED"; }
    }
    record Dispensing(UUID withdrawalId, int amountCents) implements SessionChild {
        public String name() { return "DISPENSING"; }
    }
}
```

The type system now enforces the invariant that only leaves are current: `SessionChild` is what a Transition targets, and `SessionActive` appears only in declarations.

The composite's declaration — shared edges, bracketing Actions, entry semantics:

```java
public record CompositeStateDefinition(
        String name,
        List<String> children,
        String initialChild,
        HistoryKind history,
        List<ActionSpec> entryActions,
        List<ActionSpec> exitActions,
        List<TimerSpec> timers,
        List<TransitionDefinition<String, AtmTrigger>> sharedTransitions
) { }

static final CompositeStateDefinition SESSION_ACTIVE = new CompositeStateDefinition(
    "SESSION_ACTIVE",
    List.of("CARD_INSERTED", "AUTHENTICATED", "DISPENSING"),
    "CARD_INSERTED",
    HistoryKind.NONE,                                  // a new card always starts at PIN entry
    List.of(ActionSpec.of("captureCard")),
    List.of(ActionSpec.of("ejectCardUnlessRetained"), ActionSpec.of("clearSessionData")),
    List.of(TimerSpec.timeout("sessionTimeout", AtmTrigger.SESSION_TIMEOUT, Duration.ofSeconds(30))),
    List.of(
        TransitionDefinition.of("SESSION_ACTIVE", AtmTrigger.ABORT,           "IDLE"),
        TransitionDefinition.of("SESSION_ACTIVE", AtmTrigger.SESSION_TIMEOUT, "IDLE"),
        TransitionDefinition.of("SESSION_ACTIVE", AtmTrigger.HARDWARE_FAULT,  "OUT_OF_SERVICE"),
        TransitionDefinition.of("SESSION_ACTIVE", AtmTrigger.ENTER_PIN,       "CARD_RETAINED",
                                Guards.pinAttemptsExhausted())
    )
);
```

Resolution, innermost-first, continuing upward past a failed Guard:

```java
public Optional<TransitionDefinition<String, AtmTrigger>> resolve(
        String currentLeaf, AtmTrigger trigger, Trip.Snapshot ctx) {

    String level = currentLeaf;
    while (level != null) {
        var candidate = transitionsFrom(level).stream()
                .filter(t -> t.trigger() == trigger)
                .filter(t -> t.guard().test(ctx, trigger).permitted())   // failed Guard -> keep climbing
                .findFirst();
        if (candidate.isPresent()) return candidate;
        level = parentOf(level);                 // null at the root
    }
    return Optional.empty();                     // Invalid Transition
}
```

Action ordering across levels — the part that is genuinely easy to get wrong, so it is written once and reused:

```java
/** Exit Actions run innermost-first; entry Actions outermost-first. Nothing runs for
 *  levels common to both paths — an intra-group move must not re-bracket the group. */
List<ActionSpec> orderedActions(String fromLeaf, String toLeaf) {
    List<String> fromPath = pathToRoot(fromLeaf);        // [CARD_INSERTED, SESSION_ACTIVE]
    List<String> toPath   = pathToRoot(toLeaf);          // [AUTHENTICATED, SESSION_ACTIVE]
    Set<String> common    = new HashSet<>(fromPath);
    common.retainAll(toPath);                            // {SESSION_ACTIVE} -> not exited

    List<ActionSpec> actions = new ArrayList<>();
    fromPath.stream().filter(s -> !common.contains(s))            // innermost -> outermost
            .forEach(s -> actions.addAll(exitActionsOf(s)));
    actions.addAll(transitionActions(fromLeaf, toLeaf));
    new ArrayList<>(toPath).reversed().stream().filter(s -> !common.contains(s))
            .forEach(s -> actions.addAll(entryActionsOf(s)));     // outermost -> innermost
    return actions;
}
```

The `common` set is the whole trick: it is what makes `CARD_INSERTED → AUTHENTICATED` skip the card eject and keep the session timer running, while `AUTHENTICATED → IDLE` runs both exit levels. Two tests pin it:

```java
@Test
void intraGroupTransitionDoesNotEjectTheCard() {
    assertThat(machine.orderedActions("CARD_INSERTED", "AUTHENTICATED"))
        .extracting(ActionSpec::name)
        .containsExactly("cancelPinEntryTimeout", "showTransactionMenu")
        .doesNotContain("ejectCardUnlessRetained");
}

@Test
void leavingTheGroupRunsChildThenParentExit() {
    assertThat(machine.orderedActions("AUTHENTICATED", "IDLE"))
        .extracting(ActionSpec::name)
        .containsExactly("clearMenu", "ejectCardUnlessRetained", "clearSessionData");
}
```

## Database

```sql
CREATE TABLE atms (
    id                UUID PRIMARY KEY,
    location_code     VARCHAR(32) NOT NULL,
    status            VARCHAR(32) NOT NULL DEFAULT 'IDLE',
    substatus         VARCHAR(32),                    -- non-null exactly for composites
    version           BIGINT      NOT NULL DEFAULT 0,
    state_data        JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT atm_status_valid CHECK (status IN
        ('IDLE','SESSION_ACTIVE','CARD_RETAINED','OUT_OF_SERVICE')),

    -- A Context is never "in" a composite: the leaf must be recorded.
    CONSTRAINT atm_substatus_required_for_composite CHECK (
        (status = 'SESSION_ACTIVE') = (substatus IS NOT NULL)),

    -- Only declared children may appear under the composite.
    CONSTRAINT atm_substatus_valid CHECK (
        substatus IS NULL OR substatus IN ('CARD_INSERTED','AUTHENTICATED','DISPENSING'))
);

-- Group-level queries keep working unchanged: "how many machines are in a session?"
CREATE INDEX idx_atm_status ON atms (status);

-- Leaf-level operational query: machines stuck mid-dispense.
CREATE INDEX idx_atm_leaf_stuck ON atms (substatus, status_changed_at)
    WHERE status = 'SESSION_ACTIVE';
```

The `(status = 'SESSION_ACTIVE') = (substatus IS NOT NULL)` constraint is the schema-level statement of the leaf invariant, and it is the one constraint in this chapter that will actually fire during development — every bug that sets the composite without its child is caught at the boundary rather than three requests later when a Trigger cannot be resolved.

Where history semantics are needed, the previously active child must be durable:

```sql
ALTER TABLE media_sessions
    ADD COLUMN last_substatus VARCHAR(32);           -- shallow history, survives restart

-- Restoring: resume the remembered child, or the composite's initial child.
UPDATE media_sessions
   SET status = 'PLAYING',
       substatus = COALESCE(last_substatus, 'BUFFERING'),
       version = version + 1,
       status_changed_at = now()
 WHERE id = $1 AND version = $2;
```

Transition Log rows record full paths, so intra-group moves are distinguishable from group exits:

```sql
-- Which sessions left the group without completing a transaction? Path-aware.
SELECT context_id, from_status, to_status, trigger, occurred_at
  FROM transition_log
 WHERE context_type = 'ATM'
   AND from_status LIKE 'SESSION_ACTIVE.%'
   AND to_status NOT LIKE 'SESSION_ACTIVE.%'
   AND trigger IN ('ABORT','SESSION_TIMEOUT')
 ORDER BY occurred_at DESC;

-- Dwell time inside the group, ignoring substate churn.
SELECT context_id,
       max(occurred_at) FILTER (WHERE to_status NOT LIKE 'SESSION_ACTIVE.%')
     - min(occurred_at) FILTER (WHERE to_status LIKE 'SESSION_ACTIVE.%') AS session_duration
  FROM transition_log
 WHERE context_type = 'ATM' AND context_id = $1
 GROUP BY context_id;
```

Note the deliberate asymmetry: the Context table splits the path into two columns for indexing, while the log stores it dotted in one, because the log is scanned with prefix matching rather than filtered on a narrow index. Both representations are the same information; each is shaped for its access pattern.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Flat vs nested | duplicate shared edges | Composite State | Nest at four or more shared declarations; below that duplication is cheaper than a resolution algorithm. |
| Grouping without shared behaviour | composite for taxonomy | `Status` mapping | Never nest for taxonomy. If the parent declares nothing, delete it. |
| Shared edges only, no shared obligations | composite | set-valued `from` in the transition table | Set-valued source; it removes duplication without introducing paths. |
| Persistence | dotted path in `status` | `status` + `substatus` | Two columns for two levels: existing group queries survive and indexes stay narrow. |
| Log representation | two columns | dotted path | Dotted in the log; it is prefix-scanned, not index-filtered. |
| Entry semantics | default to initial child | declare `historyKind` per composite | Always declare. Silent defaults re-buffer video and re-prompt for PINs. |
| History durability | in-memory | persisted `last_substatus` | Persist, or history breaks on restart — which is when it matters most. |
| Resolution on a failed child Guard | Invalid Transition | continue searching upward | Continue upward; the parent's default is the point of declaring it. |
| Parent self-transition | leave `kind` implicit | declare INTERNAL/EXTERNAL | Declare. An implicit external self-transition ejects the card. |
| Two dimensions | orthogonal regions | two Contexts | Two Contexts unless they share identity, row, and lock. Regions share a `version` and interleave two histories. |
| Depth | allow arbitrary nesting | cap at two levels | Cap at two. A third level is a missed aggregate boundary. |
| Implementation | hand-rolled hierarchy | framework (Spring Statemachine, XState) | Hand-roll two levels; adopt a framework when hierarchy, history, timers, and persistence are all needed at once. |

## Interview Angle

- The signal being tested is *why* to nest, not whether the candidate knows statecharts. "Three States all need an abort edge that ejects the card, and a fourth State will be added" is the answer; "the domain is hierarchical" is not.
- Ask what happens to the session timer when the machine moves from `CARD_INSERTED` to `AUTHENTICATED`. A candidate who says the parent's timer keeps running and the parent's exit Action does not fire understands entry/exit semantics rather than the notation.
- Ask how the current State is stored. Anyone who has only drawn nested diagrams stalls here; `status` + `substatus` with a `CHECK` pairing them, and the observation that existing `status =` queries must be audited, is the practical answer.
- Ask which edge wins when a Trigger is declared on both parent and child, and what happens when the child's Guard fails. Innermost-first with upward fallthrough is correct and rarely volunteered.
- Propose two orthogonal regions and see whether the candidate pushes back toward two Contexts. Sharing one `version` and one interleaved history is the concrete objection.
- Asking about history semantics is a fast way to find people who have shipped a media or workflow product: resuming `Playing` at `Buffering` instead of `Streaming` is a bug users notice immediately.

## Key Takeaways

- Nest to eliminate duplicated edges and duplicated entry/exit obligations. A composite that declares neither is pure indirection and should be a reporting `Status` grouping instead.
- The current State is always a leaf. A composite is never occupied on its own, and the schema should enforce the pairing of `status` and `substatus`.
- Entry Actions run outermost-first, exit Actions innermost-first, and neither runs for levels common to both paths — which is what keeps an intra-group move from re-bracketing the group.
- Transition resolution is innermost-first and continues upward when a child's Guard fails; the parent's edge is the group default.
- Every composite must explicitly declare initial-substate or history entry, and history must be persisted to survive a restart.
- Persist two levels as `status` + `substatus` in the Context and as a dotted path in the Transition Log; each shape matches its access pattern.
- Orthogonal regions are usually two Contexts in disguise. Use them only when both dimensions share identity, row, and lock; cap nesting at two levels.
- Next: [State Machines Consolidated](../12-state-machines-consolidated/README.md) assembles the whole of Part II into complete, labelled machines for two canonical lifecycle shapes.

## Further Reading

- David Harel, *Statecharts: A Visual Formalism for Complex Systems* (1987) — the origin of composite States, history connectors, and orthogonal regions; still the clearest statement of why hierarchy exists.
- *UML State Machine* semantics in the OMG UML specification — the normative definition of entry/exit ordering, transition resolution, and shallow versus deep history.
