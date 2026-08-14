# Revocation and Logout Everywhere

> "Log out everywhere" is not a database write. It is a broadcast to every party that ever cached a decision about this Principal, and the honest answer to "when does it take effect" is the slowest of them.

**Depends on:** [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Session](../../part-2-domain-model/07-session/README.md), [Token](../../part-2-domain-model/08-token/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Session vs Token Architecture](../../part-3-architecture/08-session-vs-token-architecture/README.md), [Key Management and Rotation](../04-key-management-and-rotation/README.md)
**Used by:** [Distributed Authorization Caching](../06-distributed-authorization-caching/README.md), [Consistency of Permission Changes](../09-consistency-of-permission-changes/README.md), [Failure Modes and Fallback](../10-failure-modes-and-fallback/README.md), [Part V — Observer Pattern for Audit Events](../../part-5-design-patterns/10-observer-pattern-for-audit-events/README.md), [Part VI — Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md), [Part VI — SSO Portal for Enterprise](../../part-6-case-studies/08-sso-portal-for-enterprise/README.md)
**Trust relationship:** primarily UI-to-service — a human clicking "sign out of all devices," or an administrator terminating a compromised account. Also service-to-service, where revoking a *service account* has no refresh boundary and no human to re-authenticate, and is therefore a strictly harder version of the same problem.

## Core Idea

A [Session](../../part-2-domain-model/07-session/README.md) is revoked by deleting a row, and the next request fails. A [Token](../../part-2-domain-model/08-token/README.md) cannot be revoked at all, because the system holds nothing it controls — [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) established this as the defining property, not a defect.

What makes revocation a *distributed systems* chapter rather than a modelling one is that neither statement is the whole picture in a real system. By the time a revocation is requested, the decision "this Principal may act" has been copied into a dozen places: minted access Tokens on devices, refresh-token families, resolved-Grant caches in nineteen services, in-flight internal Tokens mid-chain, a federated Identity Provider's session, a third-party client's consent, and every long-lived connection already authenticated. **Revocation is the problem of retracting a decision from every copy**, and its latency is the maximum over all of those paths, not the minimum.

The correct model for that retraction is the **Event/Notification handbook**'s chain — `Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency` — and this chapter uses that vocabulary deliberately rather than inventing a parallel one, because a revocation broadcast has every property that chain exists to reason about.

## Concept

### What must actually be retracted

The scope is wider than the phrase "log out" suggests. Each row below is a separate copy of the decision, with its own retraction mechanism and its own latency.

| Copy of the decision | Retraction mechanism | Latency |
|---|---|---|
| Session rows across devices | `DELETE` / `revoked_at` on every row for this Identity | One request |
| Refresh-token families | Revoke the family — subsequent exchange fails ([Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md)) | One request, at the next refresh attempt |
| Access Tokens already on devices | None natively — expiry, denylist, or privilege version | ≤ remaining lifetime |
| Internal audience-scoped Tokens mid-chain | None — they are 60 seconds old and will not be re-minted | ≤ 60 s |
| Resolved-Grant caches in every service | TTL expiry, or a push invalidation ([Chapter 6](../06-distributed-authorization-caching/README.md)) | ≤ TTL, or propagation delay |
| The federated IdP's own session | OIDC back-channel logout, if implemented on both sides | Propagation delay, or never |
| Third-party client consents | Revoke the consent [Grant](../../part-2-domain-model/10-grant-and-delegation/README.md) — their live access Token survives to `exp` | ≤ their Token lifetime |
| **Long-lived authenticated connections** — WebSocket, SSE, gRPC streams | Nothing, unless explicitly closed | **Unbounded — until the connection drops** |
| Queued jobs carrying this subject | Re-resolve the Principal at execution, per [Chapter 1](../01-token-propagation-across-services/README.md) | At execution time |
| Service-account credentials | Delete the registration entry, revoke the secret, remove the Grant | ≤ certificate lifetime |

Two rows deserve to be pulled out because they are the ones routinely missing from designs.

