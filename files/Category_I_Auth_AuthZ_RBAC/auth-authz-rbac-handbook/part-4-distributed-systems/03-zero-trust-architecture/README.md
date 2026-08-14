# Zero Trust Architecture

> One sentence — network position is not a Credential — applied without exception to every hop, in all three trust relationships, at the cost of having to verify something on every single request.

**Depends on:** [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), [Service-to-Service Auth Architecture](../../part-3-architecture/03-service-to-service-auth-architecture/README.md), [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Token Propagation Across Services](../01-token-propagation-across-services/README.md), [mTLS and Service Identity](../02-mtls-and-service-identity/README.md)
**Used by:** [Distributed Authorization Caching](../06-distributed-authorization-caching/README.md), [Multi-Tenant Isolation](../07-multi-tenant-isolation/README.md), [Failure Modes and Fallback](../10-failure-modes-and-fallback/README.md), [Part V — PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Part VI — Microservices mTLS + JWT Mesh](../../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md), [Part VI — SSO Portal for Enterprise](../../part-6-case-studies/08-sso-portal-for-enterprise/README.md)
**Trust relationship:** all three — this chapter is the synthesis. Zero trust is not a UI-to-service story with a service-to-service appendix; it is the same rule applied to a human at a coffee shop, a pod calling a peer, and an outbound call to a payment processor, and the interesting content is what the *same* rule costs in each.

## Core Idea

Zero trust is one negation and one obligation. The negation: **no request is trusted because of where it came from** — not the office network, not the VPC, not the same namespace, not `127.0.0.1`. The obligation: **every request carries a verifiable identity and is authorized by a policy at the point that serves it.**

That is [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md)'s statement that network position fails as a Credential on all four axes — unrotatable, unrevocable, universally held, unattributable — promoted from an observation about one boundary to an architectural invariant about all of them. Everything else associated with the term is either a mechanism for making that invariant affordable (mTLS from [Chapter 2](../02-mtls-and-service-identity/README.md), propagated audience-scoped Tokens from [Chapter 1](../01-token-propagation-across-services/README.md), distributed policy bundles) or vendor packaging.

The reason it needs a chapter rather than a sentence is that the invariant is expensive in a specific, quantifiable way: it puts an authentication and an authorization decision on **every hop of every request**, which multiplies the cost from [Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md) by the internal fan-out, and it makes every one of those decisions a thing that can fail closed and take the system down.

## Concept

### What the perimeter model actually assumed

The perimeter model is not stupid; it is a design whose assumptions stopped holding. It assumed that the set of principals inside the network equalled the set of principals the organization intended to admit, and it enforced admission once, at the edge.

```mermaid
flowchart TB
    subgraph PERIM["PERIMETER MODEL — one Enforcement Point, then a flat trusted space"]
        direction TB
        P1["🌐 Internet"] -->|"authenticate + authorize HERE, once"| P2["🛡️ Edge firewall / VPN concentrator"]
        P2 --> P3["🏢 Internal network — FLAT<br/>any process may call any endpoint as anyone.<br/>No hop below verifies anything."]
        P3 --> P4["Service A · Service B · Admin console ·<br/>Database with default credentials ·<br/>Metrics endpoint dumping config ·<br/>Queue management UI"]
        BREACH["Three routine events convert this into a breach —<br/>each produces requests originating INSIDE:<br/>① SSRF: a URL-fetching feature becomes the attacker's proxy<br/>② a stolen VPN credential or a compromised laptop<br/>③ a developer's port-forward, or a legacy route past the edge<br/>The perimeter has no vocabulary for refusing any of them."]
        P3 -.-> BREACH
    end
    subgraph ZT["ZERO TRUST — every hop is an Enforcement Point"]
        direction TB
        Z1["🌐 Internet / office / VPN — indistinguishable, by design"] --> Z2["Identity-aware proxy<br/>verifies: human identity + device posture + policy"]
        Z2 -->|"per-request decision"| Z3["Service A<br/>verifies peer cert + propagated Token + policy"]
        Z3 -->|"per-request decision"| Z4["Service B<br/>verifies peer cert + re-minted Token + policy"]
        Z4 -->|"per-request decision"| Z5["Data store<br/>per-workload credential, tenant-scoped"]
        GAIN["The same three events now gain:<br/>① SSRF reaches an endpoint that demands a workload identity it cannot present<br/>② a stolen credential faces device posture and per-request policy<br/>③ a port-forward arrives with no peer certificate and no Token"]
        Z5 -.-> GAIN
    end
```

