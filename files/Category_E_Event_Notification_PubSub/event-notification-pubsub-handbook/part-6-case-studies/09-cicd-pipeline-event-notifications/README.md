# CI/CD Pipeline Event Notifications

> A pipeline run emits a dozen stage-transition Events from a dozen different agents, and every Subscriber — Slack, email, the commit status check on the pull request — must end up showing the same final truth even when Events arrive out of order or twice.

**Depends on:** [Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md), [Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), [State Machines](../../part-2-domain-model/12-state-machines/README.md), [Subscription](../../part-2-domain-model/04-subscription/README.md), [Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md), [Retries, Backoff, and Dead Letter Queues](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), [Webhook Delivery System](../03-webhook-delivery-system/README.md)
**Used by:** [Generic Notification Engine](../12-generic-notification-engine/README.md)

## Core Idea

CI/CD notification is a state-projection problem wearing an Event-delivery costume. The Events are stage transitions; the Subscribers are not passive readers but *projections* — a Slack message, a GitHub check run, a PagerDuty incident — each of which must converge to the pipeline run's true terminal state. Because build agents are independent machines that retry, crash, and disagree about the time, the design rests on two mechanisms: a per-run monotonic sequence for Ordering, and a monotonic state guard that makes every projection update idempotent and reorder-safe.

## Concept

### Requirements

| # | Requirement |
|---|---|
| F1 | Each stage of a pipeline run emits Events on transition: `QUEUED`, `RUNNING`, `SUCCEEDED`, `FAILED`, `CANCELLED`, `SKIPPED` |
| F2 | The run's aggregate status is derived from its stages, not reported independently |
| F3 | Subscriptions are filtered: a Slack channel may want only terminal Events on `main`, PagerDuty only `FAILED` on `main` |
| F4 | Ordering is guaranteed per pipeline run — no Subscriber ever observes `RUNNING` after `SUCCEEDED` |
| F5 | The commit status check on a pull request is updated idempotently; a retried stage produces one final status, not two |
| F6 | A Slack notification for a run updates in place rather than posting a message per transition |
| F7 | A failed Delivery retries with backoff and lands in a DLQ, with operator replay |
| F8 | The full Event timeline for a run is queryable for debugging "why did nobody get notified?" |

Non-functional: 5 000 pipeline runs/minute at peak with an average of 8 stages and 3 transitions each (~2 000 Events/s), terminal Notification visible in Slack within 5 seconds of the transition, status check convergence guaranteed within the retry budget, 90-day Event retention for audit.

### Why ordering is the central problem here

A single run's stages execute on different agents. Each agent posts its own transitions. Wall-clock timestamps from those agents are not comparable — the drift discussion in [Clock Drift and Event Ordering](../../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md) applies directly, and a few hundred milliseconds of skew is enough to invert two adjacent transitions.

Ordering must therefore be established at the ingestion boundary, not inferred downstream:

```mermaid
flowchart LR
    A1["Agent A: build<br/>clock +300ms"] --> ING[Ingestion API]
    A2["Agent B: test<br/>clock -150ms"] --> ING
    A3["Agent C: deploy<br/>clock +40ms"] --> ING
    ING --> SEQ["Assign run_seq<br/>monotonic per run_id"]
    SEQ --> OB[(Outbox)]
    OB --> BUS[(Topic: cicd.stage_events<br/>partition key = run_id)]
    BUS --> PROJ[Projection workers]
```

Two decisions do all the work. The ingestion service assigns `run_seq` — a gap-free counter per `run_id` — inside the same transaction that records the transition, so the sequence reflects arrival order at a single authority. And the Topic is partitioned by `run_id`, so every Event for one run lands on one partition and is delivered in `run_seq` order to each consumer group. Ordering across runs is neither guaranteed nor wanted; that is what makes the system horizontally scalable.