**Long-lived connections are the most-forgotten copy.** A WebSocket authenticated at connection time keeps streaming after the Session behind it is revoked, potentially for hours, because nothing re-checks. The same is true of a gRPC stream and of an mTLS connection whose certificate has since expired ([Chapter 2](../02-mtls-and-service-identity/README.md)). Two mechanisms fix it, and both are needed: **bound the connection lifetime** so authentication is re-established periodically, and **subscribe the connection handler to revocation events** so an explicit close can be issued for the affected subject.

**The federated IdP session is a boundary the organization may not control.** [Part III, Chapter 6](../../part-3-architecture/06-sso-and-federation/README.md) states the honest number: disabling a user at the IdP does not end Service Provider sessions, and unless back-channel logout or SCIM deprovisioning is wired up, the real deprovisioning latency is the SP's absolute session lifetime.

### The four mechanisms, and what each actually costs at scale

[Token](../../part-2-domain-model/08-token/README.md) tabulated these as modelling options. Here they are as distributed-systems commitments.

**Short expiry — the baseline, and the only one with no new dependency.** Access Tokens live 5–15 minutes externally and 60 seconds internally, and the exposure window is bounded by that number. Its value is that it works during a partition, requires no coordination, and cannot fail. Its limit is that the window is a floor: there is no mechanism to go below it.

**Denylist by `jti` — buys precision, sells statelessness.** Every verifier consults a revocation set. The set is small (only revocations, self-pruning at `exp`, per [Token](../../part-2-domain-model/08-token/README.md)), so it caches well — but the cost must be stated honestly: a mandatory per-request revocation lookup is a Session store with extra cryptography ([Part III, Chapter 8](../../part-3-architecture/08-session-vs-token-architecture/README.md)). The distributed question it raises is the one nobody wants: **if the denylist store is unreachable, does the verifier accept or reject?** That is a fail-open/fail-closed decision, and it is [Chapter 10](../10-failure-modes-and-fallback/README.md).

**Privilege version (`pv`) — the best default for privileged Principals.** The Token carries the version at minting; the verifier compares against a current counter. One tiny keyed read, invalidation on the *actual triggering event* (any [Grant](../../part-2-domain-model/10-grant-and-delegation/README.md) change bumps it) rather than on someone remembering to call a revocation API, and the window collapses to one request. Its distributed cost is that the counter must be readable in-region by every verifier, which is a small, highly cacheable, replicable dataset — far easier than a Session store, and still a dependency.

**Revocation broadcast — the fan-out model, and the subject of the rest of this chapter.** Publish an event, every verifier maintains a local denylist, and no per-request remote read is needed. It converts the revocation window from *Token lifetime* into *propagation delay*, which is usually seconds. It is also the mechanism with the most ways to fail silently, which is why borrowing a delivery vocabulary matters.

### The revocation event, mapped onto the Event/Notification chain

The **Event/Notification handbook**'s chain is the right model, link by link:

| Link | What it is here | The specific failure it makes visible |
|---|---|---|
| **Event** | `PrincipalRevoked { subject, reason, privilege_version, jti?, effective_at, event_id }` — a fact, emitted once, in the same transaction as the authoritative write | An event emitted *before* the Grant row commits, so a subscriber invalidates and then re-reads the pre-change state |
| **Topic / Channel** | A revocation topic every verifying service consumes, sized for low latency rather than throughput | Routing revocations through the same queue as bulk business events, where they queue behind a backlog |
| **Subscription** | One durable subscription **per service instance**, not per service — every process holds its own cache and every process must be told | A shared consumer group: one instance acknowledges and the other nineteen never learn |
| **Delivery** | Push to every subscriber, at-least-once | A subscriber that is scaled to zero, restarting, or partitioned |
| **Acknowledgment** | Each instance acknowledges after its local denylist and cache are updated — not on receipt | Acking on receipt, which reports convergence that has not happened |
| **Retry / DLQ** | Redelivery with backoff; a revocation that lands in a dead-letter queue is a **security incident** | A DLQ nobody watches, holding a revocation for a terminated administrator |
| **Ordering / Idempotency** | Monotonic `privilege_version` per subject; duplicate delivery is harmless because a denylist insert is idempotent | "Last event wins" applied to a revoke → grant → revoke sequence that arrives out of order, re-granting access |

Four positions follow from that mapping, and each is a design rule rather than an observation.

