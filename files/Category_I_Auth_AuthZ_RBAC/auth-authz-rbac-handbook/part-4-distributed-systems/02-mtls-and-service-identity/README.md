# mTLS and Service Identity

> Every workload holds a certificate that expires in an hour, and there are nine thousand workloads. The interesting part of mTLS is not the handshake — it is the machinery that keeps ten thousand short-lived credentials fresh without a single dropped connection.

**Depends on:** [Service-to-Service Auth Architecture](../../part-3-architecture/03-service-to-service-auth-architecture/README.md), [Token Propagation Across Services](../01-token-propagation-across-services/README.md), [Credential](../../part-2-domain-model/03-credential/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md)
**Used by:** [Zero Trust Architecture](../03-zero-trust-architecture/README.md), [Key Management and Rotation](../04-key-management-and-rotation/README.md), [Failure Modes and Fallback](../10-failure-modes-and-fallback/README.md), [Part VI — Microservices mTLS + JWT Mesh](../../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md), [Part VI — IoT Device Identity and Provisioning](../../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md)
**Trust relationship:** service-to-service (internal). The Identity being authenticated is a workload, its [Credential](../../part-2-domain-model/03-credential/README.md) is a private key the platform provisioned and will replace within the hour, and the verifier is a peer workload rather than a central authority.

## Core Idea

[Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md) introduced mTLS with workload identity as the answer to *which workload is calling*, drew the mesh, and named the bootstrap chain: node attestation against a cloud-signed instance identity document, then workload attestation over a local socket against platform-observable facts. That architecture is assumed here and not redrawn.

What this chapter is about is the part that only exists because the system is distributed: **a certificate is a credential with an expiry, so a fleet running mTLS is a fleet performing continuous, unsupervised credential rotation forever.** Three distributed problems follow — keeping every workload's own certificate fresh, keeping every workload's *trust bundle* current so it can still verify its peers, and rotating the CA itself, which changes what "valid" means for every workload simultaneously.

The organizing insight: short certificate lifetimes are chosen deliberately because **lifetime is the revocation mechanism** ([Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md)), and that choice converts a security problem into an availability problem. Every failure mode in this chapter is a variation on "the rotation machinery stopped and nobody noticed until things started expiring."

## Concept

### What the certificate proves, and what it does not

A workload identity certificate — SPIFFE's term is an **SVID**, and the concept is worth adopting even without SPIFFE tooling — is an X.509 certificate whose subject alternative name is a URI naming the workload rather than a DNS hostname:

```
spiffe://prod.handbook.example/ns/payments/sa/payment-svc
```

Three properties of that string carry the whole design. It names a **trust domain** (`prod.handbook.example`), which is the scope within which one CA is authoritative. It names a **workload** rather than a host, so the identity survives rescheduling onto a different node and does not become a wildcard for everything on that node. And it is **matchable by policy** — mesh peer-authorization rules, exchange policies from [Chapter 1](../01-token-propagation-across-services/README.md), and audit records all key on it.

What it proves is narrow and worth stating exactly: *the party at the other end of this TLS session controls the private key corresponding to a certificate that a CA in this trust domain issued for this workload name, and it has not yet expired.* It does not prove which end user is being served, which is why the internal Token from [Chapter 1](../01-token-propagation-across-services/README.md) exists. It does not prove the workload is uncompromised. And it does not prove the *process* is the one attested, only that whatever holds the key can present it — which is why the key never leaves the node it was issued on and why hourly rotation matters.

### Lifetime is the revocation mechanism

CRL and OCSP are essentially absent inside service meshes, and that is a design decision rather than an oversight. Both require distributing negative information to every verifier promptly — the same fan-out problem [Chapter 5](../05-revocation-and-logout-everywhere/README.md) treats for Tokens, with the added property that OCSP puts a network dependency in the handshake path.

The alternative is to make the credential expire faster than a revocation could have propagated:

| Certificate lifetime | Effective revocation latency | Rotations per workload per day | Verdict |
|---|---|---|---|
| 1 year, with CRL | CRL distribution interval, if it works | ~0 | The pre-mesh model. The CRL is stale, unfetched, or ignored by half the fleet |
| 24 hours | ≤ 24 h | 1 | Too long. A leaked key impersonates a workload for a business day |
| **1 hour** | **≤ 1 h** | **~24** | The mesh default, and the right one |
| 5 minutes | ≤ 5 min | ~288 | Defensible for the highest-value workloads. The rotation machinery becomes a hard availability dependency |