Partitioning by `run_id` rather than by repository is deliberate. Repository partitioning would serialize a monorepo's thousands of concurrent runs behind one partition; run partitioning matches the exact granularity of the Ordering requirement, which is the general rule from [Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md): partition at the finest scope that satisfies the requirement, never coarser.

### Architecture

```mermaid
flowchart TD
    AGENTS[Build agents] -->|POST stage event<br/>Idempotency-Key| ING[Ingestion service]
    ING --> PG[(pipeline_runs<br/>stage_executions<br/>stage_events)]
    ING --> OB[(outbox)]
    OB --> BUS[(Topic cicd.stage_events)]
    BUS --> AGG["Consumer group: run-aggregator<br/>derives run status"]
    BUS --> ROUTE["Consumer group: notification-router<br/>evaluates Subscriptions"]
    AGG --> BUS
    ROUTE --> QS[Queue: slack]
    ROUTE --> QE[Queue: email]
    ROUTE --> QC[Queue: status-check]
    ROUTE --> QP[Queue: pagerduty]
    QS --> WS[Slack worker]
    QE --> WE[Email worker]
    QC --> WC[Status-check worker]
    QP --> WP[PagerDuty worker]
    WS -.->|exhausted| DLQ[(dead_letters)]
    WC -.->|exhausted| DLQ
```

One queue per Channel, as established in [Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md), because the failure characteristics differ wildly: GitHub's status API rate-limits, Slack's API returns `429` with a `Retry-After`, SMTP times out. Sharing one queue means a GitHub outage delays every Slack Notification.

The run-aggregator publishing back onto the bus is worth noting: `run_status_changed` is a derived Event, and treating it as a first-class Event rather than a side effect means Subscribers can subscribe to run-level terminal states without reimplementing the derivation.

### Deriving run status from stages

The aggregate is a pure function of the stage set, which is what makes it recomputable and therefore self-healing:

```mermaid
stateDiagram-v2
    [*] --> QUEUED
    QUEUED --> RUNNING : any stage RUNNING
    RUNNING --> RUNNING : stage SUCCEEDED, others pending
    RUNNING --> SUCCEEDED : all stages terminal and none FAILED
    RUNNING --> FAILED : any required stage FAILED
    RUNNING --> CANCELLED : cancellation requested
    FAILED --> RUNNING : stage retried
    SUCCEEDED --> [*]
    CANCELLED --> [*]
    FAILED --> [*] : retry budget exhausted
```

`FAILED → RUNNING` is the transition that breaks naive designs. A retried stage legitimately moves the run backwards out of a terminal state, so run status cannot use a simple monotonic rank guard — it must be recomputed from the stage set under a row lock on the run. Per-stage status *is* monotonic within one attempt, and that is where the rank guard belongs.

### Idempotent, reorder-safe projections

Every outbound projection uses the same guard: apply only if this Event is newer than what the projection already reflects.

```
apply if event.run_seq > projection.last_applied_seq
```

That single predicate handles three separate hazards at once. A duplicate Delivery has an equal `run_seq` and is discarded. A reordered late Delivery has a lower `run_seq` and is discarded. A genuine new transition has a higher `run_seq` and is applied. This is the version-guarded update from [Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), and it removes the need for a dedup table on the projection path entirely.

For the external status check there is a second layer, because the side effect lives at GitHub. The status check is keyed by `(commit_sha, context)` where context is a stable string like `ci/build`. GitHub's API is `POST` but semantically an upsert on that key, so re-sending the same terminal state is harmless. The worker stores the returned check-run id in `external_status_refs`, which turns a retried stage's update into a `PATCH` on the existing check rather than a second check appearing on the pull request — the visible symptom of getting this wrong.

Slack works the same way with a different key: the first Notification for a run posts a message and stores the returned `ts` (message timestamp); every subsequent transition calls `chat.update` on that `ts`. One run, one Slack message that evolves — which is both the product requirement and the idempotency mechanism, since updating to the same content twice is a no-op.

### Subscription filtering

