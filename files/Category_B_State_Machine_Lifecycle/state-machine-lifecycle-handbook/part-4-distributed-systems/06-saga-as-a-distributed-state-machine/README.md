# Saga as a Distributed State Machine

> A business process spanning several services is a state machine whose Actions are remote calls and whose backward Transitions are compensations — and the only question worth arguing about is whether anyone holds its State explicitly.

**Depends on:** [Distributed State Ownership](../03-distributed-state-ownership/README.md), [Idempotent Transition Handling](../04-idempotent-transition-handling/README.md), [Event Sourcing for State History](../05-event-sourcing-for-state-history/README.md), [Part I — Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md), [Part II — Action](../../part-2-domain-model/07-action/README.md), [Part III — Event-Driven State Transitions](../../part-3-architecture/04-event-driven-state-transitions/README.md)
**Used by:** [CAP Theorem and Consistency for Stateful Resources](../07-cap-theorem-and-consistency-for-stateful-resources/README.md), [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md), [Out-of-Order and Duplicate Event Handling](../09-out-of-order-and-duplicate-event-handling/README.md)

## Core Idea

A saga is a sequence of local transactions across services, where each step's Action is a remote call and each completed step has a **compensating Transition** that semantically undoes it. There is no distributed rollback, so the state machine must be able to walk backwards deliberately. The critical design decision is whether the saga's State is held explicitly by a coordinator — an orchestrated saga, which is a Context like any other in this book — or left implicit in the collective configuration of the participating services, which is a choreographed saga and reproduces every problem [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md) warns about.

## Concept

### Why a saga is not a transaction

A trip's completion touches four services: the trip service settles the Trip, the pricing service finalizes the fare, the payment service captures the charge, and the driver service credits earnings and marks the driver available. There is no ACID transaction spanning four databases that anyone should be running in 2026 — two-phase commit exists, is supported by very little of the modern stack, holds locks across network round-trips, and blocks indefinitely when the coordinator dies at the wrong moment.

The saga's replacement guarantee is weaker and honest: each step commits locally and irrevocably, and if a later step fails, earlier steps are *compensated* rather than rolled back. Compensation is semantic, not physical:

| Forward step | Compensation | Why it is not a rollback |
|---|---|---|
| Authorize card hold | Void the hold | The authorization appears on the customer's statement briefly |
| Capture payment | Issue refund | A refund is a new financial event, visible in both ledgers |
| Send receipt email | Send correction email | The original cannot be unsent |
| Decrement inventory | Increment inventory | Another buyer may have taken the unit in between |
| Dispense cash | Nothing — reconcile instead | Physical cash cannot be recalled |

The last row is the important one and the reason this chapter is in a state-machine handbook rather than a distributed-transactions one. Some Actions have **no compensation at all**. A dispensed banknote, a launched rocket, a sent SMS, an executed trade. The state machine's structure must place such steps so that they occur only when every compensable step has already succeeded — the **pivot** step, after which the saga can only go forward. Designing the ordering around the pivot is the single highest-leverage decision in a saga, and it is a state-machine question, not a messaging question.

```mermaid
stateDiagram-v2
    [*] --> Started : completeTripRequested
    Started --> FareFinalized : finalizeFare [trip in IN_PROGRESS]
    FareFinalized --> PaymentCaptured : capturePayment [fare > 0 AND card valid]
    PaymentCaptured --> DriverCredited : creditDriver [capture confirmed]
    DriverCredited --> Settled : markTripSettled
    Settled --> [*]

    FareFinalized --> CompensatingFare : fareRejected
    PaymentCaptured --> CompensatingPayment : creditDriverFailed [retries exhausted]
    CompensatingPayment --> CompensatingFare : refundIssued
    CompensatingFare --> Failed : fareReverted
    Failed --> [*]

    note right of PaymentCaptured
        Pivot. Everything before this
        is compensable. Everything after
        must be retried until it succeeds,
        never compensated.
    end note
```

Before the pivot, failure walks backwards. After the pivot, failure walks forwards with retries — because there is nothing left that can be undone cheaply, and giving up would leave the customer charged for a trip that was never settled. A saga with retryable-only steps after the pivot is called *forward-recoverable*, and arranging for that property is what makes a saga operable at 3 a.m.