The comparison is not "more security is better." It is that the perimeter's enforcement is placed **on a path**, and every enforcement placed on a path can be routed around — the argument from [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md). Zero trust relocates enforcement to the **resource**, which is the only place that cannot be bypassed by finding another route.

### The invariant, stated as five obligations

NIST SP 800-207 enumerates tenets; the operationally useful compression is five obligations, each of which this book has already introduced somewhere:

| Obligation | Mechanism | Where this book covers it |
|---|---|---|
| **Every request has a verifiable identity** — no anonymous internal traffic, no exempt endpoints | mTLS workload identity, signed audience-scoped Tokens, Session at the edge | [Chapter 1](../01-token-propagation-across-services/README.md), [Chapter 2](../02-mtls-and-service-identity/README.md) |
| **Every request is authorized at the resource** — the decision happens where the resource is, not only at the edge | Enforcement Point at the callee, in-process PDP, resource-level check after load | [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) |
| **Authority is minimal and per-hop** — no omni-credential, no standing broad Privilege | Per-callee `aud`, Scope intersection, JIT elevation, expiry-by-default Grants | [Chapter 1](../01-token-propagation-across-services/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md) |
| **Credentials are short-lived** — so that revocation is achievable and a leak is time-bounded | 1 h certificates, 60 s internal Tokens, minutes-long access Tokens | [Chapter 2](../02-mtls-and-service-identity/README.md), [Chapter 5](../05-revocation-and-logout-everywhere/README.md) |
| **Every decision is recorded** — both identities, the reason, the deciding rule | [Audit](../../part-2-domain-model/11-audit-log/README.md) at every Enforcement Point | [Audit Log](../../part-2-domain-model/11-audit-log/README.md) |

Notice what is *not* on that list: encryption, network segmentation, and VPN removal. All three are common in zero-trust deployments and none of them is the principle. Encryption in transit protects confidentiality, not admission. Segmentation reduces reachability, which is useful defense in depth and still a statement about network position. And removing the VPN is a consequence — once every resource authenticates and authorizes per request, a network-level tunnel stops being the thing that grants access — not the goal.

### The same rule in three relationships

The rule is uniform. What it costs, and what it looks like, is not.

| | **UI-to-service** | **Service-to-service** | **Service-to-external-service** |
|---|---|---|---|
| What "never trust the network" removes | "On the corporate LAN / on the VPN, therefore trusted" | "In the VPC / in the namespace, therefore trusted" | "The webhook came from their IP range, therefore genuine" |
| Identity verified per request | Session cookie or access Token, plus **device posture** as a claim | mTLS peer certificate **and** propagated audience-scoped Token | Outbound: organization Credential from a secret manager. Inbound: signature over body + timestamp |
| The new claim zero trust adds | Device state — managed, patched, disk-encrypted, not jailbroken | Workload identity — a name bound to a process, not to a config string | None. There is nothing to attest about a third party's infrastructure |
| Enforcement Point | Identity-aware proxy at the edge, then middleware, then business logic | Sidecar peer authorization, then application Token verification, then resource check | Egress allowlist outbound; signature verification before any processing inbound |
| What it costs | An IdP and a device-posture source in the request path; a real login experience problem when posture is stale | A decision per hop, multiplied by fan-out; a rotation machine that must never stop | Almost nothing new — this boundary was never trusted, so zero trust changes little here |
| Hardest part | Device posture accuracy and the break-glass path for a broken device | Fan-out cost and the fail-closed blast radius | Rotating credentials the far side controls |

The third column is the useful surprise: **service-to-external-service is already zero trust** and always was, because nobody ever believed a third party's network position. Teams adopting zero trust are really doing two things — bringing the internal relationship up to the standard the external one always had, and adding device posture to the human one.

### Per-request verification, and what "continuous" means

"Verify every request" invites a misreading: that every request re-runs a full authentication ceremony. It does not, and could not — an Argon2 verification or an OIDC round trip per request is impossible ([Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md)).

What is verified per request is the **carrier and the decision**, both of which are designed to be cheap:

```mermaid
flowchart LR
    subgraph PER["Per request — microseconds, no I/O"]
        A1["Verify the carrier:<br/>signature via cached JWKS · iss · aud · exp<br/>· peer certificate chain, already established<br/>  for this connection"]
        A2["Reconstruct the Principal from claims"]
        A3["Evaluate the Policy in-process against<br/>a cached catalog and a versioned bundle"]
        A1 --> A2 --> A3
    end
    subgraph PERIODIC["Per session or per few minutes — the expensive parts live here"]
        B1["Credential verification, MFA, step-up"]
        B2["Device posture evaluation"]
        B3["Claim re-resolution at refresh —<br/>where revocation actually lands"]
        B4["Certificate renewal at half life"]
    end
    subgraph EVENT["Event-driven — the 'continuous' in continuous verification"]
        C1["Session revoked · Grant changed ·<br/>device falls out of compliance ·<br/>impossible-travel signal"]
        C2["→ privilege-version bump, or a revocation event<br/>fanned out to every verifier (ch.5)"]
        C1 --> C2
    end
    PERIODIC -.->|"produces the carriers the per-request path verifies"| PER
    EVENT -.->|"invalidates them out of band,<br/>which is what makes short-lived carriers safe to trust briefly"| PER
```

This decomposition is the answer to the objection that zero trust is unaffordable. The per-request path is a signature check plus an in-process policy evaluation — under a millisecond. The expensive verification is amortized over a session or a certificate lifetime. And the "continuous" property comes from **event-driven invalidation** rather than from re-verifying continuously: a device that falls out of compliance or a Grant that is revoked triggers a propagation ([Chapter 5](../05-revocation-and-logout-everywhere/README.md)) rather than being discovered by the next full re-authentication.

The honest caveat: this means the freshness of a zero-trust decision is bounded by the carrier's lifetime and the invalidation propagation delay — the same numbers [Chapter 9](../09-consistency-of-permission-changes/README.md) formalizes. "Always verify" is really "verify a recently-issued assertion, and bound how stale it can be."

### Device posture as a claim, not as a gate

For UI-to-service, the claim zero trust adds is the state of the device. The design rule that keeps it useful is that posture is **a claim on the Principal, evaluated by a Policy** — not a separate binary gate bolted in front of login.

Treating it as a claim buys three things. Policies can be graduated: a non-compliant device may read but not approve refunds, which is far more operable than all-or-nothing. The reason for a denial is expressible (`device_not_encrypted`), so the user can fix it. And the claim participates in the same [Audit](../../part-2-domain-model/11-audit-log/README.md) record as every other decision input.

Treating it as a gate produces the two characteristic zero-trust failures: a compliant device that goes stale locks out a working user with an unexplainable error, and a broad exemption gets created for the executives whose devices keep failing — which is a standing bypass of the control, held by exactly the accounts an attacker wants.

### What zero trust does not remove

Four things survive, and pretending otherwise is how zero-trust programmes lose credibility:

- **Network controls still matter as defense in depth.** Egress allowlists, private subnets, and segmentation reduce reachability. They are no longer *authentication*, and they are still worth having, because they shrink what a compromised workload can even attempt.
- **Authorization is still the hard part.** Verifying identity at every hop is mechanical. Deciding what each identity may do is [Policy](../../part-2-domain-model/06-policy/README.md), tenancy, and ownership — and a system that authenticates perfectly at nineteen hops and checks no ownership anywhere is still one IDOR away from a breach.
- **The blast radius of shared signing material is unchanged.** Zero trust adds enforcement points; it does not shrink the internal issuer's signing key or the mesh root CA, both of which mint identities everything accepts ([Chapter 4](../04-key-management-and-rotation/README.md)).
- **Fail-closed everywhere is a new availability problem.** Nineteen enforcement points are nineteen places a decision can be Indeterminate, and each resolves to deny. That is correct and it is why [Chapter 10](../10-failure-modes-and-fallback/README.md) exists.

### Getting there — the only migration order that works

A flag-day cutover to strict verification breaks everything that was quietly relying on ambient trust, and nobody knows in advance what that includes. The workable sequence is the mesh's own permissive-mode pattern generalized:

```mermaid
flowchart LR
    S1["① INVENTORY<br/>enumerate every ingress:<br/>routes, internal endpoints,<br/>queue consumers, cron jobs,<br/>admin tools, debug ports.<br/>The ones nobody remembers<br/>are the ones that break."]
    S2["② OBSERVE<br/>deploy identity plumbing in<br/>permissive mode. Accept<br/>unauthenticated traffic, but<br/>LOG it with source and route.<br/>This list is the real work item."]
    S3["③ DECLARE<br/>every route and handler declares<br/>its requirement. Undeclared is<br/>reported, not yet refused."]
    S4["④ ENFORCE PER SCOPE<br/>flip to strict one namespace,<br/>one service, one route class<br/>at a time. Never fleet-wide<br/>in one change."]
    S5["⑤ DENY BY DEFAULT<br/>undeclared route refused,<br/>undeclared handler refused,<br/>permissive mode removed so it<br/>cannot be re-enabled quietly."]
    S1 --> S2 --> S3 --> S4 --> S5
    W["⚠️ The two traps:<br/>· permissive mode becomes permanent because step ② produced<br/>  a list nobody was funded to fix<br/>· enforcement is flipped globally, an unmodelled cron job breaks,<br/>  and the rollback discredits the whole programme"]
    S4 -.-> W
```