A Subscription here is a filtered registration, not a bare Topic binding. The filter is evaluated by the router before any Channel work happens, because evaluating it downstream means N Channel workers each doing the same predicate.

| Subscriber | Filter | Rationale |
|---|---|---|
| Slack `#builds` | `repo = 'api' AND event_type IN (run_started, run_terminal)` | Humans want start and end, not every stage |
| Slack `#oncall` | `branch = 'main' AND status = 'FAILED'` | Noise floor must stay at zero |
| Status check | `event_type = stage_status_changed` | Every stage transition maps to a check |
| PagerDuty | `branch = 'main' AND status = 'FAILED' AND stage.required = true` | Optional stage failures must not page |
| Email digest | `actor = run.triggered_by AND status = 'FAILED'` | Only the author of the change |

Filters are stored as structured predicates over a fixed attribute set (`repo`, `branch`, `event_type`, `status`, `stage_name`, `required`, `actor`), not as arbitrary expressions. A fixed attribute set is indexable, statically validatable at Subscription-creation time, and cannot execute arbitrary code — the design position argued in [Subscription](../../part-2-domain-model/04-subscription/README.md).

### Happy path

```mermaid
sequenceDiagram
    participant AG as Build agent
    participant ING as Ingestion service
    participant OB as Outbox publisher
    participant BUS as Topic cicd.stage_events
    participant RT as Notification router
    participant SW as Slack worker
    participant GW as Status-check worker

    AG->>ING: POST /runs/R7/stages/build/events {status: SUCCEEDED}<br/>Idempotency-Key: R7-build-a1-succeeded
    ING->>ING: BEGIN; lock run R7
    ING->>ING: guard: rank(SUCCEEDED) > rank(stored RUNNING) - ok
    ING->>ING: run_seq = 4; update stage_executions; insert stage_events; insert outbox
    ING->>ING: recompute run status from stage set -> RUNNING
    ING-->>AG: 202 Accepted {runSeq: 4}
    OB->>BUS: publish stage_status_changed (key = R7)
    BUS->>RT: deliver in run_seq order
    RT->>RT: match Subscriptions (2 matched)
    RT->>SW: enqueue slack delivery
    RT->>GW: enqueue status-check delivery
    SW->>SW: load slack_ts for R7 -> found
    SW->>SW: chat.update(ts) "build passed, test running"
    GW->>GW: load check_run_id for (sha, ci/build) -> found
    GW->>GW: PATCH check run -> conclusion success
```

The Acknowledgment to the agent is `202` with the assigned `run_seq`, not `200` with a Notification result. The agent's contract is "the transition is durably recorded," and coupling the agent's build step to Slack availability would be a serious design error — a Slack outage must never fail a build.

### Failure paths

The most instructive failure is the late Event, because it looks like data loss and is actually correct behaviour:

```mermaid
sequenceDiagram
    participant BUS as Topic
    participant W as Status-check worker
    participant P as external_status_refs
    participant GH as GitHub API

    Note over BUS: run_seq=7 (SUCCEEDED) delivered and applied
    BUS->>W: stage_status_changed run_seq=7 SUCCEEDED
    W->>P: UPDATE ... WHERE last_applied_seq < 7
    P-->>W: 1 row
    W->>GH: PATCH check run -> success
    Note over BUS: retry of run_seq=6 (RUNNING) arrives late
    BUS->>W: stage_status_changed run_seq=6 RUNNING
    W->>P: UPDATE ... WHERE last_applied_seq < 6
    P-->>W: 0 rows - already at 7
    W->>W: log out_of_order_discarded, ack
    Note over GH: check stays green - no flap back to in-progress
```

Zero rows updated is the success signal, not an error. Without this guard the pull request's check would flap from green back to in-progress and stay there, blocking a merge — the exact production incident this design exists to prevent.

The rest of the failure catalogue:

- **Stage retried after run reached `FAILED`.** The stage gets a new `attempt_no`, its rank guard resets within that attempt, and the run status is recomputed under lock. The Slack message updates in place; the check run is patched back to in-progress and then to its new conclusion. Only one check ever exists because the key is `(sha, context)`, not `(sha, context, attempt)`.
- **Slack returns `429`.** The worker honours `Retry-After` and re-enqueues with jitter. Slack rate limits are per-channel, so the queue is keyed by channel to avoid one busy channel starving others, and a [circuit breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md) stops hammering during a Slack incident.
- **GitHub status API returns `422 no commit found`.** This is permanent — a force-push removed the commit. Permanent failures must not consume the retry budget; they go straight to the DLQ classified as `PERMANENT`, per the taxonomy in [Retries, Backoff, and DLQ](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md).
- **Agent crashes mid-stage.** No terminal Event ever arrives. A reaper marks stages exceeding their timeout as `FAILED` with reason `agent_lost` and emits the Event itself — the system must not depend on a dead agent to report its own death.
- **Duplicate submission from an agent retry.** The `Idempotency-Key` on the ingestion API is `(run_id, stage, attempt_no, status)`, which is deterministic from the agent's own state and therefore identical across its retries. The second call returns the original `run_seq` with `200` rather than allocating a new sequence.
- **Router lag during a monorepo-wide rebuild.** Lag is per-partition and runs are independent, so lag is absorbed by adding consumers up to the partition count. Notifications are late, never wrong — an acceptable degradation, whereas dropping Events would not be.

### APIs

| Endpoint | Behaviour |
|---|---|
| `POST /v1/runs` | Creates a run; returns `runId`. Body carries `repo`, `branch`, `commitSha`, `triggeredBy`, stage plan |
| `POST /v1/runs/{runId}/stages/{stage}/events` | Records a transition. Requires `Idempotency-Key`. `202` with `runSeq`; `200` with the original `runSeq` on replay; `409` on an illegal transition |
| `GET /v1/runs/{runId}/timeline` | Ordered Event list with `runSeq`, plus per-Subscription Delivery outcome — the debugging endpoint |
| `POST /v1/subscriptions` | Creates a filtered Subscription; `400` if the filter references an unknown attribute |
| `GET /v1/runs/{runId}/deliveries?status=FAILED` | Per-Delivery attempt history with response codes |
| `POST /v1/dead-letters/{id}/replay` | Operator replay; re-enters the Channel queue with the original `runSeq`, so the guard still protects against stale application |

The `409` on an illegal transition matters: `SUCCEEDED → RUNNING` within the same attempt is a bug in the agent, and silently accepting it would corrupt every projection. Rejecting it loudly at the boundary is how the invariant is kept in one place.

## Model / Design

```mermaid
classDiagram
    class PipelineRun {
        +UUID id
        +String repo
        +String branch
        +String commitSha
        +UUID triggeredBy
        +RunStatus status
        +long lastSeq
        +recomputeStatus(List~StageExecution~) RunStatus
    }
    class StageExecution {
        +UUID id
        +UUID runId
        +String stageName
        +int attemptNo
        +StageStatus status
        +boolean required
        +int statusRank
    }
    class StageEvent {
        +UUID eventId
        +UUID runId
        +long runSeq
        +String stageName
        +int attemptNo
        +StageStatus status
        +Instant recordedAt
    }
    class NotificationSubscription {
        +UUID id
        +String channel
        +String target
        +FilterPredicate filter
        +boolean active
        +matches(StageEvent, PipelineRun) boolean
    }
    class ProjectionRef {
        +UUID runId
        +String channel
        +String externalId
        +long lastAppliedSeq
    }
    class ChannelSender {
        <<interface>>
        +apply(ProjectionCommand) SendResult
    }
    class SlackSender
    class StatusCheckSender
    class EmailSender
    class PagerDutySender
    PipelineRun "1" --> "many" StageExecution
    PipelineRun "1" --> "many" StageEvent
    NotificationSubscription --> StageEvent : filters
    ChannelSender <|.. SlackSender
    ChannelSender <|.. StatusCheckSender
    ChannelSender <|.. EmailSender
    ChannelSender <|.. PagerDutySender
    ChannelSender --> ProjectionRef : reads/writes
```