### Orchestrated saga: the State is a Context

An orchestration coordinator holds a row. That row has a `status`, a `version`, a Transition Log, and Guards — it is a Context, and every mechanism from Part II and the first five chapters of Part IV applies unchanged.

```mermaid
sequenceDiagram
    autonumber
    participant O as TripSettlementSaga<br/>(coordinator)
    participant DB as saga_instance row
    participant PR as Pricing service
    participant PAY as Payment service
    participant DR as Driver service

    O->>DB: INSERT status=STARTED, version=0
    O->>PR: finalizeFare(trip42, key=s7:FARE)
    PR-->>O: fare=184000
    O->>DB: UPDATE status=FARE_FINALIZED WHERE version=0
    O->>PAY: capture(184000, key=s7:CAPTURE)
    PAY-->>O: captured
    O->>DB: UPDATE status=PAYMENT_CAPTURED WHERE version=1
    O->>DR: credit(driver88, key=s7:CREDIT)
    DR--xO: 500, retries exhausted
    O->>DB: UPDATE status=COMPENSATING_PAYMENT WHERE version=2
    O->>PAY: refund(key=s7:REFUND)
    PAY-->>O: refunded
    O->>DB: UPDATE status=COMPENSATING_FARE WHERE version=3
    O->>PR: revertFare(key=s7:REVERT_FARE)
    O->>DB: UPDATE status=FAILED WHERE version=4
```

Notice how little of this is new. Each step is a Transition with a Guard, an Action that is an outbound call, and a durable Status written before the next step begins. Each Action carries a derived idempotency key exactly as [Chapter 4](../04-idempotent-transition-handling/README.md) prescribes, which is what makes the coordinator safe to crash and restart at any point. The saga's State is queryable: "how many settlements are stuck in `PAYMENT_CAPTURED`?" is a `WHERE` clause.

The obligation the coordinator carries is the same one every state machine in this book carries: **persist the Status before firing the Action, not after.** A coordinator that calls the payment service and then records `PAYMENT_CAPTURED` has a crash window in which the money moved and nothing knows. The correct order is to record the *intent* to capture, fire the Action, and record the outcome — which makes the saga table look exactly like the [outbox and recovery](../08-recovery-after-crash-mid-transition/README.md) structures already established.

### Choreographed saga: the State is implicit and nobody has it

In choreography there is no coordinator. Each service reacts to events published by others: pricing emits `FareFinalized`, payment listens and emits `PaymentCaptured`, the driver service listens to that, and so on. The saga's State is the *union* of the participants' local states, held nowhere.

```mermaid
flowchart LR
    T["Trip service<br/>emits TripCompleted"] --> P["Pricing<br/>emits FareFinalized"]
    P --> PAY["Payment<br/>emits PaymentCaptured"]
    PAY --> DR["Driver<br/>emits DriverCredited"]
    DR --> T2["Trip service<br/>marks Settled"]
    PAY -.->|"on failure emits<br/>PaymentFailed"| P2["Pricing must know<br/>to revert"]
    DR -.->|"on failure emits<br/>CreditFailed"| PAY2["Payment must know<br/>to refund"]
    style P2 stroke-dasharray: 5 5
    style PAY2 stroke-dasharray: 5 5
```

This is genuinely attractive for two or three steps. It has no single point of failure, adding a participant requires no change to a coordinator, and each service stays in charge of its own data. For a two-step saga with no compensation, choreography is the right choice and orchestration is overhead.

It degrades badly past that, and the reasons are precisely the ones [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md) sets out and [Explicit vs Implicit Modeling](../../part-3-architecture/03-explicit-vs-implicit-modeling/README.md) generalizes.

**No one can answer "where is this saga?"** The State exists only as a join across four databases nobody is allowed to join. Support engineers reconstruct it by grepping logs across services — which is the operational definition of implicit state.

**The Transition rules are scattered.** "After payment capture, credit the driver" lives in the driver service's event handler. "If crediting fails, refund" lives somewhere else. The state machine exists, but no artifact expresses it, so it cannot be reviewed, diagrammed, or tested as a whole. Every engineer holds a different partial model, and they disagree.

