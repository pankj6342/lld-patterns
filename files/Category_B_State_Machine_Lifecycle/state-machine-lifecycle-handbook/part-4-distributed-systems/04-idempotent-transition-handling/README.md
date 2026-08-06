# Idempotent Transition Handling

> "Retrying is safe" and "replaying is safe" are different guarantees, and a Transition needs the first one delivered by machinery, not by hope.

**Depends on:** [Race Conditions on Concurrent Transitions](../01-race-conditions-on-concurrent-transitions/README.md), [Optimistic Locking with Version Columns](../02-optimistic-locking-with-version-columns/README.md), [Part II — Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Part II — Action](../../part-2-domain-model/07-action/README.md), [Part III — API Design for Stateful Resources](../../part-3-architecture/05-api-design-for-stateful-resources/README.md)
**Used by:** [Event Sourcing for State History](../05-event-sourcing-for-state-history/README.md), [Saga as a Distributed State Machine](../06-saga-as-a-distributed-state-machine/README.md), [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md), [Out-of-Order and Duplicate Event Handling](../09-out-of-order-and-duplicate-event-handling/README.md)

## Core Idea

An **Idempotent Transition** is one that, when its Trigger is delivered more than once, reaches the same resulting State and fires its Action at most once. Optimistic locking gives the *detection* of a duplicate; idempotency gives the *correct response* to one — return what the first attempt produced instead of an error. The mechanism is a dedup table keyed by `(context_id, idempotency_key)` written in the same transaction as the Transition, plus a stored result that a duplicate can be served from.

## Concept

### Three different questions people call "idempotency"

Precision here prevents most of the confusion in this area.

**Is the Transition naturally idempotent?** `Idle → Cancelled` applied twice leaves the Context in `Cancelled` either way. The *State* is idempotent under repetition. This says nothing about the Action.

**Is retrying safe?** A retry is the *same* logical request delivered again, usually because the client did not see a response. The caller's intent is one Transition; the network produced two attempts. Correct handling: recognize the duplicate and return the original outcome.

**Is replaying safe?** A replay is the *same historical Trigger* re-delivered later — from a Transition Log replay, a message-broker redelivery after a consumer group reset, a manual reprocessing job. The caller's intent may be long past; the Context may have moved on by ten Transitions.

```mermaid
flowchart TD
    subgraph RETRY["Retry — same intent, unknown outcome"]
        R1["Client sends complete(trip42)"] --> R2["timeout, no response"]
        R2 --> R3["Client sends complete(trip42) again"]
        R3 --> R4["Correct: return the first attempt's<br/>result, 200 OK, no second charge"]
    end
    subgraph REPLAY["Replay — historical Trigger, new time"]
        P1["Broker redelivers<br/>complete(trip42) from 3 days ago"] --> P2["Trip is now CANCELLED<br/>after a dispute"]
        P2 --> P3["Correct: recognize as already-processed<br/>and DISCARD — do not resurrect COMPLETED"]
    end
```

The two require different answers. A retry should be *satisfied*; a replay of an already-applied Trigger should be *discarded*. A replay of a Trigger that was never applied and is no longer legal should be *rejected* as an [Invalid Transition](../../part-1-foundations/06-guards-and-invariants/README.md). Systems that implement only "make it idempotent" and stop conflate these three, and the symptom is a Context that gets resurrected out of a Terminal State by an old message.

| Situation | Dedup record exists? | Transition legal now? | Correct response |
|---|---|---|---|
| Retry after timeout | Yes | irrelevant | Return stored result, `200 OK` |
| Retry before first completed | No (in flight) | yes | Block or `409`, then retry |
| First delivery | No | yes | Apply the Transition |
| First delivery, Context moved on | No | no | `InvalidTransitionException`, `422` |
| Replay of applied Trigger | Yes | irrelevant | Return stored result / discard |
| Replay of never-applied stale Trigger | No | no | Reject and record; do not apply |

### The idempotency key belongs to the Trigger, not the Transition

A Transition is a rule shared by every Context. The idempotency key identifies *one attempt to fire that rule at one Context*. It therefore lives on the Trigger, and its uniqueness scope is `(context_id, idempotency_key)`.

Where the key comes from matters, because a badly chosen key either fails to dedup or dedups too much.