**The subscription is per instance.** This is the single most common structural mistake. Revocation invalidates *process-local* caches, so a consumer group that delivers each event once per service leaves every other replica stale. The correct shape is a fan-out where every process receives every revocation.

**Acknowledgment means "my local state reflects this," not "I received the bytes."** Only then is the acknowledgment set a usable convergence signal, and only then can the lagging subscriber be identified.

**Ordering is solved by a monotonic version, not by delivery ordering.** A subscriber that receives `pv: 9` then `pv: 7` keeps 9. Attempting to guarantee global ordering across a fan-out to hundreds of instances is far harder than making the payload order-independent, and getting it wrong re-grants revoked access — the worst available failure.

**A revocation in a DLQ is an incident.** It means one or more verifiers are still honouring credentials the system believes are dead, and nobody knows which. It gets an alert with a page, not a dashboard, and the runbook's fallback is the blunt instrument: bump the privilege version so the stale verifiers fail closed on their next request anyway, or in the extreme, rotate the signing key ([Chapter 4](../04-key-management-and-rotation/README.md)) and accept the mass re-authentication.

### The propagation-delay window is a named risk

Between the authoritative write and the last subscriber's acknowledgment there is a window in which the system is **inconsistent about authority**: some verifiers deny, some permit, and the same request would succeed or fail depending on which node received it.

That window has three components, and each is measurable:

```
propagation delay  =  emit latency (event published after commit)
                    + broker delivery latency
                    + subscriber apply latency (local cache write)
                    + straggler tail (restarting, partitioned, or scaled-to-zero instances)
```

The first three are typically tens of milliseconds to a couple of seconds. **The straggler tail is what makes the number honest**, and it is unbounded unless something else bounds it. Which is the argument for defense in depth rather than for a better broker: the broadcast is the *fast path*, and a short TTL on the resolved-Grant cache plus a short Token lifetime is the *floor* that holds when the fast path fails. A design that relies on broadcast alone has an unbounded revocation latency whenever a subscriber is unhealthy, and it will not know.

### Service-account revocation is harder

Revoking a human is comparatively easy because there is a refresh boundary where claims are re-resolved and a human who can re-authenticate. A workload has neither.

| | Human Principal | Service-account / workload Principal |
|---|---|---|
| Refresh boundary where claims re-resolve | Yes — every 5–15 minutes | Often none — it re-mints from its own Credential |
| Someone to re-authenticate afterwards | Yes | No. Revocation means the workload *stops working* |
| Primary retraction lever | Delete Sessions, revoke refresh families | Delete the registration entry so renewal fails ([Chapter 2](../02-mtls-and-service-identity/README.md)); revoke the secret-manager credential; remove the [Grant](../../part-2-domain-model/10-grant-and-delegation/README.md) |
| Effective latency | One request to one refresh interval | ≤ certificate lifetime, ≤ cached-credential TTL |
| Blast radius of getting it wrong | One person is annoyed | A pipeline stops, a payment path fails — so revocation is *hesitated over*, which is the real risk |

The last row is the important one. Because revoking a workload breaks something, it is delayed, scoped narrowly, or done partially — and a partially revoked service account with a cached credential in one region is exactly the persistence mechanism an attacker wants. Two mitigations: **one identity per workload** so revocation is surgical rather than fleet-wide ([Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md)), and **certificate lifetimes short enough that "stop renewing" is a complete revocation** rather than the first step of one.

## Architecture / Flow

### The fan-out, with acknowledgments and one lagging subscriber

