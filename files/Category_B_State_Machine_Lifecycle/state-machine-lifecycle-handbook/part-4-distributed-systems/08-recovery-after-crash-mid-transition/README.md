# Recovery After Crash Mid-Transition

> A Transition is not one atomic act but a sequence — decide, commit, act — and the process can die between any two steps. Recovery is the design that makes each surviving fragment resolvable.

**Depends on:** [Optimistic Locking with Version Columns](../02-optimistic-locking-with-version-columns/README.md), [Idempotent Transition Handling](../04-idempotent-transition-handling/README.md), [Event Sourcing for State History](../05-event-sourcing-for-state-history/README.md), [Saga as a Distributed State Machine](../06-saga-as-a-distributed-state-machine/README.md), [CAP Theorem and Consistency for Stateful Resources](../07-cap-theorem-and-consistency-for-stateful-resources/README.md), [Part II — Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Part III — Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md)
**Used by:** [Out-of-Order and Duplicate Event Handling](../09-out-of-order-and-duplicate-event-handling/README.md), [Clock-Driven Transitions and Drift](../10-clock-driven-transitions-and-drift/README.md)

## Core Idea

The State commit and the [Action](../../part-2-domain-model/07-action/README.md) it triggers land in different systems — a database row and a payment gateway, a motor, an SMS provider — and no mechanism makes them atomic. A crash therefore leaves either a State that advanced without its Action, or an Action that fired without its State advancing. The discipline is to fix one order (State first, Action from a durable queue), to represent every in-flight step as a *named* State rather than a gap between States, and to run a reaper that finds Contexts stalled in those States and drives each one deliberately forward or backward.

## Concept

### The four crash windows

Take the ATM withdrawal: authenticate, evaluate the Guard (`balance >= amount` and the till can make the amount), debit the account, dispense the notes, return to idle. Five steps, four gaps.

```mermaid
sequenceDiagram
    autonumber
    participant U as Cardholder
    participant A as ATM controller
    participant DB as Context row + Transition Log
    participant CORE as Core banking
    participant M as Cash dispenser

    U->>A: withdraw 200
    A->>DB: read status=AUTHENTICATED, version=3
    Note over A: W1 — crash here: nothing happened, nothing to fix
    A->>DB: UPDATE status=DISPENSING WHERE version=3
    Note over A,DB: W2 — crash here: status advanced, no debit, no cash
    A->>CORE: debit(acct, 200, key=w7:DEBIT)
    CORE-->>A: debited
    Note over A,CORE: W3 — crash here: money gone, no cash out
    A->>M: dispense(200)
    M-->>A: notes presented
    Note over A,M: W4 — crash here: cash out, status still DISPENSING
    A->>DB: UPDATE status=COMPLETED WHERE version=4
```

W1 is free. W2, W3, and W4 each leave a distinct, recoverable inconsistency, and they require *different* recovery actions: W2 must roll forward or release, W3 must either finish dispensing or refund the debit, W4 must only finish bookkeeping. A recovery routine that treats "stuck in `DISPENSING`" as one case will refund a customer who already has the cash.

Distinguishing them requires knowing how far the previous attempt got — which is precisely what the [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md), the dedup table from [Chapter 4](../04-idempotent-transition-handling/README.md), and the outbox provide. Recovery is not a clever algorithm; it is reading records that a correctly designed write path already left behind.

### There is no atomic crossing, so pick an order

Two orders are possible and they fail differently.

| Order | Crash consequence | Recovery obligation | Verdict |
|---|---|---|---|
| Action first, then commit State | Action fired, State behind. Duplicate Action on retry unless the Action is idempotent; the system's own records deny that anything happened | Query the external system to discover truth; reconcile | Avoid |
| Commit State first, then fire Action | State advanced, Action possibly unfired. The system knows what it owes | Re-fire the Action from a durable record; idempotency prevents duplicates | Correct |

State-first is correct because it makes the missing half *knowable from inside the database*. The system's own row says `DISPENSING`, and an outbox row says a dispense Action is owed. Action-first inverts this into the one situation distributed systems handle worst: an external effect that local records do not mention.