**Compensation becomes a broadcast negotiation.** Each participant must know which of its predecessors to notify and in what order, so each participant encodes knowledge of the others — the coupling choreography was supposed to remove, reappearing as event-handler logic instead of API calls, and now invisible to dependency tooling.

**Cycles and duplicate paths creep in.** With N services each reacting to each other's events, the reachable graph is not obviously acyclic. A retry loop between two participants that each react to the other's failure event is a real production failure mode, and nothing in the design prevents it because there is no design artifact.

**There is no Terminal State.** No participant knows the saga finished; the "end" is the absence of further events. Absence is not observable, so timeouts cannot be attached to the saga, only to individual steps. A saga that stalls between step 2 and step 3 stalls silently forever.

| | Orchestrated | Choreographed |
|---|---|---|
| Saga State | Explicit row, queryable | Implicit union of local states |
| Transition rules | One place, reviewable | Scattered across event handlers |
| "Where is saga 7?" | `SELECT status ...` | Cross-service log archaeology |
| Compensation ordering | Coordinator drives, deterministic | Each participant must know the others |
| Terminal State detection | Explicit | Absence of events — unobservable |
| Stall detection / timeout | One reaper over one table | Per-step only; whole-saga stalls invisible |
| Coupling | Participants coupled to coordinator | Participants coupled to each other's events |
| Adding a step | Change the coordinator | Change two participants |
| Single point of failure | The coordinator (mitigable) | None |
| Testability as a unit | Yes — the machine is an object | No |
| Reasonable at | 3+ steps, any compensation | 2 steps, no compensation |

Position: **orchestrate any saga with three or more steps or any compensation logic.** Choreography's benefit is decoupling; its cost is that the most important object in the process — the process itself — has no representation. In a handbook whose thesis is that explicit state machines beat implicit ones, a choreographed multi-step saga is the canonical counterexample, and the argument against it is not a preference but the book's central claim applied one level up.

The "single point of failure" objection to orchestration is largely a misreading. The coordinator is stateless code over a durable row; N replicas can run it, and ownership of a given saga instance is settled by the [conditional write](../02-optimistic-locking-with-version-columns/README.md) on that row. The coordinator's *database* is a dependency, which is true of every participant too.

### The coordinator must not do the participants' work

The failure mode of orchestration is a coordinator that accretes business logic until it is a distributed monolith: computing the fare itself, deciding refund eligibility, validating the card. The discipline is that the coordinator owns **sequencing, Guards over saga State, and compensation ordering**, and nothing else. Every domain decision is a call to the service that owns that decision.

A useful test: if a step's Action needs data the coordinator does not already hold in its saga row, the coordinator should be asking a service, not querying a database. A coordinator with foreign keys into four services' tables has become the wrong thing.

### Semantic locks and the isolation problem

Sagas have no isolation. Between step 2 and step 3, other transactions see a world where the fare is finalized but payment has not been captured — a state that no single-database transaction would ever expose. Three countermeasures, and one of them is a state machine:

**Semantic lock.** The participant records a pending marker in its own Status — a Trip in `SETTLING` rather than `COMPLETED`, an order line in `RESERVED` rather than `SOLD`. Other operations see the marker and either wait or refuse. This is the standard answer and it is why a saga usually adds intermediate States to *participants*, not just to the coordinator.

**Commutative operations.** Design steps so that ordering does not matter — crediting and debiting a balance commute, so a partially-applied saga leaves a correct if temporary balance.

**Reread value / version check.** A compensation verifies that the value it is reverting is still the one it wrote, using the participant's own `version` column. If an unrelated change intervened, the compensation escalates to a human rather than clobbering.

The semantic lock deserves emphasis because it explains an otherwise puzzling design smell: sagas make participant state machines *bigger*. A Trip that would have gone `IN_PROGRESS → COMPLETED` now goes `IN_PROGRESS → SETTLING → COMPLETED`, with `SETTLING` existing purely so the rest of the system can tell that a saga is in flight. That extra State is not accidental complexity — it is the isolation the saga cannot get from the database, expressed in the vocabulary this book already has.

### Timeouts belong to the coordinator