```mermaid
sequenceDiagram
    autonumber
    participant ADM as Admin console
    participant AS as Auth service (authority)
    participant DB as Grant / Session store
    participant TOP as Revocation topic
    participant S1 as orders-svc instance 1
    participant S2 as payments-svc instance 1
    participant S3 as reporting-svc instance 4<br/>(GC pause, then a restart)
    participant ATT as Holder of a still-valid access Token

    Note over ADM,AS: ── 🌐 internal admin surface → 🏢 INTERNAL NETWORK ──
    ADM->>AS: terminate all access for u_5512 (reason: credential_compromised)
    AS->>DB: revoke Sessions + refresh families, bump privilege_version 7 → 8
    Note over DB: ONE committed write. The truth is now unambiguous at 14:22:03.000
    DB-->>AS: committed
    AS->>TOP: publish PrincipalRevoked {sub: u_5512, pv: 8,<br/>reason: credential_compromised, event_id: e_9f2, effective_at: 14:22:03}
    Note over AS,TOP: emitted AFTER commit — an event published first would let a<br/>subscriber invalidate and then re-read the pre-change state

    TOP->>S1: deliver e_9f2
    S1->>S1: apply — drop cached Grants for u_5512, denylist pv < 8
    S1-->>TOP: ACK at 14:22:03.180 (after applying, not on receipt)
    TOP->>S2: deliver e_9f2
    S2->>S2: apply
    S2-->>TOP: ACK at 14:22:03.240

    TOP->>S3: deliver e_9f2
    Note over S3: 🚨 no ACK — paused, then restarts and loses its<br/>in-memory position. This instance still holds<br/>u_5512's cached Grants at pv 7.
    TOP->>S3: redeliver (backoff 1 s, 2 s, 4 s …)

    rect rgb(255, 235, 235)
        Note over ATT,S3: ── THE PROPAGATION-DELAY WINDOW — a real, named risk ──
        ATT->>S1: request with the still-valid access Token (pv: 7)
        S1--xATT: 401 — pv 7 < 8, revoked
        ATT->>S3: the SAME request, same Token
        S3-->>ATT: 200 — S3 has not applied the revocation.<br/>The system is inconsistent about authority.
    end

    Note over S3,TOP: recovery — two independent bounds, and both are needed
    S3->>S3: cached Grants for u_5512 expire at TTL (≤ 60 s) — the FLOOR
    TOP->>S3: redelivery succeeds
    S3->>S3: apply
    S3-->>TOP: ACK at 14:22:11.400 — convergence complete, 8.4 s
    Note over TOP: convergence = LAST ack, not first. This number is the SLI,<br/>and its P99 belongs on a dashboard next to Token lifetime.
```

Four things this diagram is drawn to fix:

**The authoritative write commits before the event is published.** Reversing that order produces a subscriber that invalidates its cache, immediately re-reads, and caches the pre-change state — a self-inflicted permanent staleness that is very hard to diagnose.

**Acknowledgment happens after applying.** That is what makes the ack set a convergence signal rather than a delivery receipt.

**Convergence is the last acknowledgment.** The metric worth publishing is the P99 of last-ack latency and, separately, the count of subscribers whose ack is outstanding beyond a threshold — because that count is the number of places currently honouring revoked credentials.

**The TTL is what bounds the window when the broadcast fails.** The broadcast made revocation fast; the TTL made it *bounded*. Removing the TTL because "we have push invalidation now" is how a two-second window becomes an unbounded one during a subscriber outage.

### Logout everywhere, end to end

```mermaid
flowchart TB
    subgraph TRIGGER["The request"]
        T["User clicks 'sign out of all devices'<br/>— or an admin terminates a compromised account.<br/>Same fan-out, different reason code."]
    end
    subgraph AUTH["🏢 AUTHORITY — one transaction"]
        A1["Revoke every Session row for this Identity"]
        A2["Revoke every refresh-token family"]
        A3["Bump privilege_version"]
        A4["Write the Audit record — same transaction<br/>as the privilege change (Part II ch.11)"]
    end
    subgraph FAN["Fan-out — the Event/Notification chain: Topic → Subscription → Delivery → Ack"]
        F1["Every service instance:<br/>drop cached Grants, apply pv floor"]
        F2["Edge gateways: drop cached Principals"]
        F3["Long-lived connection handlers:<br/>CLOSE WebSocket / SSE / gRPC streams<br/>for this subject — the most-forgotten copy"]
        F4["🏛️ Federated IdP: OIDC back-channel logout<br/>(crosses a trust-domain boundary —<br/>best-effort, and often not implemented)"]
        F5["Third-party clients holding consent:<br/>consent Grant revoked → their next refresh fails.<br/>Their live access Token survives to ITS exp."]
    end
    subgraph BOUND["What remains true regardless of fan-out success"]
        B1["Access Tokens on devices: valid ≤ remaining lifetime"]
        B2["Internal Tokens mid-chain: valid ≤ 60 s"]
        B3["Grant caches: stale ≤ TTL"]
        B4["Queued jobs: re-resolve the Principal at execution,<br/>so a 3-hour-old message does not resurrect access"]
    end
    T --> AUTH
    AUTH --> FAN
    AUTH --> BOUND
    ANS["'When is the user logged out everywhere?'<br/>= MAX over every path above.<br/>Typically: propagation delay (seconds) for the fast paths,<br/>Token lifetime for the devices, and — if a subscriber is<br/>unhealthy — the cache TTL.<br/>A design that answers 'immediately' has not enumerated the copies."]
    BOUND --> ANS
    FAN --> ANS
```

