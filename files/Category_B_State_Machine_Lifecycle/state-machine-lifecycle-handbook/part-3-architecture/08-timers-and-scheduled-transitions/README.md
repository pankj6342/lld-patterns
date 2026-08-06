# Timers and Scheduled Transitions

> How the passage of time becomes a Trigger, and what happens when a real Trigger arrives before the timer fires.

**Depends on:** [Part II — Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Part II — Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [Part II — Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Layered Architecture for Stateful Systems](../01-layered-architecture-for-stateful-systems/README.md), [Event-Driven State Transitions](../04-event-driven-state-transitions/README.md), [Concurrency Control for Transitions](../06-concurrency-control-for-transitions/README.md)
**Used by:** [Scaling Stateful Services](../10-scaling-stateful-services/README.md), [Part IV — Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md), [Part VI — Traffic Light Controller](../../part-6-case-studies/02-traffic-light-controller/README.md)

## Core Idea

A timer-driven Transition is an ordinary Transition whose Trigger source is the clock. That reframing does all the work: the timer subsystem's only job is to deliver a Trigger at approximately the right moment, and every correctness concern — is the move still legal, has the Context moved on, has this already fired — is handled by the same transition-evaluation layer as any other Trigger. The architectural difficulty is not firing timers; it is that a timer armed five minutes ago describes an intention about a State the Context may have already left.

## Concept

### Two kinds of time-driven Transition

**Timeouts** are armed on entry to a State and are expected *not* to fire: "if no driver accepts within 5 minutes, expire the request." The normal path cancels them. Their defining property is that firing is the exceptional outcome.

**Scheduled phase changes** are armed on entry and are expected to fire: "Green lasts 45 seconds, then Yellow." The traffic light is nothing but a chain of these. Their defining property is that firing *is* the normal path, and failing to fire is an outage.

The distinction matters because it inverts the alerting. A timeout that never fires is healthy; a phase timer that never fires means an intersection is stuck Green. Any timer subsystem serving both must expose per-timer-type liveness, not a single global "timers are running" check.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip / arm noDriverTimeout(5m)
    Requested --> DriverAssigned : assignDriver [driverAvailable] / cancel noDriverTimeout, arm pickupTimeout(10m)
    Requested --> Expired : noDriverTimeout [status still Requested]
    DriverAssigned --> InProgress : startTrip [driverNearPickup] / cancel pickupTimeout
    DriverAssigned --> Cancelled : pickupTimeout [status still DriverAssigned]
    InProgress --> Completed : completeTrip [dropoffConfirmed]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Read the entry Actions in that diagram carefully: every Transition out of a State with a timeout *cancels* it and often arms a new one. Arming and cancelling timers is an **Action**, fired by a Transition, inside the same transaction as the Status change. That placement is the single most important design decision in this chapter, and it is why a database-backed timer table is the default recommendation — an in-memory `ScheduledExecutorService` cannot participate in the transaction, so a committed Transition can leave its timer unarmed.

### Three architectures

```mermaid
flowchart TD
    subgraph A1["A. Delayed message queue"]
        Q1["Transition -> publish message<br/>with delay = 5m"]
        Q2["Broker holds it (SQS DelaySeconds,<br/>Rabbit TTL + DLX, Kafka + tumbling topic)"]
        Q3["Consumer receives -> Trigger"]
        Q1 --> Q2 --> Q3
    end
    subgraph A2["B. External scheduler"]
        S1["Quartz / cron / k8s CronJob"]
        S2["Wakes on a schedule, scans<br/>for work, or fires named jobs"]
        S1 --> S2
    end
    subgraph A3["C. Database due-transitions table"]
        D1["Transition -> INSERT pending_timer<br/>(same transaction)"]
        D2["Poller: SELECT ... WHERE fire_at <= now()<br/>FOR UPDATE SKIP LOCKED"]
        D3["Deliver Trigger to the engine"]
        D1 --> D2 --> D3
    end
```

**A. Delayed queue.** The broker holds the message; delivery is the Trigger. Cheap, operationally boring, and horizontally scalable for free. Three real limitations: delays are capped (SQS at 15 minutes, so longer timeouts need chaining or a scheduler), **cancellation is not supported** by most brokers, and the publish cannot be transactional with the Status change unless it goes through the outbox — which reintroduces a table anyway. Best fit: short, high-volume timeouts where the fire-and-ignore pattern below is acceptable.

**B. External scheduler.** Quartz with a JDBC job store, or a cron job that scans. Quartz gives named, cancellable, clustered jobs, at the cost of a second scheduling system with its own tables, its own clustering semantics, and its own failure modes to learn. A plain cron scanner is really architecture C with a coarser trigger. Best fit: genuinely calendar-shaped work — monthly subscription renewals, business-day-aware escalations — where cron expressions express something a `fire_at` timestamp cannot.

**C. Database due-transitions table.** A `pending_timer` row inserted in the same transaction as the Transition that arms it; a poller claims due rows with `FOR UPDATE SKIP LOCKED` and feeds them to the engine. This is the default recommendation for lifecycle systems, for four reasons that no other option provides together: arming is **transactional** with the Status change, cancellation is a row update, pending timers are **inspectable** ("show me every trip about to expire"), and recovery after a crash is automatic because the rows are still there and still due. The cost is polling latency — a 1-second poll interval means up to 1 second of jitter — and a hot table that needs a partial index and a retention policy.

Most production systems end up with C as the backbone and A for high-volume short timeouts where a timer table's write amplification would hurt.

### The central problem: a timer that fires into the wrong State

A timer armed when the Trip entered `Requested` fires five minutes later. By then the Trip may be `DriverAssigned`, `Cancelled`, or `Completed`. Delivering `noDriverTimeout` blindly would expire an in-progress trip.

Three mechanisms address this, and they are complementary rather than alternative.

**Fencing on expected State (mandatory).** The timer row records the State it was armed in. On firing, the Trigger is only delivered if the Context is still in that State. This is a Guard, expressed in the timer row: `expected_status`. It makes a stale timer *harmless* rather than *wrong*, which means cancellation becomes an optimization rather than a correctness requirement.

**Fencing on version (stronger).** Record the Context's `version` at arming time. Fire only if unchanged. This catches the case that `expected_status` misses: a cyclic machine that left the State and came back. A vending machine armed a 30-second `HasMoney` timeout, the user cancelled, then inserted coins again — `expected_status` still matches, but the timer belongs to the previous excursion and would cut the new one short. Version fencing rejects it correctly.

**Explicit cancellation (an optimization).** Mark the timer row `CANCELLED` in the same transaction as the Transition that supersedes it. This keeps the table small and the "upcoming timers" view honest; it is not what makes the system correct.

```mermaid
sequenceDiagram
    participant T as Timer poller
    participant DB as DB
    participant E as Engine

    Note over DB: pending_timer(trip=42, expected_status=REQUESTED,<br/>expected_version=1, fire_at=T+5m)
    Note over DB: at T+2m: assignDriver commits.<br/>status=DRIVER_ASSIGNED, version=2,<br/>timer row -> CANCELLED (same tx)
    T->>DB: claim due timers (fire_at <= now, status=PENDING)
    DB-->>T: (no rows — cancelled)

    Note over DB: alternative universe: cancellation update was lost
    T->>DB: claim due timer for trip 42
    DB-->>T: row(expected_status=REQUESTED, expected_version=1)
    T->>E: evaluate NO_DRIVER_TIMEOUT with fence
    E-->>T: fence fails (status=DRIVER_ASSIGNED, version=2)
    T->>DB: timer -> SUPERSEDED; metric incremented; no Transition
```

The two-universe framing is the point: correctness does not depend on the cancellation succeeding. Any design where a missed cancellation causes a wrong Transition is one lost update away from expiring live trips.

### Delivery semantics and idempotency

A poller that claims a row, fires the Trigger, then crashes before marking the row `FIRED` will re-deliver. Timers are therefore **at-least-once**, exactly like the broker Triggers in [Chapter 4](../04-event-driven-state-transitions/README.md), and the same defense applies: the timer row's id is the `trigger_id`. A redelivered timer finds its own `trigger_id` in the Transition Log and is recognized as a duplicate rather than applied twice.

Claiming order also matters. `FOR UPDATE SKIP LOCKED` lets N poller instances work the same table without blocking each other and without any leader election — each claims a disjoint batch. This is the single most useful pattern in this chapter and the reason the DB-table approach scales further than people expect.

### Timer storms and clock questions

Two operational failure modes deserve design attention up front.

**The thundering herd.** A deploy pauses the poller for 90 seconds; 40,000 timers come due simultaneously; the poller resumes and floods the engine. Bound this with a claim batch size and a per-poll rate limit, and accept that late timers stay late rather than all firing at once. For timeouts that is fine. For traffic-light phase timers it is not — which is an argument for driving hard-real-time phase changes from a local controller rather than a shared backend poller, a point developed in [Scaling Stateful Services](../10-scaling-stateful-services/README.md).

**Whose clock.** `fire_at` is compared against the database's `now()`, not the application server's, precisely so that N pollers on N machines with N slightly different clocks all agree on what is due. Skew between application nodes then cannot cause early firing. Drift, monotonic-versus-wall-clock hazards, and DST/leap-second effects on calendar-shaped schedules belong to [Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md); the architectural rule here is simply that one clock is authoritative and it is the database's.

## Model / Design

Timer inventory for the four seed domains — a useful design artifact in its own right, because writing it down exposes missing timeouts:

| Context | Timer | Kind | Duration | Fires into | Cancelled by | Architecture |
|---|---|---|---|---|---|---|
| Trip | `noDriverTimeout` | timeout | 5 min | `Expired` | `assignDriver`, `cancel` | DB table |
| Trip | `pickupTimeout` | timeout | 10 min | `Cancelled` | `startTrip`, `cancel` | DB table |
| Trip | `maxDurationAlert` | timeout | 4 h | no Transition — alert only | `completeTrip` | DB table |
| Vending Machine | `sessionTimeout` | timeout | 60 s | `Idle` (refund balance) | any user Trigger (rearms) | in-process + DB backstop |
| Vending Machine | `dispenseTimeout` | timeout | 8 s | `OutOfService` | `dispenseComplete` | in-process (hard real-time) |
| Traffic Light | `greenPhase` | scheduled | 45 s | `Yellow` | emergency preemption | local controller |
| Traffic Light | `yellowPhase` | scheduled | 5 s | `Red` | never | local controller |
| ATM | `pinEntryTimeout` | timeout | 30 s | `Idle` (eject card) | `enterPin` | in-process |
| ATM | `hostReplyTimeout` | timeout | 15 s | `Failed` (reverse) | host reply | in-process + DB reversal record |

Two patterns fall out. Device-local, sub-minute, hard-deadline timers (dispenser jam detection, PIN entry, traffic phases) belong **in the device's own process**, because a 200ms network hiccup must not stall a motor — with a database backstop for the cases where the device dies mid-State. Business timeouts measured in minutes or hours belong in the **shared timer table**, because they must survive process restarts and be visible to operations.

The vending machine's `sessionTimeout` is the instructive middle case: it rearms on every user interaction rather than being armed once. Rearming is *cancel the old row plus insert a new one*, and this is where version fencing earns its keep, because the sequence produces several timer rows all with `expected_status = HAS_MONEY`.

### The poller

```mermaid
flowchart TD
    P1["Every 1s: claim batch"] --> P2["UPDATE pending_timer SET status='CLAIMED', claimed_by=$node<br/>WHERE id IN (SELECT id ... WHERE status='PENDING' AND fire_at<=now()<br/>ORDER BY fire_at LIMIT 200 FOR UPDATE SKIP LOCKED) RETURNING *"]
    P2 --> P3{"For each claimed row"}
    P3 --> P4["Build Trigger(type=timer.trigger, triggerId=timer.id)"]
    P4 --> P5["Apply through the SAME engine + fence<br/>(expected_status, expected_version)"]
    P5 --> P6{"Outcome"}
    P6 -->|Permitted| P7["timer -> FIRED"]
    P6 -->|fence failed| P8["timer -> SUPERSEDED; metric"]
    P6 -->|duplicate triggerId| P9["timer -> FIRED (no-op)"]
    P6 -->|transient error| P10["timer -> PENDING, fire_at = now() + backoff, attempts++"]
    P6 -->|attempts exhausted| P11["timer -> FAILED; ALERT"]
```

Note that a claimed row must be *un*claimable-forever-proof: if the node dies between `CLAIMED` and `FIRED`, the row is stranded. A reaper returns rows `CLAIMED` for longer than a lease window to `PENDING`, which is why `claimed_at` exists. This is the same lease-recovery shape as any work-queue design, and skipping it produces timers that silently never fire — the worst possible failure for a scheduled phase change.

## Code

Arming and cancelling as Actions inside the Transition's transaction:

```java
package com.handbook.statemachine.timer;

public interface TimerService {

    /** Armed inside the Transition's transaction. Fenced on the State and version it was armed in. */
    UUID arm(UUID contextId, TriggerType timeoutTrigger, String expectedStatus,
             long expectedVersion, Duration delay);

    /** Best-effort tidiness, not a correctness requirement — the fence is what protects us. */
    void cancelFor(UUID contextId, Set<TriggerType> triggers);
}

@Component
class TimerArmingActionHandler implements ActionHandler {

    private final TimerService timers;

    /** Invoked as part of applying a Transition, before commit. */
    @Override
    public void handle(ActionSpec spec, Trip trip, Trigger trigger) {
        switch (spec.type()) {
            case CANCEL_STATE_TIMERS ->
                    timers.cancelFor(trip.id(), spec.triggers());
            case ARM_TIMER ->
                    timers.arm(trip.id(), spec.timeoutTrigger(), trip.status().name(),
                               trip.version(), spec.delay());
            default -> { /* non-timer Actions are dispatched from the outbox after commit */ }
        }
    }
}
```

Timer Actions are the deliberate exception to the "Actions fire after commit" rule from [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md): because the timer is a database row, it *can* participate in the transaction, and it must, or a committed Transition can end up with no timer armed. External Actions (SMS, charge) cannot join the transaction and therefore go through the outbox. The rule generalizes cleanly: **anything that can be transactional should be; anything that cannot goes in the outbox.**

The poller, with fencing applied through the ordinary engine:

```java
@Component
class DueTimerPoller {

    private static final int BATCH = 200;

    @Scheduled(fixedDelay = 1000)
    void poll() {
        List<PendingTimer> due = timerRepository.claimDue(BATCH, nodeId(), Duration.ofSeconds(30));
        for (PendingTimer timer : due) {
            try {
                fire(timer);
            } catch (RuntimeException e) {
                timerRepository.reschedule(timer.id(), backoff(timer.attempts()));
            }
        }
    }

    @Transactional
    void fire(PendingTimer timer) {
        Trip trip = trips.findById(timer.contextId()).orElse(null);
        if (trip == null) { timerRepository.markSuperseded(timer.id(), "context missing"); return; }

        // The fence: a stale timer is harmless, not wrong.
        if (!trip.status().name().equals(timer.expectedStatus())
                || trip.version() != timer.expectedVersion()) {
            timerRepository.markSuperseded(timer.id(), "state or version moved on");
            meters.counter("timer.superseded", "trigger", timer.trigger()).increment();
            return;
        }

        // Timer id doubles as the idempotency key for the Trigger.
        Trigger trigger = new Trigger(timer.trigger(), timer.id().toString(),
                                      Instant.now(), Actor.system(), Map.of());
        var result = engine.evaluate(trip.snapshot(), trigger, GuardFacts.none());

        if (result instanceof TransitionResult.Permitted<TripStatus> p) {
            trip.applyTransition(p.to(), trigger);
            outbox.enqueue(trip.id(), p.actions(), trigger);
        }
        timerRepository.markFired(timer.id());
    }
}
```

Two details worth naming. `GuardFacts.none()` is honest: a timer-driven Transition's Guard should depend only on the Context and the fence, because a Guard needing external facts inside a poller loop reintroduces the network-call-per-row problem at 200 rows per second. And the fence check happens *before* `engine.evaluate`, so a superseded timer never reaches the engine and never pollutes the Invalid Transition metrics.

Hard-real-time device timers, for contrast — in-process, monotonic, with a database backstop:

```java
/** Device-local timers: a 200ms network stall must not stall the dispenser. */
@Component
class DeviceTimerRegistry {

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
    private final Map<TimerKey, ScheduledFuture<?>> armed = new ConcurrentHashMap<>();

    void arm(UUID deviceId, TriggerType trigger, Duration delay, long expectedVersion) {
        TimerKey key = new TimerKey(deviceId, trigger);
        cancel(key);
        armed.put(key, scheduler.schedule(
                () -> deliverWithFence(deviceId, trigger, expectedVersion),
                delay.toMillis(), TimeUnit.MILLISECONDS));
        // Backstop: if this process dies, the DB timer still fires (later, but it fires).
        timers.arm(deviceId, trigger, currentStatusOf(deviceId), expectedVersion,
                   delay.plus(Duration.ofSeconds(30)));
    }

    private void cancel(TimerKey key) {
        var f = armed.remove(key);
        if (f != null) f.cancel(false);
    }
}
```

## Database

```sql
CREATE TABLE pending_timer (
    id               UUID PRIMARY KEY,
    context_id       UUID        NOT NULL REFERENCES trips(id),
    trigger          VARCHAR(64) NOT NULL,
    expected_status  VARCHAR(32) NOT NULL,     -- the fence: State it was armed in
    expected_version BIGINT      NOT NULL,     -- the stronger fence: catches re-entry
    fire_at          TIMESTAMPTZ NOT NULL,
    status           VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts         INT         NOT NULL DEFAULT 0,
    claimed_by       VARCHAR(64),
    claimed_at       TIMESTAMPTZ,
    fired_at         TIMESTAMPTZ,
    note             TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pending_timer_status_valid CHECK (status IN
        ('PENDING','CLAIMED','FIRED','CANCELLED','SUPERSEDED','FAILED')),
    -- At most one live timer per Context per trigger type; rearming must cancel first.
    CONSTRAINT pending_timer_one_live EXCLUDE (context_id WITH =, trigger WITH =)
        WHERE (status IN ('PENDING','CLAIMED'))
);

-- The only hot query: due work. Partial index keeps it tiny regardless of history size.
CREATE INDEX idx_pending_timer_due ON pending_timer (fire_at)
    WHERE status = 'PENDING';

-- Cancellation path: "all live timers for this Context".
CREATE INDEX idx_pending_timer_context ON pending_timer (context_id)
    WHERE status IN ('PENDING','CLAIMED');
```

The `EXCLUDE` constraint is the schema-level statement of "one live timeout of a given kind per Context." Without it, a bug in the rearm path silently accumulates duplicate timers, and a vending machine session gets cut short by a timer nobody remembers arming.

Claiming, releasing stranded rows, and inspecting:

```sql
-- Claim: N pollers, no leader election, disjoint batches.
UPDATE pending_timer
   SET status = 'CLAIMED', claimed_by = $1, claimed_at = now(), attempts = attempts + 1
 WHERE id IN (
     SELECT id FROM pending_timer
      WHERE status = 'PENDING' AND fire_at <= now()
      ORDER BY fire_at
      LIMIT $2
      FOR UPDATE SKIP LOCKED
 )
RETURNING id, context_id, trigger, expected_status, expected_version, attempts;

-- Reaper: a node died holding claims. Lease expiry returns them to the pool.
UPDATE pending_timer
   SET status = 'PENDING', claimed_by = NULL, claimed_at = NULL
 WHERE status = 'CLAIMED' AND claimed_at < now() - INTERVAL '30 seconds';

-- Cancellation, in the arming Transition's transaction.
UPDATE pending_timer
   SET status = 'CANCELLED'
 WHERE context_id = $1 AND trigger = ANY($2) AND status IN ('PENDING','CLAIMED');

-- Operations: is the poller keeping up? Anything overdue is latency, not correctness.
SELECT trigger, count(*) AS overdue, max(now() - fire_at) AS worst_lag
  FROM pending_timer
 WHERE status = 'PENDING' AND fire_at < now() - INTERVAL '10 seconds'
 GROUP BY trigger;

-- Business visibility, impossible with an in-memory scheduler:
-- "which trips are about to expire in the next 60 seconds?"
SELECT context_id, fire_at FROM pending_timer
 WHERE status = 'PENDING' AND trigger = 'NO_DRIVER_TIMEOUT'
   AND fire_at BETWEEN now() AND now() + INTERVAL '60 seconds'
 ORDER BY fire_at;
```

Retention: `FIRED`, `CANCELLED`, and `SUPERSEDED` rows are historical and should be purged or partitioned by `created_at`; only `PENDING` and `CLAIMED` rows are operationally live, which is why every hot index is partial.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Timer architecture | delayed queue / external scheduler | DB due-transitions table | DB table as the backbone: transactional arming, cancellable, inspectable, crash-recoverable. Delayed queue for very high-volume short timeouts. |
| Arming | after commit, alongside other Actions | in the Transition's transaction | In the transaction. A committed Transition with an unarmed timer is a silently stuck Context. |
| Correctness on stale fire | cancel reliably | fence on `expected_status` + `expected_version` | Fence. Cancellation is an optimization; a design that depends on it is one lost update from expiring live trips. |
| Fence strength | `expected_status` only | plus `expected_version` | Both. Status alone fails on cyclic machines that re-enter the same State. |
| Idempotency of firing | trust once-only delivery | timer id as `trigger_id` | Timer id as the key. Pollers crash between firing and marking. |
| Multi-node polling | leader election | `FOR UPDATE SKIP LOCKED` | Skip-locked. No coordination, linear scaling, trivial to operate. |
| Authoritative clock | application node | database `now()` | Database. N nodes with N clocks must agree on what is due. |
| Hard real-time device deadlines | shared poller | in-process timer + DB backstop | In-process. A network stall must not stall a motor. |
| Timer storm after an outage | fire everything immediately | bounded batch, stay late | Bounded batch for timeouts; local control for phase timers that cannot be late. |
| Rearming | insert another row | cancel-then-insert, enforced by `EXCLUDE` | Enforce one live timer per (Context, trigger) in the schema. |

## Interview Angle

- "How does a request expire after 5 minutes?" — `Thread.sleep`, an in-memory `ScheduledExecutorService`, or a Redis TTL are the common answers, and all three lose timers on restart. The expected answer persists the intent.
- The decisive follow-up is "the driver accepts at minute 2 — what happens at minute 5?" A candidate who only says "we cancel the timer" has built something that breaks when the cancel is lost. Fencing on expected State (and version) is the strong answer, phrased as *a stale timer must be harmless, not wrong*.
- Ask how N application nodes poll one timer table without double-firing. `FOR UPDATE SKIP LOCKED` is the expected answer; leader election is a heavier and less scalable one.
- Ask whether the timer row is written inside or outside the Transition's transaction, and why timers are the exception to "Actions fire after commit." The answer — a DB row can be transactional, an SMS cannot — shows whether the candidate understands the outbox rationale rather than the outbox recipe.
- Ask about a vending machine that rearms its session timeout on every coin. This surfaces the cyclic re-entry hazard that `expected_status` alone cannot catch.
- Ask what happens after the poller is down for two minutes. Strong candidates distinguish timeouts (late is fine) from phase timers (late is an outage) and conclude that hard-real-time transitions do not belong in a shared backend poller.

## Key Takeaways

- A timer-driven Transition is an ordinary Transition whose Trigger source is the clock; the timer subsystem only needs to deliver a Trigger approximately on time.
- Distinguish timeouts (expected not to fire) from scheduled phase changes (expected to fire); they need opposite alerting.
- Arm and cancel timers inside the arming Transition's transaction. Timers are the one Action type that can be transactional, and must therefore be.
- Fence every timer on the State *and* version it was armed in. Cancellation is an optimization; the fence is the correctness mechanism, and it makes a stale timer harmless rather than wrong.
- Timer delivery is at-least-once: use the timer row's id as the `trigger_id` so a redelivered timer is recognized as a duplicate.
- Poll with `FOR UPDATE SKIP LOCKED` for coordination-free multi-node scaling, compare against the database's clock, add a lease reaper for rows stranded by a dead node, and keep every hot index partial.
- Hard real-time deadlines (dispenser jams, traffic phases, PIN entry) belong in the device's own process with a database backstop; business timeouts belong in the shared table.