Every step gets a deadline, and the deadline's expiry is a Trigger like any other. This is the mechanism from [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md) applied to saga steps, and it is the thing choreography cannot do.

```mermaid
stateDiagram-v2
    [*] --> AwaitingCapture : capturePaymentRequested
    AwaitingCapture --> PaymentCaptured : captureConfirmed [key matches]
    AwaitingCapture --> CaptureUncertain : stepDeadlineExpired [no reply within 30s]
    CaptureUncertain --> PaymentCaptured : reconciliationFoundCapture
    CaptureUncertain --> CompensatingFare : reconciliationFoundNoCapture
    CaptureUncertain --> ManualReview : reconciliationInconclusive [3 attempts]
    note right of CaptureUncertain
        A timeout is NOT a failure.
        The Action may have succeeded.
        Query the participant using the
        idempotency key before deciding.
    end note
```

`CaptureUncertain` is the State most implementations omit, and its absence causes the worst saga bugs. A step timeout means *unknown*, not *failed*. Treating it as failed and compensating a capture that actually succeeded refunds money that was correctly taken; treating it as succeeded and moving on credits a driver for a payment that never landed. The only correct response is to ask the participant "what happened to idempotency key `s7:CAPTURE`?" — which is why every participant needs a query endpoint keyed by idempotency key, not just a command endpoint. Designing that endpoint is the operational price of a saga and it is routinely forgotten until the first incident.

## Model / Design

```mermaid
classDiagram
    class SagaInstance {
        <<aggregate root / Context>>
        +UUID id
        +String sagaType
        +UUID businessKey
        +SagaStatus status
        +long version
        +int currentStep
        +Instant stepDeadlineAt
        +Map sagaData
    }
    class SagaStepDefinition {
        <<definition>>
        +String name
        +SagaStatus from
        +SagaStatus onSuccess
        +SagaStatus onFailure
        +boolean pivot
        +Duration timeout
        +Action forward
        +Action compensate
    }
    class SagaDefinition {
        <<definition>>
        +List~SagaStepDefinition~ steps
        +int pivotIndex
        +Optional~SagaStepDefinition~ nextFrom(SagaStatus)
        +List~SagaStepDefinition~ compensationsFor(int completedStep)
    }
    class SagaStepLog {
        <<entity, child>>
        +UUID id
        +UUID sagaId
        +long sequenceNo
        +String stepName
        +String direction
        +String outcome
        +String idempotencyKey
        +Instant occurredAt
    }
    SagaDefinition "1" --> "1..*" SagaStepDefinition : ordered
    SagaInstance ..> SagaDefinition : interpreted by
    SagaInstance "1" --> "0..*" SagaStepLog : appends
```

`SagaInstance` is a Context and `SagaStepLog` is its Transition Log — the same two-entity model as [Part II](../../part-2-domain-model/01-entities-aggregates-relationships/README.md). `SagaDefinition` is shared, not per-instance, for the same reason a Transition rule is. Nothing about a saga requires new domain concepts, which is the strongest argument that orchestration is the natural fit: the vocabulary already covers it.

`direction` on the step log (`FORWARD` / `COMPENSATE`) is what makes the history readable. A saga that went four steps forward and three back has seven log entries, and without a direction marker the sequence is impossible to interpret.

### The step execution loop

```mermaid
flowchart TD
    A["Reaper or event wakes the saga"] --> B["Load SagaInstance FOR UPDATE SKIP LOCKED"]
    B --> C{"status direction?"}
    C -->|forward| D["step = definition.nextFrom(status)"]
    C -->|compensating| E["step = next compensation to run"]
    C -->|terminal| Z["Nothing to do"]
    D --> F["Record intent: status = step.inFlightStatus,<br/>stepDeadlineAt = now + timeout"]
    E --> F
    F --> G["COMMIT, then fire Action<br/>with key sagaId:stepName"]
    G --> H{"outcome?"}
    H -->|success| I["status = step.onSuccess, append log"]
    H -->|failure, before pivot| J["status = COMPENSATING_*"]
    H -->|failure, after pivot| K["Retry with backoff;<br/>never compensate past the pivot"]
    H -->|timeout| L["status = *_UNCERTAIN →<br/>query participant by key"]
    I --> M{"more steps?"}
    M -->|yes| A
    M -->|no| N["status = COMPLETED (Terminal)"]
```