The tradeoff being accepted is explicit: **shorter lifetimes reduce the blast radius of a key leak and increase the blast radius of a rotation outage.** At one hour, the issuance path can be down for roughly thirty minutes before anything starts failing, which is enough time for a human to notice. At five minutes it is not, so a five-minute lifetime requires the issuance path to be more available than the workloads it serves — a demanding property that most platforms do not have.

### Rotation without downtime

Rotation is continuous and must be invisible. Three mechanisms make it so, and all three are needed.

```mermaid
sequenceDiagram
    autonumber
    participant AG as Node agent
    participant CA as Mesh CA / identity server
    participant SC as Sidecar proxy (payments)
    participant PEER as Peer sidecar (orders), mid-conversation

    Note over SC,PEER: ── 🏢 INTERNAL NETWORK — long-lived mTLS connections already established ──
    Note over SC: holds SVID_1, valid 09:00 → 10:00
    Note over AG: renewal fires at ~50% of lifetime, NOT at expiry
    AG->>CA: renew — presents current SVID_1 as proof (no re-attestation needed)
    Note over CA: verify SVID_1 still valid and the registration entry<br/>still exists — a deleted entry stops renewal, which is<br/>how deprovisioning actually takes effect
    CA-->>AG: SVID_2, valid 09:30 → 10:30, plus the current trust bundle
    AG->>SC: push SVID_2 over the local socket
    Note over SC: hot-swap: SVID_2 becomes the identity for NEW handshakes.<br/>Existing sessions continue on the keys they negotiated —<br/>TLS does not re-check peer certificate validity mid-session.
    PEER->>SC: request on the EXISTING session (negotiated under SVID_1)
    SC-->>PEER: 200 — undisturbed
    PEER->>SC: new connection — handshake presents SVID_2
    SC-->>PEER: verified against the trust bundle — accepted
    Note over SC,PEER: overlap window 09:30 → 10:00 — both SVIDs verify.<br/>Nothing is a cutover.
```

**Renew at half life, not at expiry.** A renewal attempt at 50% of lifetime leaves an entire half-lifetime of retries before anything breaks. Renewing at 90% converts a brief CA blip into a fleet-wide outage. This is the same reasoning as the refresh-jitter rule in [Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md), and it needs the same jitter: nine thousand workloads that all started together will otherwise renew in the same second.

**Hot-swap the credential, do not restart the process.** The sidecar accepts a new certificate at runtime and applies it to subsequent handshakes. A design that requires a pod restart to pick up a certificate has made rotation a deployment, which means rotation happens at deployment frequency rather than at security-relevant frequency.

**Existing sessions survive their own certificate's expiry.** TLS validates the peer certificate at handshake time, not continuously, so a connection established at 09:59 under a certificate expiring at 10:00 keeps working. This is usually convenient and occasionally wrong: a long-lived gRPC channel can outlive the identity that established it by hours. The mitigation is a **maximum connection lifetime** — the mesh recycles connections on an interval comparable to the certificate lifetime — so that identity is re-proven periodically rather than once per process lifetime.

### Trust bundle distribution — the half people forget

A workload needs two things to participate: **its own SVID** (to prove who it is) and **the trust bundle** (to verify who others are). The bundle is the set of CA certificates the trust domain considers authoritative, and it is a *set* rather than a single certificate precisely so that CA rotation is possible.

