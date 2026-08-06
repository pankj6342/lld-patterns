# Document and Approval Workflow

> A lifecycle whose Transitions are performed by people, whose Guard counts sign-offs rather than checking a balance, and whose Transition Log is not a diagnostic aid but the product itself.

**Depends on:** [Part II — Guard](../../part-2-domain-model/05-guard/README.md), [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [Part III — Explicit vs Implicit Modeling](../../part-3-architecture/03-explicit-vs-implicit-modeling/README.md), [Part IV — Event Sourcing for State History](../../part-4-distributed-systems/05-event-sourcing-for-state-history/README.md), [Part V — Memento Pattern](../../part-5-design-patterns/05-memento-pattern/README.md), [Chain of Responsibility](../../part-5-design-patterns/08-chain-of-responsibility/README.md), [Specification Pattern](../../part-5-design-patterns/10-specification-pattern/README.md)

## Core Idea

Approval workflows invert the usual priority. In every previous case study the [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md) was a valuable by-product; here it is the deliverable — "who approved this, when, on what version, and what did they see" is the reason the system exists, and a regulator will read it. That inversion changes the design: Transitions must be non-repudiable, revisions must be immutable and restorable, and the Guard is a *quorum* over sign-offs rather than a predicate over a single value.

## Concept

### The Context, and why it is the document rather than the workflow

The [Context](../../part-2-domain-model/02-context/README.md) here is the `Document` — it holds the current State, and every Trigger is directed at it. That is worth stating because the instinctive alternative is to make the *workflow instance* the Context and treat the document as its payload, which is how most off-the-shelf workflow engines model it. The difference is consequential: with the document as Context, a document has exactly one lifecycle, one `version`, and one Transition Log spanning its entire existence including every revision cycle. With the workflow instance as Context, each submission creates a new instance, and reconstructing "everything that ever happened to this contract" means stitching together five workflow instances whose histories do not link.

Sign-offs, revisions, and delegations are all satellites of that one Context, and the `WorkflowDefinition` is configuration rather than a Context — it has no lifecycle of its own from the document's point of view.

### The lifecycle

```mermaid
stateDiagram-v2
    [*] --> Draft : create [authorHasCreateRight] / snapshotRevision(1)

    Draft --> Draft : edit [isAuthor && !locked] / snapshotRevision(n+1)
    Draft --> PendingReview : submit [mandatorySectionsComplete && attachmentsPresent && approverSetResolvable] / lockRevision, notifyApprovers, armTimer(reviewSla 5d)
    Draft --> Withdrawn : withdraw [isAuthor] / recordWithdrawal

    PendingReview --> PendingReview : approve [quorumNotYetMet] / recordSignOff, notifyRemainingApprovers
    PendingReview --> Approved : approve [quorumMet && noBlockingRejection] / recordSignOff, cancelTimer, notifyAuthor
    PendingReview --> Rejected : reject [rejectorIsBlocking] / recordRejection, notifyAuthor
    PendingReview --> RevisionRequested : requestRevision / recordComments, notifyAuthor, armTimer(revisionSla 3d)
    PendingReview --> Escalated : reviewSlaBreached [noQuorumWithinSla] / notifyDelegates, armTimer(escalationSla 2d)
    PendingReview --> Withdrawn : withdraw [isAuthor && noSignOffsRecorded] / recordWithdrawal

    Escalated --> Approved : approve [quorumMetWithDelegates] / recordSignOff
    Escalated --> RevisionRequested : requestRevision / recordComments
    Escalated --> Rejected : escalationSlaBreached [noResponse] / recordAutoRejection, notifyAuthor

    RevisionRequested --> Draft : beginRevision [isAuthor] / unlockRevision, resetSignOffs
    RevisionRequested --> Withdrawn : revisionSlaBreached [noAuthorAction] / recordAbandonment

    Rejected --> Draft : reopen [isAuthor && withinReopenWindow] / unlockRevision, resetSignOffs, snapshotRevision(n+1)

    Approved --> Published : publish [publisherHasRight && effectiveDateReached] / renderFinal, distribute, notifySubscribers
    Approved --> Draft : recall [isAuthor && !published && withinRecallWindow] / resetSignOffs, unlockRevision
    Approved --> Expired : approvalExpired [notPublishedWithin 30d] / resetSignOffs, notifyAuthor

    Published --> Superseded : supersede [newerVersionPublished] / linkSuccessor
    Published --> Retracted : retract [retractorHasRight] / recordRetractionReason, notifySubscribers

    Superseded --> [*]
    Retracted --> [*]
    Withdrawn --> [*]
```

Three features of this machine are unlike anything in the preceding case studies.

**A self-Transition carries the interesting work.** `PendingReview → PendingReview : approve [quorumNotYetMet]` is where three of four required sign-offs are recorded. In previous chapters self-Transitions were minor (incrementing a PIN attempt, crediting a coin); here the accumulation of sign-offs *is* the review process, and each one must appear in the Transition Log as a distinct, attributable, timestamped entry. A design that only logs the eventual `PendingReview → Approved` Transition has destroyed the audit trail it exists to produce.

**`RevisionRequested → Draft` is a cycle that resets accumulated Guard state.** Sign-offs collected against revision 4 are meaningless against revision 5, so `resetSignOffs` is mandatory on this edge. Forgetting it is the single most serious bug this domain has: a document approved by four people, edited afterward, and published with the old approvals attached. It is not detectable by inspection of the current State, which is precisely why it must be an Action on the edge and an assertion in the schema.

**`Rejected` is not Terminal.** A rejected document can be reopened and revised, which is what makes rejection a normal part of the process rather than a failure. The Terminal States are `Superseded`, `Retracted`, and `Withdrawn` — and note that a published document's ending is *supersession*, not deletion, because a published document that was ever relied upon must remain retrievable.

`Expired` on the `Approved` State catches a real failure: a document approved in March and never published, whose approvals are eight months stale by the time someone remembers it. Approval has a shelf life, and expressing it as a timer rather than as a comment in the policy document is what makes it enforced.

### The quorum Guard: N-of-M is four different rules

"Requires approval from multiple people" decomposes into distinct rules that look similar and behave differently.

| Rule | Guard shape | Real example |
|---|---|---|
| **All of M** | every required approver has signed | Two-person integrity on a payment release |
| **N of M** | at least N of M have signed | 3 of 5 committee members |
| **N of M per role** | quorum within each role group | 1 legal + 1 finance + 2 engineering |
| **Sequential chain** | approver k may sign only after k−1 | Manager → Director → VP |
| **Any one blocking** | a single rejection ends it regardless of sign-offs | Legal veto |

Real workflows combine them: "1 legal (blocking) + 2 of 4 engineering + the author's manager, in that order." The evaluation is a composition of predicates over the sign-off set, which is the [Specification Pattern](../../part-5-design-patterns/10-specification-pattern/README.md) applied to a Guard:

```java
package com.handbook.statemachine.approval;

public sealed interface QuorumRule {
    record AllOf(Set<UUID> approverIds) implements QuorumRule { }
    record NOfM(int required, Set<UUID> candidateIds) implements QuorumRule { }
    record NOfRole(int required, String role) implements QuorumRule { }
    record Sequential(List<UUID> orderedApproverIds) implements QuorumRule { }
    record Blocking(Set<UUID> vetoHolderIds) implements QuorumRule { }
    record And(List<QuorumRule> all) implements QuorumRule { }
    record Or(List<QuorumRule> any) implements QuorumRule { }
}

@Component
public class QuorumEvaluator {

    public QuorumResult evaluate(QuorumRule rule, List<SignOff> signOffs) {
        return switch (rule) {
            case QuorumRule.AllOf r -> {
                var missing = new HashSet<>(r.approverIds());
                signOffs.stream().filter(SignOff::isApproval).forEach(s -> missing.remove(s.approverId()));
                yield missing.isEmpty() ? QuorumResult.met()
                                        : QuorumResult.pending(missing, r.approverIds().size(),
                                                               r.approverIds().size() - missing.size());
            }
            case QuorumRule.NOfM r -> {
                long have = signOffs.stream().filter(SignOff::isApproval)
                        .filter(s -> r.candidateIds().contains(s.approverId()))
                        .map(SignOff::approverId).distinct().count();
                yield have >= r.required() ? QuorumResult.met()
                                           : QuorumResult.pending(r.candidateIds(), r.required(), (int) have);
            }
            case QuorumRule.NOfRole r -> {
                long have = signOffs.stream().filter(SignOff::isApproval)
                        .filter(s -> r.role().equals(s.roleAtSigning()))
                        .map(SignOff::approverId).distinct().count();
                yield have >= r.required() ? QuorumResult.met()
                                           : QuorumResult.pendingRole(r.role(), r.required(), (int) have);
            }
            case QuorumRule.Sequential r -> {
                int idx = 0;
                for (UUID expected : r.orderedApproverIds()) {
                    boolean signed = signOffs.stream().filter(SignOff::isApproval)
                            .anyMatch(s -> s.approverId().equals(expected));
                    if (!signed) break;
                    idx++;
                }
                yield idx == r.orderedApproverIds().size()
                        ? QuorumResult.met()
                        : QuorumResult.awaiting(r.orderedApproverIds().get(idx));
            }
            case QuorumRule.Blocking r -> signOffs.stream()
                    .filter(SignOff::isRejection)
                    .anyMatch(s -> r.vetoHolderIds().contains(s.approverId()))
                        ? QuorumResult.blocked()
                        : QuorumResult.met();
            case QuorumRule.And r -> r.all().stream().map(x -> evaluate(x, signOffs))
                    .reduce(QuorumResult.met(), QuorumResult::and);
            case QuorumRule.Or r -> r.any().stream().map(x -> evaluate(x, signOffs))
                    .reduce(QuorumResult.blocked(), QuorumResult::or);
        };
    }
}
```

Four properties of this design carry real weight.

`QuorumResult` returns *progress*, not just a boolean. A Guard that answers only yes/no cannot tell the UI "waiting on 1 more engineering approval" or tell the escalation logic who to nudge. This is the general point from [Guard](../../part-2-domain-model/05-guard/README.md) that a Guard's failure should be informative; here it is informative *and* the primary content of the reviewer dashboard.

`roleAtSigning` is stored on the sign-off, not looked up from the approver's current role. An approver who was in Finance when they signed and moved to Sales last month must still count as a Finance approval on that document. Resolving roles at evaluation time makes historical quorum results change as the org chart changes — which means a document that was validly approved becomes invalidly approved, retroactively. Freezing the role at signing time is the fix, and it is the same discipline as storing the return-window deadline in [Order Lifecycle (E-Commerce)](../05-order-lifecycle-ecommerce/README.md): **facts that a decision depended on are recorded with the decision, never recomputed.**

The `Sequential` rule needs a Guard on `approve` itself, not just on the Transition to `Approved`: an out-of-turn approval should be *rejected* with "waiting on the Director first", not silently recorded and ignored. Sequential chains are also where [Chain of Responsibility](../../part-5-design-patterns/08-chain-of-responsibility/README.md) is the natural implementation of routing — each link decides whether it can approve at its authority level or must pass upward, which is how expense-approval thresholds work.

A sign-off is never deleted. An approver who changes their mind records a *withdrawal* of their sign-off as a new entry; the original stands in the log with its withdrawal linked. Deleting a sign-off row destroys the audit trail, and audit trails that can be edited are worth nothing.

### Idempotent Transitions when a human double-clicks

Approve is the Trigger most likely to be delivered twice, and for the least exotic reason: a slow page, an impatient reviewer, two clicks. Recording two sign-offs from one person would inflate an N-of-M count and could carry a document to `Approved` on one human's authority.

`approve` is made an [Idempotent Transition](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md) by a natural key rather than a client-supplied one, because the domain already supplies a perfect key: `(documentId, revisionNumber, approverId, decision)` is exactly the `so_one_per_approver_per_revision` unique constraint in the schema below. The second insert violates it, and the correct response is to return the first sign-off's outcome with `200`, not an error — a reviewer who double-clicks should see "approved", because that is true.

The distinction from a *replay* matters here as much as anywhere in the book. A duplicate click is a retry and should be satisfied. An `approve` re-delivered from a message queue against a document that has since moved to `RevisionRequested` is a replay of a Trigger whose revision is gone, and it must be discarded — which the `revisionNumber` in the key handles automatically, because the sign-off would be recorded against a revision that is no longer under review and the content-hash Guard rejects it first.

### Separation of duties: the Guard nobody remembers until the audit

Two constraints belong in the quorum Guard and are routinely omitted.

The author must not be able to approve their own document. That is one line, and its absence is the most common finding in a first-time SOX or ISO audit of a home-grown workflow.

An approver must not be able to satisfy two required roles simultaneously. Someone who holds both a Finance and a Legal role cannot single-handedly provide "1 Finance + 1 Legal" — that is one person approving, which is exactly what the rule exists to prevent. The evaluator's `distinct()` on `approverId` within a role handles duplicates within a role; cross-role double-counting needs an explicit check.

```java
public void assertSeparationOfDuties(Document doc, UUID approverId, QuorumRule rule) {
    if (approverId.equals(doc.authorId()))
        throw new GuardFailedException("SELF_APPROVAL", "The author cannot approve their own document");
    if (doc.signOffs().stream().anyMatch(s -> s.approverId().equals(approverId) && s.isApproval()))
        throw new GuardFailedException("DUPLICATE_SIGNOFF", "Already signed off on this revision");
    // One person cannot fill two distinct required role slots.
    var rolesAlreadyFilledByThisPerson = doc.signOffs().stream()
            .filter(s -> s.approverId().equals(approverId)).map(SignOff::roleAtSigning).count();
    if (rolesAlreadyFilledByThisPerson >= 1 && QuorumRules.requiresDistinctPeople(rule))
        throw new GuardFailedException("SEPARATION_OF_DUTIES",
                "Distinct approvers are required for each role");
}
```

### Revisions and the Memento

A revision is an immutable snapshot of the document's content at a point in time, and it exists for three independent reasons: the audit trail must show *what the approvers saw*, the author needs to roll back a bad edit, and a rejection must be diffable against the version that was rejected.

This is [Memento](../../part-5-design-patterns/05-memento-pattern/README.md) in its proper form. The document (the originator) produces an opaque snapshot; a caretaker stores it; restoring it does not require the caretaker to understand the content.

```java
/** The Memento: opaque to the caretaker, complete for the originator. */
public record DocumentRevision(
        UUID id,
        UUID documentId,
        int revisionNumber,
        String title,
        JsonNode body,                    // the full content, not a diff
        List<AttachmentRef> attachments,
        UUID createdBy,
        Instant createdAt,
        String contentHash               // SHA-256 of canonicalized body + attachments
) { }

public interface RevisionStore {                    // the caretaker
    DocumentRevision save(DocumentRevision revision);
    DocumentRevision get(UUID documentId, int revisionNumber);
    Optional<DocumentRevision> latest(UUID documentId);
}
```

Three decisions about revisions matter more than the pattern's mechanics.

**Snapshots, not diffs, for the content.** Reconstructing revision 4 by replaying seventeen diffs is fragile, slow at exactly the moment an auditor is waiting, and breaks if any diff is malformed. Content is small and cheap; store it whole. This is the snapshot-versus-log tradeoff from [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md), and for approval documents the snapshot side wins decisively — the [Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md) records the *process* history while revisions record the *content* history, and neither substitutes for the other.

**A content hash, recorded on every sign-off.** This is what makes the audit trail non-repudiable. The sign-off row stores the hash of the revision the approver saw, so "the document was changed after I approved it" is answerable by comparing hashes rather than by argument. Without it, an audit trail records only that someone clicked approve at 14:32, which is not evidence of what they approved.

**Rollback creates a new revision; it does not delete the intervening ones.** Restoring revision 4 produces revision 8 whose content equals revision 4's, with revisions 5–7 intact and visible. This is the rule that separates a versioned document from an editable one, and it is worth being blunt: a workflow in which history can be rewritten has no audit value at all.

```java
@Transactional
public DocumentRevision rollbackTo(UUID documentId, int targetRevision, UUID actorId) {
    var doc = documents.lockForUpdate(documentId);
    if (!"DRAFT".equals(doc.getStatus()))
        throw new InvalidTransitionException("NOT_DRAFT",
                "Rollback is only legal in DRAFT", doc.getStatus());

    var target = revisions.get(documentId, targetRevision);          // the Memento
    var restored = new DocumentRevision(UUID.randomUUID(), documentId,
            doc.getCurrentRevision() + 1,                            // forward, never backward
            target.title(), target.body(), target.attachments(),
            actorId, Instant.now(), target.contentHash());
    revisions.save(restored);
    doc.setCurrentRevision(restored.revisionNumber());
    doc.bumpVersion();

    transitionLog.append(documentId, "DRAFT", "DRAFT", "rollback",
            Map.of("restoredFrom", targetRevision, "newRevision", restored.revisionNumber(),
                   "actorId", actorId));
    return restored;
}
```

Note that the rollback itself is a logged self-Transition on `Draft`. Content changes that do not change the State still belong in the Transition Log in this domain, because "what happened to this document" is the question the log answers, and an unlogged content change is a hole in the answer.

### The Transition Log as the product

Everywhere else in this book the Transition Log has been infrastructure. Here it is a user-facing feature, and that changes four things about its design.

**It is append-only, enforced, not merely by convention.** A trigger or a revoked `UPDATE`/`DELETE` grant, so that no application bug and no well-meaning operator can alter it.

**Entries carry the actor, their role at the time, their delegation chain if they acted on someone's behalf, and the content hash.** The generic Transition Log schema from [Part II](../../part-2-domain-model/09-transition-log-and-history/README.md) carries `from_status`, `to_status`, `trigger`, and `payload`; this domain needs identity and provenance as first-class columns because they are queried and filtered constantly.

**Comments are part of the log, not a separate feature.** "Rejected because clause 7 conflicts with the master agreement" is the most valuable content in the whole system, and attaching comments to the Transition that carried them — rather than to a general comment thread — is what makes the reason for a decision inseparable from the decision.

**It is hash-chained when the compliance regime requires tamper evidence.** Each entry stores the hash of the previous entry for the same document, so any alteration or deletion breaks the chain verifiably. This is cheap and it is the difference between "we believe the log is intact" and "the log proves itself intact."

```sql
-- Each entry commits to its predecessor: alteration or deletion is detectable.
ALTER TABLE document_transition_log
    ADD COLUMN prev_entry_hash CHAR(64),
    ADD COLUMN entry_hash      CHAR(64) NOT NULL;

-- Verification: walk the chain per document and confirm the linkage.
WITH chain AS (
    SELECT id, document_id, sequence_no, prev_entry_hash, entry_hash,
           lag(entry_hash) OVER (PARTITION BY document_id ORDER BY sequence_no) AS expected_prev
      FROM document_transition_log)
SELECT * FROM chain
 WHERE (sequence_no = 1 AND prev_entry_hash IS NOT NULL)
    OR (sequence_no > 1 AND prev_entry_hash IS DISTINCT FROM expected_prev);
```

Whether to hash-chain is a compliance decision, not an engineering preference: it costs one column and one hash per Transition, and it is the only mechanism that makes tampering *detectable* rather than merely *prohibited*. For a document workflow subject to regulatory audit, take it.

### Delegation, escalation, and the timer that has to be there

Human Triggers do not arrive on schedule. An approver goes on leave, and the document sits in `PendingReview` indefinitely — which is the human-workflow version of the trip held by two silent phones.

`reviewSlaBreached` is the escape, and `Escalated` is where it lands. Escalation adds delegates to the eligible approver set rather than replacing the original approvers, so the original approver returning from leave can still act. That is a small modelling decision with a large effect: replacing the approver set means a returning approver gets a permission error on a document they are responsible for.

Delegation must be recorded in the sign-off, not resolved silently. "Approved by Priya on behalf of Rahul, under delegation D-42 valid 1–15 August" is auditable; "approved by Priya" when the rule required Rahul is a finding.

```mermaid
sequenceDiagram
    autonumber
    participant A as Author
    participant WF as WorkflowService
    participant AP1 as Approver 1 (Legal)
    participant AP2 as Approver 2 (Finance, on leave)
    participant DEL as Delegate (Finance)
    participant LOG as Transition Log

    A->>WF: submit(doc 77, revision 4)
    WF->>WF: Guard [sectionsComplete && approverSetResolvable] -> pass
    WF->>LOG: DRAFT -> PENDING_REVIEW, revision=4, hash=a91f…
    Note over WF: lockRevision, arm reviewSla(5d)

    AP1->>WF: approve(doc 77, hash=a91f…)
    WF->>WF: assertSeparationOfDuties -> ok
    WF->>WF: quorum: 1 Legal ok, 1 Finance missing -> pending
    WF->>LOG: PENDING_REVIEW -> PENDING_REVIEW, approve, actor=AP1,<br/>roleAtSigning=LEGAL, hash=a91f…
    WF->>AP2: reminder

    Note over WF: 5 days elapse, no Finance sign-off
    WF->>LOG: PENDING_REVIEW -> ESCALATED, reviewSlaBreached
    WF->>DEL: you may now approve under delegation D-42

    DEL->>WF: approve(doc 77, hash=a91f…, onBehalfOf=AP2)
    WF->>WF: quorum met (Legal + Finance-by-delegate)
    WF->>LOG: ESCALATED -> APPROVED, approve, actor=DEL,<br/>onBehalfOf=AP2, delegationId=D-42, hash=a91f…
    WF->>A: approved
```

Every sign-off carries the hash the approver saw. If the author had somehow edited revision 4 between the two approvals, the second approve would arrive with a mismatched hash and be rejected — which is the mechanism that makes `lockRevision` enforceable rather than aspirational.

### The failure path: an edit that would invalidate collected approvals

```mermaid
stateDiagram-v2
    [*] --> PendingReview : submit / lockRevision(rev 4)

    PendingReview --> PendingReview : approve [hashMatches && quorumNotMet] / recordSignOff
    PendingReview --> Rejected : approve [hashMismatch] / rejectAttempt, alertSecurity

    PendingReview --> Draft : edit [isAuthor] / REJECTED — revision is locked
    PendingReview --> RevisionRequested : requestRevision / recordComments
    RevisionRequested --> Draft : beginRevision / unlockRevision, resetSignOffs, snapshotRevision(5)

    Draft --> PendingReview : submit [rev 5 complete] / lockRevision(rev 5), notifyApprovers
    note right of RevisionRequested
        resetSignOffs is mandatory here.
        Sign-offs against rev 4 do not
        transfer to rev 5 — and the stored
        content hash makes that enforceable
        rather than merely intended.
    end note
```

There are two independent defences against the "approved, then edited, then published" failure, and both are needed. `lockRevision` makes `edit` illegal from `PendingReview` at all, so the ordinary path cannot produce the situation. The content hash on each sign-off makes it *detectable* if some other path — a data fix, a migration, a bug in a new bulk-update endpoint — changed the content anyway. Prohibition plus detection, exactly as [Traffic Light Controller](../02-traffic-light-controller/README.md) pairs a software invariant with an external conflict monitor.

The `resetSignOffs` obligation is worth one more sentence because it is the failure with the worst consequences and the lowest visibility. Nothing about a document in `Approved` reveals whether its sign-offs belong to its current revision. The schema constraint below makes the mismatch unwritable, which is the only reliable defence.

## Model / Design

```mermaid
classDiagram
    class Document {
        +UUID id
        +String title
        +Status status
        +long version
        +UUID authorId
        +int currentRevision
        +int lockedRevision
        +UUID workflowDefinitionId
        +Instant nextTimerAt
        +UUID supersededById
    }
    class DocumentRevision {
        +UUID id
        +int revisionNumber
        +JSONB body
        +String contentHash
        +UUID createdBy
        +Instant createdAt
    }
    class SignOff {
        +UUID id
        +UUID documentId
        +int revisionNumber
        +UUID approverId
        +String roleAtSigning
        +String decision
        +String comment
        +String contentHash
        +UUID onBehalfOfId
        +UUID delegationId
        +Instant signedAt
        +UUID withdrawnBySignOffId
    }
    class WorkflowDefinition {
        +UUID id
        +JSONB quorumRule
        +int reviewSlaDays
        +boolean allowSelfApproval
        +boolean requireDistinctApprovers
    }
    class Delegation {
        +UUID id
        +UUID fromApproverId
        +UUID toApproverId
        +Instant validFrom
        +Instant validTo
    }
    class DocumentTransitionLogEntry {
        +UUID documentId
        +long sequenceNo
        +String fromStatus
        +String toStatus
        +String trigger
        +UUID actorId
        +String actorRole
        +int revisionNumber
        +String contentHash
        +String comment
        +String prevEntryHash
        +String entryHash
    }
    Document "1" --> "*" DocumentRevision
    Document "1" --> "*" SignOff
    Document "1" --> "1" WorkflowDefinition
    Document "1" --> "*" DocumentTransitionLogEntry
    SignOff "0..1" --> "0..1" Delegation
```

`SignOff.revisionNumber` and `SignOff.contentHash` together are what bind an approval to a specific version of specific content. `withdrawnBySignOffId` is how a retracted approval is expressed without deleting anything.

`WorkflowDefinition` holds the quorum rule as data rather than as code, which is what allows a legal team to configure "2 of 3 partners plus the compliance officer" without a deployment. The rule is validated at save time against the resolvable approver set, so an unsatisfiable rule is rejected when a human is present to fix it rather than when a document is submitted.

## Code

```java
package com.handbook.statemachine.approval;

public sealed interface DocumentState
        permits DocumentState.Draft, DocumentState.PendingReview, DocumentState.Escalated,
                DocumentState.RevisionRequested, DocumentState.Approved, DocumentState.Rejected,
                DocumentState.Published, DocumentState.Superseded, DocumentState.Retracted,
                DocumentState.Withdrawn, DocumentState.Expired {

    record Draft(int currentRevision) implements DocumentState { }
    record PendingReview(int lockedRevision, String contentHash, Instant slaEndsAt)
            implements DocumentState { }
    record Escalated(int lockedRevision, String contentHash, Set<UUID> delegates)
            implements DocumentState { }
    record RevisionRequested(int rejectedRevision, List<String> comments, Instant slaEndsAt)
            implements DocumentState { }
    record Approved(int approvedRevision, String contentHash, Instant approvedAt,
                    Instant approvalExpiresAt) implements DocumentState { }
    record Rejected(int rejectedRevision, UUID rejectedBy, String reason) implements DocumentState { }
    record Published(int publishedRevision, String contentHash, Instant publishedAt)
            implements DocumentState { }
    record Superseded(UUID successorId, Instant supersededAt) implements DocumentState { }
    record Retracted(String reason, UUID retractedBy) implements DocumentState { }
    record Withdrawn(String reason) implements DocumentState { }
    record Expired(int expiredRevision) implements DocumentState { }

    default boolean terminal() {
        return this instanceof Superseded || this instanceof Retracted || this instanceof Withdrawn;
    }

    /** Content is frozen: any Trigger that would change it must be rejected. */
    default boolean revisionLocked() {
        return this instanceof PendingReview || this instanceof Escalated
            || this instanceof Approved || this instanceof Published;
    }

    /** Sign-offs collected so far are meaningful only while this holds. */
    default boolean holdsSignOffs() {
        return this instanceof PendingReview || this instanceof Escalated
            || this instanceof Approved;
    }
}
```

```java
@Component
public class DocumentTransitionFunction {

    private final QuorumEvaluator quorum;
    private final WorkflowDefinitionRepository definitions;

    public TransitionResult apply(DocumentState current, DocumentTrigger trigger, DocumentView view) {
        return switch (current) {
            case DocumentState.Draft s             -> fromDraft(s, trigger, view);
            case DocumentState.PendingReview s     -> review(s.lockedRevision(), s.contentHash(),
                                                             Set.of(), trigger, view);
            case DocumentState.Escalated s         -> review(s.lockedRevision(), s.contentHash(),
                                                             s.delegates(), trigger, view);
            case DocumentState.RevisionRequested s -> fromRevisionRequested(s, trigger, view);
            case DocumentState.Approved s          -> fromApproved(s, trigger, view);
            case DocumentState.Rejected s          -> fromRejected(s, trigger, view);
            case DocumentState.Published s         -> fromPublished(s, trigger, view);
            case DocumentState.Expired s           -> fromExpired(s, trigger, view);
            case DocumentState.Superseded s        -> new Rejected("TERMINAL", "Document superseded");
            case DocumentState.Retracted s         -> new Rejected("TERMINAL", "Document retracted");
            case DocumentState.Withdrawn s         -> new Rejected("TERMINAL", "Document withdrawn");
        };
    }

    /** PendingReview and Escalated share their review logic; only the eligible set differs. */
    private TransitionResult review(int lockedRevision, String contentHash, Set<UUID> delegates,
                                    DocumentTrigger t, DocumentView view) {
        var def = definitions.get(view.workflowDefinitionId());
        return switch (t) {
            case DocumentTrigger.Approve a -> {
                // Defence in depth: the revision is locked AND the approver's hash must match.
                if (!contentHash.equals(a.seenContentHash()))
                    yield new Rejected("CONTENT_CHANGED",
                            "The document changed since it was opened; reload and review again");
                view.assertSeparationOfDuties(a.approverId(), def);
                if (!view.isEligible(a.approverId(), delegates))
                    yield new Rejected("NOT_AN_APPROVER", "Not in the approver set for this document");

                var signOffs = view.signOffsFor(lockedRevision).withAdded(a.toSignOff(contentHash));
                var result = quorum.evaluate(def.quorumRule(), signOffs);

                yield switch (result.kind()) {
                    case MET -> new Applied(
                            new DocumentState.Approved(lockedRevision, contentHash, Instant.now(),
                                    Instant.now().plus(Duration.ofDays(30))),
                            List.of(ActionSpec.of("recordSignOff", a),
                                    ActionSpec.of("cancelTimer", "reviewSla"),
                                    ActionSpec.of("armTimer", "approvalExpiry", Duration.ofDays(30)),
                                    ActionSpec.afterCommit("notifyAuthor", "APPROVED")));
                    case BLOCKED -> new Applied(
                            new DocumentState.Rejected(lockedRevision, a.approverId(), "VETOED"),
                            List.of(ActionSpec.of("recordSignOff", a),
                                    ActionSpec.afterCommit("notifyAuthor", "VETOED")));
                    // Self-Transition: the sign-off is the point, even though the State is unchanged.
                    case PENDING -> new Applied(
                            view.currentState(),
                            List.of(ActionSpec.of("recordSignOff", a),
                                    ActionSpec.afterCommit("notifyRemaining", result.stillNeeded())));
                };
            }

            case DocumentTrigger.RequestRevision rr -> new Applied(
                    new DocumentState.RevisionRequested(lockedRevision, rr.comments(),
                            Instant.now().plus(Duration.ofDays(3))),
                    List.of(ActionSpec.of("recordComments", rr.comments()),
                            ActionSpec.of("cancelTimer", "reviewSla"),
                            ActionSpec.of("armTimer", "revisionSla", Duration.ofDays(3)),
                            ActionSpec.afterCommit("notifyAuthor", "REVISION_REQUESTED")));

            // Content changes are illegal while a revision is locked. This is the primary defence.
            case DocumentTrigger.Edit e -> new Rejected("REVISION_LOCKED",
                    "Revision %d is under review; request a revision first".formatted(lockedRevision));

            case DocumentTrigger.ReviewSlaBreached b -> new Applied(
                    new DocumentState.Escalated(lockedRevision, contentHash,
                            view.resolveDelegates(Instant.now())),
                    List.of(ActionSpec.of("armTimer", "escalationSla", Duration.ofDays(2)),
                            ActionSpec.afterCommit("notifyDelegates")));

            default -> new Rejected("INVALID_TRANSITION", "Not legal while under review");
        };
    }

    private TransitionResult fromRevisionRequested(DocumentState.RevisionRequested s,
                                                   DocumentTrigger t, DocumentView view) {
        return switch (t) {
            case DocumentTrigger.BeginRevision br -> new Applied(
                    new DocumentState.Draft(s.rejectedRevision() + 1),
                    List.of(ActionSpec.of("unlockRevision"),
                            // Mandatory: sign-offs against the old revision must not survive.
                            ActionSpec.of("resetSignOffs", s.rejectedRevision()),
                            ActionSpec.of("snapshotRevision", s.rejectedRevision() + 1),
                            ActionSpec.of("cancelTimer", "revisionSla")));
            case DocumentTrigger.RevisionSlaBreached rb -> new Applied(
                    new DocumentState.Withdrawn("AUTHOR_ABANDONED"),
                    List.of(ActionSpec.afterCommit("notifyStakeholders", "ABANDONED")));
            default -> new Rejected("INVALID_TRANSITION", "Awaiting author revision");
        };
    }
}
```

The `resetSignOffs` obligation, asserted mechanically rather than trusted:

```java
@Test
void everyEdgeLeavingSignOffHoldingStatesResetsSignOffs() {
    for (var edge : machine.allEdges()) {
        if (edge.from().holdsSignOffs() && !edge.to().holdsSignOffs()
                && !(edge.to() instanceof DocumentState.Published)) {
            assertThat(edge.actionNames())
                .as("edge %s -> %s carries stale sign-offs forward",
                    edge.from().status(), edge.to().status())
                .contains("resetSignOffs");
        }
    }
}

@Test
void contentCannotChangeWhileARevisionIsLocked() {
    for (var state : DocumentState.all()) {
        if (!state.revisionLocked()) continue;
        assertThat(machine.apply(state, new DocumentTrigger.Edit(someBody()), view))
            .isInstanceOf(Rejected.class);
    }
}
```

## Database

```sql
CREATE TABLE documents (
    id                      UUID PRIMARY KEY,
    title                   VARCHAR(200) NOT NULL,
    status                  VARCHAR(24)  NOT NULL DEFAULT 'DRAFT',
    version                 BIGINT       NOT NULL DEFAULT 0,
    author_id               UUID         NOT NULL REFERENCES users(id),
    workflow_definition_id  UUID         NOT NULL REFERENCES workflow_definitions(id),
    current_revision        INTEGER      NOT NULL DEFAULT 1 CHECK (current_revision >= 1),
    locked_revision         INTEGER,
    locked_content_hash     CHAR(64),
    superseded_by_id        UUID REFERENCES documents(id),
    timer_name              VARCHAR(32),
    next_timer_at           TIMESTAMPTZ,
    published_at            TIMESTAMPTZ,
    status_changed_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT d_status_valid CHECK (status IN
        ('DRAFT','PENDING_REVIEW','ESCALATED','REVISION_REQUESTED','APPROVED','REJECTED',
         'PUBLISHED','SUPERSEDED','RETRACTED','WITHDRAWN','EXPIRED')),
    -- Content is frozen exactly in the locked States, and the frozen hash is recorded.
    CONSTRAINT d_lock_pairing CHECK (
        (status IN ('PENDING_REVIEW','ESCALATED','APPROVED','PUBLISHED'))
        = (locked_revision IS NOT NULL AND locked_content_hash IS NOT NULL)),
    CONSTRAINT d_lock_within_current CHECK (
        locked_revision IS NULL OR locked_revision <= current_revision),
    CONSTRAINT d_superseded_has_successor CHECK (
        (status = 'SUPERSEDED') = (superseded_by_id IS NOT NULL)),
    CONSTRAINT d_published_has_timestamp CHECK (
        status NOT IN ('PUBLISHED','SUPERSEDED','RETRACTED') OR published_at IS NOT NULL),
    -- Human Triggers do not arrive on schedule: every waiting State needs an escape.
    CONSTRAINT d_timer_when_waiting CHECK (
        status NOT IN ('PENDING_REVIEW','ESCALATED','REVISION_REQUESTED','APPROVED')
        OR next_timer_at IS NOT NULL)
);

-- Revisions are immutable Mementos. No UPDATE grant is issued on this table.
CREATE TABLE document_revisions (
    id              UUID PRIMARY KEY,
    document_id     UUID    NOT NULL REFERENCES documents(id) ON DELETE RESTRICT,
    revision_number INTEGER NOT NULL CHECK (revision_number >= 1),
    title           VARCHAR(200) NOT NULL,
    body            JSONB   NOT NULL,
    attachments     JSONB   NOT NULL DEFAULT '[]'::jsonb,
    content_hash    CHAR(64) NOT NULL,
    restored_from   INTEGER,                       -- non-null when created by a rollback
    created_by      UUID    NOT NULL REFERENCES users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT dr_unique UNIQUE (document_id, revision_number),
    CONSTRAINT dr_restored_is_earlier CHECK (restored_from IS NULL OR restored_from < revision_number)
);

CREATE TABLE sign_offs (
    id                     UUID PRIMARY KEY,
    document_id            UUID    NOT NULL REFERENCES documents(id) ON DELETE RESTRICT,
    revision_number        INTEGER NOT NULL,
    approver_id            UUID    NOT NULL REFERENCES users(id),
    -- Frozen at signing: a later role change must not retroactively invalidate this sign-off.
    role_at_signing        VARCHAR(40) NOT NULL,
    decision               VARCHAR(16) NOT NULL,
    comment                TEXT,
    -- What the approver actually saw. Non-repudiation lives in this column.
    content_hash           CHAR(64) NOT NULL,
    on_behalf_of_id        UUID REFERENCES users(id),
    delegation_id          UUID REFERENCES delegations(id),
    withdrawn_by_signoff_id UUID REFERENCES sign_offs(id),
    signed_at              TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT so_decision_valid CHECK (decision IN ('APPROVE','REJECT','REQUEST_REVISION','WITHDRAW')),
    -- One live decision per approver per revision. A change of mind is a withdrawal plus a new row.
    CONSTRAINT so_one_per_approver_per_revision
        UNIQUE (document_id, revision_number, approver_id, decision),
    CONSTRAINT so_delegation_pairing CHECK ((on_behalf_of_id IS NULL) = (delegation_id IS NULL)),
    FOREIGN KEY (document_id, revision_number)
        REFERENCES document_revisions (document_id, revision_number)
);

-- Separation of duties cannot be a CHECK constraint (PostgreSQL forbids subqueries there),
-- so it is a trigger — still enforced by the database, not only by the Guard.
CREATE OR REPLACE FUNCTION reject_self_approval() RETURNS trigger AS $$
BEGIN
    IF NEW.decision = 'APPROVE'
       AND NEW.approver_id = (SELECT author_id FROM documents WHERE id = NEW.document_id) THEN
        RAISE EXCEPTION 'SEPARATION_OF_DUTIES: the author cannot approve their own document';
    END IF;
    RETURN NEW;
END; $$ LANGUAGE plpgsql;

CREATE TRIGGER trg_reject_self_approval
    BEFORE INSERT ON sign_offs
    FOR EACH ROW EXECUTE FUNCTION reject_self_approval();

CREATE TABLE document_transition_log (
    id              BIGSERIAL PRIMARY KEY,
    document_id     UUID        NOT NULL REFERENCES documents(id) ON DELETE RESTRICT,
    sequence_no     BIGINT      NOT NULL,
    from_status     VARCHAR(24) NOT NULL,
    to_status       VARCHAR(24) NOT NULL,
    trigger         VARCHAR(32) NOT NULL,
    actor_id        UUID        NOT NULL REFERENCES users(id),
    actor_role      VARCHAR(40) NOT NULL,
    on_behalf_of_id UUID REFERENCES users(id),
    revision_number INTEGER     NOT NULL,
    content_hash    CHAR(64)    NOT NULL,
    comment         TEXT,
    payload         JSONB       NOT NULL DEFAULT '{}'::jsonb,
    prev_entry_hash CHAR(64),
    entry_hash      CHAR(64)    NOT NULL,
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT dtl_sequence_unique UNIQUE (document_id, sequence_no)
);

-- Append-only, enforced. The audit trail must not be alterable by any application path.
CREATE RULE dtl_no_update AS ON UPDATE TO document_transition_log DO INSTEAD NOTHING;
CREATE RULE dtl_no_delete AS ON DELETE TO document_transition_log DO INSTEAD NOTHING;
REVOKE UPDATE, DELETE ON document_transition_log FROM PUBLIC;
REVOKE UPDATE, DELETE ON document_revisions FROM PUBLIC;

CREATE TABLE delegations (
    id                UUID PRIMARY KEY,
    from_approver_id  UUID NOT NULL REFERENCES users(id),
    to_approver_id    UUID NOT NULL REFERENCES users(id),
    scope             VARCHAR(40),
    valid_from        TIMESTAMPTZ NOT NULL,
    valid_to          TIMESTAMPTZ NOT NULL,
    CONSTRAINT del_window CHECK (valid_to > valid_from),
    CONSTRAINT del_not_self CHECK (from_approver_id <> to_approver_id)
);

CREATE INDEX idx_d_awaiting_me   ON documents (status, next_timer_at)
    WHERE status IN ('PENDING_REVIEW','ESCALATED');
CREATE INDEX idx_d_due_timers    ON documents (next_timer_at)
    WHERE status IN ('PENDING_REVIEW','ESCALATED','REVISION_REQUESTED','APPROVED');
CREATE INDEX idx_so_by_document  ON sign_offs (document_id, revision_number);
CREATE INDEX idx_so_by_approver  ON sign_offs (approver_id, signed_at DESC);
CREATE INDEX idx_dtl_by_document ON document_transition_log (document_id, sequence_no);
CREATE INDEX idx_dtl_by_actor    ON document_transition_log (actor_id, occurred_at DESC);
CREATE INDEX idx_dr_by_document  ON document_revisions (document_id, revision_number DESC);
```

The composite foreign key from `sign_offs` to `(document_id, revision_number)` in `document_revisions` is the constraint that makes a sign-off against a nonexistent revision impossible. Combined with `so_one_per_approver_per_revision` and the `content_hash` column, the schema itself now states the domain's central rule: **an approval is a signature on a specific, immutable version of specific content by a specific person in a specific role.**

The audit queries this whole design exists to serve:

```sql
-- The audit trail for one document: the deliverable, not a diagnostic.
SELECT l.sequence_no, l.occurred_at, l.from_status, l.to_status, l.trigger,
       u.full_name AS actor, l.actor_role,
       ob.full_name AS on_behalf_of, l.revision_number,
       left(l.content_hash, 12) AS content, l.comment
  FROM document_transition_log l
  JOIN users u ON u.id = l.actor_id
  LEFT JOIN users ob ON ob.id = l.on_behalf_of_id
 WHERE l.document_id = $1
 ORDER BY l.sequence_no;

-- Published documents whose approvals do not belong to the published revision.
-- Must always be empty; this is the highest-severity integrity check in the system.
SELECT d.id, d.title, d.locked_revision AS published_revision,
       array_agg(DISTINCT so.revision_number) AS signoff_revisions
  FROM documents d
  JOIN sign_offs so ON so.document_id = d.id AND so.decision = 'APPROVE'
                   AND so.withdrawn_by_signoff_id IS NULL
 WHERE d.status IN ('PUBLISHED','APPROVED','SUPERSEDED')
 GROUP BY d.id, d.title, d.locked_revision
HAVING bool_or(so.revision_number <> d.locked_revision);

-- Self-approvals. Also must always be empty.
SELECT so.document_id, so.approver_id, so.signed_at
  FROM sign_offs so JOIN documents d ON d.id = so.document_id
 WHERE so.approver_id = d.author_id AND so.decision = 'APPROVE';

-- Approver responsiveness: who is the bottleneck, and by how much?
SELECT u.full_name, count(*) AS decisions,
       round(avg(EXTRACT(EPOCH FROM (so.signed_at - l.occurred_at)) / 3600.0), 1) AS avg_hours,
       count(*) FILTER (WHERE so.on_behalf_of_id IS NOT NULL) AS via_delegation
  FROM sign_offs so
  JOIN users u ON u.id = so.approver_id
  JOIN document_transition_log l ON l.document_id = so.document_id
       AND l.to_status = 'PENDING_REVIEW' AND l.revision_number = so.revision_number
 WHERE so.signed_at > now() - INTERVAL '90 days'
 GROUP BY 1 ORDER BY avg_hours DESC;

-- Revision churn: documents cycling repeatedly through review signal a process problem.
SELECT document_id, count(*) AS revision_requests,
       max(revision_number) AS revisions
  FROM document_transition_log
 WHERE trigger = 'RequestRevision' AND occurred_at > now() - INTERVAL '180 days'
 GROUP BY 1 HAVING count(*) >= 3 ORDER BY 2 DESC;
```

The second and third queries are the ones an auditor will effectively ask, and having them written, scheduled, and alerting is the difference between a workflow that is compliant and one that is merely intended to be.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Recording partial approvals | log only the final `Approved` Transition | log every sign-off as a self-Transition | Every sign-off. In this domain the accumulation *is* the process, and the log is the product. |
| `Rejected` terminality | Terminal | non-Terminal, reopenable | Non-Terminal. Rejection is a normal step, and forcing a new document loses the history that explains the change. |
| Sign-offs after a revision | carry forward | `resetSignOffs` on the cycle back to `Draft` | Reset, plus a schema check. Publishing with stale approvals is the worst defect this domain has. |
| Approver role | resolved at evaluation time | frozen on the sign-off | Frozen. Otherwise an org-chart change retroactively invalidates a valid approval. |
| Quorum rule | hard-coded per document type | data on the workflow definition, validated at save | Data. Legal teams change quorum rules far more often than engineers deploy. |
| Guard result | boolean | progress object naming who is still needed | Progress. It drives the dashboard, the reminder, and the escalation. |
| Self-approval | rely on process | Guard plus schema constraint | Both. It is the most common audit finding and costs one predicate. |
| One person filling two role slots | allow | require distinct approvers | Require distinct. Otherwise "1 Legal + 1 Finance" is satisfiable by one dual-hatted person. |
| Content storage | diffs | full snapshots per revision | Snapshots. Reconstruction by replaying diffs fails at exactly the wrong moment. |
| Content integrity | trust the lock | lock plus a content hash recorded on each sign-off | Both. The lock prevents; the hash detects when some other path did it anyway. |
| Rollback | overwrite/delete later revisions | create a new revision equal to the target | New revision. Rewritable history has no audit value. |
| Content changes with no State change | leave unlogged | log as a self-Transition | Log them. "What happened to this document" must have no holes. |
| Log mutability | append-only by convention | revoked grants plus rules | Enforced. A log an application bug can edit is not an audit trail. |
| Tamper evidence | trust the database | hash-chain each entry to its predecessor | Chain it where the compliance regime demands it: one column buys detectability. |
| Comments | a separate thread feature | attached to the Transition that carried them | On the Transition. The reason for a decision must be inseparable from the decision. |
| Duplicate `approve` click | client-supplied idempotency key | natural key `(documentId, revision, approver, decision)` | Natural key — it is already the uniqueness constraint the domain requires; return the first outcome with `200`. |
| Stalled reviews | wait indefinitely | SLA timer to `Escalated`, then bounded auto-rejection | Timers. Human Triggers do not arrive on schedule. |
| Escalation | replace the approver set | add delegates to it | Add. A returning approver must not be locked out of their own document. |
| Delegated approval | record the delegate only | record actor, principal, and delegation id | All three. "Approved by X" when the rule named Y is an audit finding. |
| Approval shelf life | approvals last forever | `approvalExpiry` timer to `Expired` | Expire them. Eight-month-old approvals on a just-published document are not approvals. |
| Published endings | delete or overwrite | `Superseded` / `Retracted`, both retrievable | Retrievable. Anything ever relied upon must remain readable. |

## Interview Angle

- The decisive question is what happens to collected approvals when the author revises the document. Candidates who do not reset them have designed a system that publishes documents approved in a version nobody approved — and the follow-up "how would you *detect* that it happened anyway" separates people who prohibit from people who also verify.
- Ask how "1 legal, 2 of 4 engineering, and the author's manager in sequence" is expressed. A composable rule structure evaluated over the sign-off set is the expected answer; a hard-coded chain of `if`s is where the design starts calcifying.
- Ask what the Guard returns. A boolean is a weak answer; a progress result naming who is still needed is what powers the dashboard, the reminder, and the escalation, and it comes from the same evaluation.
- Ask whether the author can approve their own document, and whether one person holding both Finance and Legal roles can satisfy "1 Finance + 1 Legal." Both are one-line rules and both are standard audit findings when missing.
- Ask what the approver's sign-off record contains. If it does not include the revision number and a content hash, the trail records a click rather than a signature, and "the document changed after I approved it" becomes unanswerable.
- Ask how rollback works. Creating a new revision equal to an older one, with the intervening revisions intact, is right; deleting or overwriting is disqualifying in a domain whose product is its history.
- Ask what happens when an approver goes on leave. Timers to `Escalated`, delegates *added* rather than substituted, and the delegation recorded on the sign-off is the full answer.
- Ask how the approver's role is determined. Freezing it at signing time versus looking it up live is a subtle question with a concrete consequence: a reorganization retroactively invalidating past approvals.

## Key Takeaways

- When the Transition Log is the product, it changes the design: append-only enforced by grants and rules, actor and role and delegation as first-class columns, comments attached to Transitions, and hash-chaining where tamper evidence is required.
- Record every sign-off as its own logged self-Transition. The accumulation toward quorum *is* the process; logging only the final Transition to `Approved` destroys the trail.
- `resetSignOffs` on the cycle back to `Draft` is mandatory, and it must be backed by a schema constraint, because nothing about a document in `Approved` reveals whether its approvals match its current revision.
- Freeze the facts a decision depended on at the moment of the decision: the approver's role, the revision number, and a hash of the content they saw. Recomputing any of them later makes valid past approvals invalid.
- Express quorum as composable rules — all-of, N-of-M, N-per-role, sequential, blocking — evaluated over the sign-off set, held as configuration data, and returning progress rather than a boolean.
- Separation of duties (no self-approval, distinct people per role slot) costs two predicates and is the most common finding when absent. Enforce it in the Guard *and* in the schema.
- Store revisions as full immutable snapshots, not diffs, and implement rollback as a new revision equal to the target — history that can be rewritten has no audit value.
- Human Triggers do not arrive on schedule: every waiting State needs an SLA timer, escalation must *add* delegates rather than replace approvers, and approvals themselves need a shelf life.
- Published documents end by being superseded or retracted, never deleted; anything ever relied upon must remain retrievable.
- Ship the integrity queries — approvals not matching the published revision, self-approvals, hash-chain breaks — and run them on a schedule, because "must always be empty" is only true if something checks.

## Further Reading

- ISO 9001 clause 7.5 on control of documented information, and the SOX §404 control objectives for change approval — the source of the separation-of-duties, non-repudiation, and retention requirements this chapter models as Guards, constraints, and Terminal States rather than as policy prose.