Step ② is where the real content is. The output is a list of callers that had been relying on ambient trust — a legacy batch job with no service account, a monitoring tool scraping an unauthenticated endpoint, a partner integration that never went through the gateway. Each needs an identity before enforcement can be flipped, and the count is always higher than the architecture diagram suggests.

## Architecture / Flow

### A zero-trust system, with enforcement at every hop

```mermaid
flowchart TB
    subgraph ANY["🌐 ANY NETWORK — office, home, VPN, hostile café. Treated identically."]
        BR["Browser on a managed laptop"]
        MOB["Mobile app"]
    end
    subgraph EDGE["🛡️ EDGE — Enforcement Point 1. This is the FIRST of many, not the only one."]
        IAP["Identity-aware proxy / gateway<br/>· strips ALL inbound identity headers<br/>· Session or access Token → Principal<br/>· device posture claim consulted<br/>· deny-by-default routing<br/>· first Token exchange (aud: orders-api)"]
    end
    subgraph INT["🏢 INTERNAL NETWORK — no ambient trust. Every arrow below is a Trust Boundary."]
        subgraph P1["Pod: orders"]
            SC1["sidecar — EP 2a<br/>peer cert verified<br/>peer authorization"]
            AP1["app — EP 2b<br/>Token verified<br/>capability + resource decision"]
        end
        subgraph P2["Pod: payments"]
            SC2["sidecar — EP 3a"]
            AP2["app — EP 3b"]
        end
        STS["Token exchange service<br/>audience + scope narrowing per hop"]
        PDP["PDP<br/>versioned Policy bundles,<br/>distributed to every process"]
        PIP["Device posture / attribute source<br/>consulted per SESSION, cached,<br/>not per request"]
        CA["Mesh CA<br/>1 h SVIDs, watched trust bundle"]
        DB[("Data store — EP 4<br/>per-workload credential,<br/>tenant-scoped by construction")]
        AUD[("Audit store<br/>every decision: both identities,<br/>reason, deciding rule")]
    end
    subgraph EXT["🏦 THIRD-PARTY INFRASTRUCTURE — never trusted, and never was"]
        PP["Payment processor<br/>organization Credential, narrow scope"]
        WH["Inbound webhook sender<br/>signature + timestamp verified at EP 1"]
    end

    BR -->|"Cookie / Bearer + device claim"| IAP
    MOB -->|"Bearer access Token"| IAP
    WH -->|"HMAC signature over timestamp‖body"| IAP
    IAP --> STS
    IAP ==>|"mTLS + Bearer (aud: orders-api)"| SC1
    SC1 --> AP1
    AP1 --> STS
    AP1 ==>|"mTLS + Bearer (aud: payments-api)"| SC2
    SC2 --> AP2
    AP2 --> DB
    AP2 -->|"egress allowlist — one host, one scope"| PP
    CA -.->|"SVIDs + trust bundle"| SC1
    CA -.->|SVIDs| SC2
    PDP -.->|"Policy bundle, versioned"| AP1
    PDP -.->|Policy bundle| AP2
    PDP -.->|Policy bundle| IAP
    PIP -.->|"posture claim, per session"| IAP
    IAP -.-> AUD
    AP1 -.-> AUD
    AP2 -.-> AUD
```

Five properties this diagram is drawn to make legible:

**There are at least seven Enforcement Points on one request path**, and none of them is "the security layer." The edge is EP 1 and is the least authoritative, because it has seen no resource.

**The `INT` subgraph is drawn without an internal trust claim.** In a perimeter diagram, that box would be labelled "trusted." Here it is labelled with the absence of ambient trust, and every arrow inside it carries a credential.

**The PDP is distributed, not central.** Policy bundles are pushed to every process, so nineteen enforcement points do not become nineteen network calls per request. This is the placement position from [Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md), and it is what makes the invariant affordable.

**The posture source is consulted per session, not per request.** It is the most expensive input and the least volatile, and putting it on the per-request path is the single most common way a zero-trust deployment becomes slow.