```mermaid
flowchart TB
    subgraph CP["🏢 CONTROL PLANE — one trust domain: prod.handbook.example"]
        ROOT["Root CA<br/>lifetime ~10 years<br/>private key OFFLINE or in HSM,<br/>used only to sign intermediates"]
        INT1["Intermediate CA — current<br/>lifetime ~90 days, key in KMS"]
        INT2["Intermediate CA — next<br/>pre-published, not yet issuing"]
        BUNDLE["Trust bundle (a SET)<br/>[root, root_next?]<br/>distributed to EVERY workload"]
        ROOT --> INT1
        ROOT --> INT2
        ROOT --> BUNDLE
    end
    subgraph R1["🌍 REGION eu-west — 4,000 workloads"]
        AG1["Node agents ×250<br/>cache the bundle, watch for updates"]
        W1["Sidecars: SVID + bundle"]
        AG1 --> W1
    end
    subgraph R2["🌎 REGION us-east — 5,000 workloads"]
        AG2["Node agents ×300"]
        W2["Sidecars: SVID + bundle"]
        AG2 --> W2
    end
    subgraph FED["🏛️ SEPARATE TRUST DOMAIN — partner.handbook.example"]
        FROOT["Their root CA"]
        FW["Their workloads"]
        FROOT --> FW
    end

    INT1 -.->|"issues 1 h SVIDs on demand"| AG1
    INT1 -.->|issues SVIDs| AG2
    BUNDLE -->|"streamed / watched, NOT polled hourly"| AG1
    BUNDLE -->|streamed| AG2
    FROOT -.->|"federation: their root is added to OUR bundle<br/>and ours to theirs — explicitly, per domain,<br/>never a blanket 'trust all partners'"| BUNDLE
    NOTE["⚠️ Asymmetric failure:<br/>· stale SVID → this workload cannot be a CLIENT<br/>· stale bundle → this workload cannot VERIFY anyone,<br/>  so it rejects the entire fleet.<br/>The second is much worse and much less monitored."]
    W2 -.-> NOTE
```

Three properties of bundle distribution that differ from SVID issuance:

**Bundles are watched, not polled.** A workload that refreshes its bundle hourly has an hour-long window in which a newly-added root is unknown to it, which makes CA rotation take an hour longer than it should and makes the rollback path slower. Streaming updates (a watch on the control plane) reduces that to seconds.

**Bundle staleness fails in the *verifier* direction.** A workload with an expired SVID cannot initiate calls — an obvious, loud, well-monitored failure. A workload with a stale bundle cannot *verify peers* whose certificates chain to a root it does not have, so it rejects legitimate traffic while appearing healthy itself. Bundle freshness deserves its own metric and its own alert, and most deployments only monitor certificate expiry.

**Federation is per-domain and explicit.** Two trust domains interoperate by exchanging roots — each adds the other's root to its bundle, scoped so that `spiffe://partner.../...` names are accepted only where policy says so. The failure to avoid is a bundle that accumulates roots because adding one was the fastest way to unblock an integration: every root in the bundle can mint any identity that the policy layer does not explicitly exclude.

### Rotating the CA itself

This is the operation that genuinely tests the design, because it changes what "valid" means for every workload in the trust domain at once. It is done wrong when it is treated as a swap. It is done right when it is treated as an overlap with a strict ordering — the same shape as signing-key rotation in [Chapter 4](../04-key-management-and-rotation/README.md) and dual-credential rotation in [Credential](../../part-2-domain-model/03-credential/README.md).

```mermaid
sequenceDiagram
    autonumber
    participant OP as Platform operator
    participant CP as Control plane / CA
    participant BUN as Trust bundle distribution
    participant FLEET as 9,000 workloads (fleet-wide)

    Note over OP,FLEET: ── PHASE 1 — publish trust, issue nothing ──
    OP->>CP: generate root_next (key in HSM), sign nothing with it yet
    CP->>BUN: bundle = [root_current, root_next]
    BUN->>FLEET: streamed update
    Note over FLEET: every workload now VERIFIES certificates from either root.<br/>Nothing has changed about what it presents.
    OP->>OP: wait for 100% bundle convergence — a MEASURED number,<br/>not an assumed one. Stragglers: paused nodes,<br/>scaled-to-zero services, a partitioned region.

    Note over OP,FLEET: ── PHASE 2 — switch issuance ──
    OP->>CP: new SVIDs are signed by an intermediate under root_next
    Note over FLEET: as each workload's 1 h SVID renews, it starts<br/>presenting a root_next chain. Peers accept it because<br/>Phase 1 already distributed root_next.<br/>Full fleet conversion takes ONE certificate lifetime.

    Note over OP,FLEET: ── PHASE 3 — retire, only after convergence ──
    OP->>OP: verify no live certificate chains to root_current<br/>(query issuance records, not intuition)
    OP->>CP: bundle = [root_next]
    CP->>BUN: streamed update
    Note over FLEET: root_current is now untrusted. Any workload that<br/>somehow still holds an old SVID is refused —<br/>which is the intended end state, and the reason<br/>Phase 3 must not be rushed.

    Note over OP,FLEET: ── the failure to avoid ──
    Note over OP: doing Phase 2 before Phase 1 converges = every workload<br/>that renewed early is rejected by every workload that has<br/>not received root_next. A partial, self-inflicted,<br/>fleet-wide authentication outage with no attacker involved.
```