The `ChannelSender` hierarchy is the [Strategy pattern](../../part-5-design-patterns/04-strategy-pattern/README.md) with a [Factory](../../part-5-design-patterns/05-factory-pattern/README.md) selecting by Channel — but with a CI-specific twist: senders are *upserting projections* rather than fire-and-forget senders, so the interface takes a `ProjectionCommand` carrying `runSeq` and returns an external id to persist.

Concurrency: parallel stages within one run write concurrently, so the ingestion transaction takes `SELECT ... FOR UPDATE` on the run row. That serializes `run_seq` allocation and run-status recomputation per run, with no contention across runs — the lock scope exactly matches the Ordering scope. Sequence allocation cannot be an optimistic counter, because a gap in `run_seq` would make the timeline endpoint unable to distinguish "lost Event" from "skipped number."

## Code

```java
package com.handbook.events.cicd;

@Service
public class StageEventIngestionService {

    private final PipelineRunRepository runs;
    private final StageExecutionRepository stages;
    private final StageEventRepository events;
    private final OutboxRepository outbox;

    @Transactional
    public IngestResult record(UUID runId, String stage, StageTransition transition, String idempotencyKey) {
        Optional<StageEvent> replay = events.findByIdempotencyKey(idempotencyKey);
        if (replay.isPresent()) {
            return IngestResult.replayed(replay.get().runSeq());     // agent retry
        }

        PipelineRun run = runs.lockById(runId)                        // SELECT ... FOR UPDATE
                .orElseThrow(() -> new SubscriptionNotFoundException("run " + runId));
        StageExecution execution = stages.lockByRunAndStage(runId, stage, transition.attemptNo());

        if (!execution.status().canTransitionTo(transition.status())) {
            throw new IllegalTransitionException(execution.status(), transition.status());
        }

        long runSeq = run.nextSeq();                                  // gap-free, per run
        execution.applyStatus(transition.status());
        StageEvent event = StageEvent.of(runId, runSeq, stage, transition, idempotencyKey);
        events.save(event);

        RunStatus derived = run.recomputeStatus(stages.findByRunId(runId));
        outbox.append(event.toEnvelope(runId));                       // partition key = runId
        if (derived != run.status()) {
            run.setStatus(derived);
            outbox.append(RunStatusChanged.of(run, run.nextSeq()).toEnvelope(runId));
        }
        return IngestResult.accepted(runSeq);
    }
}
```

The reorder-safe projection, which is the heart of the chapter:

```java
public abstract class ProjectionSender implements ChannelSender {

    protected final ProjectionRefRepository refs;

    @Override
    public final SendResult apply(ProjectionCommand command) {
        // Guarded claim: 0 rows means this Event is a duplicate or arrived late.
        boolean fresh = refs.advanceIfNewer(command.runId(), channel(), command.runSeq());
        if (!fresh) {
            return SendResult.skipped(SkipReason.OUT_OF_ORDER_OR_DUPLICATE);
        }
        Optional<String> externalId = refs.externalId(command.runId(), channel());
        try {
            String id = externalId.isPresent()
                    ? update(externalId.get(), command)     // in-place update
                    : create(command);                      // first Notification for this run
            refs.rememberExternalId(command.runId(), channel(), id);
            return SendResult.delivered(id);
        } catch (TransientDeliveryException e) {
            refs.rollbackSeq(command.runId(), channel(), command.runSeq());
            throw e;                                        // let the retry policy handle it
        }
    }

    protected abstract String create(ProjectionCommand command);
    protected abstract String update(String externalId, ProjectionCommand command);
    protected abstract String channel();
}
```

