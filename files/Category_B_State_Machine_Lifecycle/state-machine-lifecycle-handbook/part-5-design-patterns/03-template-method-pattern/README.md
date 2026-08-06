# Template Method Pattern

> How does every Transition in a system get forced through the same safety pipeline, with no way to bypass it?

**Depends on:** [State Pattern](../01-state-pattern/README.md), [Strategy Pattern](../02-strategy-pattern/README.md), [Transition](../../part-2-domain-model/04-transition/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Concurrency Control for Transitions](../../part-3-architecture/06-concurrency-control-for-transitions/README.md)
**Used by:** [Observer Pattern](../04-observer-pattern/README.md), [Command Pattern](../06-command-pattern/README.md), [Chain of Responsibility](../08-chain-of-responsibility/README.md)

## Core Idea

A Transition is never just a State assignment. It is a fixed sequence: evaluate the Guard, run exit Actions, change the State, run entry Actions, persist with a concurrency check, append to the [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md), publish. Template Method puts that sequence in one `final` method and gives each Transition only *hook points* to fill. The value is negative rather than positive: it makes it impossible to write a Transition that forgets to check its Guard or forgets to write its log entry.

## Concept

### The failure mode this prevents

Without a shared skeleton, each Transition is hand-written by whoever added it, and the steps drift. The observed drift in real codebases is remarkably consistent:

- The Transition added in a hurry checks the Guard *after* mutating the State.
- Two of eleven Transitions forget to append to the Transition Log, so history has holes exactly where the incident happened.
- One Transition persists with `save()` and no version check, silently defeating the [optimistic locking](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) every other Transition respects.
- Entry Actions fire before the row is committed, so a downstream consumer reads the old Status and the system contradicts itself.
- Exit Actions are skipped on one path, leaving a timer armed for a State the Context has already left.

None of these are exotic. All of them are cheap to prevent by removing the *ability* to write the sequence, rather than documenting the correct sequence and hoping.

### The canonical Transition pipeline

```mermaid
flowchart TD
    A[Trigger received] --> B{Trigger legal in current State?}
    B -->|no| R1[Reject: InvalidTransitionException]
    B -->|yes| C{Guard holds?}
    C -->|no| R2[Reject: GuardFailedException]
    C -->|yes| D{Already applied? Idempotency check}
    D -->|yes| R3[Return prior outcome, no effects]
    D -->|no| E[onExit hook: exit Actions of source State]
    E --> F[Mutate: currentState = target]
    F --> G[onEntry hook: entry Actions of target State]
    G --> H[Persist Context with version check]
    H -->|version conflict| R4[Reject: ConcurrentTransitionException]
    H -->|ok| I[Append Transition Log entry]
    I --> J[Commit transaction]
    J --> K[Post-commit hook: publish, notify Observers]
```

Step ordering here is not stylistic; every adjacency is load-bearing.

**Guard before mutation.** Obvious, universally agreed, and still violated. The pipeline makes the ordering structural.

**Idempotency check before exit Actions.** A duplicate Trigger must produce no Actions at all, not "harmless" ones. Deciding duplication before any effect runs is what makes an [Idempotent Transition](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) actually idempotent rather than approximately so.

**Exit Actions before mutation.** Exit Actions describe leaving the source State — cancelling its timer, releasing its held resource. They need the source State's data, which the mutation destroys.

**Persist and log inside one transaction.** The Status and its history must be atomic. A committed Status with a missing log entry is unauditable; a committed log entry with an uncommitted Status is a lie.

**Publish after commit.** This is the single most consequential ordering rule. Publishing inside the transaction risks a consumer observing an event for a Transition that later rolls back; publishing after commit risks losing the publish if the process dies. The second failure is recoverable (the log row exists, a relay can republish), the first is not. Hence: after commit, with the log row as the durable record — the Outbox shape formalized in [Observer Pattern](../04-observer-pattern/README.md).

### Which steps are fixed and which are hooks

Template Method's discipline lies in the split. The skeleton is `final`; subclasses cannot reorder or skip. Hooks are overridable and default to doing nothing.