The mechanism that makes State-first work is the transactional outbox, already introduced in [Chapter 4](../04-idempotent-transition-handling/README.md): the Action is not invoked inside the Transition, it is *enqueued* inside the Transition's transaction and dispatched afterwards by a separate loop. The Transition then has exactly one durable artifact set — Context row, Transition Log entry, dedup row, outbox row — all committed or none. Recovery for W2 and most of W3 collapses into "the dispatcher keeps draining the outbox after restart," which needs no special code at all.

What remains is the residue the outbox cannot cover: Actions whose effect is physical, whose confirmation is asynchronous, or that were dispatched but whose outcome is unknown because the response was lost. That residue is what a reaper exists for.

### Name the in-flight step; never leave a gap

The single most effective recovery design is a modelling decision, not an operational one.

An implicit in-flight step is invisible. If the machine goes `AUTHENTICATED → COMPLETED` in one Transition with the debit and dispense inside it, then a crash leaves the row in `AUTHENTICATED` and there is nothing in the database suggesting that money may have moved. Operators cannot query for it, alerts cannot fire on it, and the only detection is a customer complaint.

An explicit in-flight State is a row that can be found with a `WHERE` clause:

```mermaid
stateDiagram-v2
    [*] --> Authenticated : pinVerified

    Authenticated --> Dispensing : withdraw [balance >= amount AND till can make amount]
    Dispensing --> Completed : dispenseConfirmed [notes taken]
    Dispensing --> Reconciling : reaperTimeout [transition_deadline_at passed]

    Reconciling --> Completed : gatewayAndSensorAgreeDispensed
    Reconciling --> Refunding : sensorReportsNoNotesDispensed
    Reconciling --> ManualReview : evidenceInconclusive [recovery_attempts >= 3]

    Refunding --> Authenticated : creditReversed [session still valid]
    Refunding --> ManualReview : creditFailed [retries exhausted]

    Completed --> [*]
    ManualReview --> [*]
```

Three properties of this diagram are the chapter's practical content. `DISPENSING` is a real Status with a deadline, so stalling in it is detectable. `RECONCILING` is a State whose job is to *establish facts* before deciding, which is why recovery does not have to guess. `MANUAL_REVIEW` is a Terminal State for the automation even though the business case continues — automation that cannot resolve a case must stop, loudly, rather than retry forever.

The rule generalizes: **every Transition whose Action can outlive the process gets its own intermediate State.** `SETTLING` between `IN_PROGRESS` and `COMPLETED` for a trip whose fare capture is in flight. `SUBMITTING` between `DRAFT` and `SUBMITTED` when submission calls an external registry. This inflates the State count, and that is the correct trade: an extra Status is cheap, an undetectable crash window is not.

### Detecting stalled Transitions

Three detection sources, each catching a different failure:

| Source | Query | Catches |
|---|---|---|
| Context deadline | Contexts in a transient Status past `transition_deadline_at` | Crash between commit and Action completion |
| Outbox backlog | `transition_outbox` rows `PENDING` past `next_attempt_at` with high `attempts` | Action that keeps failing, or a dead dispatcher |
| Dedup limbo | `transition_idempotency_strict` rows with `completed_at IS NULL` older than a threshold | Attempt that crashed before committing its Transition |

The third deserves comment, because it is the one most designs omit. A dedup row claimed in its own committed transaction, with the Transition still uncommitted when the process died, blocks the retry forever: the retry sees the claim, finds `resulting_status IS NULL`, and reports in-flight. [Chapter 4](../04-idempotent-transition-handling/README.md) named this the in-flight problem; the resolution is a reaper that deletes claims with no committed Transition after a bounded lease, which is safe precisely because no Transition exists to be duplicated.

Deadlines belong on the Context row rather than being inferred from `status_changed_at + constant`, because different Transitions have different tolerances: a dispense should confirm in 8 seconds, a fare capture may take 90, an external registry submission may legitimately take an hour. Storing the deadline makes the reaper's query a single indexed range scan and makes the tolerance visible in data rather than buried in code.

### Safe resume versus safe rollback