The `F → G` ordering is the whole crash-safety argument: intent is durable before the Action fires, so recovery always knows what might be in flight.

## Code

The definition, expressed as data so the machine can be diagrammed and tested:

```java
package com.handbook.statemachine.saga;

public record SagaStepDefinition(
        String name,
        SagaStatus inFlight,
        SagaStatus onSuccess,
        boolean pivot,
        Duration timeout,
        ForwardAction forward,
        CompensateAction compensate) {

    public SagaStepDefinition {
        if (!pivot && compensate == null) {
            throw new IllegalArgumentException(
                    "non-pivot step " + name + " must define a compensation");
        }
    }
}
```

The constructor invariant is deliberate: a step before the pivot without a compensation is a design error, and failing at startup is better than discovering it during an incident.

```java
@Component
public class TripSettlementSaga implements SagaDefinition {

    private final List<SagaStepDefinition> steps;

    TripSettlementSaga(PricingClient pricing, PaymentClient payments, DriverClient drivers,
                       TripClient trips) {
        this.steps = List.of(
            new SagaStepDefinition("FINALIZE_FARE",
                SagaStatus.FINALIZING_FARE, SagaStatus.FARE_FINALIZED, false,
                Duration.ofSeconds(10),
                (saga, key) -> pricing.finalizeFare(saga.businessKey(), key),
                (saga, key) -> pricing.revertFare(saga.businessKey(), key)),

            new SagaStepDefinition("CAPTURE_PAYMENT",
                SagaStatus.CAPTURING_PAYMENT, SagaStatus.PAYMENT_CAPTURED, false,
                Duration.ofSeconds(30),
                (saga, key) -> payments.capture(saga.longData("fareMinorUnits"), key),
                (saga, key) -> payments.refund(saga.stringData("captureId"), key)),

            // Pivot: crediting the driver is irreversible in the ledger, so from here
            // the saga is forward-only and every later step must be retried, not undone.
            new SagaStepDefinition("CREDIT_DRIVER",
                SagaStatus.CREDITING_DRIVER, SagaStatus.DRIVER_CREDITED, true,
                Duration.ofSeconds(30),
                (saga, key) -> drivers.credit(saga.uuidData("driverId"), key),
                null),

            new SagaStepDefinition("MARK_SETTLED",
                SagaStatus.SETTLING_TRIP, SagaStatus.COMPLETED, true,
                Duration.ofSeconds(10),
                (saga, key) -> trips.markSettled(saga.businessKey(), key),
                null));
    }
    // ...
}
```

The coordinator. Two transactions per step — record intent, then record outcome — with the Action strictly between them:

```java
@Service
@RequiredArgsConstructor
public class SagaCoordinator {

    private final SagaInstanceRepository sagas;
    private final SagaStepLogRepository stepLog;
    private final Map<String, SagaDefinition> definitions;
    private final Clock clock;

    /** One step per invocation. Called by the reaper and by inbound step replies. */
    public void advance(UUID sagaId) {
        SagaInstance saga = sagas.findById(sagaId)
                .orElseThrow(() -> new ContextNotFoundException(sagaId));
        SagaDefinition def = definitions.get(saga.sagaType());

        if (saga.status().isTerminal()) return;

        if (saga.status().isCompensating()) {
            compensateNext(saga, def);
        } else {
            forwardNext(saga, def);
        }
    }

    private void forwardNext(SagaInstance saga, SagaDefinition def) {
        SagaStepDefinition step = def.nextFrom(saga.status())
                .orElseThrow(() -> new InvalidTransitionException(saga.status(), "advance"));

        // Transaction 1: durable intent. Conditional on version — only one coordinator wins.
        if (!recordIntent(saga, step)) return;

        String key = saga.id() + ":" + step.name();
        try {
            StepOutcome outcome = step.forward().execute(saga, key);
            recordSuccess(saga, step, outcome);
        } catch (ParticipantRejectedException e) {
            // Deterministic business rejection — no point retrying.
            beginCompensationOrFailForward(saga, def, step, e.getMessage());
        } catch (ParticipantTimeoutException e) {
            // Unknown outcome. Do NOT compensate. Let the reaper reconcile by key.
            markUncertain(saga, step, key);
        }
    }

    @Transactional
    boolean recordIntent(SagaInstance saga, SagaStepDefinition step) {
        int rows = sagas.claim(saga.id(), saga.status(), step.inFlight(), saga.version(),
                clock.instant().plus(step.timeout()));
        if (rows == 0) {
            return false;   // another coordinator replica is driving this saga
        }
        stepLog.append(saga.id(), step.name(), Direction.FORWARD, Outcome.STARTED,
                saga.id() + ":" + step.name(), clock.instant());
        return true;
    }

    @Transactional
    void beginCompensationOrFailForward(SagaInstance saga, SagaDefinition def,
                                        SagaStepDefinition failed, String reason) {
        if (def.isPastPivot(failed)) {
            // Forward-recoverable region: retry forever with backoff, escalate to humans.
            sagas.scheduleRetry(saga.id(), failed.inFlight(), backoff(saga.attempts()), reason);
            return;
        }
        sagas.beginCompensation(saga.id(), saga.version(), reason);
    }
    // ...
}
```