| Step | Fixed or hook | Why |
|---|---|---|
| Trigger legality check | Fixed | Derived from the State pattern's rules; no Transition may opt out |
| Guard evaluation | Hook (`checkGuard`) | Every Transition has a different precondition; default is "pass" |
| Idempotency key derivation | Hook (`idempotencyKey`) | Trigger-specific; default is no dedup |
| Exit Actions | Hook (`onExit`) | Source-State-specific; default is no-op |
| State mutation | Fixed | The one step no Transition may customize |
| Entry Actions | Hook (`onEntry`) | Target-State-specific; default is no-op |
| Persistence with version check | Fixed | Uniformity here is the entire correctness argument |
| Transition Log append | Fixed | A Transition that can skip its log entry will |
| Transaction boundary | Fixed | Owned by the template, never by a hook |
| Post-commit publish | Fixed (content via hook) | *That* it publishes is fixed; *what* is a hook |

A useful heuristic: a step is a hook if its correct implementation differs per Transition, and fixed if a per-Transition difference would be a bug.

### Template Method versus Strategy versus middleware

Three ways to express a pipeline, and they are not interchangeable.

**Template Method** — an abstract base class owns the order; subclasses fill hooks. Order is compile-time fixed and cannot be misconfigured. Costs inheritance, and a subclass gets exactly one place in the hierarchy.

**Strategy composition** — the pipeline is a list of injected collaborators the executor calls in a hardcoded order. Avoids inheritance, keeps order fixed in the executor. This is the more common modern shape, and in Spring it composes better with dependency injection. It is Template Method with the base class flattened into a coordinator; the pipeline order is still not customizable, which is the property that matters.

**Middleware/filter chain** — an ordered, runtime-assembled list of interceptors, each able to short-circuit. Maximum flexibility, and the flexibility is the problem: a misordered list compiles and deploys fine, and now the Guard runs after mutation in one environment. Use a filter chain for cross-cutting concerns that are genuinely optional per Transition (metrics, tracing, rate limiting), never for the correctness-critical spine.

The position taken here: the spine is Template Method (or its flattened Strategy-composition equivalent), and only the observability layer is a filter chain. [Chain of Responsibility](../08-chain-of-responsibility/README.md) is the right shape *inside* the Guard hook, where a runtime-ordered list of preconditions is exactly what is wanted.

## Model / Design

```mermaid
classDiagram
    class TransitionTemplate~C, T~ {
        <<abstract>>
        +execute(C ctx, T trigger) TransitionResult
        #checkGuard(C, T) GuardResult
        #idempotencyKey(C, T) Optional~String~
        #onExit(C, T)
        #targetState(C, T) Status
        #onEntry(C, T)
        #logMetadata(C, T) Map
    }
    class TripCompleteTransition {
        #checkGuard()
        #onEntry() : compute Fare via PricingStrategy
        #targetState() : COMPLETED
    }
    class TripCancelTransition {
        #checkGuard() : cancellable Status and window
        #onExit() : release driver assignment
        #targetState() : CANCELLED
    }
    class AtmDispenseTransition {
        #idempotencyKey() : withdrawal request id
        #onEntry() : debit account, deduct cash
        #targetState() : AUTHENTICATED
    }
    TransitionTemplate <|-- TripCompleteTransition
    TransitionTemplate <|-- TripCancelTransition
    TransitionTemplate <|-- AtmDispenseTransition
```

Applied to the trip lifecycle, every edge below runs the identical eleven steps; the only per-edge variation is which hooks are non-empty.

```mermaid
stateDiagram-v2
    [*] --> Requested
    Requested --> DriverAssigned : assignDriver [driverAvailable and not driverOnAnotherTrip]
    Requested --> Cancelled : cancelByRider
    DriverAssigned --> InProgress : startTrip [driverWithinPickupRadius]
    DriverAssigned --> Requested : cancelByDriver [reassignmentAttempts < 3]
    DriverAssigned --> Cancelled : cancelByRider [withinFreeWindow or feeAccepted]
    InProgress --> Completed : completeTrip [atDropoff]
    Completed --> [*]
    Cancelled --> [*]
```

`DriverAssigned --> Requested` is the edge that proves the pipeline's worth. It needs an exit Action (release the driver's assignment and re-enter the matching pool), an entry Action (re-queue for matching), an incremented reassignment counter, and a log entry that records *why* the trip went backwards. Hand-written, this edge forgets one of those roughly every time; through the template, forgetting is only possible by leaving a hook empty, which is visible in review.

## Code

The skeleton. `execute` is `final` — the non-negotiable part of the pattern.