| Key source | Example | Verdict |
|---|---|---|
| Client-generated UUID per intent | `Idempotency-Key: 7f3c...` header | Best for synchronous APIs. The client decides what "one intent" means |
| Upstream message id | Kafka `(topic, partition, offset)` or broker message id | Best for event-driven Triggers. Stable across redeliveries |
| Business identifier of the causing fact | `paymentIntentId`, `driverAppEventId` | Excellent when it exists — survives infrastructure changes |
| Hash of the request payload | `sha256(body)` | Dangerous — two genuinely distinct identical requests (two ₹100 top-ups) collapse into one |
| `(contextId, triggerType)` alone | `(trip42, COMPLETE)` | Only valid when the Trigger can legitimately occur at most once in a lifecycle |
| Server-generated on receipt | `UUID.randomUUID()` in the controller | Useless — a retry gets a new key |

The last row is a real and common bug: a service generates the key itself, stores it dutifully, and dedups nothing, because every retry produces a fresh key. The key must be generated by whoever owns the *intent*, upstream of the retry boundary.

The `(contextId, triggerType)` row deserves a note because it is more often correct than people expect. For a Trip, `COMPLETE` can happen at most once in the entire lifecycle — so `(trip42, COMPLETE)` is a perfectly sound natural idempotency key and requires no client cooperation at all. For `insertMoney` on a vending machine, it is catastrophic: the second coin would be ignored. The test is whether the Trigger appears more than once in any legal path through the machine, including self-loops.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip
    Requested --> DriverAssigned : assignDriver [driver available]
    DriverAssigned --> Requested : driverCancelled [reassignment allowed]
    DriverAssigned --> InProgress : startTrip [driver at pickup]
    InProgress --> Completed : complete [trip not already settled]
    Requested --> Cancelled : cancel
    DriverAssigned --> Cancelled : cancel
    InProgress --> Cancelled : cancel [refund policy applies]
    Completed --> [*]
    Cancelled --> [*]
    note right of DriverAssigned
        assignDriver can fire many times
        (reassignment loop) → needs a
        client-supplied key.
        complete fires at most once →
        (tripId, COMPLETE) suffices.
    end note
```

### The dedup record must be written in the Transition's transaction

This is the non-negotiable structural requirement. If the dedup row is inserted before the Transition commits, a crash in between leaves a key marked processed for a Transition that never happened, and the retry is answered with a lie. If it is inserted after, a crash leaves the Transition applied and the key unrecorded, and the retry applies it again.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant S as TripService
    participant DB as Postgres
    participant PAY as Payment service

    C->>S: POST /trips/42/complete<br/>Idempotency-Key: k1
    S->>DB: BEGIN
    S->>DB: INSERT INTO transition_idempotency (context_id, idempotency_key, ...)
    Note over DB: UNIQUE(context_id, idempotency_key)<br/>— this INSERT is the claim
    S->>DB: UPDATE trips SET status='COMPLETED' WHERE id=42 AND status='IN_PROGRESS' AND version=7
    S->>DB: INSERT INTO transition_log (...)
    S->>DB: COMMIT
    S->>PAY: charge(trip42, key=k1:TRIP_FARE)
    S-->>C: 200 {status: COMPLETED, version: 8}

    C->>S: POST /trips/42/complete (retry)<br/>Idempotency-Key: k1
    S->>DB: INSERT ... → unique violation
    S->>DB: SELECT stored_response WHERE (42, k1)
    S-->>C: 200 {status: COMPLETED, version: 8}
    Note over PAY: charge NOT called again
```

The `INSERT` into the dedup table *is* the claim, and the unique constraint *is* the mutual exclusion — which means idempotency and concurrency control can be the same mechanism. Two simultaneous requests with the same key: one inserts, the other gets a unique violation and reads the winner's result. Two simultaneous requests with *different* keys for conflicting Triggers: both insert, and the conditional `UPDATE` on `(status, version)` decides. Both defences are needed; neither subsumes the other.

### Stored response, and the in-flight problem

Answering a retry requires having kept the answer. The dedup row therefore stores the outcome: resulting Status, resulting version, and enough of the response body to reproduce it. Without this, a duplicate can only be told "already processed," which forces the client to re-read and reconcile — acceptable for internal event consumers, poor for a public API.

The awkward case is a retry arriving while the first attempt is still in flight. The dedup row exists (inserted, uncommitted) but has no result. Three behaviours, in order of preference:

**Let the database block.** The second `INSERT` on the same unique key waits until the first transaction commits or rolls back. On commit, it gets a unique violation and reads the result; on rollback, it proceeds. This is free, correct, and needs no state machine of its own — its only cost is a held connection for the duration.