Compensation, driven in reverse order with each compensation independently idempotent:

```java
    private void compensateNext(SagaInstance saga, SagaDefinition def) {
        List<SagaStepDefinition> remaining = def.compensationsFor(saga.currentStep());
        if (remaining.isEmpty()) {
            sagas.markFailed(saga.id(), saga.version());
            return;
        }
        SagaStepDefinition step = remaining.getFirst();
        String key = saga.id() + ":COMPENSATE:" + step.name();

        if (!recordCompensationIntent(saga, step)) return;
        try {
            step.compensate().execute(saga, key);
            recordCompensationDone(saga, step);
        } catch (ParticipantTimeoutException | ParticipantUnavailableException e) {
            // Compensations must eventually succeed. Retry indefinitely with backoff;
            // after N attempts raise an operator alert — never abandon a compensation.
            sagas.scheduleCompensationRetry(saga.id(), backoff(saga.attempts()), e.getMessage());
        }
    }
```

The asymmetry between forward steps and compensations is deliberate and worth stating: a forward step may give up and compensate; a compensation may never give up, because there is nothing behind it. A saga stuck compensating is an operational problem to be escalated, not a state to be abandoned.

Reconciling an uncertain step, which requires the participant's query-by-key endpoint:

```java
@Component
@RequiredArgsConstructor
class UncertainStepReconciler {

    private final SagaInstanceRepository sagas;
    private final Map<String, ParticipantQuery> queries;
    private final SagaCoordinator coordinator;

    @Scheduled(fixedDelay = 15_000)
    void reconcile() {
        for (SagaInstance saga : sagas.findUncertainPastDeadline(50)) {
            String key = saga.id() + ":" + saga.currentStepName();
            ParticipantQuery query = queries.get(saga.currentStepName());

            switch (query.outcomeOf(key)) {
                case APPLIED    -> coordinator.confirmStepSucceeded(saga.id(), key);
                case NOT_FOUND  -> coordinator.confirmStepNeverApplied(saga.id(), key);
                case IN_FLIGHT  -> sagas.extendDeadline(saga.id(), Duration.ofSeconds(30));
                case UNKNOWN    -> sagas.escalateToManualReview(saga.id(), key);
            }
        }
    }
}
```

## Database