```java
package com.handbook.statemachine.engine;

public abstract class TransitionTemplate<C extends StatefulContext, T extends Trigger> {

    protected final TransitionLogRepository transitionLog;
    protected final ContextRepository<C> contexts;
    protected final IdempotencyStore idempotency;
    protected final TransitionEventPublisher publisher;

    protected TransitionTemplate(TransitionLogRepository transitionLog,
                                 ContextRepository<C> contexts,
                                 IdempotencyStore idempotency,
                                 TransitionEventPublisher publisher) {
        this.transitionLog = transitionLog;
        this.contexts = contexts;
        this.idempotency = idempotency;
        this.publisher = publisher;
    }

    /** The pipeline. Deliberately final: no Transition may reorder or skip a step. */
    @Transactional
    public final TransitionResult execute(C ctx, T trigger) {
        Status from = ctx.status();

        // 1. Is this Trigger legal from this State at all?
        if (!permittedFrom().contains(from)) {
            throw new InvalidTransitionException(trigger.name(), from, permittedFrom());
        }

        // 2. Idempotency: a repeat Trigger returns the prior outcome and fires nothing.
        Optional<String> key = idempotencyKey(ctx, trigger);
        if (key.isPresent()) {
            Optional<TransitionResult> prior = idempotency.find(key.get());
            if (prior.isPresent()) {
                return prior.get().asReplay();
            }
        }

        // 3. Guard.
        GuardResult guard = checkGuard(ctx, trigger);
        if (guard.failed()) {
            transitionLog.appendRejection(ctx.id(), from, trigger.name(), guard.reason());
            throw new GuardFailedException(trigger.name(), from, guard.reason());
        }

        // 4. Exit Actions — need the source State's data, so they run before mutation.
        onExit(ctx, trigger);

        // 5. The mutation. The only step that is neither hook nor overridable.
        Status to = targetState(ctx, trigger);
        ctx.applyStatus(to);

        // 6. Entry Actions.
        onEntry(ctx, trigger);

        // 7. Persist with the version check. Uniform across every Transition.
        try {
            contexts.saveWithVersionCheck(ctx);
        } catch (OptimisticLockingFailureException e) {
            throw new ConcurrentTransitionException(ctx.id(), from, trigger.name(), e);
        }

        // 8. Transition Log — same transaction as the Status change.
        TransitionLogEntry entry = transitionLog.append(new TransitionLogEntry(
                ctx.id(), from, to, trigger.name(), trigger.actorId(),
                key.orElse(null), logMetadata(ctx, trigger), Instant.now()));

        TransitionResult result = new TransitionResult(ctx.id(), from, to, entry.id(), false);
        key.ifPresent(k -> idempotency.record(k, result));

        // 9. Publish after commit — never inside the transaction.
        publisher.publishAfterCommit(entry);
        return result;
    }

    // --- Fixed contract each Transition must declare ---
    protected abstract Set<Status> permittedFrom();
    protected abstract Status targetState(C ctx, T trigger);

    // --- Hooks: all default to the safe, empty behavior ---
    protected GuardResult checkGuard(C ctx, T trigger) { return GuardResult.pass(); }
    protected Optional<String> idempotencyKey(C ctx, T trigger) { return Optional.empty(); }
    protected void onExit(C ctx, T trigger) { }
    protected void onEntry(C ctx, T trigger) { }
    protected Map<String, Object> logMetadata(C ctx, T trigger) { return Map.of(); }
}
```

A concrete Transition is now small enough that its entire behavior fits on one screen, and everything absent from it is guaranteed correct by the template.