Four rules this sequence encodes:

1. **Trust before use.** The new root is distributed and confirmed everywhere *before* anything is signed with it. Reversing these two steps is the classic CA-rotation outage.
2. **Convergence is measured, not assumed.** "Every workload has the new bundle" is a query against a fleet inventory — and the interesting answers are always the ones nobody thought about: a scaled-to-zero service that will wake up next week, a node cordoned for maintenance, a region behind a partition.
3. **Retirement waits a full certificate lifetime after the switch, plus margin.** Removing the old root while any live certificate chains to it converts working traffic into 401s.
4. **The rollback is Phase 1 in reverse and must be rehearsed.** If the new intermediate is misconfigured, the fix is to resume issuing under `root_current` — which only works if `root_current` is still in the bundle. That is another reason Phase 3 is not rushed.

The root's own key custody is worth stating: it signs intermediates and nothing else, it lives in an HSM or offline, and its compromise is the only event in this chapter with no bounded blast radius — an attacker holding it mints any workload identity in the trust domain, verifiable by every workload, indistinguishable from legitimate. That is the same category of blast radius as the internal Token signing key in [Chapter 4](../04-key-management-and-rotation/README.md), and it gets the same controls.

### The sidecar model's distributed consequences

The sidecar terminates mTLS so the application never sees a certificate, which [Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md) covers as a division of labour. Three consequences appear only at fleet scale:

**Certificate handling is a platform capability, not per-service code.** Nine thousand workloads in five languages do not each implement rotation correctly. The sidecar (or an ambient per-node proxy) implements it once, which is the strongest practical argument for a mesh — stronger than the observability and traffic-shaping arguments usually made for one.

**The agent is a per-node single point of failure for identity.** If the node agent dies, every workload on that node stops renewing. Certificates do not expire instantly, so the correct alert is *renewal failure*, not *certificate expired* — by the time expiry fires, the node has been quietly degrading for thirty minutes and is now about to fail all outbound calls at once. This is the highest-value alert in the whole mechanism.

**Sidecarless (ambient) deployments change the blast radius per node, not the reasoning.** A per-node proxy holds identities for every workload on that node, which concentrates key material: compromising the node proxy yields several identities instead of one. The rotation, bundle, and CA mechanics are unchanged.

## Architecture / Flow

### The rotation control loop, and where it breaks

```mermaid
flowchart TB
    subgraph LOOP["The continuous loop every workload is in, forever"]
        L1["① SVID valid, 50% of lifetime elapsed"]
        L2["② Agent requests renewal<br/>(current SVID as proof — no re-attestation)"]
        L3["③ CA checks the registration entry still exists"]
        L4["④ New SVID + current bundle returned"]
        L5["⑤ Hot-swap into the proxy —<br/>new handshakes use it, existing sessions unaffected"]
        L1 --> L2 --> L3 --> L4 --> L5 --> L1
    end
    F1["💥 Agent crashed / OOMKilled<br/>→ no renewals on this node.<br/>Symptom appears ~30 min later,<br/>then ALL outbound calls fail at once.<br/>ALERT ON THIS, not on expiry."]
    F2["💥 CA / control plane unavailable<br/>→ fleet-wide renewal failure.<br/>Grace = half a certificate lifetime.<br/>This is why lifetime is an availability parameter."]
    F3["💥 Registration entry deleted<br/>→ renewal refused. This is the<br/>DEPROVISIONING path, and it takes<br/>effect within one lifetime."]
    F4["💥 Node clock skewed forward<br/>→ the workload considers its own fresh<br/>SVID not-yet-valid, or peers' certs expired.<br/>See ch.8 — nbf/exp on certificates has the<br/>same clock dependency as on Tokens."]
    F5["💥 Stale trust bundle<br/>→ verifies nobody. Rejects the fleet<br/>while reporting itself healthy."]
    L2 -.-> F1
    L3 -.-> F2
    L3 -.-> F3
    L5 -.-> F4
    L4 -.-> F5
```