### The ordering hazard, and why version beats ordering

```mermaid
flowchart LR
    subgraph SEQ["What the authority did, in order"]
        E1["14:00 revoke admin role → pv 8"]
        E2["14:05 re-grant after review → pv 9"]
        E3["14:09 revoke again, incident → pv 10"]
        E1 --> E2 --> E3
    end
    subgraph BAD["❌ Subscriber applying 'last event wins' on ARRIVAL order"]
        B1["arrives: pv 10 (revoked)"]
        B2["arrives late, redelivered: pv 9 (granted)"]
        B3["state: GRANTED.<br/>A revocation has been undone by a<br/>retried older event. Silent, and the<br/>worst outcome available."]
        B1 --> B2 --> B3
    end
    subgraph GOOD["✅ Subscriber applying MONOTONIC version"]
        G1["arrives: pv 10 → local floor = 10"]
        G2["arrives: pv 9 → 9 < 10, DISCARDED"]
        G3["state: REVOKED.<br/>Order-independent, duplicate-safe,<br/>and no broker ordering guarantee needed."]
        G1 --> G2 --> G3
    end
    NOTE["The general rule: make the payload order-independent rather than<br/>making the channel ordered. A fan-out to hundreds of instances<br/>cannot be globally ordered cheaply, and the failure mode of trying<br/>is re-granting revoked access."]
    GOOD -.-> NOTE
```

Idempotency follows for free from the same shape: a denylist insert keyed by `jti` and a monotonic `pv` floor are both idempotent, so at-least-once delivery needs no deduplication layer. That is the property that lets the delivery guarantee stay at at-least-once, which is the only guarantee a broker gives cheaply.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Baseline revocation mechanism | Short expiry only / denylist / privilege version / broadcast | Short expiry as the non-negotiable floor, privilege version for privileged Principals, broadcast as the fast path. All three, because each covers the others' failure. |
| Denylist placement | Central store read per request / local denylist populated by broadcast | Local, populated by broadcast, with a short TTL as the floor. A mandatory central read per request is a Session store with extra cryptography. |
| Subscription granularity | One per service (consumer group) / one per service **instance** | Per instance. Revocation invalidates process-local caches, so a consumer group leaves every other replica stale — the most common structural error here. |
| Acknowledgment semantics | Ack on receipt / ack after applying | After applying. Otherwise the ack set reports a convergence that has not happened. |
| Ordering strategy | Require ordered delivery / monotonic version in the payload | Monotonic version. Global ordering across a large fan-out is expensive, and the failure mode of getting it wrong is re-granting revoked access. |
| Event emission | In the same transaction as the write / after commit | After commit, with an outbox so it cannot be lost. Publishing first lets a subscriber invalidate and re-read stale state. |
| Revocation in a DLQ | An operational ticket / a paged security incident | A paged incident. It means unknown verifiers are still honouring dead credentials, and the fallback is a privilege-version bump or, in extremis, key rotation. |
| Keeping cache TTLs after adding push invalidation | Remove them, push is faster / keep them short as a floor | Keep them. Push makes revocation fast; TTL makes it bounded when push fails. |
| Long-lived connections | Authenticate at connect / bound the lifetime **and** close on revocation | Both. A stream authenticated once can outlive a revoked Session by hours, and nothing else in the design notices. |
| Federated deprovisioning | Rely on IdP disablement / back-channel logout or SCIM, plus a short SP absolute session | Wire up back-channel logout where possible and keep SP absolute sessions short, because otherwise the SP session lifetime *is* the deprovisioning latency. |
| Service-account revocation | Revoke the shared account / one identity per workload, stop renewal | Per-workload identity plus short certificate lifetimes, so "stop renewing" is a complete revocation rather than its first step. |
| Denylist store unavailable | Accept (fail open) / reject (fail closed) | Fail closed for anything privileged, and the reasoning is [Chapter 10](../10-failure-modes-and-fallback/README.md)'s. Designing this in advance is the point — the default is always wrong. |
| Reporting revocation latency | "Immediately" / a measured P99 of last-ack convergence plus the Token-lifetime floor | Measured, and published next to Token lifetime. It is a stated design parameter, not a hope. |