```java
@Component
public class CompleteTripTransition extends TransitionTemplate<Trip, CompleteTripTrigger> {

    private final PricingStrategyResolver pricing;
    private final GeoFence geoFence;

    // constructor injection, super(...) elided

    @Override protected Set<Status> permittedFrom() { return Set.of(Status.IN_PROGRESS); }

    @Override protected Status targetState(Trip trip, CompleteTripTrigger t) { return Status.COMPLETED; }

    @Override protected Optional<String> idempotencyKey(Trip trip, CompleteTripTrigger t) {
        // A duplicate "complete" event must not recompute or re-charge the fare.
        return Optional.of("trip:" + trip.id() + ":complete");
    }

    @Override protected GuardResult checkGuard(Trip trip, CompleteTripTrigger t) {
        if (!geoFence.within(t.dropoffLocation(), trip.requestedDropoff(), Meters.of(500))) {
            return GuardResult.fail("DROPOFF_TOO_FAR", "dropoff outside tolerance of requested location");
        }
        return GuardResult.pass();
    }

    @Override protected void onExit(Trip trip, CompleteTripTrigger t) {
        trip.stopMeter(t.occurredAt());          // IN_PROGRESS owned the meter; releasing it belongs to exit
    }

    @Override protected void onEntry(Trip trip, CompleteTripTrigger t) {
        TripSnapshot snapshot = TripSnapshot.from(trip);
        trip.recordFare(pricing.resolve(snapshot).calculateFare(snapshot));
        trip.releaseDriver();
    }

    @Override protected Map<String, Object> logMetadata(Trip trip, CompleteTripTrigger t) {
        return Map.of("distanceKm", trip.distanceKm(),
                      "fareTotal", trip.fare().total().amount(),
                      "strategy", trip.fare().strategyKey());
    }
}
```

`CancelTripTransition` reuses the same skeleton with a different hook profile — note that it is the only Transition needing `permittedFrom` with several source States, and the template handles that with no special casing:

```java
@Component
public class CancelTripTransition extends TransitionTemplate<Trip, CancelTripTrigger> {

    @Override protected Set<Status> permittedFrom() {
        return Set.of(Status.REQUESTED, Status.DRIVER_ASSIGNED);   // never from COMPLETED
    }

    @Override protected Status targetState(Trip trip, CancelTripTrigger t) { return Status.CANCELLED; }

    @Override protected GuardResult checkGuard(Trip trip, CancelTripTrigger t) {
        return cancellationPolicy.evaluate(trip, t.actor());       // policy Strategy, see Chapter 2
    }

    @Override protected void onExit(Trip trip, CancelTripTrigger t) {
        trip.cancelPickupTimer();                                   // the timer armed on entry to DRIVER_ASSIGNED
        driverPool.release(trip.driverId());
    }

    @Override protected void onEntry(Trip trip, CancelTripTrigger t) {
        trip.recordCancellationFee(cancellationPolicy.feeFor(trip, t.actor()));
    }
}
```

### The flattened variant

Where inheritance is unwelcome — and in a Spring codebase with many Transitions it often is — the same guarantees hold with composition. The executor owns the order; each Transition is a plain bean implementing a hook interface.

```java
public interface TransitionDefinition<C extends StatefulContext, T extends Trigger> {
    Set<Status> permittedFrom();
    Status targetState(C ctx, T trigger);
    default GuardResult checkGuard(C ctx, T trigger) { return GuardResult.pass(); }
    default Optional<String> idempotencyKey(C ctx, T trigger) { return Optional.empty(); }
    default void onExit(C ctx, T trigger) { }
    default void onEntry(C ctx, T trigger) { }
    default Map<String, Object> logMetadata(C ctx, T trigger) { return Map.of(); }
}

@Service
public class TransitionExecutor {
    /** Identical eleven steps, now calling into a definition instead of `this`. */
    @Transactional
    public <C extends StatefulContext, T extends Trigger> TransitionResult run(
            C ctx, T trigger, TransitionDefinition<C, T> def) { /* same body */ }
}
```

The choice between these is about codebase ergonomics, not correctness. Both make the order unmodifiable, which is the property being bought.

## Database

The pipeline's steps 7, 8 and the rejection path in step 3 all write to the schema, and the schema should make a bypassed pipeline detectable.

```sql
CREATE TABLE transition_log (
    id              UUID        PRIMARY KEY,
    context_id      UUID        NOT NULL,
    context_type    VARCHAR(32) NOT NULL,
    from_status     VARCHAR(32) NOT NULL,
    to_status       VARCHAR(32),                -- NULL when the attempt was rejected
    trigger_name    VARCHAR(64) NOT NULL,
    outcome         VARCHAR(16) NOT NULL,       -- APPLIED | REJECTED_GUARD | REJECTED_INVALID | REPLAYED
    rejection_code  VARCHAR(64),
    actor_id        VARCHAR(64),
    idempotency_key VARCHAR(128),
    metadata        JSONB       NOT NULL DEFAULT '{}'::jsonb,
    context_version BIGINT      NOT NULL,
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT transition_log_outcome_chk CHECK (
        (outcome = 'APPLIED'  AND to_status IS NOT NULL AND rejection_code IS NULL)
     OR (outcome = 'REPLAYED' AND to_status IS NOT NULL)
     OR (outcome LIKE 'REJECTED%' AND rejection_code IS NOT NULL)
    )
);

CREATE INDEX idx_transition_log_context ON transition_log (context_id, occurred_at);
CREATE UNIQUE INDEX idx_transition_log_idem ON transition_log (idempotency_key)
    WHERE idempotency_key IS NOT NULL AND outcome = 'APPLIED';
```