This is the [Template Method pattern](../../part-5-design-patterns/06-template-method-pattern/README.md): the guard, the create-or-update decision, and the sequence rollback on transient failure are fixed; only `create` and `update` vary per Channel. `rollbackSeq` is essential — advancing the sequence before a failed send would permanently suppress the retry.

```java
@Component
public class SlackSender extends ProjectionSender {

    private final SlackClient slack;
    private final TemplateEngine templates;

    @Override
    protected String create(ProjectionCommand command) {
        var rendered = templates.render("cicd/run-status", command.model());
        return slack.postMessage(command.target(), rendered).ts();   // ts is the projection id
    }

    @Override
    protected String update(String ts, ProjectionCommand command) {
        var rendered = templates.render("cicd/run-status", command.model());
        slack.updateMessage(command.target(), ts, rendered);
        return ts;
    }

    @Override protected String channel() { return "SLACK"; }
}
```

Subscription matching, kept as a pure predicate over a fixed attribute set:

```java
public sealed interface FilterPredicate {
    boolean test(EventAttributes attrs);

    record Equals(String attribute, String value) implements FilterPredicate {
        public boolean test(EventAttributes a) { return value.equals(a.get(attribute)); }
    }
    record In(String attribute, Set<String> values) implements FilterPredicate {
        public boolean test(EventAttributes a) { return values.contains(a.get(attribute)); }
    }
    record And(List<FilterPredicate> clauses) implements FilterPredicate {
        public boolean test(EventAttributes a) { return clauses.stream().allMatch(c -> c.test(a)); }
    }
}
```

A sealed interface makes the predicate set closed, so validation at Subscription-creation time is exhaustive and no Subscription can be stored that the router cannot evaluate.

## Database

```sql
CREATE TABLE pipeline_runs (
    id            UUID PRIMARY KEY,
    repo          VARCHAR(255) NOT NULL,
    branch        VARCHAR(255) NOT NULL,
    commit_sha    CHAR(40)     NOT NULL,
    triggered_by  UUID         NOT NULL,
    status        VARCHAR(16)  NOT NULL DEFAULT 'QUEUED',
    last_seq      BIGINT       NOT NULL DEFAULT 0,
    started_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    finished_at   TIMESTAMPTZ
);
CREATE INDEX idx_runs_commit ON pipeline_runs(commit_sha);
CREATE INDEX idx_runs_active ON pipeline_runs(repo, branch) WHERE finished_at IS NULL;

CREATE TABLE stage_executions (
    id          UUID PRIMARY KEY,
    run_id      UUID        NOT NULL REFERENCES pipeline_runs(id) ON DELETE CASCADE,
    stage_name  VARCHAR(128) NOT NULL,
    attempt_no  INT         NOT NULL DEFAULT 1,
    status      VARCHAR(16) NOT NULL DEFAULT 'QUEUED',
    status_rank SMALLINT    NOT NULL DEFAULT 0,     -- monotonic within one attempt
    required    BOOLEAN     NOT NULL DEFAULT true,
    timeout_at  TIMESTAMPTZ NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_stage_attempt UNIQUE (run_id, stage_name, attempt_no)
);
CREATE INDEX idx_stages_reaper ON stage_executions(timeout_at)
    WHERE status IN ('QUEUED', 'RUNNING');

CREATE TABLE stage_events (
    event_id        UUID        NOT NULL,
    run_id          UUID        NOT NULL,
    run_seq         BIGINT      NOT NULL,
    stage_name      VARCHAR(128) NOT NULL,
    attempt_no      INT         NOT NULL,
    status          VARCHAR(16) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    payload         JSONB       NOT NULL DEFAULT '{}',
    recorded_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (run_id, run_seq)
) PARTITION BY RANGE (recorded_at);

CREATE TABLE stage_events_2026_08 PARTITION OF stage_events
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');
CREATE UNIQUE INDEX uq_stage_events_idem ON stage_events(idempotency_key);

CREATE TABLE notification_subscriptions (
    id         UUID PRIMARY KEY,
    channel    VARCHAR(24)  NOT NULL,        -- SLACK | EMAIL | STATUS_CHECK | PAGERDUTY
    target     VARCHAR(255) NOT NULL,        -- channel id, address, repo context
    filter     JSONB        NOT NULL,
    active     BOOLEAN      NOT NULL DEFAULT true,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    deleted_at TIMESTAMPTZ
);
CREATE INDEX idx_subs_repo ON notification_subscriptions((filter->>'repo')) WHERE active;

-- One projection per (run, channel): the reorder guard and the external handle.
CREATE TABLE projection_refs (
    run_id           UUID        NOT NULL,
    channel          VARCHAR(24) NOT NULL,
    external_id      VARCHAR(255),           -- Slack ts, GitHub check_run_id, PD dedup key
    last_applied_seq BIGINT      NOT NULL DEFAULT 0,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (run_id, channel)
);

CREATE TABLE delivery_attempts (
    id             UUID PRIMARY KEY,
    run_id         UUID        NOT NULL,
    run_seq        BIGINT      NOT NULL,
    subscription_id UUID       NOT NULL REFERENCES notification_subscriptions(id),
    attempt_no     INT         NOT NULL,
    status         VARCHAR(16) NOT NULL,     -- DELIVERED | RETRYING | DEAD_LETTERED | SKIPPED
    response_code  INT,
    error          TEXT,
    attempted_at   TIMESTAMPTZ NOT NULL DEFAULT now()
) PARTITION BY RANGE (attempted_at);

CREATE TABLE dead_letters (
    id              UUID PRIMARY KEY,
    run_id          UUID        NOT NULL,
    run_seq         BIGINT      NOT NULL,
    subscription_id UUID        NOT NULL,
    failure_class   VARCHAR(16) NOT NULL,    -- TRANSIENT_EXHAUSTED | PERMANENT
    last_error      TEXT        NOT NULL,
    payload         JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    replayed_at     TIMESTAMPTZ
);
```