## Interview Angle

- "The user clicks log out — what happens?" is the question this chapter exists for, and the complete answer enumerates the copies: Session rows, refresh families, access Tokens on devices, cached Grants in every process, long-lived connections, the federated IdP session, and third-party consents. Then it gives a number that is the maximum, not the minimum.
- The highest-value structural point: revocation propagation is a publish/subscribe delivery problem, so it is reasoned about with the Event/Notification vocabulary — topic, per-instance subscription, delivery, acknowledgment-after-apply, retry, DLQ, ordering and idempotency. Naming the per-instance subscription requirement is the detail that lands.
- Volunteering that a revocation sitting in a dead-letter queue is a security incident rather than an ops ticket reframes the DLQ correctly: it is a set of verifiers still honouring credentials the system believes are dead.
- Ordering is a strong follow-up. A monotonic privilege version makes the payload order-independent and duplicate-safe, whereas "last event wins" on arrival order lets a retried older event undo a revocation.
- Long-lived connections are the detail almost nobody raises. A WebSocket authenticated at connect time survives revocation indefinitely unless the connection lifetime is bounded and the handler subscribes to revocation events.
- Service-account revocation is a good senior probe: no refresh boundary, no human to re-authenticate, and revoking it breaks something — which is why it gets hesitated over, and why one identity per workload plus a one-hour certificate lifetime is the real answer.
- A weak answer is "we keep a denylist, so JWTs are revocable." It is true and incomplete: it reintroduces a per-request lookup, and the follow-up is what the verifier does when that store is unreachable.

## Key Takeaways

- Revocation is the retraction of a decision from every copy of it, and its latency is the maximum over all copies: Sessions, refresh families, access Tokens, internal Tokens mid-chain, resolved-Grant caches, long-lived connections, a federated IdP's session, and third-party consents.
- Short expiry is the floor that always works, privilege version is the cheap precise lever for privileged Principals, and broadcast is the fast path. A design keeps all three because each covers the others' failure.
- The propagation-delay window — from the authoritative commit to the last subscriber's acknowledgment — is a real, nameable risk in which the system is inconsistent about authority: the same request succeeds on one node and fails on another.
- The Event/Notification handbook's chain is the correct model: `Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency`, and each link names a specific revocation failure.
- Subscriptions are per service *instance*, not per service, because revocation invalidates process-local caches. A shared consumer group acknowledges once and leaves every other replica stale.
- Acknowledge after applying, and treat the last acknowledgment — not the first — as convergence. The count of outstanding acknowledgments is the count of places currently honouring revoked credentials.
- Use a monotonic privilege version rather than relying on ordered delivery. Order-independent, idempotent payloads let at-least-once delivery suffice and prevent a retried older event from re-granting access.
- Publish the event after the authoritative write commits, via an outbox. Publishing first lets a subscriber invalidate its cache and immediately re-cache pre-change state.
- Keep short cache TTLs after adding push invalidation. Push makes revocation fast, TTL makes it bounded, and only the TTL holds when a subscriber is partitioned or restarting.
- A revocation in a dead-letter queue is a paged security incident, and the fallback is blunt: bump the privilege version, or rotate the signing key and accept mass re-authentication.
- Long-lived connections must be both lifetime-bounded and explicitly closed on revocation, or they outlive it by hours in silence.
- Revoking a service account has no refresh boundary and no human to re-authenticate, and it breaks something — which is why per-workload identities and short certificate lifetimes matter, so that ceasing renewal is itself a complete revocation.
- Next: [Distributed Authorization Caching](../06-distributed-authorization-caching/README.md) — the caches this chapter has been invalidating, and why they exist in the first place.