The loop is unremarkable. The failure list is the content, and the pattern across it is that **every failure mode is silent for approximately half a certificate lifetime and then simultaneous across a blast radius determined by which component failed** — one node for the agent, one region for a partitioned control plane, everything for the CA. Sizing lifetimes is therefore choosing how much silent warning time the platform gets.

### What a peer actually verifies, per connection

```mermaid
sequenceDiagram
    autonumber
    participant OS as orders sidecar
    participant PS as payments sidecar
    participant PA as payments application

    Note over OS,PS: ── 🏢 INTERNAL NETWORK — Trust Boundary between these two pods ──
    OS->>PS: TLS 1.3 ClientHello + client cert<br/>SAN spiffe://prod.handbook.example/ns/orders/sa/order-svc
    Note over PS: ① chain verifies to a root IN THE CURRENT BUNDLE<br/>② notBefore ≤ now < notAfter, on THIS node's clock<br/>③ SAN is a spiffe:// URI in an ACCEPTED trust domain<br/>④ the SAN matches a peer-authorization rule for this route
    PS-->>OS: ServerHello + server cert<br/>SAN spiffe://prod.handbook.example/ns/payments/sa/payment-svc
    Note over OS: the CALLER verifies the callee identically —<br/>this is what defeats a rogue endpoint answering the service name
    alt any check fails
        PS--xOS: connection refused at the transport layer.<br/>The application never observes the request, and the<br/>only evidence is a mesh-level metric.
    end
    OS->>PS: application request + Authorization: Bearer <aud-scoped Token>
    PS->>PA: forward over loopback + verified peer identity header
    Note over PA: verifies the TOKEN itself — mTLS answered<br/>"which workload", not "on whose behalf" (ch.1)
```

Two details that matter operationally. Check ② is evaluated **on the verifying node's clock**, so certificate validity has exactly the clock-skew dependency that Token `exp` has — [Chapter 8](../08-clock-skew-and-token-expiry/README.md) treats it, and a node skewed forward by two minutes rejects certificates that were issued sixty seconds ago. And a transport-layer refusal produces no application-level error anywhere, so mTLS failures are invisible in application logs and visible only in mesh metrics — which is why "the callee is returning nothing and logging nothing" is the signature of a certificate or bundle problem rather than an application one.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Revocation mechanism | CRL / OCSP / short lifetimes | Short lifetimes. CRLs are stale and unfetched, and OCSP puts a network dependency in the handshake path. Lifetime achieves the same bound with no distribution problem. |
| Certificate lifetime | 24 h / 1 h / 5 min | 1 hour as the default. It bounds a key leak to an hour and gives the platform half an hour of silent warning before a rotation outage bites. 5 minutes only where the issuance path is more available than the workloads. |
| Renewal trigger | At ~90% of lifetime / at ~50%, with jitter | 50% with jitter. It converts a CA blip into a non-event, and jitter prevents nine thousand simultaneous renewals. |
| Credential reload | Restart the pod / hot-swap at runtime | Hot-swap. Requiring a restart ties rotation frequency to deployment frequency. |
| Connection lifetime | Unlimited / bounded, comparable to certificate lifetime | Bounded. Otherwise a long-lived channel outlives the identity that established it by hours, since TLS does not re-check the peer certificate mid-session. |
| Trust bundle delivery | Periodic poll / watched stream | Watched. Poll intervals become the floor on CA-rotation duration and on rollback speed. |
| Bundle monitoring | Alert on certificate expiry / alert on renewal failure and bundle staleness | Alert on renewal failure and bundle age. Expiry alerts fire after the damage is already inevitable, and bundle staleness produces a workload that rejects everyone while looking healthy. |
| CA rotation ordering | Swap the CA / distribute the new root, converge, then switch issuance, then retire | The four-phase overlap, with measured convergence. Switching issuance before convergence is a self-inflicted fleet-wide authentication outage. |
| Root key custody | On the control-plane host / HSM or offline, signing intermediates only | HSM/offline. This key mints any identity in the trust domain and its compromise has no bounded blast radius. |
| Cross-domain trust | Add roots as integrations require / explicit, per-domain federation with name-scoped policy | Explicit federation. Every root in the bundle can mint any name the policy layer does not exclude. |
| Identity granularity | One identity per node or per environment / one per workload | One per workload. A node-scoped identity is a shared service account with extra steps, and it makes peer authorization unwritable. |
| Where mTLS terminates | In the application / in a sidecar or per-node proxy | Sidecar or ambient proxy. Nine thousand workloads in five languages will not each implement rotation correctly, and this is the strongest argument for running a mesh at all. |

