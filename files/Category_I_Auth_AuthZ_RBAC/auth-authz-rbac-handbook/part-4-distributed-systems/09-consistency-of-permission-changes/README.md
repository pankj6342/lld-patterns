# Consistency of Permission Changes

> The direction of the change decides the consistency requirement. Adding privilege can be eventually consistent, because staleness under-permits and fails closed. Removing privilege cannot, because staleness means unauthorized access is still being served.

**Depends on:** [Revocation and Logout Everywhere](../05-revocation-and-logout-everywhere/README.md), [Distributed Authorization Caching](../06-distributed-authorization-caching/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md)
**Used by:** [Failure Modes and Fallback](../10-failure-modes-and-fallback/README.md), [Part V — RBAC Engine Pattern](../../part-5-design-patterns/01-rbac-engine-pattern/README.md), [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [Part VI — Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md), [Part VII — Optimization and Tradeoffs](../../part-7-interview-guide/04-optimization-and-tradeoffs/README.md)
**Trust relationship:** all three. A [Grant](../../part-2-domain-model/10-grant-and-delegation/README.md) change must converge across every verifier that serves a human, every workload that caches a peer's authority, and every external client whose Token or consent encodes the old state.

## Core Idea

[Chapter 5](../05-revocation-and-logout-everywhere/README.md) showed how a revocation is propagated and [Chapter 6](../06-distributed-authorization-caching/README.md) showed why every process holds a copy of the truth. This chapter answers the question both of them defer: **how fast must a permission change take effect everywhere, and what does the system promise?**

The formalization has two halves. First, an authorization system is a **bounded-staleness** system, not a strongly consistent one: without a distributed transaction spanning every process cache, every minted Token, and every device, there is no instant at which all parties agree. Claiming immediate consistency is the defect — the correct engineering output is a *measured bound* plus a fail-closed fallback when the bound is exceeded.

Second, and more useful: **the bound required depends on the direction of the change.** Additive changes tolerate eventual consistency because their staleness under-permits, which fails closed and produces an annoyed user. Subtractive changes require a fast path because their staleness over-permits, which is an unauthorized action. That asymmetry — the same asymmetry [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) states as "over-permitting is silent and unbounded, over-denying is loud and bounded" — is what lets a system reserve expensive machinery for the small subset of changes that need it.

## Concept

### There is no global instant

A permission change lands in one committed row. Everything else is a copy that converges:

```mermaid
flowchart TB
    W["Grant revoked — ONE committed row at 14:22:03.000<br/>From this instant the TRUTH is unambiguous.<br/>Nothing else in the system knows yet."]
    W --> P1["Authoritative store<br/>converged: immediately<br/>(this is the definition)"]
    W --> P2["L2 regional cache<br/>converged: push invalidation, or version bump,<br/>or TTL — whichever fires first"]
    W --> P3["200 × L1 process caches<br/>converged: last acknowledgment, or TTL floor<br/>← usually the dominant term"]
    W --> P4["Access Tokens on devices<br/>converged: ≤ remaining lifetime,<br/>unless a pv check rejects them sooner"]
    W --> P5["Internal audience-scoped Tokens mid-chain<br/>converged: ≤ 60 s, and they will not be re-minted"]
    W --> P6["Third-party clients holding consent<br/>converged: their Token's exp — a lifetime<br/>we may not control"]
    W --> P7["Long-lived connections (ch.5)<br/>converged: never, unless explicitly closed"]
    W --> P8["Other regions<br/>converged: their own fan-out delay,<br/>a SEPARATE bound"]
    P3 --> B["Convergence bound = MAX over every path.<br/>Not the average, not the fast path, not the one on the slide."]
    P4 --> B
    P7 --> B
    B --> S["The engineering deliverable is this number, measured,<br/>per change class — plus what happens when it is exceeded.<br/>'Immediately' is not an answer, it is an unexamined assumption."]
```

Three consequences of taking the maximum seriously. **The slowest path is usually one nobody listed** — a long-lived stream, a scaled-to-zero consumer, a partner's Token lifetime. **Improving the fast paths does not improve the bound**, which is why adding push invalidation to a system whose real limit is a 15-minute access Token buys nothing measurable. And **the bound is per change class**, because a design that gives every change the strictest bound pays the strictest cost on every routine role edit.

### The direction asymmetry, formalized

```mermaid
flowchart TB
    subgraph ADD["➕ ADDITIVE — granting a Role, widening a Scope, adding a Permission to a Role"]
        A1["A stale verifier has the OLD, SMALLER privilege set"]
        A2["Effect of staleness: the Principal is DENIED something<br/>they are now entitled to"]
        A3["Failure direction: FAILS CLOSED<br/>Visibility: LOUD — the user reports a 403 immediately<br/>Bound: unbounded harm? No — bounded annoyance<br/>Security cost: ZERO"]
        A4["✅ Eventual consistency is CORRECT here.<br/>Ride the normal cache TTL. Do not build machinery for this."]
        A1 --> A2 --> A3 --> A4
    end
    subgraph SUB["➖ SUBTRACTIVE — revoking a Role, narrowing a Scope, suspending an account or tenant"]
        S1["A stale verifier has the OLD, LARGER privilege set"]
        S2["Effect of staleness: the Principal is PERMITTED something<br/>they are no longer entitled to"]
        S3["Failure direction: FAILS OPEN<br/>Visibility: SILENT — nobody reports successful access<br/>Bound: the harm is whatever the privilege allows<br/>Security cost: the entire point of the revocation"]
        S4["⚠️ Requires a stated bound, and for high-value privilege<br/>a FAST PATH that beats the normal TTL."]
        S1 --> S2 --> S3 --> S4
    end
    RULE["The rule: consistency requirements are derived from the change's DIRECTION<br/>and the PRIVILEGE'S VALUE — never from the change's frequency or from<br/>which admin screen produced it.<br/><br/>Corollary that saves real money: the majority of permission changes in<br/>any organization are additive or lateral, and they need no fast path at all."]
    ADD --> RULE
    SUB --> RULE
```

One subtlety worth stating because it trips people: a **lateral** change — swapping one Role for another — is simultaneously additive and subtractive, and it inherits the *subtractive* requirement. A role swap applied in the wrong order at a stale verifier can leave the Principal holding both sets briefly, which is a union larger than either. The mechanism that avoids it is the one from [Chapter 5](../05-revocation-and-logout-everywhere/README.md): the change is expressed as a single new privilege version, so a verifier holds either the whole old set or the whole new set, never a mixture.

### Classifying changes, with target bounds

| Change | Direction | Privilege value | Target bound | Mechanism |
|---|---|---|---|---|
| **Compromised admin credential revoked** | Subtractive | Highest | **One request** | `pv` check per request on privileged Principals + push invalidation + Session deletion |
| **Employee terminated** | Subtractive | High | Seconds | Push invalidation + Session deletion + refresh-family revocation. Note the federated caveat: the SP session lifetime may dominate ([Part III, Chapter 6](../../part-3-architecture/06-sso-and-federation/README.md)) |
| **Tenant suspended** (non-payment, abuse) | Subtractive | High — it is every user in that tenant | Seconds | Push invalidation keyed by tenant, plus a tenant-level version counter |
| **JIT elevation expires** | Subtractive | High while held | At `expires_at`, ± cache TTL | Expiry is evaluated at decision time from the Grant's own `expires_at`, so no propagation is needed if the Grant set is re-read |
| **Consent revoked by a user** | Subtractive | Medium | Their Token's `exp` | Consent Grant revoked → next refresh fails. The live Token survives, and that must be stated to the user rather than implied |
| **Routine role downgrade** (reorg, project ended) | Subtractive, low urgency | Low | Normal TTL — 30–60 s | Nothing special. Riding the TTL is the correct answer |
| **Role granted to a new joiner** | Additive | — | Normal TTL, and even minutes is fine | Nothing. Staleness produces a 403 the user will report |
| **Permission added to an existing Role** | Additive | — | Catalog TTL — minutes | Nothing |
| **Permission removed from an existing Role** | Subtractive, **broad** | Depends — affects **every holder** | Seconds, and staged | Catalog invalidation + shadow evaluation before activation, because the blast radius is every holder rather than one subject |
| **Policy rule change** | Either, and **broadest** | Highest blast radius in the system | Deliberately slow and staged | Versioned bundle, shadow evaluation, atomic activation ([Policy](../../part-2-domain-model/06-policy/README.md)). Speed is the wrong goal here |

The last two rows are the ones that invert the chapter's usual direction, and the reason is blast radius rather than direction. A Grant change affects one subject and its correctness is easy to verify. A Policy or Role-composition change affects every holder simultaneously, and a mistaken predicate is a silent, system-wide authorization change with no member list to inspect. **For those, propagating faster makes a mistake spread faster** — so the right design is staged activation with shadow evaluation, and the fast path is reserved for the *rollback*.

### The fast path, and why it is not the default

The architectural pattern is two propagation classes over the same infrastructure:

| | **Normal path** | **Fast path** |
|---|---|---|
| Applies to | Additive changes, routine downgrades, catalog edits | Security-critical revocations: compromised credentials, terminations, tenant suspension, abuse response |
| Mechanism | Cache TTL expiry (30–60 s), version-keyed reads | Push invalidation to every instance **plus** a per-request `pv` comparison for the affected Principal |
| Cost per change | Zero — no messages, no extra reads | A fan-out to every instance, and a small keyed read per request for the Principals covered |
| Convergence | ≤ TTL, plus Token lifetime for issued carriers | One request at any verifier that performs the `pv` check |
| Failure behaviour | Cannot fail — expiry is unconditional | Degrades to the normal path, which is why the normal path's TTL must remain short |

Four reasons the fast path is not simply applied to everything:

**It costs a read per request.** The `pv` comparison is small and cacheable, but it is not free, and applying it to every Principal on every request reintroduces a per-request dependency across the entire fleet — which is a Session store with extra cryptography ([Part III, Chapter 8](../../part-3-architecture/08-session-vs-token-architecture/README.md)). Scoping it to privileged Principals keeps the hot path clean for the 99% of traffic that does not need it.

**Push invalidation of popular keys stampedes.** Invalidating a Role held by every employee drops the entry in two hundred processes at once and they all refill immediately ([Chapter 6](../06-distributed-authorization-caching/README.md)).

**It is a second code path, and second code paths rot.** A fast path exercised twice a year will not work the day it is needed. The mitigation is deliberate: run *routine* revocations through it so it is continuously exercised, exactly as [Chapter 4](../04-key-management-and-rotation/README.md) argues that routine key rotation is the rehearsal for emergency rotation.

**Its failure mode is the normal path.** If the fast path is the only bound, an unhealthy subscriber has unbounded staleness. Keeping a short TTL underneath means the worst case is degraded rather than unbounded — the layering position from [Chapter 6](../06-distributed-authorization-caching/README.md).

### Two session guarantees that matter more than global consistency

Global consistency is unachievable, but two much weaker per-actor guarantees are achievable and they cover most of what users and administrators actually perceive.

**Read-your-writes, for the administrator.** An admin who revokes a Role must see the revocation reflected on the next screen. Without it, the console shows the old state, the admin clicks again, and the system accumulates duplicate operations — or worse, the admin concludes the revocation failed and takes a blunter action during an incident. Achieved by reading the admin's own view from the primary (or a read-your-writes-consistent replica) and by making the write return the new privilege version that the subsequent read must observe.

**Monotonic reads, for the affected Principal.** A user whose privilege was just changed must not observe it flapping as their requests land on different nodes — permitted, denied, permitted — which is what a naive multi-node convergence produces.

```mermaid
sequenceDiagram
    autonumber
    participant U as User u_5512
    participant LB as Load balancer
    participant N1 as Node 1 — converged, pv 9
    participant N2 as Node 2 — stale, pv 8
    participant PVC as Privilege-version counter

    Note over U,PVC: ── a Role was revoked at 14:22:03, pv 8 → 9 ──
    rect rgb(255, 235, 235)
        Note over U,N2: ❌ without a version floor — privilege flaps
        U->>LB: request
        LB->>N1: routed
        N1--xU: 403 (converged, Role gone)
        U->>LB: retry
        LB->>N2: routed
        N2-->>U: 200 (stale, Role present)
        Note over U: The same action is denied and then permitted.<br/>Users interpret this as a bug and retry until it works —<br/>which is an availability problem AND a security one.
    end
    rect rgb(235, 245, 235)
        Note over U,N2: ✅ with a per-request version floor
        U->>LB: request with Token carrying pv 8
        LB->>N2: routed to the stale node
        N2->>PVC: current version for u_5512?
        PVC-->>N2: 9
        Note over N2: Token pv 8 < current 9 → REJECT.<br/>The node has not converged its Grant cache,<br/>but it refuses to decide on state it knows is stale.
        N2--xU: 401 — re-authenticate, and the fresh Token carries pv 9
        Note over U: Monotonic: once denied, never silently permitted again.<br/>The stale node fails CLOSED rather than guessing.
    end
```

The mechanism in the second block is worth naming precisely because it is cheap and widely skipped: **a verifier that knows its inputs may be stale can refuse to decide rather than deciding on stale inputs.** The version counter is a tiny read that tells a node "your cached Grants for this subject are out of date," and the correct response is to fail closed on that subject rather than to serve the old answer. This is the same instinct as [Policy](../../part-2-domain-model/06-policy/README.md)'s `Indeterminate` outcome, applied to staleness rather than to unavailability.

### Stating the promise

The output of this chapter, for a real design, is a small table that appears in the architecture document and on a dashboard:

| Change class | Promised bound | Measured as | If exceeded |
|---|---|---|---|
| Security-critical revocation | 1 request at any verifier performing the `pv` check | P99 of (commit → first rejection observed) and the count of subscribers with outstanding acknowledgments | Page. Fallback: privilege-version bump for the whole tenant, or signing-key rotation |
| Termination / tenant suspension | 5 s to converged caches, plus access-Token lifetime for issued carriers | P99 last-acknowledgment latency | Page. It means verifiers are honouring dead credentials |
| Routine Grant change | 60 s | Cache TTL, verified by a synthetic probe | Alert only |
| Catalog (Role composition) change | 5 min | Catalog TTL plus distribution latency | Alert only |
| Policy bundle activation | Deliberately staged — hours to days of shadow evaluation | Bundle version adoption across the fleet | Block activation until adoption is complete |

Two things this table does that prose cannot. It makes the bound **falsifiable** — a synthetic probe that grants, revokes, and measures when each takes effect turns the promise into a monitored SLI rather than a claim. And it makes the *difference* between classes explicit, which is what stops the organization from either treating every change as an emergency or treating a compromised admin like a reorg.

## Architecture / Flow

### Two paths, one infrastructure

```mermaid
flowchart TB
    subgraph WRITE["🏢 THE WRITE SIDE — one writer of privilege"]
        GWS["Grant-write service<br/>classifies every change:<br/>direction (additive / subtractive / lateral)<br/>× privilege value → path"]
        GDB[("Grant store + Audit — one transaction")]
        PVC[("Privilege-version counters<br/>per subject, and per TENANT for<br/>tenant-wide suspension")]
        OBX[("Outbox")]
    end
    subgraph PATHS["Propagation"]
        NP["NORMAL PATH<br/>no message at all.<br/>Version-keyed reads + 30-60 s TTL.<br/>Cost: zero. Cannot fail."]
        FP["FAST PATH<br/>invalidation topic → every INSTANCE<br/>+ pv comparison per request for<br/>privileged Principals.<br/>Cost: fan-out + one small read."]
    end
    subgraph VERIFY["🏢 Verifiers ×200, across regions"]
        V["L1 caches · subscriber per instance ·<br/>pv floor per subject ·<br/>REFUSES TO DECIDE when it knows<br/>its inputs are stale"]
    end
    subgraph POLICY["Policy and catalog changes — the slow-on-purpose lane"]
        PB["Versioned bundle → shadow evaluation →<br/>diff review → staged atomic activation.<br/>Blast radius is every holder, so speed is the WRONG goal.<br/>The fast path here is the ROLLBACK."]
    end
    subgraph OBS["Measurement — what makes the promise falsifiable"]
        PR["Synthetic probe: grant, revoke, measure when each<br/>takes effect at a sampled verifier"]
        SLI["Convergence SLIs per change class +<br/>count of outstanding acknowledgments"]
    end

    GWS --> GDB
    GWS --> PVC
    GWS --> OBX
    GWS -->|"additive · routine downgrade"| NP
    GWS -->|"compromised · terminated · suspended"| FP
    NP -.->|"entries simply age out or become unaddressable"| V
    OBX --> FP
    FP -->|"fan-out"| V
    PB -.->|"pushed bundle version"| V
    V --> SLI
    PR --> SLI
    NOTE["Read the two arrows out of the Grant-write service:<br/>classification happens at WRITE time, from the change's direction and<br/>the privilege's value — not from which admin screen was used and not<br/>from how urgent the operator felt.<br/>Routine revocations are deliberately routed through the fast path so<br/>it is exercised continuously rather than annually."]
    PATHS -.-> NOTE
```

### The same two changes, side by side

```mermaid
sequenceDiagram
    autonumber
    participant ADM as Admin console
    participant GWS as Grant-write service
    participant PVC as Privilege-version counter
    participant TOP as Invalidation topic
    participant V1 as Verifier (converged)
    participant V2 as Verifier (stale L1)
    participant U as Affected Principal

    Note over ADM,U: ── CASE 1: additive — grant analytics_viewer to u_7781 ──
    ADM->>GWS: grant Role
    GWS->>PVC: commit + bump pv
    Note over GWS: classified ADDITIVE → NORMAL PATH.<br/>No invalidation message is published at all.
    U->>V2: request needing the new Role
    Note over V2: stale cache → Role absent → Deny(permission_not_held)
    V2--xU: 403
    Note over U: The user reports it. It resolves within the TTL.<br/>Cost: one confused person for under a minute.<br/>Security cost: zero. This is the CORRECT design.

    Note over ADM,U: ── CASE 2: subtractive, high value — revoke platform_admin (credential compromised) ──
    ADM->>GWS: revoke Role, reason credential_compromised
    GWS->>PVC: commit + bump pv 8 → 9 (one transaction with Audit)
    Note over GWS: classified SUBTRACTIVE + HIGH VALUE → FAST PATH
    GWS->>TOP: publish (via outbox) to every instance
    TOP->>V1: invalidate
    V1->>V1: applied, ACK after applying
    TOP--xV2: delivery lost — V2 is restarting
    U->>V2: request with a Token carrying pv 8
    V2->>PVC: current version for this subject?
    PVC-->>V2: 9
    Note over V2: 8 < 9 → the cached Grants are known stale.<br/>REFUSE TO DECIDE — fail closed on this subject.
    V2--xU: 401 — re-authenticate
    Note over V2,U: Converged in ONE REQUEST despite the lost message,<br/>because the version check does not depend on delivery.<br/>The fast path made it fast — the version check made it CORRECT.
```

The final note is the chapter's practical conclusion. Push invalidation provides *speed* and can be lost. A version comparison provides *correctness* and cannot, because it is a pull rather than a push. Security-critical revocation uses both, and the reason it converges in one request is the pull, not the push.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Consistency model claimed | Strong / eventual / bounded staleness with a measured bound | Bounded staleness, measured, per change class. Claiming immediate consistency is the defect, because no distributed transaction spans every cache, Token, and device. |
| What determines the required bound | Change frequency / which admin screen produced it / direction plus privilege value | Direction plus privilege value. Additive staleness fails closed and costs nothing; subtractive staleness is unauthorized access. |
| Lateral changes (role swap) | Treat as additive / treat as subtractive | Subtractive, and expressed as a single version transition so no verifier ever holds a union of the old and new sets. |
| Fast path scope | Every change / security-critical revocations only | Security-critical only. Universal per-request version checks reintroduce a fleet-wide per-request dependency for traffic that does not need it. |
| Keeping the normal path's TTL short after building a fast path | Relax it, push is faster / keep it short | Keep it short. The fast path's failure mode *is* the normal path, and only the TTL bounds an unhealthy subscriber. |
| Exercising the fast path | Reserve it for emergencies / route routine revocations through it | Route routine revocations through it. A path used twice a year will not work the day it is needed. |
| Policy and Role-composition changes | Propagate as fast as possible / stage with shadow evaluation | Stage them. Their blast radius is every holder, so faster propagation spreads a mistaken predicate faster. The fast path there is the rollback. |
| Admin's own view after a write | Eventually consistent read / read-your-writes | Read-your-writes. Otherwise the admin re-clicks, duplicating operations, or escalates to a blunter action mid-incident. |
| Affected user's experience during convergence | Accept flapping / enforce a monotonic version floor | Monotonic floor. Flapping permits-then-denies teaches users to retry until it works, which is both an availability and a security problem. |
| A verifier that knows its inputs are stale | Serve the cached answer / refuse to decide | Refuse. Failing closed on one subject is strictly better than deciding on state known to be superseded — the `Indeterminate` instinct applied to staleness. |
| Measuring the bound | Reason about it / synthetic probe plus convergence SLIs | Measure it. A grant/revoke probe turns the promise into a monitored SLI, and outstanding acknowledgments count the verifiers currently honouring stale privilege. |
| Where the bound is documented | Implicitly in code / a table in the design and on a dashboard | Explicit table per change class, with the action taken when a bound is exceeded. |

## Interview Angle

- The formalization that scores: authorization is a bounded-staleness system, and the engineering deliverable is a measured bound per change class plus a fail-closed fallback — not a claim of immediacy that no distributed system can honour.
- The strongest single idea available here is the direction asymmetry: additive changes can be eventually consistent because their staleness under-permits and fails closed, while subtractive changes need a fast path because their staleness silently over-permits. Most candidates treat all permission changes as one problem.
- Expect "how fast must a revocation take effect?" The right answer asks *which* revocation. A compromised admin is one request via a per-request version check; a reorg downgrade rides the 60-second TTL; a Policy change should be deliberately slow and staged.
- Volunteering that the convergence bound is the *maximum* over all paths — and that the slowest path is usually an unlisted one like a long-lived stream or a partner's Token lifetime — shows the copies were enumerated rather than assumed.
- The distinction between push and pull is a senior-level point: push invalidation gives speed and can be lost, a version comparison gives correctness and cannot, so security-critical revocation uses both and converges because of the pull.
- Read-your-writes for the admin and monotonic reads for the affected user are two achievable guarantees worth naming when global consistency is not, and the flapping failure they prevent is concrete and recognizable.
- Volunteering that Policy and Role-composition changes invert the urgency — broad blast radius means faster propagation spreads a mistake faster — distinguishes blast-radius reasoning from latency reasoning.
- A weak answer proposes making all authorization strongly consistent, usually via a central PDP with no cache. That is a correlated failure domain on every request path, and it still does not bind already-issued Tokens.

## Key Takeaways

- There is no global instant at which a permission change is in effect everywhere. The convergence bound is the maximum over every copy — caches, Tokens, consents, long-lived connections, other regions — and the slowest path is usually one nobody enumerated.
- The required bound is derived from the change's direction and the privilege's value. Additive staleness under-permits, fails closed, and is loudly reported. Subtractive staleness over-permits and is silent.
- Lateral changes inherit the subtractive requirement, and are expressed as one version transition so no verifier holds a union of the old and new privilege sets.
- The majority of permission changes in a real organization are additive or routine, need no fast path, and riding a 60-second TTL is the correct design for them.
- The fast path — push invalidation plus a per-request privilege-version comparison — is reserved for security-critical revocations, because a universal per-request version check is a fleet-wide dependency for traffic that does not need it.
- Push provides speed and can be lost; a version comparison provides correctness and cannot, because it is a pull. Security-critical revocation converges in one request because of the pull, not the push.
- The fast path's failure mode is the normal path, so the normal path's TTL stays short. And routine revocations are deliberately routed through the fast path so it is exercised continuously rather than annually.
- Policy and Role-composition changes invert the urgency: their blast radius is every holder, so staged activation with shadow evaluation is correct and the fast path is reserved for the rollback.
- Two achievable per-actor guarantees cover most of what is perceived: read-your-writes for the administrator, so they do not re-click or escalate, and monotonic reads for the affected Principal, so privilege does not flap between nodes.
- A verifier that knows its cached inputs are superseded should refuse to decide rather than serve the old answer — the `Indeterminate` instinct applied to staleness instead of to unavailability.
- The promise is written down per change class, with a measured SLI from a synthetic grant/revoke probe and an action for when a bound is exceeded. Outstanding acknowledgment counts are the number of verifiers currently honouring stale privilege.
- Next: [Failure Modes and Fallback](../10-failure-modes-and-fallback/README.md) — what all of this does when a dependency is simply down, and why the answer is fail-closed.