**Return `409 Conflict` with `Retry-After`.** Requires a two-phase dedup row (`IN_PROGRESS` → `COMPLETED`) committed before the work, which reintroduces the crash window: a row stuck in `IN_PROGRESS` because the processor died must be reaped, exactly as in [Chapter 8](../08-recovery-after-crash-mid-transition/README.md).

**Return `202 Accepted` with a status URL.** Right when the Transition is genuinely long-running (a Saga step), wrong for a fast database Transition.

Position: rely on the database's blocking behaviour for synchronous Transitions and use two-phase dedup rows only for Transitions whose Actions are long-running and externally visible.

### Idempotent Actions are a separate obligation

The dedup table guarantees the Transition applies once. It does not guarantee the Action fires once, because the Action runs after commit and the process can die between the two.

```mermaid
flowchart TD
    T["Transition committed<br/>dedup row written"] --> A{"Action fires?"}
    A -->|"process dies first"| L["Action never ran.<br/>Retry with same key returns<br/>200 and NEVER fires it.<br/>← silent loss"]
    A -->|"fires, then dies before ack"| D["Retry mechanism fires again.<br/>← duplicate effect unless the<br/>Action is itself idempotent"]
    A -->|"fires and acks"| OK["Correct"]
```

The left branch is the one that surprises people: perfect Transition idempotency *causes* a lost Action, because the retry is answered from the dedup table without ever reaching the Action. The fix is not in the dedup table — it is that Actions must be dispatched through a durable mechanism written inside the same transaction. An **outbox** row is the standard shape:

```sql
INSERT INTO transition_outbox (id, context_id, action_type, payload, idempotency_key, status)
VALUES (:id, :contextId, 'CHARGE_FARE', :payload, :key || ':CHARGE_FARE', 'PENDING');
```

Committed atomically with the Transition, drained by a separate dispatcher, retried until acknowledged. The dispatcher's retries are at-least-once, which is why each Action carries its own derived idempotency key (`k1:CHARGE_FARE`) to pass to the downstream service. Deriving the Action's key from the Trigger's key is what makes the whole chain deterministic under replay: the same Trigger always produces the same downstream key, so the payment service dedups on its side without any coordination.

### Retention, and why the dedup table is not forever

Dedup rows are only useful for as long as duplicates can plausibly arrive. That window is bounded by the client's retry policy plus the broker's retention: typically hours, occasionally days. Keeping them forever turns the dedup table into the largest table in the system and its unique index into the hottest one.

Retention must be *longer* than the longest possible redelivery window, or duplicates will slip through after purge. The failure is silent, which is why the retention interval should be a documented constant tied to the broker's configured retention, not a number someone picked. A practical arrangement: 7 days, daily `RANGE` partitions, drop the oldest partition each night — `DROP TABLE` on a partition is instant, whereas `DELETE FROM ... WHERE created_at < ...` on a hot table with a unique index is an operational event.

## Model / Design

```mermaid
classDiagram
    class Trigger {
        <<message>>
        +String idempotencyKey
        +TriggerType type
        +UUID contextId
        +Map payload
        +Instant requestedAt
    }
    class IdempotencyRecord {
        <<entity>>
        +UUID contextId
        +String idempotencyKey
        +TriggerType trigger
        +String requestFingerprint
        +String resultingStatus
        +long resultingVersion
        +long transitionSequenceNo
        +String storedResponse
        +Instant createdAt
    }
    class TransitionResult {
        +boolean replayed
        +String resultingStatus
        +long resultingVersion
    }
    class OutboxEntry {
        +UUID id
        +UUID contextId
        +String actionType
        +String derivedIdempotencyKey
        +String status
        +int attempts
    }
    Trigger ..> IdempotencyRecord : claims via UNIQUE(contextId, idempotencyKey)
    IdempotencyRecord ..> TransitionResult : replays
    IdempotencyRecord "1" --> "0..*" OutboxEntry : dispatches Actions
```

`requestFingerprint` guards against key reuse with different payloads — a client that sends `complete` with key `k1` and then `cancel` with key `k1` has a bug, and the honest response is `422`, not silently returning the `complete` result. Stripe's API returns an explicit error in this case, and copying that behaviour is the right call.

### The decision procedure