```sql
CREATE TABLE saga_instance (
    id                UUID PRIMARY KEY,
    saga_type         VARCHAR(64)  NOT NULL,
    business_key      UUID         NOT NULL,          -- e.g. the trip id
    status            VARCHAR(40)  NOT NULL,
    version           BIGINT       NOT NULL DEFAULT 0,
    current_step      INT          NOT NULL DEFAULT 0,
    direction         VARCHAR(12)  NOT NULL DEFAULT 'FORWARD',
    attempts          INT          NOT NULL DEFAULT 0,
    saga_data         JSONB        NOT NULL DEFAULT '{}'::jsonb,
    step_deadline_at  TIMESTAMPTZ,
    next_attempt_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    failure_reason    TEXT,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT saga_direction_valid CHECK (direction IN ('FORWARD','COMPENSATE')),
    -- One live saga of a given type per business entity: prevents double settlement.
    CONSTRAINT saga_one_live_per_key EXCLUDE USING btree (saga_type WITH =, business_key WITH =)
        WHERE (status NOT IN ('COMPLETED','FAILED'))
);

CREATE TABLE saga_step_log (
    id              UUID PRIMARY KEY,
    saga_id         UUID         NOT NULL REFERENCES saga_instance(id),
    sequence_no     BIGINT       NOT NULL,
    step_name       VARCHAR(64)  NOT NULL,
    direction       VARCHAR(12)  NOT NULL,
    outcome         VARCHAR(16)  NOT NULL,      -- STARTED | SUCCEEDED | REJECTED | UNCERTAIN
    idempotency_key VARCHAR(256) NOT NULL,
    detail          JSONB        NOT NULL DEFAULT '{}'::jsonb,
    occurred_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT saga_step_seq_unique UNIQUE (saga_id, sequence_no)
);

-- The reaper's only query: sagas due for work or past their step deadline.
CREATE INDEX idx_saga_due ON saga_instance (next_attempt_at)
    WHERE status NOT IN ('COMPLETED','FAILED');
CREATE INDEX idx_saga_deadline ON saga_instance (step_deadline_at)
    WHERE step_deadline_at IS NOT NULL AND status NOT IN ('COMPLETED','FAILED');
```

The `EXCLUDE` constraint is the schema-level defence against the most expensive saga bug: two concurrent settlement sagas for one trip, each capturing payment. It is the database refusing to allow the situation rather than the application remembering to check.

The reaper claim, using `SKIP LOCKED` so replicas partition the work:

```sql
UPDATE saga_instance
   SET next_attempt_at = now() + interval '60 seconds', attempts = attempts + 1
 WHERE id IN (
       SELECT id FROM saga_instance
        WHERE status NOT IN ('COMPLETED','FAILED')
          AND (next_attempt_at <= now()
               OR (step_deadline_at IS NOT NULL AND step_deadline_at < now()))
        ORDER BY next_attempt_at
          FOR UPDATE SKIP LOCKED
        LIMIT 50)
RETURNING id, saga_type, status, version, current_step, direction, saga_data;
```

Operational visibility — the query choreography cannot produce:

```sql
-- Where are sagas piling up, and how long have they been stuck?
SELECT saga_type, status, direction,
       count(*)                        AS instances,
       max(now() - updated_at)         AS longest_stuck,
       count(*) FILTER (WHERE step_deadline_at < now()) AS past_deadline
  FROM saga_instance
 WHERE status NOT IN ('COMPLETED','FAILED')
 GROUP BY 1, 2, 3
 ORDER BY longest_stuck DESC;
```

```sql
-- Sagas that failed after the pivot: these always require a human.
SELECT s.id, s.business_key, s.status, s.failure_reason, s.attempts, s.updated_at
  FROM saga_instance s
 WHERE s.direction = 'FORWARD'
   AND s.status LIKE '%UNCERTAIN%' OR s.attempts > 10
 ORDER BY s.updated_at;
```

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Coordination style | Orchestrated vs choreographed | Orchestrated for 3+ steps or any compensation; choreographed only for 2-step, compensation-free flows |
| Where saga State lives | Coordinator row vs participants' collective state | Explicit row. Implicit saga state is the book's central anti-pattern one level up |
| Step ordering | Arbitrary vs pivot-last-compensable | Put all compensable steps before the pivot; make everything after it retry-only |
| Non-compensable step position | Anywhere vs at/after the pivot | At the pivot or later, always. A non-compensable step in the middle makes the saga unsound |
| Intent recording | Before the Action vs after | Before, in its own committed transaction. Otherwise crash recovery cannot know what is in flight |
| Step timeout meaning | Failure vs unknown | Unknown. Query the participant by idempotency key; never compensate on a timeout alone |
| Participant API | Command endpoints only vs command + query-by-key | Both. The query endpoint is what makes uncertainty resolvable |
| Compensation give-up policy | Abandon after N vs retry forever + escalate | Retry forever with backoff and alert. A compensation has nothing behind it |
| Isolation | Ignore vs semantic lock | Semantic lock — add an intermediate State to the participant (`SETTLING`) so others can see the saga in flight |
| Duplicate saga prevention | Application check vs DB constraint | `EXCLUDE` constraint on `(saga_type, business_key)` for live instances |
| Build vs adopt | Hand-rolled vs Temporal / Step Functions / Camunda | Hand-roll for one or two sagas; adopt an engine once several exist, timers get complex, or history queries become a product need |
| Coordinator scope | Sequencing only vs business decisions | Sequencing, saga-State Guards, and compensation ordering only. Domain decisions stay in participants |