The partial unique index on `idempotency_key` is the database-level backstop for step 2: even if two nodes pass the in-memory idempotency check concurrently, only one `APPLIED` row can exist.

Detecting Transitions that bypassed the pipeline — the audit query worth having in a dashboard:

```sql
-- Contexts whose current version exceeds the number of logged APPLIED transitions:
-- someone mutated status without going through the template.
SELECT t.id, t.status, t.version, count(l.id) AS logged_transitions
FROM trips t
LEFT JOIN transition_log l
       ON l.context_id = t.id AND l.context_type = 'TRIP' AND l.outcome = 'APPLIED'
GROUP BY t.id, t.status, t.version
HAVING t.version > count(l.id);
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Pipeline ownership | Each Transition writes its own sequence | One `final` skeleton with hooks | Skeleton — drift in step order is the dominant defect class |
| Skeleton mechanism | Abstract base class (Template Method) | Executor + definition interface (composition) | Composition in Spring codebases; both are acceptable, inheritance is not required |
| Hook default | Abstract, must be implemented | Concrete no-op default | No-op defaults, except `targetState` and `permittedFrom` which must be declared |
| Guard failure signalling | Return a result | Throw `GuardFailedException` | Throw at the template boundary, after logging the rejection — the caller needs a typed failure |
| Publish timing | Inside the transaction | After commit, backed by the log row | After commit; a lost publish is recoverable, a phantom publish is not |
| Log writes for rejections | Only log successes | Log rejections too | Log rejections — "why was this refused at 03:14?" is the most common production question |
| Cross-cutting concerns | Extra template steps | Filter chain around `execute` | Filter chain for metrics/tracing; never for Guard, persist, or log |

### Where not to use it

- **A single-Transition system.** One `activate()` method does not need a skeleton.
- **Genuinely heterogeneous steps.** If half the Transitions must not persist (pure in-memory machines like the traffic light's per-second tick) and half must, one template forced over both produces a skeleton full of `if (persistent)`. Split into two templates.
- **Runtime-configurable pipelines.** If the order of steps must be operator-editable, Template Method is the wrong pattern by definition — but wanting that is almost always a design smell in the correctness spine.
- **Where the pipeline is really per-step optional.** Deep hook hierarchies (a template whose hooks are themselves templates) become harder to follow than the duplication they replaced. Two levels is the practical limit.

## Interview Angle

- The high-signal move is naming the pipeline steps in order, unprompted, when asked "how do you apply a transition?" Candidates who say only "check if allowed, then set the status" are describing step 3 and step 5 of eleven.
- Ordering questions are the real probe. Expect "why do exit actions run before the mutation?" and "why publish after commit?" Both answers must be about what breaks otherwise, not about convention.
- Say explicitly that the skeleton method is `final`. The pattern's value is the removal of a capability; a non-final skeleton is a suggestion.
- Logging rejections, not just successful Transitions, is a senior signal — it shows operational experience rather than happy-path design.
- A common wrong answer is putting the publish inside `@Transactional` "for atomicity." Name the phantom-event problem and the Outbox alternative; this is covered fully in [Observer Pattern](../04-observer-pattern/README.md).

## Key Takeaways

- A Transition is eleven steps, not one; Template Method makes the order structural instead of documentary.
- Fixed steps are the ones where a per-Transition difference would be a bug: legality check, mutation, versioned persist, log append, transaction boundary, publish-after-commit.
- Hooks are the ones that legitimately differ: Guard, idempotency key, exit Actions, target State, entry Actions, log metadata — all defaulting to safe no-ops.
- Exit Actions must precede the mutation because they need the source State's data; the idempotency check must precede all Actions or idempotency is only approximate.
- Persist and log in one transaction; publish only after it commits, using the log row as the durable record for retry.
- The composition variant (executor plus definition interface) preserves every guarantee without inheritance and fits Spring better.