Normalization notes. `PRIMARY KEY (run_id, run_seq)` on `stage_events` encodes the Ordering invariant in the schema — a duplicate sequence is impossible, and the timeline query is a single ordered index scan on one run. `last_seq` is denormalized onto the run so sequence allocation is one `UPDATE ... RETURNING` under the row lock already held, rather than a `max()` scan. `projection_refs` is deliberately one row per `(run, channel)` rather than per Delivery, because the guard needs a single mutable high-water mark; the per-attempt history lives in `delivery_attempts`, which is append-only and range-partitioned for cheap retention.

```sql
-- The reorder-safe guard. 0 rows updated = duplicate or late Event.
UPDATE projection_refs
   SET last_applied_seq = :runSeq, updated_at = now()
 WHERE run_id = :runId AND channel = :channel AND last_applied_seq < :runSeq;

-- First-time projection: create the row atomically.
INSERT INTO projection_refs (run_id, channel, last_applied_seq)
VALUES (:runId, :channel, :runSeq)
ON CONFLICT (run_id, channel) DO UPDATE
   SET last_applied_seq = :runSeq
 WHERE projection_refs.last_applied_seq < :runSeq;

-- Sequence allocation, under the run row lock.
UPDATE pipeline_runs SET last_seq = last_seq + 1
 WHERE id = :runId RETURNING last_seq;

-- Debugging endpoint: full timeline with per-Subscription outcome.
SELECT e.run_seq, e.stage_name, e.status, e.recorded_at,
       d.subscription_id, d.status AS delivery_status, d.response_code
  FROM stage_events e
  LEFT JOIN delivery_attempts d ON d.run_id = e.run_id AND d.run_seq = e.run_seq
 WHERE e.run_id = :runId
 ORDER BY e.run_seq, d.attempt_no;

-- Reaper: stages whose agent died without reporting.
SELECT id, run_id, stage_name FROM stage_executions
 WHERE status IN ('QUEUED', 'RUNNING') AND timeout_at < now();
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Ordering scope | Per repository | Per pipeline run | Per run; repository scope serializes a monorepo behind one partition |
| Ordering mechanism | Agent timestamps | Server-assigned `run_seq` | Server-assigned; agent clocks are not comparable |
| Projection idempotency | Dedup table on `eventId` | `last_applied_seq` guard | Sequence guard; it handles duplicates *and* reordering with one predicate and no retention policy |
| Run status | Reported by the orchestrator | Derived from the stage set | Derived; it is recomputable, so a lost `run_status_changed` Event self-heals |
| Slack behaviour | New message per transition | Update one message in place | Update in place; per-transition messages make a busy channel unusable |
| Status check identity | `(sha, context, attempt)` | `(sha, context)` | Without attempt; including it creates a second check on the pull request for every retry |
| Channel queues | Shared | One per Channel | Per Channel; GitHub rate limits must not delay Slack |
| Permanent failures | Retry the full budget | DLQ immediately | Immediately; a force-pushed commit will never accept a status |
| Agent-facing response | Wait for Notification result | `202` after durable record | `202`; a Slack outage must never fail a build |
| Filter language | Arbitrary expressions | Closed predicate set | Closed set; indexable, validatable, and not an execution surface |

Scaling. Events are ~2 000/s, which is small; the pressure is on Fan-out to external APIs with strict rate limits, so the meaningful scaling levers are per-target concurrency limits and token buckets keyed by Slack channel and GitHub installation rather than more workers. `stage_events` and `delivery_attempts` are range-partitioned so 90-day retention is a `DROP TABLE`, not a mass `DELETE`. Subscription matching is cached per repository with a short TTL ([Caching](../../part-3-architecture/09-caching/README.md)) because the Subscription set changes rarely and is read on every Event.

Extensions that fit cleanly: a "flaky test" Subscriber consuming the same Topic and building a failure-rate projection; deployment-gate Subscribers that block promotion until a manual approval Event arrives; per-team quiet hours deferring non-`FAILED` Notifications; and replaying the Event log into a new Channel (Microsoft Teams, say) for historical runs, which works precisely because the Events are retained and the projections are derived rather than authoritative.

## Interview Angle

- The distinguishing move is identifying Ordering scope early: per pipeline run, enforced by a server-assigned sequence and a partition key, not by timestamps.
- Explaining that the projection guard `last_applied_seq < runSeq` solves duplicates and reordering simultaneously — replacing a dedup table — is a strong signal.
- Expect "what happens when a stage is retried?" The complete answer covers `attempt_no`, run-status recomputation under lock, in-place Slack update, and the `(sha, context)` check key that prevents a duplicate check appearing.
- Expect "how do you debug a missing notification?" The answer is the timeline endpoint joining Events to per-Subscription Delivery attempts — observability designed in, not bolted on.
- Common wrong answer: treating run status as a reported field. Deriving it from the stage set is what makes the system self-healing when a derived Event is lost.

## Key Takeaways

- CI/CD notification is state projection: each Subscriber is a converging view of the run's true state, not a passive Event reader.
- Ordering is established at ingestion with a gap-free per-run sequence; agent wall clocks are unusable for ordering.
- Partition by `run_id` — the finest scope that satisfies the requirement — so runs scale out while each run stays ordered.
- One guard, `last_applied_seq < runSeq`, makes every projection idempotent and reorder-safe, eliminating the dedup table.
- External projections are keyed by a stable business key (Slack `ts`, `(sha, context)`) so retries update rather than duplicate.
- Derive run status from the stage set under a row lock; retries legitimately move a run out of a terminal state.
- Classify failures at the boundary: illegal transitions get `409`, permanent Channel errors skip the retry budget, and a lost agent is reported by a reaper rather than by itself.