On buying versus building: a workflow engine (Temporal, AWS Step Functions, Camunda) is an orchestrated-saga coordinator with durable timers, replay, and history already solved. The hand-rolled version in this chapter is roughly 400 lines plus a reaper plus retention plus a history viewer, and every one of those is a maintenance surface. Building it once teaches the model, which is why it is shown here; running five of them is a reason to adopt an engine.

## Interview Angle

- "Orchestration or choreography?" is a trap if answered as a preference. The strong answer picks orchestration for multi-step sagas and justifies it as *making the process an explicit object*, then names the specific cost of implicit state: nobody can answer where a given saga is.
- The pivot concept is the highest-signal idea here. Ask what happens when a step cannot be compensated — a dispensed banknote, a sent SMS. Candidates who reorder the saga so that step is last are thinking structurally.
- "The payment service timed out — do you compensate?" No. A timeout is unknown, not failed. Compensating a successful capture refunds correctly-taken money. This requires a participant query endpoint keyed by idempotency key, and most candidates have not considered that participants need one.
- Ask about isolation. Sagas expose intermediate states no ACID transaction would; the semantic lock — an extra participant State like `SETTLING` — is the expected answer, and it connects the saga back to ordinary state-machine design.
- A candidate who calls the coordinator a single point of failure without noticing it is stateless code over a durable row has not thought about how it actually deploys.
- Good closing probe: "how do you know a saga is stuck?" One indexed query over one table for orchestration; unanswerable for choreography, because the absence of an event is not observable.

## Key Takeaways

- A saga is a state machine whose Actions are remote calls and whose backward Transitions are semantic compensations. There is no distributed rollback, so walking backwards must be designed, not assumed.
- Some Actions cannot be compensated. Order the saga so every compensable step precedes the pivot, and make everything after the pivot forward-recoverable by retry.
- Orchestration makes the saga's State an explicit Context with a `status`, a `version`, and a Transition Log — all of Part II and Part IV applies unchanged. Choreography leaves that State implicit across services, which is this book's central anti-pattern applied to a process.
- Choreography is defensible only for two-step, compensation-free flows. Past that, the Transition rules scatter, compensation ordering becomes mutual coupling, and no Terminal State is observable.
- Record intent durably before firing an Action, in its own committed transaction. Recovery can only reason about steps it knows might be in flight.
- A step timeout means unknown, not failed. Resolve it by querying the participant with the step's idempotency key — which means every participant needs a query-by-key endpoint.
- Forward steps may give up and compensate; compensations may never give up. Retry them indefinitely with backoff and escalate to a human.
- Sagas have no isolation, so participants acquire semantic locks by adding intermediate States (`SETTLING`, `RESERVED`) that let the rest of the system see a saga in flight.
- Next: [CAP Theorem and Consistency for Stateful Resources](../07-cap-theorem-and-consistency-for-stateful-resources/README.md) examines what consistency model the coordinator's own Context actually requires.

## Further Reading

- Hector Garcia-Molina and Kenneth Salem, "Sagas" (SIGMOD 1987) — the original paper; the compensation and pivot concepts are already there.
- Chris Richardson, *Microservices Patterns*, Chapter 4 — the clearest modern treatment of orchestration versus choreography, semantic locks, and countermeasures for lost isolation.
- Caitie McCaffrey, "Applying the Saga Pattern" (GOTO 2015) — hard-won operational lessons, especially on uncertain steps and reconciliation.
- Temporal and AWS Step Functions documentation — read as reference implementations of a durable orchestrated saga coordinator, particularly their handling of timers and replay determinism.