For each stalled Transition, recovery must choose one of four resolutions. The decision procedure is mechanical once three properties of the Action are known.

```mermaid
flowchart TD
    S["Stalled Transition detected"] --> Q1{"Is the Action's outcome<br/>knowable by query?"}
    Q1 -->|"yes — query by idempotency key"| Q2{"Did it take effect?"}
    Q2 -->|yes| R1["ROLL FORWARD:<br/>commit the target State,<br/>skip the Action"]
    Q2 -->|no| R2["RESUME:<br/>re-fire the Action<br/>with the same key"]
    Q1 -->|"no — physical or opaque"| Q3{"Is there sensor or<br/>ledger evidence?"}
    Q3 -->|yes| Q2
    Q3 -->|no| Q4{"Is the Action compensable<br/>and pre-pivot?"}
    Q4 -->|yes| R3["ROLL BACK:<br/>compensate, return to<br/>the origin State"]
    Q4 -->|no| R4["ESCALATE:<br/>MANUAL_REVIEW,<br/>freeze the Context"]
```

**Resume (roll forward with the Action).** The default and the cheapest. Legal only because the Action carries a derived idempotency key: re-firing `w7:DEBIT` cannot debit twice. Every Action that a reaper might re-fire must have been designed with this key, which is why [Chapter 4](../04-idempotent-transition-handling/README.md) is a hard prerequisite for this one and not an optional refinement.

**Roll forward without the Action.** The W4 case: the query says the effect landed, only the bookkeeping is missing. Complete the Transition and append the Transition Log entry with a metadata marker recording that it was completed by recovery rather than by the original request. That marker is what lets an analyst later distinguish a clean Transition from a repaired one.

**Roll back.** Legal when the Action is compensable and the saga has not passed its pivot ([Chapter 6](../06-saga-as-a-distributed-state-machine/README.md)). Rolling back is *not* setting `status` back to its old value quietly: it is a Transition in its own right, with its own Transition Log entry and its own compensating Action. Overwriting the Status to look as though nothing happened destroys the only evidence of the incident.

**Escalate.** When the outcome is unknowable and the Action is not compensable — cash dispensed with a broken note-presence sensor, a physical vend where the motor's position is unknown. Move to `MANUAL_REVIEW`, stop automating, page. The failure mode to avoid is a reaper that retries an unknowable, uncompensable Action every 30 seconds for a week.

The asymmetry worth internalizing: **an unknown outcome is not a failed outcome.** Treating a timed-out debit as failed and refunding it is how a customer gets both the cash and the money back. Recovery must query, and if it cannot query, it must escalate rather than assume.

### Recovery must itself be crash-safe and bounded

The reaper is a process, so it can crash too, and two reapers can wake at once. Three requirements follow.

Claim work rather than merely reading it. `SELECT ... FOR UPDATE SKIP LOCKED` over the due set lets N reapers partition the backlog without contending, and a crashed reaper's rows become available again when its transaction aborts.

Perform recovery through the same transition service used by live traffic. A reaper that writes `UPDATE trips SET status = ...` directly bypasses Guards, the version check, and the Transition Log — and reapers are the most common source of impossible State in production systems, precisely because they are written as "just a cleanup script."

Bound the attempts. Increment `recovery_attempts` on the Context, and route to `MANUAL_REVIEW` past a small threshold. An unbounded recovery loop against a permanently broken dependency generates load exactly when the system is least able to absorb it.

### Restart: rebuilding State, not trusting memory

A node that restarts must not resume from anything it held in memory — cached States, in-flight timers, partially applied phase plans. It rehydrates from the authority: the `status` column, or a fold of the Transition Log for an event-sourced Context ([Chapter 5](../05-event-sourcing-for-state-history/README.md)). Any Context it previously owned must be re-acquired with a fresh fencing token ([Chapter 3](../03-distributed-state-ownership/README.md)) before it may transition anything, because during the outage another node may have owned and advanced it.

For machines with physical state, rehydration includes reading the hardware. A vending controller restarting mid-vend cannot know from the database whether the motor completed its rotation; it reads the motor position sensor and the drop sensor, then reconciles. Where no sensor exists, the honest design records the *intent* before actuating and escalates on restart — which is the same State-first rule applied to a motor instead of a payment gateway.

