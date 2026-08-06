# Clock-Driven Transitions and Drift

> A timer is a Trigger with no sender to blame when it fires wrong. Getting it right means separating "how long" from "when" and never trusting a single node's clock for either.

**Depends on:** [Part II — Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [Distributed State Ownership](../03-distributed-state-ownership/README.md), [Out-of-Order and Duplicate Event Handling](../09-out-of-order-and-duplicate-event-handling/README.md), [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md)
**Used by:** [Part V — Template Method Pattern](../../part-5-design-patterns/03-template-method-pattern/README.md), [Part VI — Traffic Light Controller](../../part-6-case-studies/02-traffic-light-controller/README.md)

## Core Idea

Every other Trigger in this Part IV has a sender that can be asked "did you mean to send that, and when." A timer-driven Trigger has no sender — it is the *absence* of another Trigger for long enough, judged by a clock. That judgment is only as good as the clock making it, and in a distributed deployment there is no single clock: there is a fleet of clocks that agree approximately, drift independently, and occasionally jump. This chapter is about designing timeout Transitions so that "approximately" is good enough and a clock jump cannot corrupt a Context's State.

## Concept

### Two clocks, two jobs, one common mistake

Every timing decision in a state machine is answering one of two distinct questions, and conflating them is the single most common defect in timer-driven design.

**"How much time has elapsed?"** — a duration measurement. Answered correctly only by a **monotonic clock**, one guaranteed never to run backward and unaffected by wall-clock adjustments (NTP corrections, leap seconds, a manual clock change). Java's `System.nanoTime()` and `Instant` sourced from `Clock.systemUTC()`'s underlying monotonic source (where the platform provides one) are for this job.

**"When should this fire, in absolute terms?"** — a scheduling decision, meaningfully compared against other nodes' clocks, persisted, and expected to survive a process restart. This *must* be wall-clock time, because "arm a timer for 30 seconds from now, measured by this process's monotonic clock" is meaningless to any other process, including this same process after a restart, since a monotonic clock's origin is arbitrary and resets on restart.

```mermaid
flowchart TD
    Q["Timing decision needed"] --> W{"Does the answer need to be<br/>compared across processes,<br/>persisted, or survive a restart?"}
    W -->|yes| ABS["Absolute deadline:<br/>wall-clock timestamp (TIMESTAMPTZ),<br/>e.g. transition_deadline_at"]
    W -->|no| DUR["Elapsed duration within one process:<br/>monotonic clock,<br/>e.g. measuring a Guard's own latency"]
```

The common mistake is using `System.currentTimeMillis()` (wall-clock) to measure an elapsed duration within a single process — for example, timing how long a Guard evaluation took, in order to log a slow-Guard warning. A wall-clock adjustment during that measurement (NTP stepping the clock backward by 200ms, which happens routinely) can produce a negative duration, and code that does not expect a negative duration from a monotonic-shaped measurement tends to either crash or silently produce nonsense. The fix is mechanical: any "how long did X take" measurement uses a monotonic source; any "when does Y happen" decision uses wall-clock time and is persisted.

### Why a bare timeout window is the wrong primitive

[Part II — Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) established `transition_deadline_at` as a persisted wall-clock column, checked by a scheduler or a reaper. That design already avoids the worst failure mode — an in-memory-only timer that vanishes on restart — but it still assumes every node's wall clock agrees closely enough that "past the deadline" means the same thing everywhere. It usually does, within a few milliseconds under NTP, but "usually" is not the same as "always," and the failure cases are exactly the ones worth designing for deliberately rather than discovering in production.

```mermaid
sequenceDiagram
    autonumber
    participant N1 as Node A (clock +400ms fast)
    participant N2 as Node B (clock correct)
    participant DB as Context row

    Note over N1,N2: Session ATM-77 armed at 10:00:00.000<br/>with a 30s timeout — deadline stored as 10:00:30.000 (wall clock, DB-authoritative)
    N1->>DB: poll: now() [N1's clock] = 10:00:29.700 -> not yet due
    N2->>DB: poll: now() [N2's clock] = 10:00:30.100 -> due, claims and fires sessionTimeout
    Note over N1,N2: 400ms of skew changed WHICH node fires the<br/>timeout, not WHETHER it fires — this is harmless<br/>only because deadline checking happens against DB time, not local time
```

The reason this sequence is harmless is the detail worth generalizing: the deadline comparison in the diagram is `now() [as read from the database server, via a query like WHERE transition_deadline_at < now()]`, not `now()` read from each polling node's own clock. Centralizing the "is it due" comparison onto one clock — the database's — removes inter-node skew from the correctness-critical comparison entirely, and demotes it to a scheduling-latency question (which node happens to poll and win the claim first), which is harmless by design because [Distributed State Ownership](../03-distributed-state-ownership/README.md) already ensures only the claiming node acts on it.

### When node-local clocks cannot be avoided

Not every deployment has one authoritative clock available for every comparison — an edge device (a physical vending machine, an ATM with intermittent connectivity) may need to make a timeout decision locally, without a round trip to a central database, because the network itself may be down. This is the situation that makes clock drift a first-class design concern rather than a rounding error.

Three concrete defenses, used together rather than as alternatives:

**A tolerance window, not a knife-edge comparison.** A session timeout intended to be "30 seconds" is implemented as "fire no earlier than 29 seconds, no later than 33 seconds" — an explicit acceptance that clocks disagree by a few percent, rather than a design that assumes they agree exactly. The tolerance is a business decision (how much early/late firing the domain can tolerate) exposed as a configuration value, not a hidden implementation detail.

**Reconciliation against the server clock at the point of consequence.** An edge device may *decide* locally that a timeout has elapsed, but the Transition it requests still passes through the same State-based Guard and optimistic-locking machinery as every other Trigger ([Race Conditions on Concurrent Transitions](../01-race-conditions-on-concurrent-transitions/README.md)). If the server's authoritative clock disagrees enough that the deadline genuinely has not passed by the server's own accounting, the Transition is legitimately rejected as an Invalid Transition and the edge device's premature timeout is simply a rejected attempt with no lasting effect — not a State corruption.

**Never let a timeout Trigger bypass the ordinary Guard pipeline.** This is the same principle established in [Out-of-Order and Duplicate Event Handling](../09-out-of-order-and-duplicate-event-handling/README.md) for reordered Triggers, applied here to clock-originated ones: a timeout firing "late" due to drift, after some other legitimate Trigger has already moved the Context on, must be rejected by the ordinary State Guard exactly like any other stale Trigger. A timer that special-cases itself to always apply, bypassing the Guard because "it's just a timeout," is precisely how a session that already completed gets forced back into a timed-out State by a delayed local clock.

```mermaid
flowchart TD
    T["Local timer fires: sessionTimeout"] --> G{"Ordinary Guard: does<br/>current status still permit<br/>sessionTimeout?"}
    G -->|"yes — still SESSION_ACTIVE"| APPLY["Apply Transition normally"]
    G -->|"no — already COMPLETED,<br/>e.g. by a fast legitimate Trigger"| REJ["Rejected, exactly like any<br/>other stale Trigger — no special case"]
```

### Drift between two nodes that might both think they own timer duty

[Distributed State Ownership](../03-distributed-state-ownership/README.md) established fencing tokens to prevent two nodes from both believing they own a Context after a failover. Clock drift interacts with that mechanism specifically around lease expiry: if node A's clock runs fast, it may believe its ownership lease has expired and relinquish early; if node B's clock runs slow, it may believe A's lease is still valid and refuse to claim ownership, leaving a window where *no* node is servicing that Context's timers.

The practical mitigation is asymmetric on purpose: lease durations are chosen generously relative to expected clock drift (NTP-synchronized data-center clocks typically stay within single-digit milliseconds of each other; a lease measured in seconds has enormous margin), and lease *renewal* happens well before expiry — at perhaps one-third of the lease duration — so that ordinary drift never gets close to the boundary where two nodes might disagree about whether a lease is still held. Drift becomes a real problem only when a clock is wrong by an amount comparable to the lease duration, which is a hardware or configuration fault (a stopped NTP daemon, a VM host with a broken time source), not routine operation — and that class of fault is a monitoring and alerting problem, not something the state machine's Guard logic should attempt to compensate for silently.

### Code

```java
package com.handbook.statemachine.timer;

public record TimeoutPolicy(Duration nominal, Duration tolerance) {

    /** The earliest wall-clock instant this timeout may legitimately fire. */
    public Instant earliestFireAt(Instant armedAt) {
        return armedAt.plus(nominal).minus(tolerance);
    }

    /** The latest instant after which a reaper should treat the timer as missed
     *  entirely (the node responsible for firing it likely crashed — see
     *  Recovery After Crash Mid-Transition) rather than merely delayed. */
    public Instant latestExpectedFireAt(Instant armedAt) {
        return armedAt.plus(nominal).plus(tolerance);
    }
}

public TriggerOutcome handleSessionTimeout(UUID atmId, Instant localFiredAt) {
    return transactionally(() -> {
        Atm atm = atmRepository.findByIdForUpdate(atmId);

        // The ordinary Guard pipeline — no special case for timer-originated Triggers.
        // A timeout that fires "late" against a Context that already moved on is
        // rejected exactly like any other stale Trigger (Chapter 9).
        if (!atm.state().permits(Trigger.SESSION_TIMEOUT)) {
            return new TriggerOutcome.DiscardedStale(
                "sessionTimeout arrived but status is already " + atm.status());
        }

        // Reconciliation against the server's own clock, not the caller's timestamp,
        // for the deadline comparison itself — the caller's localFiredAt is logged
        // for drift observability but never used to decide legitimacy.
        Instant serverNow = databaseClock.now();
        if (serverNow.isBefore(atm.transitionDeadlineAt())) {
            driftMetrics.recordEarlyFire(atmId, atm.transitionDeadlineAt(), localFiredAt, serverNow);
            return new TriggerOutcome.Rejected("timeout fired before server-side deadline");
        }

        TripSnapshot result = atm.apply(Trigger.SESSION_TIMEOUT);
        return new TriggerOutcome.Applied(result);
    });
}
```

The `driftMetrics.recordEarlyFire` call is not defensive noise. A production system that never records how far off edge-device clocks run has no way to distinguish "tolerance window is well-tuned" from "we have been silently rejecting 4% of legitimate timeouts for six months." Drift is measurable, and measuring it is what turns "30 seconds plus a tolerance" from a guess into a maintained number.

## Database

```sql
-- Every armed timer records the deadline in server wall-clock time,
-- computed and stored server-side at arm time — never trusting a
-- client-supplied deadline for the authoritative comparison.
ALTER TABLE atms
    ADD COLUMN transition_deadline_at TIMESTAMPTZ,
    ADD COLUMN timeout_tolerance_ms   INTEGER NOT NULL DEFAULT 3000;

-- The reaper's due-set query compares against the DATABASE's own now(),
-- not any application node's clock — centralizing the correctness-critical
-- comparison onto one clock, per the sequence diagram above.
SELECT id, status, transition_deadline_at
  FROM atms
 WHERE status = 'SESSION_ACTIVE'
   AND transition_deadline_at + (timeout_tolerance_ms * interval '1 millisecond') < now()
 ORDER BY transition_deadline_at
   FOR UPDATE SKIP LOCKED
 LIMIT 100;

-- Drift observability: how far apart are edge-reported and server-observed
-- fire times, aggregated to catch a node whose clock has silently skewed.
CREATE TABLE timer_drift_samples (
    id              UUID PRIMARY KEY,
    context_id      UUID        NOT NULL,
    node_id         VARCHAR(64) NOT NULL,
    local_fired_at  TIMESTAMPTZ NOT NULL,
    server_now_at   TIMESTAMPTZ NOT NULL,
    drift_ms        INTEGER     NOT NULL,   -- server_now_at - local_fired_at, in ms
    recorded_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_drift_by_node ON timer_drift_samples (node_id, recorded_at);

-- Alert-worthy query: a node whose median drift has grown past the tolerance.
SELECT node_id, percentile_cont(0.5) WITHIN GROUP (ORDER BY drift_ms) AS median_drift_ms
  FROM timer_drift_samples
 WHERE recorded_at > now() - interval '1 hour'
 GROUP BY node_id
HAVING abs(percentile_cont(0.5) WITHIN GROUP (ORDER BY drift_ms)) > 2000;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Measuring elapsed duration within one process | Wall clock (`currentTimeMillis`) | Monotonic clock (`nanoTime`) | Monotonic, always — wall-clock adjustments can make a duration negative |
| Where the "is it due" comparison happens | Each polling node's local clock | The database server's clock | Centralize on one clock (the DB) whenever a shared authority is reachable; this removes inter-node skew from the correctness-critical path entirely |
| Handling an edge device with no reachable central clock | Trust the local timeout unconditionally | Tolerance window + reconciliation through the ordinary Guard on reconnect | Reconcile through the Guard; a premature local timeout becomes a harmlessly-rejected attempt rather than a corrupted State |
| Special-casing timer-originated Triggers in the Guard pipeline | Bypass the Guard because "it's just a timeout" | Run through the exact same Guard as every other Trigger | Never bypass — this is what prevents a delayed timeout from reviving a Context that already moved on |
| Lease renewal timing for distributed timer ownership | Renew close to expiry | Renew at roughly one-third of the lease duration | Renew early — cheap, and gives enormous margin against realistic clock drift |
| Responding to a genuinely broken clock (stopped NTP, bad VM host) | Silently widen the tolerance window | Alert and treat as an infrastructure fault | Alert; widening tolerance to paper over a broken clock hides a fault that will eventually exceed any tolerance chosen |

## Interview Angle

- Asking "is `System.currentTimeMillis()` safe to use for a timeout duration?" is a fast filter. The strong answer distinguishes measuring elapsed duration (monotonic, always) from scheduling an absolute deadline (wall-clock, and it must be persisted).
- A good follow-up: "two nodes disagree on whether a session has timed out — what actually happens?" The strong answer is that it is harmless as designed, because the authoritative deadline comparison happens against one shared clock (typically the database), and any node-local timeout still passes through the ordinary State Guard before it can take effect.
- Candidates who propose synchronizing clocks more tightly (a local NTP server, PTP) as the *primary* fix are solving the wrong layer — tighter synchronization reduces the frequency of drift-related edge cases but does not remove the need for a tolerance window and Guard-based reconciliation, because clocks can still fail even when usually well-synchronized.
- "How would you know in production if your tolerance window is too tight or too wide?" — expecting a metrics-based answer (recording actual observed drift, as in the code example) distinguishes someone who has operated this from someone who has only designed it on paper.

## Key Takeaways

- Separate "how long has elapsed" (monotonic clock, never persisted, never compared across processes) from "when should this fire" (wall-clock, persisted, comparable across processes) — conflating them is the most common timer-related defect.
- Centralize the "is it due" comparison onto one authoritative clock (typically the database server's) whenever reachable; this removes inter-node clock skew from the correctness-critical decision entirely.
- When a shared clock is not reachable (edge devices, intermittent connectivity), use an explicit tolerance window and reconcile the local decision through the ordinary State Guard at the point of consequence — never let a local timeout apply unconditionally.
- A timeout Trigger must pass through the same Guard pipeline as every other Trigger. Special-casing it to bypass the Guard is how a delayed or drifted timer resurrects a Context that has already legitimately moved on.
- Distributed timer ownership (fencing, leases) tolerates realistic clock drift by using generous lease durations and early renewal; a clock wrong enough to break this is an infrastructure fault to alert on, not a case to silently compensate for.
- Measure actual drift in production. A tolerance window chosen once and never validated against real observed drift is a guess, not an engineering decision.
