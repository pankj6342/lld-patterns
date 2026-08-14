# Observer Pattern for Audit Events

> Every pattern in this Part produces a fact worth recording — a permit, a deny, a delegated action, a proxy's peer decision — and none of them should know who is listening. The Observer pattern is how nine decision points feed one Audit Log without nine copies of the writing code.

**Depends on:** [Audit Log](../../part-2-domain-model/11-audit-log/README.md), [RBAC Engine Pattern](../01-rbac-engine-pattern/README.md), [PEP/PDP/PIP/PAP Pattern](../02-pep-pdp-pip-pap-pattern/README.md), [Chain of Responsibility for Middleware](../04-chain-of-responsibility-for-middleware/README.md), [Delegation and Impersonation Pattern](../06-delegation-and-impersonation-pattern/README.md), [Proxy Pattern for Gateways](../09-proxy-pattern-for-gateways/README.md)
**Used by:** [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [Part VI — Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md), [Part VII — Interview Checklist](../../part-7-interview-guide/05-interview-checklist/README.md)
**Trust relationship:** all three — every decision point this Part built (RBAC engine, PDP, middleware chain, delegation, proxy) fires across all three relationships, and every one of them needs the same decoupled path to Audit.

## Core Idea

Look back across this Part and count how many components now produce a fact that belongs in the [Audit Log](../../part-2-domain-model/11-audit-log/README.md): the [RBAC engine](../01-rbac-engine-pattern/README.md)'s permit or deny, the [PDP](../02-pep-pdp-pip-pap-pattern/README.md)'s reasoned decision, each link in the [middleware chain](../04-chain-of-responsibility-for-middleware/README.md) that rejects a request, a [delegated or impersonated](../06-delegation-and-impersonation-pattern/README.md) action's dual identity, and a [proxy](../09-proxy-pattern-for-gateways/README.md)'s peer-authorization outcome. If each of those calls an `AuditWriter` directly, adding a second Audit sink — a SIEM export, a compliance archive, a real-time fraud-detection stream — means editing five call sites, in five places, and the sixth one added next quarter will be missed exactly the way the nineteenth `role == "admin"` check was missed in [Chapter 1](../01-rbac-engine-pattern/README.md).

The Observer pattern is the structural fix: a decision point **publishes** the fact that something happened, and has no reference to, and no knowledge of, who consumes it. [Audit Log](../../part-2-domain-model/11-audit-log/README.md)'s two write paths — transactional for privilege changes, buffered for decisions — are what Observers are attached to, not something Observers replace.

## Concept

### What is being decoupled, precisely

The pattern separates two things that keep getting welded together by convenience: **deciding** and **recording that a decision was made**. A PDP's job is to evaluate a Policy and return a Decision; whether that Decision is written to Postgres, streamed to Kafka, forwarded to a SIEM, or all three, is not a fact the PDP should need to change code to support.

```mermaid
flowchart LR
    subgraph SUBJECTS["Subjects — fire an event, know nothing about consumers"]
        S1["RBAC engine<br/>hasPermission returns"]
        S2["PDP<br/>decide returns"]
        S3["Middleware chain<br/>a link rejects"]
        S4["Delegation<br/>impersonated action taken"]
        S5["Proxy<br/>peer authorization decided"]
    end
    subgraph BUS["Event channel — in-process list, or an outbox row"]
        EV["AuthzDecisionEvent /<br/>AuthnOutcomeEvent /<br/>PrivilegeChangeEvent"]
    end
    subgraph OBS["Observers — added without touching a Subject"]
        O1["Audit-store writer<br/>Part II ch.11's two write paths"]
        O2["SIEM forwarder"]
        O3["Real-time anomaly detector<br/>— forty denies in 90 seconds"]
        O4["Metrics — decision latency,<br/>deny rate per Policy version"]
    end
    S1 --> EV
    S2 --> EV
    S3 --> EV
    S4 --> EV
    S5 --> EV
    EV --> O1
    EV --> O2
    EV --> O3
    EV --> O4
```

Every arrow into `EV` is a publish with no return value the Subject waits on. Every arrow out of `EV` is a consumer the Subject has never heard of. Adding O4 next month touches nothing upstream of the channel.

### The event, not the mechanism, is the contract

The pattern's actual discipline lives in the event's shape, not in whether the fan-out is an in-process `List<Observer>` or a message broker. [Audit Log](../../part-2-domain-model/11-audit-log/README.md) already specified what a record needs to answer "who did what, under what authority, when" — the event published here is that record's payload, assembled once, at the one place that has every field available:

```java
package com.handbook.authzrbac.audit;

public sealed interface SecurityEvent {
    Instant occurredAt();
    String requestId();                 // threads the event across every boundary it crossed

    record AuthzDecision(
        Principal principal, String actor,      // actor set only when delegated — never collapsed
        String action, String resourceType, String resourceId,
        Decision decision, String reasonCode, int policyVersion,
        Instant occurredAt, String requestId) implements SecurityEvent {}

    record PrivilegeChange(
        String subjectId, String grantId, String changeType,   // GRANTED | REVOKED | EXPIRED
        String granterId, Instant occurredAt, String requestId) implements SecurityEvent {}
}
```

Two things about this shape are load-bearing, both inherited without modification from earlier chapters. The `actor` field is separate from `principal` because [Delegation and Impersonation](../06-delegation-and-impersonation-pattern/README.md) requires the acting identity and the on-behalf-of identity to never collapse into one — an Observer that only sees `principal` cannot reconstruct who really clicked the button. And `PrivilegeChange` is its own event type, not a specialization of `AuthzDecision`, because [Audit Log](../../part-2-domain-model/11-audit-log/README.md)'s transactional write path applies to it and must not apply to the high-volume decision stream.

### Where the Subject's obligation ends

The Subject's contract is narrow and each of the three lines below closes a specific way this goes wrong in practice:

- **Publish exactly once per decision**, synchronously with respect to *deciding*, but never blocked *by* a slow Observer. A [PDP](../02-pep-pdp-pip-pap-pattern/README.md) that waits for a SIEM forwarder's HTTP call before returning its Decision has turned an availability dependency of the audit pipeline into an availability dependency of every authorized request.
- **Publish the event whether the Decision was Permit or Deny.** [Audit Log](../../part-2-domain-model/11-audit-log/README.md) recorded permits as the compliance trail and denies as the intrusion signal; a Subject that only fires on deny has silently deleted half the record.
- **Never decide differently because an Observer might fail.** The Subject's decision and its announcement are separate concerns, and coupling them (`if audit write fails, deny the request`) reintroduces exactly the availability coupling the pattern exists to remove — for the buffered path. [Audit Log](../../part-2-domain-model/11-audit-log/README.md)'s *transactional* path for privilege changes is the deliberate, narrow exception, and it is enforced at the write path, not by making the Subject synchronous with an Observer.

### The one place fan-out is allowed to matter: durability

An in-process `List<Observer>` is correct for metrics and for anything that tolerates loss. It is the wrong mechanism for anything Audit-grade, because a crash between "decision made" and "observer notified" silently drops the record — and [Audit Log](../../part-2-domain-model/11-audit-log/README.md) named silent loss as unacceptable for exactly this family of event. The fix is not a smarter in-process list; it is publishing into a durable, local, ordered buffer (the same construction [Audit Log](../../part-2-domain-model/11-audit-log/README.md)'s buffered write path already specified) and letting the fan-out to SIEM, metrics, and anomaly detection happen from consumers of that buffer rather than from direct calls inside the request path.

```mermaid
sequenceDiagram
    autonumber
    participant PDP as PDP
    participant BUF as Durable local buffer
    participant AUD as Audit store (writer)
    participant SIEM as SIEM forwarder
    participant ANO as Anomaly detector

    Note over PDP: decide() returns Permit/Deny — this line never blocks on any Observer
    PDP->>BUF: publish(AuthzDecision) — fire and forget, durable
    Note over BUF: crash-safe: survives a PDP restart between publish and delivery
    par fan-out, independent of each other
        BUF->>AUD: deliver
        BUF->>SIEM: deliver
        BUF->>ANO: deliver
    end
    Note over AUD,ANO: SIEM being down does not affect AUD.<br/>AUD being slow does not affect ANO.<br/>None of them affect the PDP.
```

This is the same shape [Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md) and the Event/Notification handbook's chain (`Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ`) describe for propagating a fact to parties who don't know each other — cited there by name, and worth citing again here: **Observer is the same idea at in-process scale, and Pub-Sub is what Observer becomes once "the consumers" live in different processes and might be down independently.** A system that starts with in-process Observers and later needs a SIEM in another region has not changed patterns; it has moved the same contract onto a broker.

### What an Observer must not be allowed to do

An Observer that can veto the Subject's decision, or that the Subject waits on before proceeding, is not an Observer — it has become a second [PEP](../02-pep-pdp-pip-pap-pattern/README.md) with none of the reasoning that a real one requires (no reason codes, no PIP-supplied attributes, no [Audit](../../part-2-domain-model/11-audit-log/README.md) of *its own* decision). If a real business need exists to block on an external check — a fraud service that can hold a transaction — that is a legitimate additional PEP in the [middleware chain](../04-chain-of-responsibility-for-middleware/README.md) or PDP composition, named and reasoned about as such, not an audit consumer quietly promoted to a gate.

## Architecture / Flow

### Every Part V pattern feeding one channel

```mermaid
flowchart TB
    subgraph DECIDERS["Decision points from this Part"]
        RBAC["RBAC engine<br/>ch.1"]
        PDP2["PDP<br/>ch.2"]
        MW["Middleware chain link<br/>ch.4"]
        DEL["Delegated action<br/>ch.6"]
        PRX["Proxy peer decision<br/>ch.9"]
    end
    CH["Event channel<br/>(durable local buffer,<br/>per Audit Log's buffered path)"]
    subgraph SINKS["Consumers — added without touching a Decider"]
        WR["Audit store writer"]
        SM["SIEM forwarder"]
        MT["Decision-latency /<br/>deny-rate metrics"]
        AN["Anomaly detector<br/>(forty denies, one Principal, 90s)"]
    end
    RBAC -->|AuthzDecision| CH
    PDP2 -->|AuthzDecision| CH
    MW -->|AuthzDecision, reason = which link| CH
    DEL -->|AuthzDecision, actor set| CH
    PRX -->|AuthzDecision, no resource| CH
    CH --> WR
    CH --> SM
    CH --> MT
    CH --> AN
```

Note that the middleware chain's event carries the same `reasonCode` field the chain's own rejection used — [Chain of Responsibility](../04-chain-of-responsibility-for-middleware/README.md) already named its links by what they check and what they reject with, so the audit event's reason is that name, not a re-derivation.

## Code

```java
package com.handbook.authzrbac.audit;

public interface SecurityEventPublisher {
    void publish(SecurityEvent event);      // durable, non-blocking w.r.t. the caller's decision
}

// A Subject calls exactly this, and knows nothing else exists downstream.
final class DecisionAnnouncingPdp implements PolicyDecisionPoint {
    private final PolicyDecisionPoint delegate;
    private final SecurityEventPublisher events;
    // ...
    public Decision decide(AuthorizationRequest request) {
        Decision d = delegate.decide(request);                         // deciding is untouched
        events.publish(toEvent(request, d));                           // announcing is separate, never awaited
        return d;                                                      // returns regardless of publish outcome
    }
}

// Adding a consumer touches ONLY this file, never a Decider:
final class SiemForwardingObserver implements Consumer<SecurityEvent> {
    public void accept(SecurityEvent e) { /* ship to SIEM, retried independently of Audit */ }
}
```

The `decide` method's shape is the whole pattern: one call to the real decision, one call to announce it, and a return that does not depend on the second call's outcome.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Coupling of deciding and announcing | Inline call to an `AuditWriter` inside every Decider / publish an event, decouple consumers | Decouple. A direct call means every new consumer is a change to every Decider — the same nineteen-call-site problem [Chapter 1](../01-rbac-engine-pattern/README.md) fixed for permission checks, recreated for audit. |
| Publish blocking | Await the audit write before returning a Decision / fire-and-forget into a durable buffer | Fire-and-forget into a durable local buffer for decisions. Awaiting turns an audit sink's latency into every request's latency. |
| The one exception | Treat all events the same / make privilege changes synchronous and transactional | Exception, per [Audit Log](../../part-2-domain-model/11-audit-log/README.md): a Grant write and its audit record commit together. Decisions do not need this because a lost decision record is not a missing control point the way a lost Grant record is. |
| Mechanism | In-process observer list always / durable buffer with fan-out consumers | In-process is fine for metrics; anything Audit-grade needs the durable buffer, because a crash between decide and notify must not silently drop the record. |
| Observer authority | Let an Observer veto or block the Subject / Observers never gate | Never gate. A blocking, decision-altering "Observer" is an unreasoned PEP wearing an Observer's name — make it a real, named PEP instead. |
| Relationship to Pub-Sub | Treat as unrelated to distributed messaging / recognize it as the same pattern at smaller scale | Same pattern. The Event/Notification handbook's Delivery/Ack/Retry/DLQ chain is what this becomes once consumers live in other processes — moving to a broker later is not a pattern change. |
| Event granularity | One generic `Event` type with a string tag / typed sealed events per family | Typed. `AuthzDecision` and `PrivilegeChange` need different durability guarantees, and a sealed interface makes that a compile-time distinction rather than a string comparison at the consumer. |

## Interview Angle

- The strongest opening move: name that decoupling *deciding* from *recording the decision* is the point, and that the reason is the same one motivating every other pattern in this Part — a direct call from N decision points to an audit writer is N places to update when a SIEM export is added.
- Expect "does the request wait for the audit write?" The differentiated answer is Audit Log's own split: decisions are fire-and-forget into a durable buffer; privilege changes (Grants) are the deliberate exception and commit transactionally with the change.
- A sharp follow-up is "what if the audit consumer is down?" — the answer is that a Subject never changes its decision because an Observer might fail, and durability is bought by buffering the publish, not by blocking the Decider.
- Volunteering that this is Observer at in-process scale and the Event/Notification handbook's Pub-Sub chain is the identical contract at distributed scale signals having seen the same shape recur, which is the through-line of this whole book.
- A weak answer lets a fraud-detection "observer" block the transaction. The correct move is naming that as a real PEP with its own reasoning and Audit trail, not an audit consumer quietly promoted to a gate.
- "How do you add a new audit destination without redeploying every service that makes authorization decisions?" is really asking whether the candidate has internalized that the event schema, not the transport, is the actual contract.

## Key Takeaways

- Every decision point built in this Part — RBAC engine, PDP, middleware chain, delegated action, proxy — produces a fact worth recording, and none of them should hold a reference to who consumes it.
- The Subject publishes a typed event and returns; it never awaits an Observer and never changes its decision because one might fail. Blocking on an audit sink turns its latency into every request's latency.
- The event's shape carries what [Audit Log](../../part-2-domain-model/11-audit-log/README.md) requires: a separate `actor` field so delegation is never collapsed into a single identity, and `PrivilegeChange` as its own type because it needs transactional, not buffered, durability.
- In-process Observer lists are fine for metrics. Anything Audit-grade needs a durable local buffer, because a crash between deciding and notifying must not silently drop the record.
- No Observer gates the Subject. A consumer that can block or veto a decision is an unreasoned enforcement point wearing an Observer's name — give it a real PEP role instead.
- This is the same contract as the Event/Notification handbook's `Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ` chain, at smaller scale. Moving consumers to a broker later is a transport change, not a pattern change.
- Adding a new consumer — SIEM, anomaly detection, metrics — touches the consumer's own code only, never a Decider. That is the entire return on the indirection.
- This closes Part V. Next: [Part VI, Case Studies](../../part-6-case-studies/) — every pattern from this Part, and every architecture from Part III, instantiated in twelve fully worked systems, starting with [Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md).