## Interview Angle

- "How does mTLS work internally?" invites a handshake description, which is the least interesting answer. The distributed answer is about the credential *lifecycle*: hourly issuance, renewal at half life, hot-swap without restart, trust bundle distribution, and a four-phase CA rotation.
- The highest-signal single statement: certificate lifetime *is* the revocation mechanism, which is why CRL and OCSP are effectively absent inside meshes — and the consequence is that shortening lifetimes trades key-leak blast radius for rotation-outage blast radius.
- Expect "how do you rotate the CA?" The complete answer is ordered: distribute the new root to every trust bundle, measure convergence, then switch issuance, then wait a full certificate lifetime, then retire the old root. Naming that reversing the first two steps causes a fleet-wide outage is the point.
- Volunteering the asymmetry between a stale SVID and a stale trust bundle — the first cannot call, the second cannot verify anyone and so rejects the entire fleet while reporting itself healthy — reads as operational experience.
- "What do you alert on?" is a strong differentiator. Renewal failure, not certificate expiry: by the time expiry fires, the node has been silently degrading for half a lifetime and is about to fail everything at once.
- Naming that TLS validates the peer certificate at handshake time only, so a long-lived connection outlives the identity that established it unless connection lifetime is bounded, is a detail almost nobody raises.
- A weak answer treats mTLS as sufficient for internal authorization. It answers *which workload*, never *on whose behalf*, and the callee still needs the propagated [Principal](../../part-2-domain-model/02-principal/README.md) from [Chapter 1](../01-token-propagation-across-services/README.md) plus its own authorization decision.

## Key Takeaways

- A workload identity certificate proves that the peer controls a key for a named workload in a named trust domain, right now. It proves nothing about which end user is being served and nothing about whether the workload is compromised.
- Certificate lifetime is the revocation mechanism, which is why CRL and OCSP are absent from meshes — and it converts a security parameter into an availability parameter, because rotation must then run continuously and correctly forever.
- Rotation is invisible because of three mechanisms together: renew at half life with jitter, hot-swap the credential without restarting, and let existing sessions run out on the keys they negotiated. Bound connection lifetime so identity is re-proven periodically.
- A workload needs its own SVID *and* a current trust bundle. Bundle staleness is the worse and less-monitored failure: the workload rejects every peer while appearing healthy.
- CA rotation is a four-phase overlap — distribute the new root, measure convergence, switch issuance, retire the old root after a full lifetime. Switching issuance before convergence is a self-inflicted fleet-wide authentication outage.
- Convergence is measured against a fleet inventory, and the stragglers are always the ones nobody modelled: scaled-to-zero services, cordoned nodes, a partitioned region.
- The root key signs intermediates only and lives in an HSM or offline. It is one of the two credentials in this book whose compromise has no bounded blast radius.
- Alert on renewal failure and bundle age, not on expiry. Every failure in the rotation loop is silent for about half a certificate lifetime and then simultaneous across a blast radius set by which component failed.
- Certificate validity is checked on the verifying node's clock, so `notBefore`/`notAfter` carry the same skew dependency as Token `exp` — [Chapter 8](../08-clock-skew-and-token-expiry/README.md).
- mTLS failures are transport-level, so they appear in mesh metrics and not in application logs. A callee that returns nothing and logs nothing is the signature.
- Next: [Zero Trust Architecture](../03-zero-trust-architecture/README.md) — this chapter and the last one, generalized into a single principle applied to all three trust relationships.