```mermaid
flowchart TD
    S["Trigger arrives with (contextId, key)"] --> I["INSERT dedup row<br/>inside the transaction"]
    I --> U{"unique violation?"}
    U -->|yes| F["Read stored record"]
    F --> FP{"fingerprint matches?"}
    FP -->|no| E1["422 — key reused<br/>with a different request"]
    FP -->|yes| R{"result stored?"}
    R -->|yes| E2["200 — return stored result<br/>replayed = true"]
    R -->|no| E3["First attempt still in flight —<br/>block on the lock, or 409 Retry-After"]
    U -->|no| L{"Transition legal from<br/>current Status?"}
    L -->|no| E4["422 InvalidTransitionException<br/>— dedup row rolls back with it"]
    L -->|yes| C["Conditional UPDATE on (status, version)"]
    C --> CR{"rows = 1?"}
    CR -->|no| E5["409 ConcurrentTransitionException<br/>— retry loop from Ch 2"]
    CR -->|yes| W["Append Transition Log,<br/>write outbox rows,<br/>store result in dedup row"]
    W --> OK["COMMIT → 200"]
```

The rollback path at `E4` is worth naming: because the dedup row is inserted inside the transaction, rejecting an Invalid Transition also discards the dedup row. That is correct — the Trigger was not processed, so a later retry should be allowed to try again against a possibly-changed Status. Recording *rejections* is a separate concern (see the `guard_violations` table in [Chapter 9](../09-out-of-order-and-duplicate-event-handling/README.md)), deliberately kept out of the dedup table so a rejection never masquerades as a completed Transition.

## Code

The Trigger, carrying its key as a first-class field:

```java
package com.handbook.statemachine.trigger;

public record Trigger(
        UUID contextId,
        TriggerType type,
        String idempotencyKey,
        Map<String, Object> payload,
        Instant requestedAt) {

    public Trigger {
        Objects.requireNonNull(idempotencyKey, "every Trigger requires an idempotency key");
    }

    /** Natural key for Triggers that can legally occur at most once per lifecycle. */
    public static Trigger once(UUID contextId, TriggerType type) {
        return new Trigger(contextId, type,
                contextId + ":" + type.name(), Map.of(), Instant.now());
    }

    /** Derives the key an Action must pass downstream, so replay is deterministic. */
    public String actionKey(String actionType) {
        return idempotencyKey + ":" + actionType;
    }
}
```

The dedup repository. `ON CONFLICT DO NOTHING` plus a zero-row return is cleaner than catching the exception, because it keeps the transaction usable:

```java
public interface IdempotencyRepository extends Repository<IdempotencyRecord, Long> {

    @Modifying
    @Query(value = """
           INSERT INTO transition_idempotency
                  (context_id, idempotency_key, trigger, request_fingerprint, created_at)
           VALUES (:contextId, :key, :trigger, :fingerprint, now())
           ON CONFLICT (context_id, idempotency_key) DO NOTHING
           """, nativeQuery = true)
    int tryClaim(@Param("contextId") UUID contextId,
                 @Param("key") String key,
                 @Param("trigger") String trigger,
                 @Param("fingerprint") String fingerprint);

    Optional<IdempotencyRecord> findByContextIdAndIdempotencyKey(UUID contextId, String key);

    @Modifying
    @Query(value = """
           UPDATE transition_idempotency
              SET resulting_status = :status,
                  resulting_version = :version,
                  transition_sequence_no = :seq,
                  stored_response = cast(:response AS jsonb),
                  completed_at = now()
            WHERE context_id = :contextId AND idempotency_key = :key
           """, nativeQuery = true)
    void storeResult(@Param("contextId") UUID contextId, @Param("key") String key,
                     @Param("status") String status, @Param("version") long version,
                     @Param("seq") long seq, @Param("response") String response);
}
```

The handler, implementing the decision procedure end to end:

```java
package com.handbook.statemachine.trip;

@Service
@RequiredArgsConstructor
public class IdempotentTripTransitionService {

    private final IdempotencyRepository dedup;
    private final TripRepository trips;
    private final TransitionLogRepository log;
    private final OutboxRepository outbox;
    private final TripMachineDefinition definition;
    private final ObjectMapper json;
    private final Clock clock;

    @Transactional
    public TransitionResult handle(Trigger trigger) {
        String fingerprint = fingerprint(trigger);

        int claimed = dedup.tryClaim(trigger.contextId(), trigger.idempotencyKey(),
                trigger.type().name(), fingerprint);

        if (claimed == 0) {
            return replay(trigger, fingerprint);
        }
        return applyFresh(trigger);
    }

    /** Duplicate path: serve the winner's outcome, or reject a reused key. */
    private TransitionResult replay(Trigger trigger, String fingerprint) {
        IdempotencyRecord existing = dedup
                .findByContextIdAndIdempotencyKey(trigger.contextId(), trigger.idempotencyKey())
                .orElseThrow(() -> new ConcurrentTransitionException(
                        trigger.contextId(), trigger.type(), "dedup row vanished"));

        if (!existing.requestFingerprint().equals(fingerprint)) {
            throw new IdempotencyKeyReusedException(trigger.idempotencyKey());
        }
        if (existing.resultingStatus() == null) {
            // First attempt still in flight and uncommitted, or it crashed.
            throw new TransitionInFlightException(trigger.contextId(), trigger.idempotencyKey());
        }
        return TransitionResult.replayed(
                TripStatus.valueOf(existing.resultingStatus()), existing.resultingVersion());
    }

    /** Fresh path: Guard, claim, log, outbox, store result — one transaction. */
    private TransitionResult applyFresh(Trigger trigger) {
        TripSnapshot current = trips.findSnapshot(trigger.contextId())
                .orElseThrow(() -> new ContextNotFoundException(trigger.contextId()));

        TransitionDefinition def = definition.find(current.status(), trigger.type())
                .orElseThrow(() -> new InvalidTransitionException(current.status(), trigger.type()));

        GuardResult guard = def.guard().evaluate(current, trigger);
        if (!guard.satisfied()) {
            throw new GuardFailedException(trigger.type(), guard.reason());
        }

        Instant now = clock.instant();
        if (trips.claim(trigger.contextId(), current.status().name(), def.to().name(),
                        current.version(), now) == 0) {
            throw new ConcurrentTransitionException(
                    trigger.contextId(), trigger.type(), current.version());
        }

        long seq = log.append(TransitionLogEntry.builder()
                .contextId(trigger.contextId())
                .fromStatus(current.status()).toStatus(def.to())
                .trigger(trigger.type()).triggerId(trigger.idempotencyKey())
                .contextVersionAfter(current.version() + 1)
                .occurredAt(now).build());

        // Actions become durable outbox rows, each with a derived key.
        for (ActionDefinition action : def.actions()) {
            outbox.enqueue(OutboxEntry.pending(
                    trigger.contextId(), action.type(),
                    trigger.actionKey(action.type()), action.payload(current, trigger)));
        }

        dedup.storeResult(trigger.contextId(), trigger.idempotencyKey(),
                def.to().name(), current.version() + 1, seq,
                writeResponse(def.to(), current.version() + 1));

        return TransitionResult.accepted(def.to(), current.version() + 1);
    }

    private String fingerprint(Trigger t) {
        return DigestUtils.sha256Hex(t.type().name() + '|' + canonicalJson(t.payload()));
    }
    // ...
}
```

The dispatcher that drains the outbox, showing where the *downstream* idempotency key does its work:

```java
@Component
@RequiredArgsConstructor
class OutboxDispatcher {

    private final OutboxRepository outbox;
    private final Map<String, ActionExecutor> executors;

    @Scheduled(fixedDelay = 500)
    void drain() {
        // SKIP LOCKED so N dispatchers partition the backlog without contending.
        for (OutboxEntry entry : outbox.claimBatch(64)) {
            try {
                executors.get(entry.actionType())
                        .execute(entry.payload(), entry.derivedIdempotencyKey());
                outbox.markSent(entry.id());
            } catch (RetryableActionException e) {
                outbox.scheduleRetry(entry.id(), backoff(entry.attempts()));
            } catch (PermanentActionException e) {
                outbox.markFailed(entry.id(), e.getMessage());   // → operator queue
            }
        }
    }
    // ...
}
```

Two duplicate deliveries of the same Trigger therefore produce: one dedup row, one Transition, one Transition Log entry, one outbox row, and — because the downstream service dedups on `k1:CHARGE_FARE` — one charge, even if the dispatcher retries the HTTP call six times.

## Database