## Model / Design

The reaper's own lifecycle per claimed Context, kept explicit so the operational behavior is reviewable:

```mermaid
stateDiagram-v2
    [*] --> Claimed : claimBatch [FOR UPDATE SKIP LOCKED]
    Claimed --> Investigating : classify [transient Status past deadline]
    Investigating --> Resumed : actionOutcomeUnknown [key queryable, not applied]
    Investigating --> ForwardCompleted : actionOutcomeConfirmed [effect present]
    Investigating --> Compensated : actionNotApplied [compensable AND pre-pivot]
    Investigating --> Escalated : outcomeUnknowable [OR recovery_attempts >= 3]
    Resumed --> [*]
    ForwardCompleted --> [*]
    Compensated --> [*]
    Escalated --> [*]
```

## Code

The classification, as a sealed interface so the resolution switch cannot silently miss a case:

```java
package com.handbook.statemachine.recovery;

public sealed interface RecoveryDecision {
    /** Re-fire the Action with the original derived key; State stays put until it confirms. */
    record Resume(String actionType, String derivedKey) implements RecoveryDecision {}

    /** The Action's effect is confirmed present; only the State commit is missing. */
    record CompleteForward(TripStatus target, String evidence) implements RecoveryDecision {}

    /** Pre-pivot and compensable: transition backwards with a compensating Action. */
    record Compensate(TripStatus origin, String compensationType) implements RecoveryDecision {}

    /** Unknowable or exhausted: freeze and page. */
    record Escalate(String reason) implements RecoveryDecision {}
}
```

The reaper. Note that it never writes `status` itself — it always goes through the transition service, so Guards, the version check, and the Transition Log all still apply:

```java
package com.handbook.statemachine.recovery;

@Component
@RequiredArgsConstructor
public class StuckTransitionReaper {

    private static final int BATCH = 50;
    private static final int MAX_RECOVERY_ATTEMPTS = 3;

    private final StuckContextRepository stuck;
    private final ActionOutcomeProbe probe;          // queries participants by idempotency key
    private final TripTransitionService transitions; // the same service live traffic uses
    private final OutboxRepository outbox;
    private final MeterRegistry metrics;

    @Scheduled(fixedDelay = 5_000)
    public void sweep() {
        for (StuckContext ctx : stuck.claimBatch(BATCH)) {   // FOR UPDATE SKIP LOCKED
            try {
                resolve(ctx);
            } catch (RuntimeException e) {
                // Never let one poisoned Context stop the sweep.
                metrics.counter("recovery.error", "status", ctx.status().name()).increment();
            }
        }
    }

    /** One Context, one short transaction, so a reaper crash loses at most one unit of work. */
    @Transactional
    void resolve(StuckContext ctx) {
        RecoveryDecision decision = ctx.recoveryAttempts() >= MAX_RECOVERY_ATTEMPTS
                ? new RecoveryDecision.Escalate("recovery attempts exhausted")
                : classify(ctx);

        metrics.counter("recovery.decision",
                "kind", decision.getClass().getSimpleName(),
                "status", ctx.status().name()).increment();

        switch (decision) {
            case RecoveryDecision.Resume(String actionType, String key) ->
                    // Idempotency of the Action is what makes this safe.
                    outbox.reEnqueue(ctx.contextId(), actionType, key);

            case RecoveryDecision.CompleteForward(TripStatus target, String evidence) ->
                    transitions.apply(ctx.contextId(),
                            Trigger.recovery(ctx.contextId(), TriggerType.CONFIRM, evidence, target));

            case RecoveryDecision.Compensate(TripStatus origin, String compensationType) ->
                    transitions.apply(ctx.contextId(),
                            Trigger.recovery(ctx.contextId(), TriggerType.COMPENSATE,
                                    compensationType, origin));

            case RecoveryDecision.Escalate(String reason) -> {
                transitions.apply(ctx.contextId(),
                        Trigger.recovery(ctx.contextId(), TriggerType.ESCALATE, reason,
                                TripStatus.MANUAL_REVIEW));
                stuck.page(ctx.contextId(), reason);
            }
        }
        stuck.recordAttempt(ctx.contextId());
    }

    /** Establish facts before choosing. An unknown outcome is never treated as a failure. */
    private RecoveryDecision classify(StuckContext ctx) {
        Optional<PendingAction> owed = outbox.findUnsent(ctx.contextId());
        if (owed.isEmpty()) {
            // Nothing owed: the Action already dispatched. Ask the participant what happened.
            return switch (probe.probe(ctx.contextId(), ctx.lastDerivedKey())) {
                case APPLIED       -> new RecoveryDecision.CompleteForward(
                                          ctx.targetStatus(), "probe:APPLIED");
                case NOT_APPLIED   -> ctx.compensable()
                                          ? new RecoveryDecision.Compensate(
                                                ctx.originStatus(), ctx.compensationType())
                                          : new RecoveryDecision.Escalate("not applied, no compensation");
                case UNKNOWN       -> new RecoveryDecision.Escalate("participant cannot confirm outcome");
            };
        }
        return new RecoveryDecision.Resume(owed.get().actionType(), owed.get().derivedKey());
    }
}
```