**The third-party boundary is unchanged from [Part III, Chapter 4](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md).** Nothing that authenticates inside the perimeter crosses it outward, and the inbound leg is authenticated by signature. Zero trust adds nothing here because nothing was assumed here.

### One request, verified at every hop

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (unmanaged network)
    participant IAP as Identity-aware proxy
    participant PIP as Device posture source
    participant A as orders app
    participant STS as Token exchange
    participant B as payments app
    participant DB as Data store

    Note over BR,IAP: ── 🌐 UNTRUSTED NETWORK → 🛡️ EDGE — boundary ① ──
    BR->>IAP: POST /orders/88/refund + Cookie: __Host-sid + client cert (device)
    IAP->>PIP: posture for this device (cached for the session)
    PIP-->>IAP: {managed: true, encrypted: true, patch_age_days: 3}
    Note over IAP: AuthN → Principal {sub: u_5512, tenant: acme, amr: [webauthn],<br/>device: compliant}. NOTHING is authorized yet.
    Note over IAP: AuthZ 1 — route declared? role gate? posture policy?<br/>Deny-by-default: an undeclared route never reaches a service.
    IAP->>STS: exchange → aud: orders-api, scope narrowed
    Note over IAP,A: ── 🏢 INTERNAL — boundary ②, and it is a REAL boundary ──
    IAP->>A: mTLS (proxy SVID) + Bearer (aud: orders-api)
    Note over A: AuthN — peer cert verified by the sidecar,<br/>Token verified by the app itself (the sidecar can be bypassed)
    Note over A: AuthZ 2 — capability: does the Principal hold order:refund?
    A->>STS: exchange → aud: payments-api, scope: payments:refund
    Note over A,B: ── boundary ③ ──
    A->>B: mTLS (orders SVID) + Bearer (aud: payments-api)
    Note over B: AuthN — peer identity spiffe://prod/ns/orders/sa/order-svc,<br/>Token aud == payments-api
    Note over B: AuthZ 3 — peer authorization: may orders call refund?
    B->>DB: load invoice 9f2 (per-workload credential, tenant-scoped)
    DB-->>B: {tenant: acme, amount: 42000, state: SETTLED}
    Note over B: AuthZ 4 — resource decision: tenancy · ownership ·<br/>amount ≤ limit · amr sufficient for money movement.<br/>ONLY THIS LAYER can make this call.
    B-->>A: 200
    A-->>IAP: 200
    IAP-->>BR: 200

    rect rgb(255, 235, 235)
        Note over BR,DB: ── the perimeter model's version of the same request ──
        Note over IAP: authenticate + authorize once, at the edge
        Note over A: "internal call — no checks"
        Note over B: "internal call — no checks"
        Note over DB: shared credential with access to every tenant
        Note over BR: a port-forward, an SSRF hop, or a compromised<br/>pod reaches B and DB directly, as anyone, with nothing to present.
    end