```sql
CREATE TABLE transition_idempotency (
    context_id             UUID         NOT NULL,
    idempotency_key        VARCHAR(200) NOT NULL,
    trigger                VARCHAR(64)  NOT NULL,
    request_fingerprint    CHAR(64)     NOT NULL,
    resulting_status       VARCHAR(32),              -- null while in flight
    resulting_version      BIGINT,
    transition_sequence_no BIGINT,
    stored_response        JSONB,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at           TIMESTAMPTZ,
    PRIMARY KEY (context_id, idempotency_key, created_at)
) PARTITION BY RANGE (created_at);

CREATE TABLE transition_idempotency_2026_08_05
    PARTITION OF transition_idempotency
    FOR VALUES FROM ('2026-08-05') TO ('2026-08-06');
```

The primary key must include the partition key in a partitioned table, which is why `created_at` appears in it. Uniqueness is therefore per-partition — acceptable only because the retention window (7 days) exceeds any plausible redelivery window and a duplicate arriving on a different day would be a pathological case. When strict global uniqueness is required, do not partition; use a single table with `PRIMARY KEY (context_id, idempotency_key)` and accept a slower purge:

```sql
CREATE TABLE transition_idempotency_strict (
    context_id          UUID         NOT NULL,
    idempotency_key     VARCHAR(200) NOT NULL,
    trigger             VARCHAR(64)  NOT NULL,
    request_fingerprint CHAR(64)     NOT NULL,
    resulting_status    VARCHAR(32),
    resulting_version   BIGINT,
    stored_response     JSONB,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at        TIMESTAMPTZ,
    PRIMARY KEY (context_id, idempotency_key)
);

-- Purge scan support; retention MUST exceed the broker's redelivery window.
CREATE INDEX idx_idem_created ON transition_idempotency_strict (created_at);

-- Detect processors that died mid-Transition (see Chapter 8).
CREATE INDEX idx_idem_in_flight ON transition_idempotency_strict (created_at)
    WHERE completed_at IS NULL;
```

The outbox, which is what makes Actions at-least-once rather than best-effort:

```sql
CREATE TABLE transition_outbox (
    id                      UUID PRIMARY KEY,
    context_id              UUID         NOT NULL,
    action_type             VARCHAR(64)  NOT NULL,
    derived_idempotency_key VARCHAR(256) NOT NULL,
    payload                 JSONB        NOT NULL,
    status                  VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    attempts                INT          NOT NULL DEFAULT 0,
    next_attempt_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_error              TEXT,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at                 TIMESTAMPTZ,
    CONSTRAINT outbox_status_valid CHECK (status IN ('PENDING','SENT','FAILED')),
    CONSTRAINT outbox_action_unique UNIQUE (derived_idempotency_key)
);

-- The dispatcher's only query. Partial index keeps it small as SENT rows accumulate.
CREATE INDEX idx_outbox_due ON transition_outbox (next_attempt_at)
    WHERE status = 'PENDING';
```

`UNIQUE (derived_idempotency_key)` is the second line of defence: even if a bug enqueues the same Action twice, the database refuses.

The dispatcher's claim:

```sql
UPDATE transition_outbox
   SET status = 'PENDING', attempts = attempts + 1, next_attempt_at = now() + interval '30 seconds'
 WHERE id IN (
       SELECT id FROM transition_outbox
        WHERE status = 'PENDING' AND next_attempt_at <= now()
        ORDER BY next_attempt_at
          FOR UPDATE SKIP LOCKED
        LIMIT :batchSize)
RETURNING *;
```

Bumping `next_attempt_at` at claim time gives a crash-safe visibility timeout: a dispatcher that dies mid-send leaves the row to become visible again in 30 seconds, without any separate reaper.

Nightly retention:

```sql
-- Partitioned variant: instant.
DROP TABLE IF EXISTS transition_idempotency_2026_07_29;

-- Strict variant: batched, so the unique index is not locked for minutes.
DELETE FROM transition_idempotency_strict
 WHERE created_at < now() - interval '7 days'
   AND completed_at IS NOT NULL;
```