Reclaiming abandoned dedup claims — the fix for the in-flight limbo, safe because a claim with no committed Transition proves nothing happened:

```java
@Modifying
@Query(value = """
       DELETE FROM transition_idempotency_strict
        WHERE completed_at IS NULL
          AND created_at < now() - :lease
          AND NOT EXISTS (
              SELECT 1 FROM transition_log tl
               WHERE tl.context_id = transition_idempotency_strict.context_id
                 AND tl.trigger_id = transition_idempotency_strict.idempotency_key)
       """, nativeQuery = true)
int releaseAbandonedClaims(@Param("lease") Duration lease);
```

## Database

Deadlines and recovery bookkeeping on the Context, plus the index the reaper's hot query needs:

```sql
ALTER TABLE trips
    ADD COLUMN transition_deadline_at TIMESTAMPTZ,
    ADD COLUMN in_flight_action_key   VARCHAR(256),
    ADD COLUMN recovery_attempts      INT NOT NULL DEFAULT 0,
    ADD CONSTRAINT trips_recovery_attempts_sane CHECK (recovery_attempts BETWEEN 0 AND 100);

-- Partial index: only transient Statuses can be stuck, so the index stays small
-- even though the trips table is large and mostly Terminal.
CREATE INDEX idx_trips_stuck
    ON trips (transition_deadline_at)
 WHERE status IN ('SETTLING', 'DISPENSING', 'RECONCILING', 'REFUNDING')
   AND transition_deadline_at IS NOT NULL;
```

The claim query. `SKIP LOCKED` is what allows horizontal reaper scaling:

```sql
SELECT id, status, version, in_flight_action_key, transition_deadline_at, recovery_attempts
  FROM trips
 WHERE status IN ('SETTLING', 'DISPENSING', 'RECONCILING', 'REFUNDING')
   AND transition_deadline_at < now()
 ORDER BY transition_deadline_at
 LIMIT 50
   FOR UPDATE SKIP LOCKED;
```

An operational view, so "what is stuck right now" is one query rather than a tribal-knowledge join:

```sql
CREATE VIEW stuck_contexts AS
SELECT t.id,
       t.status,
       now() - t.transition_deadline_at AS overdue_by,
       t.recovery_attempts,
       o.action_type,
       o.attempts        AS action_attempts,
       o.last_error,
       (SELECT max(sequence_no) FROM transition_log tl WHERE tl.context_id = t.id) AS last_seq
  FROM trips t
  LEFT JOIN transition_outbox o
         ON o.context_id = t.id AND o.status = 'PENDING'
 WHERE t.transition_deadline_at < now()
   AND t.status NOT IN ('COMPLETED', 'CANCELLED', 'MANUAL_REVIEW');
```

Two alerts are worth wiring from this view on day one: count of rows overdue by more than five minutes, and count of Contexts in `MANUAL_REVIEW` created in the last hour. The first catches a dead dispatcher; the second catches a dependency that has started returning unknowns.

