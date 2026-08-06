# Memento Pattern

> How is a Context restored to an earlier State without exposing its internals, and how does a snapshot differ from the Transition Log?

**Depends on:** [State Pattern](../01-state-pattern/README.md), [Template Method Pattern](../03-template-method-pattern/README.md), [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md), [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
**Used by:** [Command Pattern](../06-command-pattern/README.md), [Factory Pattern](../07-factory-pattern/README.md)

## Core Idea

A Memento is an opaque, immutable capture of everything a Context needs to be put back the way it was — its Status plus the State-specific data that Status implies. It exists because "go back" is a genuine domain requirement in approval workflows, editors, and configuration systems, and because reconstructing a past State by replaying a log is expensive when all that is wanted is one specific prior point. The Memento and the [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md) are complements, not alternatives: the log is the complete ordered history of *what happened*, a Memento is a materialized *what it looked like* at one instant.

## Concept

### Snapshot versus history

The two are frequently conflated because both are "the past". They answer different questions and have different costs.

| | Transition Log | Memento (snapshot) |
|---|---|---|
| Records | Every Transition: from, to, Trigger, actor, time | The full reconstructable State at one instant |
| Completeness | Total ordered history | Discrete points only |
| Answers | "Why is it in this Status? Who did what, when?" | "Put it back exactly as it was at T" |
| Restoring an old State | Replay from the beginning, or from the last snapshot | Direct load, O(1) |
| Storage | One small row per Transition | One large row per snapshot |
| Domain visibility | Audit trail, shown to compliance | Usually internal, or exposed as "revert" |

A log entry says `IN_REVIEW -> APPROVED by user 42 at 14:03`. It does **not** contain the document body, the reviewer assignments, or the comment threads as they existed at 14:02. Reverting an approval needs that data. If only the log exists, reverting requires either replaying every Transition's effects from creation (event sourcing, which then demands that every Action be replayable) or accepting that revert restores the Status but not the associated data — which is the bug that produces a document in `DRAFT` still carrying the previous cycle's approval signatures.

The productive combination is both: the log for auditability and ordering, Mementos at the points where reversion is a real operation. This is also precisely the snapshot-plus-log arrangement that [Event Sourcing for State History](../../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md) uses to bound replay cost, applied to a different purpose.

### The pattern's actual constraint: opacity

Memento is often reduced to "save a copy of the fields", which misses the point. Its defining rule is that the Memento is **opaque to everyone except the Context that produced it**. The caller can hold it, store it, and hand it back — it cannot read or edit it.

Opacity matters here because a Context's internal State data is where invariants live. A `Document` in `IN_REVIEW` with three assigned reviewers and two recorded approvals is internally consistent. If a caretaker can construct a Memento by hand, or mutate one, it can hand the Context a configuration that no sequence of legal Transitions could ever have produced — an approval count of five with two reviewers, a `Dispensing` State with no denomination plan. The Context's Guards never ran on that data, and no Guard will ever run on it again, because restoration bypasses the [Transition](../../part-2-domain-model/04-transition/README.md) pipeline by construction.

Two enforcement mechanisms in Java 21. A sealed interface with a `private`-constructor record implementation exposes only a marker type; or the Memento is a nested record whose fields are visible but whose *only* consumer is the enclosing Context's `restore` method, with construction confined to `capture`. The second is more practical and adequate as long as `restore` re-validates.

### Restoration is a Transition, not an assignment

The most consequential design decision in this chapter: restoring a Memento must not be a silent field overwrite. It is a Transition, and it goes through the same pipeline as everything else.

```mermaid
stateDiagram-v2
    [*] --> Draft
    Draft --> InReview : submit [hasContent and reviewersAssigned]
    InReview --> Approved : approve [allRequiredApprovalsPresent]
    InReview --> Draft : requestChanges [reviewerIsAssigned]
    Approved --> Published : publish [publisherRole]
    Approved --> InReview : revert [withinRevertWindow and actorIsOwner]
    Published --> Archived : archive
    Archived --> [*]

    note right of Approved
        revert restores Memento captured
        on exit from InReview.
        It is logged as a Transition with
        trigger=revert, not a hidden rollback.
    end note
```

`Approved --> InReview : revert` is a labelled edge on the state diagram with a Guard, a Trigger name, and a Transition Log entry. Modelling revert as an out-of-band "undo" that bypasses the machine produces three failures: the history no longer explains the current Status, Guards that should restrict who may revert are absent, and Observers never learn the document went backwards — so a downstream system that already published the approved version is never told.

The Memento supplies the *data* for the target State. The state machine still decides whether the move is legal.

### What a Memento must and must not contain

**Must contain:** the Status, all State-specific data fields, and the `version` the Context had at capture time.

**Must not contain:** identity (the Context's `id` is not part of a snapshot of it), the Transition Log (history is not restored — going backwards is itself a new history entry), derived or cached values that can be recomputed, and any external resource handle.

The `version` field is the subtle one and it is what makes safe restore possible. A Memento captured at version 7 and restored when the Context is at version 12 means five Transitions occurred in between. Sometimes that is fine (deliberate revert); sometimes it means the restore is based on a stale read and must be rejected. Carrying the captured version lets the restore Guard make that decision instead of silently clobbering, consistent with [Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md).

### Undo stacks and why they are usually wrong on the server

The GoF motivating example is an editor's unbounded undo stack. Server-side lifecycle systems almost never want that, for three reasons.

Actions are not undoable. Reverting a document's Status is cheap; un-sending the approval notification is impossible. Undo across a Transition that had external effects requires *compensation*, not restoration — a different mechanism, covered under Sagas.

Multi-actor concurrency breaks the stack model. An undo stack assumes one actor's linear edit history. Five reviewers acting on one document produce no single "previous" State.

Reversion is domain-constrained. Real systems allow going back from `Approved` to `InReview`, and never from `Published` to `Draft`. That is a state diagram, not a stack. A generic undo stack would permit the illegal move; the Transition-with-Guard formulation forbids it.

The defensible server-side uses are narrow and worth naming: bounded revert of a workflow Status by an authorized actor, crash recovery to the last known-good snapshot, and pre-migration capture so a bad data migration can be rolled back per-Context.

## Model / Design

```mermaid
classDiagram
    class Document {
        -Status status
        -long version
        -String bodyHash
        -List~ReviewerId~ reviewers
        -List~Approval~ approvals
        +capture() DocumentMemento
        +restore(DocumentMemento)
    }
    class DocumentMemento {
        <<immutable>>
        +Status status
        +long capturedAtVersion
        +String bodyHash
        +List~ReviewerId~ reviewers
        +List~Approval~ approvals
        +Instant capturedAt
    }
    class SnapshotStore {
        +UUID save(UUID contextId, DocumentMemento)
        +DocumentMemento load(UUID snapshotId)
        +Optional~DocumentMemento~ latestBefore(UUID contextId, Instant)
    }
    Document ..> DocumentMemento : creates and consumes
    SnapshotStore --> DocumentMemento : persists opaquely
    note for SnapshotStore "Caretaker: stores and returns\nMementos, never reads their fields"
```

The three GoF roles map cleanly: `Document` is the Originator (the Context), `DocumentMemento` is the Memento, `SnapshotStore` is the Caretaker. The Caretaker's methods take and return the Memento type and touch no field inside it — that constraint is what "opaque" means operationally.

### When to capture

Three viable policies, and the choice determines storage cost and restore fidelity.

**On exit from every State.** Maximum fidelity: every prior State is directly restorable. Highest cost, one snapshot per Transition, which duplicates the log's row count with much larger rows.

**On exit from revertible States only.** Capture on leaving `InReview` because `Approved --> InReview` exists; do not capture on leaving `Published` because nothing goes back there. Derived mechanically from the state diagram's backward edges. This is the default recommendation.

**Every N Transitions, plus on demand.** The event-sourcing shape, where snapshots exist to bound replay cost rather than to serve reverts.

## Code

The Memento as a nested record with capture and restore owned by the Context:

```java
package com.handbook.statemachine.document;

public final class Document implements StatefulContext {

    private final UUID id;
    private Status status;
    private long version;
    private String bodyHash;
    private List<ReviewerId> reviewers;
    private List<Approval> approvals;

    /**
     * Opaque snapshot. Fields are visible for serialization, but only Document.restore
     * consumes one, and only Document.capture creates one.
     */
    public record Memento(
            Status status,
            long capturedAtVersion,
            String bodyHash,
            List<ReviewerId> reviewers,
            List<Approval> approvals,
            Instant capturedAt
    ) {
        public Memento {
            reviewers = List.copyOf(reviewers);      // defensive copy: a Memento must not alias live lists
            approvals = List.copyOf(approvals);
        }
    }

    public Memento capture() {
        return new Memento(status, version, bodyHash, reviewers, approvals, Instant.now());
    }

    /**
     * Package-private: only the restore Transition may call this, so restoration cannot
     * bypass the Guard that decides whether going back is legal.
     */
    void restore(Memento m) {
        if (m.capturedAtVersion() > this.version) {
            throw new IllegalStateException("memento is from the future; snapshot store is corrupt");
        }
        this.status = m.status();
        this.bodyHash = m.bodyHash();
        this.reviewers = List.copyOf(m.reviewers());
        this.approvals = List.copyOf(m.approvals());
        // version is deliberately NOT restored: going back is a forward step in history.
        this.version++;
    }

    @Override public Status status() { return status; }
    @Override public long version() { return version; }
}
```

The one line worth arguing about is `version` not being restored. Restoring the version would make the Context claim to be older than it is, defeating optimistic locking and making the Transition Log inconsistent with the row. A revert moves the Context *backwards in Status* and *forwards in version and history*. Those are different axes, and conflating them is the most common Memento bug in persisted systems.

Capture is wired into the Transition pipeline's exit hook, so it is not something a Transition author can forget for a revertible State:

```java
@Component
public class ApproveDocumentTransition extends TransitionTemplate<Document, ApproveTrigger> {

    private final SnapshotStore snapshots;

    @Override protected Set<Status> permittedFrom() { return Set.of(Status.IN_REVIEW); }
    @Override protected Status targetState(Document d, ApproveTrigger t) { return Status.APPROVED; }

    @Override protected GuardResult checkGuard(Document d, ApproveTrigger t) {
        return d.hasAllRequiredApprovals()
                ? GuardResult.pass()
                : GuardResult.fail("APPROVALS_MISSING", "not all required reviewers have approved");
    }

    @Override protected void onExit(Document d, ApproveTrigger t) {
        // IN_REVIEW has a backward edge from APPROVED, so its shape must be capturable.
        snapshots.save(d.id(), d.capture());
    }
}
```

And restore is itself a Transition, with its own Guard:

```java
@Component
public class RevertDocumentTransition extends TransitionTemplate<Document, RevertTrigger> {

    private final SnapshotStore snapshots;
    private final Clock clock;

    @Override protected Set<Status> permittedFrom() { return Set.of(Status.APPROVED); }

    @Override protected Status targetState(Document d, RevertTrigger t) {
        // The target Status comes from the Memento, not hardcoded — the snapshot decides
        // where "back" is, the Guard decides whether going there is allowed.
        return snapshots.load(t.snapshotId()).status();
    }

    @Override protected GuardResult checkGuard(Document d, RevertTrigger t) {
        Document.Memento m = snapshots.load(t.snapshotId());
        if (m.status() != Status.IN_REVIEW) {
            return GuardResult.fail("ILLEGAL_REVERT_TARGET",
                    "APPROVED may only revert to IN_REVIEW, snapshot is " + m.status());
        }
        if (Duration.between(m.capturedAt(), clock.instant()).toHours() > 72) {
            return GuardResult.fail("REVERT_WINDOW_EXPIRED", "snapshots older than 72h are not revertible");
        }
        if (!t.actorId().equals(d.ownerId())) {
            return GuardResult.fail("NOT_OWNER", "only the document owner may revert an approval");
        }
        return GuardResult.pass();
    }

    @Override protected void onEntry(Document d, RevertTrigger t) {
        d.restore(snapshots.load(t.snapshotId()));
    }

    @Override protected Map<String, Object> logMetadata(Document d, RevertTrigger t) {
        return Map.of("snapshotId", t.snapshotId(), "revertedBy", t.actorId());
    }
}
```

Three properties fall out of doing it this way. The revert appears in the Transition Log like any other Transition, so history explains the Status. The Guard prevents reverting to a Status the state diagram forbids, even if a snapshot for it exists. And Observers receive a `document.in_review` fact, so the system that published the approved version learns it was withdrawn — which a silent field overwrite would never have told it.

The Caretaker, which stores Mementos without reading them:

```java
public interface SnapshotStore {
    UUID save(UUID contextId, Document.Memento memento);
    Document.Memento load(UUID snapshotId);
    Optional<Document.Memento> latestFor(UUID contextId);
    int pruneOlderThan(UUID contextId, Instant cutoff);
}
```

## Database

```sql
CREATE TABLE context_snapshots (
    id                  UUID        PRIMARY KEY,
    context_id          UUID        NOT NULL,
    context_type        VARCHAR(32) NOT NULL,
    snapshot_status     VARCHAR(32) NOT NULL,   -- the Status captured INSIDE the snapshot
    captured_at_version BIGINT      NOT NULL,
    payload             JSONB       NOT NULL,   -- opaque to SQL: the serialized Memento
    payload_schema      SMALLINT    NOT NULL DEFAULT 1,
    captured_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    captured_by         VARCHAR(64),
    reason              VARCHAR(32) NOT NULL    -- STATE_EXIT | PRE_MIGRATION | MANUAL | PERIODIC
);

-- One snapshot per (Context, version): capture is idempotent under Transition retry.
CREATE UNIQUE INDEX idx_snapshots_context_version
    ON context_snapshots (context_id, captured_at_version);

CREATE INDEX idx_snapshots_lookup
    ON context_snapshots (context_id, captured_at DESC);

-- Finding revert candidates without deserializing payloads.
CREATE INDEX idx_snapshots_revertible
    ON context_snapshots (context_id, snapshot_status, captured_at DESC)
    WHERE reason = 'STATE_EXIT';
```

`snapshot_status` is duplicated out of the JSONB payload deliberately. It is the one field the Caretaker and the revert Guard need to filter on, and requiring a JSON extraction (or worse, a deserialization in application code) for every candidate lookup defeats the index. Everything else stays opaque.

```sql
-- Revert candidates for a document, newest first.
SELECT id, snapshot_status, captured_at, captured_at_version
FROM context_snapshots
WHERE context_id = :documentId
  AND context_type = 'DOCUMENT'
  AND snapshot_status = 'IN_REVIEW'
  AND reason = 'STATE_EXIT'
  AND captured_at > now() - INTERVAL '72 hours'
ORDER BY captured_at DESC;

-- Retention: keep the 5 most recent per Context, plus anything inside the revert window.
DELETE FROM context_snapshots s
WHERE s.reason = 'STATE_EXIT'
  AND s.captured_at < now() - INTERVAL '72 hours'
  AND s.id NOT IN (
      SELECT id FROM (
          SELECT id, row_number() OVER (PARTITION BY context_id ORDER BY captured_at DESC) rn
          FROM context_snapshots WHERE reason = 'STATE_EXIT'
      ) ranked WHERE rn <= 5
  );
```

`payload_schema` exists because a Memento outlives the class that produced it. A snapshot written six months ago must be deserializable by today's code, or restore fails exactly when it is needed most — during an incident. Versioning the payload is not optional; it is the same additive-compatibility discipline any long-lived serialized format requires.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Restoring a prior State | Replay the Transition Log | Load a Memento | Memento for revert; log replay only when every Action is genuinely replayable |
| Capture frequency | Every Transition | Only on exit from States with backward edges | Backward-edge States only; derive the list from the state diagram |
| Snapshot storage | Column-per-field table | Opaque `JSONB` payload | `JSONB`, with `snapshot_status` denormalized out for indexing |
| Restore mechanism | Direct field overwrite | A Transition with a Guard | Transition — restore must be logged, guarded, and observable |
| `version` on restore | Restore the captured version | Keep incrementing | Keep incrementing; Status moves back, history and version move forward |
| Memento visibility | Public fields, any caller can build one | Opaque, only the Context constructs and consumes | Opaque; hand-built Mementos bypass every Guard the Context has |
| Retention | Keep forever | Bounded by count and revert window | Bounded; snapshots are large and stale ones are a liability, not an asset |
| Undo model | Unbounded stack | Domain-constrained backward edges | Backward edges; a stack permits reverts the lifecycle forbids |

### Where not to use it

- **Transitions with irreversible external effects.** Once cash is dispensed or a card is charged, no Memento restores the world. Use compensating Transitions, per [Saga as a Distributed State Machine](../../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md).
- **Contexts with no backward edges.** A trip goes `Requested -> DriverAssigned -> InProgress -> Completed` and never back; capturing snapshots for it stores data nothing will ever read. (The single backward edge `DriverAssigned -> Requested` needs only the driver assignment cleared, which the exit Action handles directly — a full snapshot is overkill for one field.)
- **Audit requirements.** If the requirement is "show who changed what", that is the Transition Log. A snapshot store answers a different question and is far more expensive.
- **Large payloads captured frequently.** A Memento holding a multi-megabyte document body per Transition is a storage problem; capture a content hash plus a reference to versioned blob storage instead.
- **As a substitute for crash recovery.** Recovering a Context that died mid-Transition is about transaction boundaries and the log, not about restoring to a snapshot; see [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md).

## Interview Angle

- The differentiating question is "how is this different from your audit log?" The answer — log is complete history and cheap, snapshot is one materialized point and expensive, and reverting needs the second — separates candidates who have built a revert feature from those who have read about Memento.
- Saying that restore is itself a guarded, logged Transition is the strongest single point available in this chapter. Most candidates describe restore as an assignment, which quietly removes authorization and observability.
- Expect "what about the notification you already sent?" Restoration cannot un-send effects. Naming compensation as the mechanism for external effects, and Memento as the mechanism for internal State, shows the boundary is understood.
- Volunteering payload schema versioning pre-answers "what happens to snapshots after you refactor the class?"
- A common wrong answer is an unbounded undo stack. Point out that lifecycle systems have domain-constrained backward edges, not a stack, and that multi-actor workflows have no single "previous" State.

## Key Takeaways

- A Memento is an opaque, immutable capture of a Context's Status plus its State-specific data; the Transition Log is the complete ordered history. Both are needed and they answer different questions.
- Restoration is a Transition: it has a Trigger name, a Guard, a log entry, and published facts — never a silent field overwrite.
- Capture on exit from States that have backward edges in the state diagram; capturing everywhere duplicates the log at far higher cost.
- Keep the `version` moving forward on restore. Status goes backwards, history and the optimistic-locking counter do not.
- Store the Memento as an opaque `JSONB` payload with a schema version, denormalizing only the fields the Caretaker must index on.
- Memento restores internal State, never external effects. Anything already dispensed, charged, or notified requires compensation instead.