Note `completed_at IS NOT NULL` in the purge: rows still in flight are never purged, because they are evidence for the recovery job in [Chapter 8](../08-recovery-after-crash-mid-transition/README.md).

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Key ownership | Client-supplied vs server-generated | Client-supplied, or derived from an upstream message id. A server-generated key dedups nothing |
| Key derivation for once-only Triggers | Require a client key vs `(contextId, triggerType)` | Use the natural key when the Trigger provably occurs at most once per lifecycle; it removes a client obligation |
| Payload hashing as the key | Yes vs no | No. Two legitimately identical requests collapse into one |
| Dedup row timing | Same transaction vs before/after | Same transaction, always. Anything else creates a window where the record and the Transition disagree |
| Storing the response | Store vs "already processed" only | Store for public APIs; a bare 409 forces clients to reconcile. Optional for internal consumers |
| In-flight duplicate | Block on the lock vs two-phase row + `409` | Block for fast Transitions; two-phase only for long-running Actions, accepting a reaper obligation |
| Reused key, different payload | Silently return first result vs `422` | `422`. Masking a client bug produces an incident later |
| Action dispatch | Direct call after commit vs outbox | Outbox. Direct calls lose Actions when the process dies after commit |
| Action key | Reuse the Trigger key vs derive per Action | Derive (`key:ACTION_TYPE`) so each Action dedups independently and replay is deterministic |
| Retention | Forever vs bounded | Bounded, strictly longer than the broker's redelivery window; partition and drop rather than delete |
| Storage | Postgres table vs Redis `SETNX` | Postgres — it must be in the same transaction as the Transition. Redis cannot be, so a crash desynchronizes them |

The Redis position deserves emphasis because it is a popular design. `SETNX` for idempotency is fast and appealing, but it cannot participate in the database transaction that applies the Transition. Whichever order it is done in, there is a window: key set but Transition rolled back (retry wrongly rejected), or Transition committed but key not set (retry wrongly applied). Redis is a fine *pre-filter* to shed obvious duplicate load before touching the database; it is not a correctness mechanism.

## Interview Angle

- "How would you make this endpoint idempotent?" — the answer must state where the key comes from and that the dedup record is written in the same transaction as the Transition. Candidates who put the key in Redis usually cannot answer what happens when the transaction rolls back.
- The retry/replay distinction is the depth probe. Ask: "a `complete` event from three days ago is redelivered, but the Trip was cancelled after a dispute — what happens?" The right answer discards it; a candidate who says "we make it idempotent so it just re-applies `COMPLETED`" has just resurrected a Terminal State.
- The counterintuitive result worth raising: perfect Transition idempotency can *lose* an Action, because the retry is answered from the dedup table and never reaches the Action. This forces the outbox into the discussion, which is where the strongest candidates go unprompted.
- Ask what happens when the same key arrives with a different body. `422` shows they have thought about client bugs; silently returning the first result shows they have not.
- Retention is a good senior-level probe. "How long do you keep dedup rows?" The answer must reference the redelivery window, and a candidate who mentions partition-drop over `DELETE` on a hot unique index has operated one of these tables.

## Key Takeaways

- An Idempotent Transition reaches the same State on repeated delivery and fires its Action at most once. Optimistic locking detects duplicates; idempotency machinery responds to them correctly.
- Retry (same intent, unknown outcome) must be satisfied from a stored result. Replay of an already-applied Trigger must be discarded. Replay of a stale never-applied Trigger must be rejected as an Invalid Transition. Three cases, three answers.
- The idempotency key belongs to the Trigger and is scoped `(context_id, idempotency_key)`. It must be generated upstream of the retry boundary — never by the server, never by hashing the payload.
- `(contextId, triggerType)` is a sound natural key exactly when the Trigger can occur at most once in any legal path, self-loops included.
- The dedup `INSERT` lives inside the Transition's transaction and doubles as the claim: its unique constraint provides mutual exclusion for same-key requests, while the conditional `UPDATE` on `(status, version)` handles different-key conflicts.
- Actions need their own idempotency. Dispatch them through an outbox written in the same transaction, with a key derived from the Trigger's key, so at-least-once delivery becomes effectively-once effect.
- Dedup rows have bounded useful life. Retain longer than the redelivery window, partition by day, and never purge rows that are still in flight.
- Next: [Event Sourcing for State History](../05-event-sourcing-for-state-history/README.md) makes the Transition Log the authority rather than the audit trail — and idempotency keys are what make its replays safe.

## Further Reading

- Stripe API Reference, "Idempotent requests" — the canonical public-API treatment, including the reused-key-with-different-payload error and the 24-hour retention window.
- Gregor Hohpe and Bobby Woolf, *Enterprise Integration Patterns* — "Idempotent Receiver" and "Guaranteed Delivery"; the Transactional Outbox is the concrete realization used here.
- Pat Helland, "Idempotence Is Not a Medical Condition" (ACM Queue, 2012) — the clearest exposition of why at-least-once delivery plus idempotent receivers is the only workable contract.