## Tradeoffs

| Decision | Position | Consequence of the alternative |
|---|---|---|
| Order of commit and Action | State first, Action from outbox | Action-first leaves external effects that local records deny |
| In-flight steps | Explicit intermediate State per long Action | Implicit gaps are undetectable; only customers find them |
| Deadline storage | Column on the Context, set per Transition | A global constant is wrong for every Transition simultaneously |
| Reaper write path | Through the transition service | Direct `UPDATE`s bypass Guards and produce impossible States |
| Unknown Action outcome | Escalate | Assuming failure double-pays; assuming success under-delivers |
| Recovery attempts | Bounded, then `MANUAL_REVIEW` | Unbounded retries hammer a broken dependency and hide the incident |
| Rollback representation | A real backward Transition with a Log entry | Overwriting `status` erases the only evidence of the fault |
| Reaper concurrency | `FOR UPDATE SKIP LOCKED`, many instances | A singleton reaper is a throughput ceiling and a single point of failure |
| Restart behavior | Rehydrate from authority, re-acquire ownership | Trusting in-memory State after restart transitions Contexts another node owns |

## Interview Angle

- The question is almost always phrased as "what if the ATM crashes mid-dispense" or "what if the service dies after charging the card." The expected first move is to enumerate the windows precisely, not to say "we'd use a transaction" — the whole difficulty is that the two effects are in different systems.
- Saying "State first, then Action via an outbox, and the Action carries a derived idempotency key so re-firing is safe" resolves the majority of the question in one sentence and demonstrates that idempotency and recovery are understood as one design rather than two features.
- Proposing an explicit `DISPENSING`/`SETTLING` State is a strong senior signal. It converts an invisible failure into an indexed query, and interviewers notice candidates who reach for modelling before operations.
- The trap is treating a timed-out Action as failed. Volunteer that unknown ≠ failed, that recovery must probe by idempotency key, and that unprobeable + uncompensable means escalate to a human.
- Expect the follow-up "who runs the recovery, and what if it crashes?" Answer with claim-based batching (`SKIP LOCKED`), a short transaction per Context, bounded attempts, and the fact that the reaper uses the ordinary transition service so its writes are as safe as any other.

## Key Takeaways

- Commit the State first and dispatch the Action from a durable outbox row written in the same transaction. This makes the missing half of a crashed Transition discoverable from the database alone.
- Give every long-running or externally-effecting Transition its own intermediate State with a stored deadline. An unnamed in-flight step cannot be alerted on.
- Detect stalls from three places: Contexts past `transition_deadline_at`, outbox rows past `next_attempt_at`, and dedup claims with no committed Transition.
- Resolve each stall by establishing facts first — probe the participant with the original derived idempotency key — then resume, complete forward, compensate, or escalate. Never infer failure from a timeout.
- Recovery runs through the same transition service as live traffic, claims work with `FOR UPDATE SKIP LOCKED`, uses one short transaction per Context, and gives up into `MANUAL_REVIEW` after a small bounded number of attempts.
- A rollback is a forward-recorded backward Transition, not a quiet overwrite of `status`.
- Next: [Out-of-Order and Duplicate Event Handling](../09-out-of-order-and-duplicate-event-handling/README.md) covers the case where nothing crashed but the Triggers arrive in an order the machine did not expect.

## Further Reading

- Pat Helland, "Idempotence Is Not a Medical Condition" (ACM Queue, 2012) — why an external effect with no local record is the hardest state to recover from.
- Jim Gray and Andreas Reuter, *Transaction Processing: Concepts and Techniques*, Chapter 4 — the classic treatment of redo/undo recovery, which is the same forward/backward decision this chapter makes at the domain level.
- Gregor Hohpe and Bobby Woolf, *Enterprise Integration Patterns* — Guaranteed Delivery and Idempotent Receiver, the messaging primitives the outbox and dispatcher implement.
- Temporal's documentation on activity heartbeats and timeouts — a production-grade encoding of "unknown is not failed," worth reading as a reference implementation of this chapter.