```

The four `AuthZ` labels are the chapter. They are not the same decision repeated: route gate, capability, peer authorization, resource. Each reads facts the others cannot see, which is [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)'s layering restated as a zero-trust requirement rather than as good hygiene.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Basis of internal admission | Network position / verified identity per request | Verified identity. Position cannot be rotated, revoked, or attributed, and every workload holds it identically. |
| Where enforcement lives | At the edge / at every resource | Every resource. Enforcement on a path is routed around by the next legacy route, port-forward, or queue consumer that appears. |
| Exempt internal endpoints | Health, metrics, admin, debug are exempt / no exemptions | No exemptions. Each exemption is full capability one SSRF hop from the internet. |
| PDP placement under fan-out | Central authorization service / distributed versioned bundles evaluated in-process | Distributed bundles. A central PDP turns "verify every hop" into a network call per hop and a correlated failure domain covering everything. |
| Device posture | A binary gate in front of login / a claim on the Principal evaluated by Policy | A claim. Gates produce unexplainable lockouts and then permanent executive exemptions, which is a standing bypass held by the highest-value accounts. |
| Posture freshness | Evaluated per request / per session, cached, with event-driven invalidation | Per session with invalidation. Per-request posture is the classic way a zero-trust rollout becomes slow. |
| Network segmentation | Redundant once zero trust is in place / retained as defense in depth | Retained. It stops being authentication and remains valuable for reducing what a compromised workload can attempt. |
| Migration sequencing | Flip to strict enforcement / inventory, observe permissively, declare, enforce per scope, then deny by default | The staged order. Flag-day enforcement breaks the ingresses nobody inventoried, and the rollback discredits the programme. |
| Permissive mode | A useful long-term compatibility setting / a temporary state with a removal date | Temporary, with the removal tracked. Permanent permissive mode is a perimeter with extra telemetry. |
| Break-glass access | Not needed if everything verifies / an explicitly designed, alarmed, time-boxed path | Explicitly designed. Nineteen fail-closed enforcement points guarantee a day when nobody can log in — [Chapter 10](../10-failure-modes-and-fallback/README.md). |
| VPN | Removing it is the goal / removing it is a consequence | A consequence. A VPN that grants network reach to resources that each authenticate independently is redundant, not dangerous — and it is the last thing to remove, not the first. |

## Interview Angle

- Zero trust invites buzzword answers, so the strongest opening is the negation and the obligation in one sentence: no request is trusted for its network position, and every request is authenticated and authorized at the resource that serves it. Then name the mechanisms that make it affordable.
- The point that separates understanding from vocabulary: **enforcement on a path can be routed around, enforcement at the resource cannot.** Every zero-trust mechanism follows from relocating enforcement from the path to the resource.
- Expect "isn't verifying every request too expensive?" The answer is the decomposition: per request is a cached-JWKS signature check plus an in-process policy evaluation, under a millisecond; expensive verification (MFA, posture, claim re-resolution) is per session; and "continuous" means event-driven invalidation, not continuous re-authentication.
- Volunteering that service-to-external-service was always zero trust — nobody ever believed a third party's IP range — reframes the whole programme as bringing the internal relationship up to the external one's standard, plus adding device posture to the human one.
- Naming what zero trust does *not* fix is high signal: it does not shrink the internal signing key's blast radius, it does not make authorization correct, and it creates a new availability problem because every hop can now fail closed.
- Device posture as a graduated claim rather than a binary gate, and the observation that gates always end in executive exemptions, is a detail that reads as having run such a rollout.
- A weak answer equates zero trust with mTLS, or with removing the VPN. mTLS answers *which workload* at one layer, and the VPN's removal is a consequence of resources authenticating independently.

## Key Takeaways

- Zero trust is one negation and one obligation: nothing is trusted for its network position, and every request is authenticated and authorized at the resource that serves it.
- The perimeter model placed enforcement on a path. SSRF, a stolen device credential, and a port-forward each produce requests originating inside that path, and the perimeter has no vocabulary for refusing them.
- The five obligations are verifiable identity on every request, authorization at the resource, minimal per-hop authority, short-lived credentials, and a recorded decision. Encryption, segmentation, and VPN removal are not on that list.
- The rule is uniform across all three trust relationships, but the cost is not: the external relationship was already zero trust, the internal one needs identity plumbing and pays the fan-out cost, and the human one gains device posture as a new claim.
- "Verify every request" means verify a recently-issued carrier plus evaluate a cached Policy — under a millisecond — while expensive verification is amortized per session and freshness is maintained by event-driven invalidation.
- Decision freshness is therefore bounded by carrier lifetime plus invalidation propagation delay, which [Chapter 9](../09-consistency-of-permission-changes/README.md) formalizes as a consistency model rather than leaving as an implicit hope.
- Device posture belongs in the Principal as a claim evaluated by Policy, so denials are explainable and rules can be graduated. As a binary gate it produces lockouts and then permanent exemptions for the highest-value accounts.
- A distributed, versioned Policy bundle evaluated in-process is what keeps "a decision at every hop" from becoming "a network call at every hop."
- Migration order is inventory, observe permissively, declare requirements, enforce per scope, then deny by default. The observation step's output — callers relying on ambient trust — is always larger than the architecture diagram suggests.
- Zero trust does not fix authorization, does not shrink the signing key's blast radius, and does create a new availability problem: nineteen enforcement points are nineteen places a decision can fail closed, which is why break-glass is designed rather than improvised.
- Next: [Key Management and Rotation](../04-key-management-and-rotation/README.md) — the keys every verification in this chapter depends on, and what it takes to change them without invalidating the system.

## Further Reading

- NIST SP 800-207, *Zero Trust Architecture* — the tenets, the policy engine / policy administrator / policy enforcement point decomposition, and the deployment variants.
- BeyondCorp (Google) papers — the canonical published account of moving human access from a VPN perimeter to an identity- and device-aware proxy.
- SPIFFE/SPIRE specifications — workload identity naming and the attestation model this chapter's internal half depends on.
