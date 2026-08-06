# Game Character State Machine

> The deliberate contrast case: sixty Triggers per second, correctness measured in frames, and the only chapter in this book that argues *against* persisting a Transition Log.

**Depends on:** [Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [State Models](../../part-1-foundations/04-state-models/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [State Pattern](../../part-5-design-patterns/01-state-pattern/README.md), [Memento Pattern](../../part-5-design-patterns/05-memento-pattern/README.md), [Command Pattern](../../part-5-design-patterns/06-command-pattern/README.md)
**Used by:** [Generic State Machine Engine](../12-generic-state-machine-engine/README.md)

## Core Idea

Every case study so far has had Triggers arriving seconds or hours apart, Actions that move money or metal, and a durable Transition Log as an unquestioned requirement. A game character inverts all three. Its machine is evaluated 60 times per second, its Actions are animation blends and hitbox activations that vanish when the frame ends, and its history is worthless five seconds later because the match will end and the character will respawn.

Studying it is not a diversion. It isolates which parts of the discipline are intrinsic to state machines and which parts were consequences of durability and money. The intrinsic parts — a closed State set, Guards that reject rather than skip, hierarchy to eliminate duplicated edges, deterministic resolution — all survive. The parts that fall away are precisely the ones this book has been careful to justify rather than assume.

## Concept

### The frequency contrast, stated concretely

| | [ATM System](../03-atm-system/README.md) | Game character |
|---|---|---|
| Trigger rate | ~10 per session, seconds apart | ~60 per second, per character |
| Trigger source | human commands, hardware events, timers | input sampling, animation frames, physics, other characters |
| Action cost | dispenses cash, debits an account | sets an animation blend weight, toggles a hitbox |
| Consequence of a wrong Transition | financial loss, regulatory exposure | a visual glitch, or a lost round |
| Latency budget | hundreds of milliseconds | 16.6ms for the entire game loop, of which the machine gets microseconds |
| Concurrency model | multiple clients, one row, optimistic locking | one owner thread per world, no locks |
| Durability | every Transition, retained for years | none; recomputed from inputs each session |
| Invalid Transition handling | typed exception, HTTP 409, audit entry | drop the input, or buffer it briefly |

The last row is the one that reshapes everything. In every other chapter an Invalid Transition is an error to report. Here it is *the normal case*: a player mashing the attack button during a non-interruptible animation produces dozens of rejected Triggers per second, and throwing an exception per rejection would be both a performance disaster and a category error. Rejection is expected, cheap, and silent — but, crucially, still *rejection*: the machine does not perform the attack early. The Guard still holds; only the reporting changes.

### The machine

```mermaid
stateDiagram-v2
    [*] --> Grounded

    state Grounded {
        [*] --> Idle
        Idle --> Walking : moveInput [magnitude > 0.2 && magnitude <= 0.6]
        Idle --> Running : moveInput [magnitude > 0.6 && stamina > 0]
        Walking --> Running : moveInput [magnitude > 0.6 && stamina > 0]
        Running --> Walking : moveInput [magnitude <= 0.6]
        Walking --> Idle : moveInput [magnitude <= 0.2]
        Running --> Walking : staminaDepleted [stamina <= 0]
        Idle --> Crouching : crouchInput
        Crouching --> Idle : crouchRelease [headroomClear]
    }

    state Airborne {
        [*] --> Rising
        Rising --> Falling : apexReached [verticalVelocity <= 0]
        Falling --> Rising : jumpInput [doubleJumpAvailable] / consumeDoubleJump
        Falling --> Falling : moveInput [airControlAllowed]
    }

    Grounded --> Airborne : jumpInput [onGround && !crouching] / applyJumpImpulse
    Grounded --> Airborne : groundLost [!groundContact]
    Airborne --> Landing : groundContact [verticalVelocity < 0]
    Landing --> Grounded : animationComplete [landingRecoveryFrames elapsed]
    Landing --> Airborne : jumpInput [withinLandingCancelWindow] / applyJumpImpulse

    Grounded --> AttackChain : attackInput [weaponReady && stamina >= attackCost]
    Airborne --> AttackChain : attackInput [airAttackUnused] / consumeAirAttack

    state AttackChain {
        [*] --> Attack1
        Attack1 --> Attack2 : attackInput [frame >= cancelWindowStart && frame <= cancelWindowEnd]
        Attack2 --> Attack3 : attackInput [frame >= cancelWindowStart && frame <= cancelWindowEnd]
        Attack3 --> Finisher : attackInput [frame in cancelWindow && comboUnlocked]
        Attack1 --> Attack1 : hitConfirmed / applyHitstop(6 frames)
        Attack2 --> Attack2 : hitConfirmed / applyHitstop(6 frames)
    }

    AttackChain --> Grounded : animationComplete [onGround]
    AttackChain --> Airborne : animationComplete [!onGround]
    AttackChain --> Dodging : dodgeInput [frame >= cancelWindowStart && staminaSufficient]

    Grounded --> Dodging : dodgeInput [stamina >= dodgeCost] / consumeStamina, grantInvulnerability(8f)
    Dodging --> Grounded : animationComplete [onGround]
    Dodging --> Airborne : animationComplete [!onGround]

    Grounded --> Stunned : hitReceived [!invulnerable && !hyperArmor] / interruptAnimation
    Airborne --> Stunned : hitReceived [!invulnerable && !hyperArmor] / interruptAnimation
    AttackChain --> Stunned : hitReceived [!invulnerable && !hyperArmor] / interruptAnimation
    Dodging --> Stunned : hitReceived [!invulnerable && !hyperArmor] / interruptAnimation
    Landing --> Stunned : hitReceived [!invulnerable]

    Stunned --> Grounded : stunTimer [hitstunFrames elapsed && onGround]
    Stunned --> Airborne : stunTimer [hitstunFrames elapsed && !onGround]
    Stunned --> Stunned : hitReceived [comboScalingAllows] / extendHitstun

    Grounded --> Dead : hitReceived [health - damage <= 0] / ragdoll, disableInput
    Airborne --> Dead : hitReceived [health - damage <= 0] / ragdoll, disableInput
    AttackChain --> Dead : hitReceived [health - damage <= 0] / ragdoll, disableInput
    Stunned --> Dead : hitReceived [health - damage <= 0] / ragdoll, disableInput

    Dead --> Grounded : respawn [respawnTimerElapsed && livesRemaining > 0] / resetHealth
    Dead --> [*] : matchEnd [livesRemaining == 0]
```

Four hierarchy decisions carry the design, and each is the Part II Ch11 justification test passing.

**`Grounded` and `Airborne` are composites because their children share every interesting outgoing edge.** `hitReceived`, `attackInput`, and the death edge apply identically from `Idle`, `Walking`, and `Running`. Flat, that is nine `hitReceived` edges instead of three, with a new movement State silently missing its stun edge — the exact maintenance hazard the ATM's `SessionActive` composite was introduced to avoid, at three times the edge count.

**`AttackChain` is a composite with a genuinely sequential child machine.** The combo is `Attack1 → Attack2 → Attack3 → Finisher`, each advancing only if the next input arrives inside that attack's cancel window. This is the clearest example in the book of a Guard defined over *frames*: `frame >= 14 && frame <= 22` on a 60Hz clock is a 133-millisecond window, and it is the entire skill expression of a fighting game. Widening it by four frames makes a character easier; the Guard is a game-design parameter, not a technical constant.

**`Stunned` overrides the parent edges, and the resolution order matters.** `hitReceived` is declared on `Grounded`, `Airborne`, `AttackChain`, `Dodging`, and on `Stunned` itself. The innermost-first resolution from Part II Ch11 means a character already `Stunned` takes the self-transition that *extends* hitstun rather than re-entering it — which is what makes combos work, and what makes the entry Action (`interruptAnimation`) not fire again mid-combo.

**Entry into `Grounded` and `Airborne` from outside uses the initial substate, never history.** Returning to `Grounded` after an attack lands in `Idle`, then immediately transitions to `Walking` or `Running` on the next frame if the stick is still held. Using history here would restore `Running` at full speed after a recovery animation, which reads as a physics glitch. This is the mirror image of [Media Player Session](../08-media-player-session/README.md), where history is mandatory — the same mechanism, opposite correct answer, decided by whether the resumed substate is still *true*.

### Guards over frames, not over time

Every Guard in the diagram that mentions `frame` is doing something no previous chapter needed: evaluating against a deterministic integer tick rather than wall-clock time.

The reason is netcode, and it is worth being precise. A fixed-tick simulation advancing exactly 1/60th of a second per tick is *reproducible*: given the same starting State and the same input sequence, it produces the same result on every machine. A machine using `Instant.now()` and elapsed milliseconds is not, and non-reproducibility makes client prediction impossible.

This connects to [Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md) by inverting its conclusion. That chapter argues for database-evaluated wall-clock Guards because independent nodes have drifting clocks. Here the tick counter *is* the clock, it is incremented by the simulation rather than read from the OS, and drift is impossible by construction. Both chapters are solving "whose clock decides"; the game answers it by having no clock at all.

### Input buffering: the leniency window as a Trigger queue

A Trigger arriving while the current State cannot accept it is not always discarded. Fighting and action games buffer it for a few frames, because a player pressing attack two frames before their recovery ends *meant* to attack.

```mermaid
flowchart TD
    A["Frame N: attackInput sampled"] --> B{"Current State accepts<br/>attackInput now?"}
    B -->|Yes| C["Apply the Transition this frame"]
    B -->|No| D{"Is the State<br/>bufferable?"}
    D -->|"No — Stunned, Dead"| E["Discard silently"]
    D -->|"Yes — Attack recovery, Landing"| F["Push into the input buffer<br/>with expiry = N + 6 frames"]
    F --> G["Each subsequent frame:<br/>re-offer the buffered Trigger"]
    G --> H{"Accepted before expiry?"}
    H -->|Yes| C
    H -->|No| I["Drop at expiry;<br/>never accumulate"]
```

Three properties keep this from becoming a bug factory. The buffer holds at most one Trigger per input type, so mashing does not queue six attacks. Entries expire on a frame count, so a buffered input cannot fire half a second later when the player has moved on. And `Stunned` and `Dead` are explicitly non-bufferable — buffering through a stun would let a player's input from before the combo started fire when they recover, which feels broken to everyone involved.

The buffer is a small queue of [Commands](../../part-5-design-patterns/06-command-pattern/README.md) with expiry, and it is the reason Triggers in this domain are modelled as objects rather than enum values: a Trigger has to carry the frame it was sampled on.

### Animation blending is an Action, and it must not be a Guard

Entering `Running` sets a blend target; the animation system spends 150ms crossfading from the walk cycle. The temptation is to make the Transition wait for the blend, or to Guard the next Transition on the blend having finished. Both are wrong, and the distinction is the [Triggers vs Actions vs Side Effects](../../part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md) boundary applied at 60Hz.

The State changes on the frame the Guard passes. The blend is a *visual consequence* that trails it. A character whose logical State waits for its animation is a character that ignores input during every transition, which is unplayable. Conversely a character whose hitbox activation waits for the animation is a character whose attacks do not connect where they appear to — so hitbox activation is driven by the frame counter within the State, not by the blend.

There is one legitimate case where the animation *is* a Trigger: `animationComplete`. An attack's recovery ends when its animation ends, and that duration is authored by an animator, not chosen by a programmer. Modelling it as a Trigger emitted by the animation system on a specific frame keeps the authored timing in the animation data where designers can tune it, which is a domain-boundary decision as real as anything in [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md).

### Server authority and rollback

In multiplayer, the server owns the authoritative machine and clients run predicted copies. When a client's prediction diverges from the server's authority, the client must *rewind and re-simulate*.

```mermaid
sequenceDiagram
    participant CL as Client (predicting)
    participant SV as Server (authoritative)

    Note over CL: tick 1000: attackInput -> AttackChain.Attack1 (predicted)
    CL->>SV: input{tick 1000, attack}
    Note over CL: ticks 1001-1008 simulated locally, snapshots retained
    SV->>SV: tick 1000: opponent's hit landed first
    SV->>SV: character -> Stunned, hitstun 18 frames
    SV-->>CL: authoritative snapshot{tick 1000, status STUNNED, health 62}
    Note over CL: divergence at tick 1000
    CL->>CL: restore snapshot at tick 1000 from the ring buffer (Memento)
    CL->>CL: overwrite with authoritative State
    CL->>CL: re-simulate ticks 1001..1008 with the retained local inputs
    Note over CL: attack input at 1002 now rejected — Stunned is non-bufferable
    CL->>CL: visual correction blended over 100ms; logical State snaps instantly
```

Two mechanisms from Part V do real work here. Each retained snapshot is a [Memento](../../part-5-design-patterns/05-memento-pattern/README.md) — an opaque record of everything needed to restore a tick, kept in a ring buffer eight to twelve ticks deep. Each retained input is a [Command](../../part-5-design-patterns/06-command-pattern/README.md), replayable against a restored State. Rollback is exactly "restore a Memento, replay a Command list," which is why a deterministic machine is a hard requirement rather than a nice property.

The ring buffer *is* a Transition Log. It has a sequence, it records what happened, and it enables reconstruction. It is simply bounded at 200 milliseconds and never leaves memory. That observation is the bridge to this chapter's central claim.

### Why there is no persisted Transition Log

[Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md) presents a durable log as near-mandatory. Here it is correctly omitted, and the reasoning generalises into a test other domains can apply.

A Transition Log is worth persisting when at least one of four conditions holds. None holds here.

**Reconstruction after a crash.** Elsewhere the current State must survive a restart. A game character's State is meaningless across sessions: the match ended, the character respawned at full health. There is nothing to reconstruct, and the authoritative source after a disconnect is the server's live simulation, not a log.

**Dispute resolution.** Billing and ATM logs answer "what happened to my money" months later. A game's disputes are about the *outcome* — who won, what dropped — and those are recorded as results, not as the 4,000 Transitions that produced them.

**Regulatory obligation.** The elevator's log exists partly because a safety regulator requires it. No regulator cares which frame a combo was cancelled on.

**Derived analytics that cannot be computed live.** Balance telemetry does want aggregate data — how often is this move cancelled, what is the average combo length — but it wants *aggregates*, and those are computed in-process and shipped as counters. Persisting every Transition to derive them would be a 60Hz-per-character write stream to answer questions that a handful of integers answer.

The arithmetic is worth stating because it is decisive. Sixty Transition evaluations per second, per character, with 100 characters in a match and 10,000 concurrent matches, is on the order of 10^7 candidate log rows per second. Even at a 1% actual-transition rate that is 100,000 rows per second of data whose value expires in seconds.

What *is* persisted is a different thing entirely, and conflating the two is the mistake to avoid: character progression, unlocked combos, cosmetic loadout, and match results. Those have their own lifecycles, their own low Trigger rates, and their own genuine need for durability. The character's *animation machine* has none.

## Model / Design

```mermaid
classDiagram
    class CharacterSim {
        int entityId
        CharacterState current
        long tick
        Vector3 position
        Vector3 velocity
        int health
        float stamina
        InputBuffer buffer
        RingBuffer~Snapshot~ history
    }
    class CharacterState {
        <<sealed interface>>
        name()
        substatus()
        bufferable()
        invulnerable()
    }
    class Snapshot {
        long tick
        String status
        String substatus
        int stateFrame
        int health
        float stamina
        Vector3 position
    }
    class InputBuffer {
        offer(trigger, tick)
        pollAcceptable(state, tick)
        expire(tick)
    }
    class AnimationController {
        setBlendTarget(clip, weightPerTick)
        onFrameEvent(tick) Trigger
    }
    class CharacterProfile {
        UUID id
        UUID accountId
        String status
        int level
        Set~String~ unlockedCombos
    }
    CharacterSim "1" --> "1" CharacterState
    CharacterSim "1" --> "8..12" Snapshot : ring buffer
    CharacterSim "1" --> "1" InputBuffer
    CharacterSim "1" --> "1" AnimationController : fires Actions into
    CharacterProfile "1" ..> "0..*" CharacterSim : configures, never mirrors
```

The dashed relationship is the boundary. `CharacterProfile` is a persisted entity with a `status` column meaning something entirely different from the simulation's State — it is the account-level lifecycle (`ACTIVE`, `BENCHED`, `DELETED`), and it never mirrors `CharacterState`. Two things named "state" in the same system, deliberately unrelated, is exactly the State-versus-Status hazard the style guide warns about, and here the resolution is that only one of them is a State at all.

### The tick: happy path within one frame

```mermaid
sequenceDiagram
    participant IN as Input sampler
    participant GL as Game loop (fixed 60Hz)
    participant SM as CharacterSim
    participant TR as Transition resolver
    participant AN as AnimationController
    participant PH as Physics

    GL->>IN: sample(tick 1204)
    IN-->>GL: {move: 0.83, attack: pressed}
    GL->>SM: advance(tick 1204, inputs)
    SM->>SM: expire buffered Triggers older than tick 1198
    SM->>TR: resolve(current = Grounded.Walking, moveInput 0.83)
    TR-->>SM: Grounded.Running [magnitude > 0.6 && stamina > 0]
    SM->>AN: Action: setBlendTarget(run_cycle, 0.12/tick)
    SM->>TR: resolve(current = Grounded.Running, attackInput)
    TR-->>SM: AttackChain.Attack1 [weaponReady && stamina >= 12]
    SM->>AN: Action: play(attack1, authoritative 34 frames)
    SM->>SM: Action: consumeStamina(12); stateFrame = 0
    SM->>SM: push Snapshot(tick 1204) into the ring buffer
    SM->>PH: integrate position from velocity
    AN-->>GL: frame event at stateFrame 8: hitboxOn
    GL->>SM: applyTrigger(HitboxActive)
```

Two Transitions in one frame is normal and correct. The machine is evaluated until no further Trigger is acceptable, with a hard iteration cap — typically four — to make an accidental Transition cycle a logged warning rather than a frozen frame. The cap is this domain's equivalent of the bounded retry cycles in [Subscription and Billing Lifecycle](../09-subscription-and-billing-lifecycle/README.md): every legitimate cycle needs a bound, and here the bound protects a 16-millisecond budget instead of a bank account.

### Failure path: mispredicted State and the rejected buffered input

```mermaid
stateDiagram-v2
    [*] --> Attack1_predicted : attackInput at tick 1000 [locally, weaponReady]
    Attack1_predicted --> Attack2_predicted : attackInput at tick 1004 [in cancel window]
    Attack2_predicted --> Rollback : authoritativeSnapshot(tick 1000) [status != predicted]
    Rollback --> Stunned : restoreMemento(tick 1000) / adopt server State, health 62
    Stunned --> Stunned : replay attackInput(tick 1004) [Stunned is non-bufferable] / discard
    Stunned --> Grounded : stunTimer [18 frames elapsed]
    Grounded --> [*]
```

The important edge is `Stunned → Stunned` discarding the replayed input. Rollback correctness depends on the replay applying the *same* Guards that a fresh simulation would — including "Stunned is non-bufferable." A replay path with different acceptance rules than the live path produces divergence that survives reconciliation, which manifests as a character who occasionally attacks out of hitstun. One code path for both live and replay evaluation is not an optimisation here; it is the correctness requirement.

## Code

```java
package com.handbook.statemachine.character;

public sealed interface CharacterState {

    String name();
    default String substatus() { return null; }
    /** May an unacceptable Trigger be held in the input buffer while in this State? */
    default boolean bufferable() { return true; }
    default boolean invulnerable() { return false; }
    default boolean acceptsMovementInput() { return false; }

    sealed interface GroundedChild extends CharacterState {
        default String name() { return "GROUNDED"; }
        default boolean acceptsMovementInput() { return true; }
    }
    record Idle() implements GroundedChild { public String substatus() { return "IDLE"; } }
    record Walking(float speed) implements GroundedChild {
        public String substatus() { return "WALKING"; }
    }
    record Running(float speed) implements GroundedChild {
        public String substatus() { return "RUNNING"; }
    }
    record Crouching() implements GroundedChild { public String substatus() { return "CROUCHING"; } }

    sealed interface AirborneChild extends CharacterState {
        boolean doubleJumpAvailable();
        default String name() { return "AIRBORNE"; }
        default boolean acceptsMovementInput() { return true; }
    }
    record Rising(boolean doubleJumpAvailable) implements AirborneChild {
        public String substatus() { return "RISING"; }
    }
    record Falling(boolean doubleJumpAvailable) implements AirborneChild {
        public String substatus() { return "FALLING"; }
    }

    record Landing(int recoveryFrames, int stateFrame) implements CharacterState {
        public String name() { return "LANDING"; }
    }

    /** Combo chain: stateFrame is the Guard variable for every cancel window. */
    sealed interface AttackChild extends CharacterState {
        int stateFrame();
        AttackMove move();
        default String name() { return "ATTACK_CHAIN"; }
    }
    record Attack1(AttackMove move, int stateFrame) implements AttackChild {
        public String substatus() { return "ATTACK_1"; }
    }
    record Attack2(AttackMove move, int stateFrame) implements AttackChild {
        public String substatus() { return "ATTACK_2"; }
    }
    record Attack3(AttackMove move, int stateFrame) implements AttackChild {
        public String substatus() { return "ATTACK_3"; }
    }
    record Finisher(AttackMove move, int stateFrame) implements AttackChild {
        public String substatus() { return "FINISHER"; }
    }

    record Dodging(int stateFrame, int invulnerableUntilFrame) implements CharacterState {
        public String name() { return "DODGING"; }
        public boolean invulnerable() { return stateFrame < invulnerableUntilFrame; }
    }
    record Stunned(int hitstunFrames, int stateFrame, int comboCount) implements CharacterState {
        public String name() { return "STUNNED"; }
        public boolean bufferable() { return false; }   // buffering through hitstun feels broken
    }
    record Dead(long diedAtTick, int livesRemaining) implements CharacterState {
        public String name() { return "DEAD"; }
        public boolean bufferable() { return false; }
        public boolean invulnerable() { return true; }
    }
}
```

Resolution, with parent-level edges first and no exceptions on rejection:

```java
public final class CharacterTransitions {

    /** Returns the same State when the Trigger is rejected. No exception: rejection is normal. */
    public static CharacterState resolve(CharacterState current, CharacterTrigger t, SimContext ctx) {

        // Death and hitstun are declared at the composite level: legal from nearly everywhere.
        if (t instanceof CharacterTrigger.HitReceived h && !current.invulnerable()
                && !(current instanceof CharacterState.Dead)) {
            if (ctx.health() - h.damage() <= 0) {
                return new CharacterState.Dead(ctx.tick(), ctx.livesRemaining() - 1);
            }
            // Innermost-first: already Stunned extends hitstun rather than re-entering it,
            // so interruptAnimation does not fire again mid-combo.
            if (current instanceof CharacterState.Stunned s) {
                return new CharacterState.Stunned(
                        ComboScaling.scale(h.hitstunFrames(), s.comboCount()), 0, s.comboCount() + 1);
            }
            if (!ctx.hyperArmor()) {
                return new CharacterState.Stunned(h.hitstunFrames(), 0, 1);
            }
        }

        return switch (current) {
            case CharacterState.GroundedChild g -> switch (t) {
                case CharacterTrigger.JumpInput j when ctx.onGround() && !(g instanceof CharacterState.Crouching) ->
                        new CharacterState.Rising(true);
                case CharacterTrigger.AttackInput a when ctx.weaponReady() && ctx.stamina() >= 12 ->
                        new CharacterState.Attack1(ctx.moveSet().light1(), 0);
                case CharacterTrigger.DodgeInput d when ctx.stamina() >= 25 ->
                        new CharacterState.Dodging(0, 8);
                case CharacterTrigger.GroundLost gl -> new CharacterState.Falling(true);
                case CharacterTrigger.MoveInput m -> movementFor(m.magnitude(), ctx);
                default -> current;                       // rejected, silently
            };

            case CharacterState.AttackChild a -> switch (t) {
                // The cancel window: the Guard that defines a game's skill ceiling.
                case CharacterTrigger.AttackInput in when inCancelWindow(a) -> advanceCombo(a, ctx);
                case CharacterTrigger.DodgeInput d when a.stateFrame() >= a.move().cancelStart()
                        && ctx.stamina() >= 25 -> new CharacterState.Dodging(0, 8);
                case CharacterTrigger.AnimationComplete c ->
                        ctx.onGround() ? new CharacterState.Idle() : new CharacterState.Falling(true);
                case CharacterTrigger.HitConfirmed hc -> {
                    ctx.applyHitstop(6);                  // Action, not a State change
                    yield a;
                }
                default -> current;
            };

            case CharacterState.AirborneChild ab -> switch (t) {
                case CharacterTrigger.JumpInput j when ab.doubleJumpAvailable()
                        && ab instanceof CharacterState.Falling -> new CharacterState.Rising(false);
                case CharacterTrigger.ApexReached ap when ctx.verticalVelocity() <= 0 ->
                        new CharacterState.Falling(ab.doubleJumpAvailable());
                case CharacterTrigger.GroundContact gc when ctx.verticalVelocity() < 0 ->
                        new CharacterState.Landing(ctx.landingRecoveryFrames(), 0);
                case CharacterTrigger.AttackInput at when ctx.airAttackUnused() ->
                        new CharacterState.Attack1(ctx.moveSet().air1(), 0);
                default -> current;
            };

            case CharacterState.Landing l -> switch (t) {
                case CharacterTrigger.JumpInput j when l.stateFrame() <= 3 ->   // landing cancel
                        new CharacterState.Rising(true);
                case CharacterTrigger.AnimationComplete c when l.stateFrame() >= l.recoveryFrames() ->
                        new CharacterState.Idle();
                default -> current;
            };

            case CharacterState.Dodging d -> switch (t) {
                case CharacterTrigger.AnimationComplete c ->
                        ctx.onGround() ? new CharacterState.Idle() : new CharacterState.Falling(true);
                default -> current;
            };

            case CharacterState.Stunned s -> switch (t) {
                case CharacterTrigger.StunTimer st when s.stateFrame() >= s.hitstunFrames() ->
                        ctx.onGround() ? new CharacterState.Idle() : new CharacterState.Falling(false);
                default -> current;
            };

            case CharacterState.Dead d -> switch (t) {
                case CharacterTrigger.Respawn r when d.livesRemaining() > 0
                        && ctx.tick() - d.diedAtTick() >= ctx.respawnTicks() -> new CharacterState.Idle();
                default -> current;
            };
        };
    }
}
```

The tick loop, with the iteration cap, the input buffer, and snapshot capture:

```java
public final class CharacterSim {

    private static final int MAX_TRANSITIONS_PER_TICK = 4;

    private CharacterState current = new CharacterState.Idle();
    private final InputBuffer buffer = new InputBuffer(6);         // 6-frame leniency
    private final RingBuffer<Snapshot> history = new RingBuffer<>(12);

    public void advance(long tick, InputFrame inputs, SimContext ctx) {
        buffer.expire(tick);
        List<CharacterTrigger> triggers = new ArrayList<>(inputs.toTriggers(tick));
        triggers.addAll(animation.frameEvents(tick));
        triggers.addAll(buffer.drain());

        int applied = 0;
        for (CharacterTrigger t : triggers) {
            CharacterState next = CharacterTransitions.resolve(current, t, ctx);
            if (next == current) {
                if (current.bufferable() && t.bufferableInput()) buffer.offer(t, tick);
                continue;
            }
            fireExitActions(current, next);
            current = next;
            fireEntryActions(next, ctx);          // animation blend target, hitbox schedule, stamina
            if (++applied >= MAX_TRANSITIONS_PER_TICK) {
                metrics.increment("character.transition_cap_hit");
                break;                            // a cycle must cost a warning, not a frozen frame
            }
        }
        history.push(Snapshot.capture(tick, current, ctx));         // the Memento for rollback
    }

    /** Rollback: restore a Memento, then replay Commands through the same resolve() path. */
    public void reconcile(AuthoritativeSnapshot server, List<InputFrame> localInputs, SimContext ctx) {
        history.restoreTo(server.tick());
        current = server.state();
        ctx.adopt(server.health(), server.stamina(), server.position());
        for (InputFrame f : localInputs) {
            if (f.tick() > server.tick()) advance(f.tick(), f, ctx);
        }
    }
}
```

## Database

This chapter's Database section exists to argue a negative, because silently omitting it would be the wrong lesson. **The character's state machine is not persisted, and that is a design decision with stated reasons, not an oversight.** The four-condition test above is the reasoning; the arithmetic — order of 10^7 candidate rows per second across a modest fleet, for data whose value expires in seconds — is the confirmation.

What *is* persisted is the account-level entity that configures the simulation and records its outcomes. Its `status` column is a persistence lifecycle and has no relationship to `CharacterState`:

```sql
CREATE TABLE character_profiles (
    id               UUID PRIMARY KEY,
    account_id       UUID         NOT NULL REFERENCES accounts(id),
    display_name     VARCHAR(32)  NOT NULL,
    -- Account-level lifecycle. Deliberately unrelated to the simulation's State.
    status           VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    class_key        VARCHAR(32)  NOT NULL,
    level            SMALLINT     NOT NULL DEFAULT 1,
    unlocked_combos  TEXT[]       NOT NULL DEFAULT '{}',
    loadout          JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    version          BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT profile_status_valid CHECK (status IN ('ACTIVE','BENCHED','DELETED')),
    CONSTRAINT profile_level_range CHECK (level BETWEEN 1 AND 200),
    UNIQUE (account_id, display_name)
);

CREATE TABLE match_results (
    id             UUID PRIMARY KEY,
    match_id       UUID         NOT NULL,
    profile_id     UUID         NOT NULL REFERENCES character_profiles(id),
    status         VARCHAR(16)  NOT NULL,      -- the match participation lifecycle
    kills          SMALLINT     NOT NULL DEFAULT 0,
    deaths         SMALLINT     NOT NULL DEFAULT 0,
    damage_dealt   INTEGER      NOT NULL DEFAULT 0,
    xp_awarded     INTEGER      NOT NULL DEFAULT 0,
    joined_at      TIMESTAMPTZ  NOT NULL,
    left_at        TIMESTAMPTZ,
    CONSTRAINT mr_status_valid CHECK (status IN ('JOINED','PLAYING','LEFT','COMPLETED','ABANDONED')),
    -- One result row per participant per match: a retried write cannot double-award XP.
    UNIQUE (match_id, profile_id)
);

CREATE INDEX idx_match_results_profile ON match_results (profile_id, joined_at DESC);

-- Balance telemetry: aggregates, not Transitions. One row per move per build per hour,
-- written by an in-process counter flush, not by the machine.
CREATE TABLE move_usage_hourly (
    bucket_hour    TIMESTAMPTZ  NOT NULL,
    build_version  VARCHAR(24)  NOT NULL,
    class_key      VARCHAR(32)  NOT NULL,
    move_key       VARCHAR(48)  NOT NULL,
    attempts       BIGINT       NOT NULL DEFAULT 0,
    cancelled_into BIGINT       NOT NULL DEFAULT 0,
    hits_confirmed BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (bucket_hour, build_version, class_key, move_key)
);
```

`move_usage_hourly` is the honest replacement for a Transition Log. Every question a designer asks — is the second combo hop too hard to land, is the dodge cancel overused — is answerable from these counters. The insert is an hourly upsert per bucket, not a row per Transition:

```sql
INSERT INTO move_usage_hourly AS m (bucket_hour, build_version, class_key, move_key,
                                    attempts, cancelled_into, hits_confirmed)
VALUES (date_trunc('hour', now()), $1, $2, $3, $4, $5, $6)
ON CONFLICT (bucket_hour, build_version, class_key, move_key) DO UPDATE
   SET attempts       = m.attempts       + EXCLUDED.attempts,
       cancelled_into = m.cancelled_into + EXCLUDED.cancelled_into,
       hits_confirmed = m.hits_confirmed + EXCLUDED.hits_confirmed;
```

Two narrow exceptions where a bounded, targeted log *is* written, and naming them keeps the argument honest. Anti-cheat retains a short window of authoritative Transitions for flagged sessions only — sampled, server-side, and discarded within days. And competitive replays store the *input stream* plus the starting seed, which reproduces every Transition on demand precisely because the machine is deterministic. Both are the same insight from a different angle: when a machine is deterministic and its inputs are small, storing inputs strictly dominates storing Transitions.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Invalid Transition handling | typed exception | return the same State, silently | Silent. Rejection is the common case at 60Hz, and it is still rejection — the Guard still holds. |
| Persisted Transition Log | log every Transition | none; aggregate counters plus input-stream replays | None. Four conditions justify a durable log and none applies; the write volume is 10^7/s of seconds-lived data. |
| Replay storage | store Transitions | store inputs plus seed | Inputs. A deterministic machine makes the input stream a complete, tiny recording. |
| Time source | wall clock | fixed tick counter | Tick. Prediction and rollback require reproducibility, which `Instant.now()` destroys. |
| Movement States | one `Moving` State with a speed field | `Walking` and `Running` | Separate. They differ in accepted Triggers (stamina, dodge cost) and in animation, which is the State test. |
| Grouping | flat States | `Grounded`/`Airborne`/`AttackChain` composites | Composites. Nine duplicated `hitReceived` edges become three, and a new movement State inherits them. |
| Composite entry | history | initial substate | Initial. Restoring `Running` after a recovery animation reads as a physics glitch — the opposite of the media player's answer. |
| Stun on an already-stunned character | re-enter `Stunned` | self-transition extending hitstun | Self-transition. Innermost-first resolution is what makes combos work without re-firing entry Actions. |
| Rejected inputs | discard immediately | buffer for ~6 frames in bufferable States | Buffer, bounded. Discarding makes the character feel unresponsive; unbounded queuing makes it feel possessed. |
| Buffering during stun | allow | forbid (`bufferable() == false`) | Forbid. Inputs surfacing after hitstun feel like a bug to every player. |
| Animation coupling | State waits for the blend | State changes immediately, blend trails | Immediate. A State that waits for animation ignores input during every Transition. |
| Recovery duration | hard-coded frame counts | `animationComplete` Trigger from authored data | Authored. Timing belongs to animators, and the Trigger is the domain boundary. |
| Transitions per tick | one | up to four, then warn | Capped multiple. Walk-to-run-to-attack in one frame is legitimate; a cycle must cost a metric, not a frame. |
| Authority | client | server, with client prediction and rollback | Server. Client authority is cheating with extra steps. |
| Replay evaluation path | separate fast path | the same `resolve()` used live | Same path. Divergent acceptance rules survive reconciliation and manifest as attacks out of hitstun. |

## Interview Angle

- The question this domain really tests is whether the candidate treats the book's apparatus as a checklist or as a set of justified decisions. Volunteering that a persisted Transition Log is *wrong* here, and giving the conditions under which it would be right, is a stronger signal than reciting its benefits.
- Trigger frequency should change the design out loud. Exceptions per rejected input at 60Hz is the wrong answer, and the reason — rejection is the common case, not an error — is the interesting half.
- Expect a question about combos. Cancel windows as frame-range Guards inside a composite, with the window width as a game-design parameter, is the answer; a hard-coded sequence of `if` checks on a `lastAttack` field is what most candidates write first.
- The determinism requirement is a good depth probe. Asking "why a tick counter instead of elapsed milliseconds" leads to prediction, rollback, and the observation that the ring buffer is a Transition Log with a 200ms retention.
- Input buffering separates people who have shipped a game from people who have modelled one. Bounded, per-input-type, non-bufferable during stun — all three constraints matter and each fixes a specific complaint.
- A strong closing point is that the *same* `resolve()` function must serve live simulation and rollback replay, because two acceptance paths guarantee divergence that reconciliation cannot fix.

## Key Takeaways

- Frequency changes the engineering, not the model: the closed State set, rejecting Guards, hierarchy, and deterministic resolution all survive at 60Hz; exceptions, durable logs, and optimistic locking do not.
- An Invalid Transition here is silent and expected — the Guard still rejects the move, only the reporting changes, because rejection is the common case rather than an incident.
- Cancel windows are Guards over a frame counter, and their width is a game-design parameter; frames rather than wall-clock time is what makes the machine reproducible.
- `Grounded`, `Airborne`, and `AttackChain` are composites justified by shared `hitReceived` and death edges; entry uses the initial substate rather than history, the opposite of the media player's correct answer.
- Innermost-first resolution makes a hit on an already-stunned character extend hitstun instead of re-entering `Stunned`, which is what makes combos work without re-firing entry Actions.
- The input buffer is a bounded queue of Commands with frame expiry, disabled in `Stunned` and `Dead`; all three constraints exist to fix a specific way the character otherwise feels wrong.
- Animation blending is an Action that trails the Transition, never a Guard on it; only `animationComplete` is a legitimate Trigger, because that timing is authored data.
- No persisted Transition Log, for four stated reasons — nothing to reconstruct, no disputes about Transitions, no regulator, and analytics answerable by counters — while inputs plus a seed reproduce everything a replay needs.
- Next: [Generic State Machine Engine](../12-generic-state-machine-engine/README.md) collects this chapter and the eleven before it into one configurable engine, and this is the case study that constrains its design most.
