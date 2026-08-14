# Token Propagation Across Services

> A user clicks once and eleven services run. Only the first one talked to the browser — so how does the eleventh know who is asking, and how does it know it is being told the truth?

**Depends on:** [Service-to-Service Auth Architecture](../../part-3-architecture/03-service-to-service-auth-architecture/README.md), [Token](../../part-2-domain-model/08-token/README.md), [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md)
**Used by:** [mTLS and Service Identity](../02-mtls-and-service-identity/README.md), [Zero Trust Architecture](../03-zero-trust-architecture/README.md), [Revocation and Logout Everywhere](../05-revocation-and-logout-everywhere/README.md), [Multi-Tenant Isolation](../07-multi-tenant-isolation/README.md), [Clock Skew and Token Expiry](../08-clock-skew-and-token-expiry/README.md), [Part V — Delegation and Impersonation Pattern](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md), [Part VI — Microservices mTLS + JWT Mesh](../../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md)
**Trust relationship:** service-to-service (internal). The end-user [Principal](../../part-2-domain-model/02-principal/README.md) being carried was established at the UI-to-service boundary, but every hop discussed here is one internally-owned workload calling another, and each of those hops is its own [Trust Boundary](../../part-1-foundations/07-trust-boundaries/README.md).

## Core Idea

[Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md) established that an internal call answers two questions — *which workload is calling* and *on whose behalf* — and that the second is answered by a short-lived signed [Token](../../part-2-domain-model/08-token/README.md). This chapter is about what happens to that Token when the call chain is three hops long instead of one.

There are exactly three propagation strategies, and they differ in **what the second hop is given**: the original Token unchanged (pass-through), a newly minted narrower Token (exchange, RFC 8693), or no Token at all plus a header the callee is asked to believe (header-based forwarding, the trusted-subsystem pattern). The first is cheap and lets a captured Token walk the whole graph. The second costs an issuance call per hop and bounds every capture to one edge. The third costs nothing and is forgeable by anything that reaches the callee.

This book's position is that exchange is the default, pass-through is a bounded and explicitly-justified exception, and header-based forwarding is acceptable only when the header is carried inside a channel whose peer identity was cryptographically verified and the callee treats it as an assertion *about* the caller rather than as an identity claim it can act on.

## Concept

### What propagation must preserve

Propagation is not "move a string along." Four properties must survive the whole chain, and each strategy preserves a different subset:

| Property | Why it matters | What breaks it |
|---|---|---|
| **Subject fidelity** — the eleventh service knows the action is Priya's | Without it, the callee authorizes against the *caller's* authority, which is the confused deputy from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) | Dropping the Token at the first hop and relying on the service's own identity |
| **Verifiability** — the callee can check the assertion itself, with no trust in the transport | [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md)'s mechanical rule: a claim crossing a boundary must be independently verifiable by its receiver | An unsigned header |
| **Bounded reach** — a Token captured on hop 2 does not work on hop 5 | It is the entire difference between one compromised service and all of them | An omni-audience Token, or an audience *list* covering the whole graph |
| **Non-amplification** — no hop can do more than the hop before it | The [Scope](../../part-2-domain-model/09-scope-and-claim/README.md) intersection rule applied along a chain, per [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md) | An exchange that grants the requested Scope without intersecting it against the incoming one |

The fourth is the one that is silently violated most often, because it looks like a feature: a service asks the issuer for the Scopes it needs, and the issuer issues them because the *Principal* holds them. That is amplification — the incoming carrier had already been narrowed, and the new one un-narrowed it.

### Strategy 1 — pass-through

The gateway mints one Token and every hop forwards the same bytes. No issuer involvement after the first hop.

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser
    participant GW as Edge gateway
    participant A as Service A (orders)
    participant B as Service B (payments)
    participant C as Service C (ledger)

    Note over BR,GW: ── 🌐 PUBLIC INTERNET / EDGE BOUNDARY ──
    BR->>GW: GET /orders/88/refund + Cookie: __Host-sid=opaque
    Note over GW: resolve Session → Principal, mint ONE Token:<br/>{sub: u_5512, tenant: acme, roles, scope: orders:* payments:* ledger:*,<br/>aud: internal, exp: +300s}
    Note over GW,A: ── 🏢 INTERNAL NETWORK — hop 1, mTLS, Trust Boundary ──
    GW->>A: Authorization: Bearer T1 (aud: internal)
    Note over A: verify signature · iss · aud=internal · exp — accepted
    Note over A,B: ── hop 2, mTLS, Trust Boundary ──
    A->>B: Authorization: Bearer T1 — THE SAME BYTES
    Note over B: verify signature · iss · aud=internal · exp — accepted.<br/>B cannot tell whether A was entitled to present this.
    Note over B,C: ── hop 3, mTLS, Trust Boundary ──
    B->>C: Authorization: Bearer T1 — still the same bytes
    Note over C: accepted. Scope orders:* is present here even though<br/>the ledger has no use for it.
    C-->>B: 200
    B-->>A: 200
    A-->>GW: 200
    GW-->>BR: 200
```

Two costs, both structural rather than incidental.

**Scope creep is forced by the design.** The single Token must carry the union of everything any service in the call graph might need, because it is minted before the graph is known. That union grows monotonically: every new downstream capability adds a Scope to the Token every hop already holds. A year in, `T1` is a general-purpose internal credential, and the [Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md) statement "narrow Scopes per carrier" has quietly become untrue.

**Every hop is a capture point for the whole graph.** `T1` appears in service A's outbound request logs, in service B's inbound access logs, in a proxy's error trace, in an APM span attribute someone added for debugging. Anything holding it can call anything that accepts `aud: internal`, as Priya, for the remaining lifetime. Pass-through is what makes the bottom-left cell of [Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md)'s matrix dangerous even when mTLS is deployed: the certificate proves which workload is calling, and the Token proves nothing about whether that workload was supposed to have it.

Pass-through is nevertheless defensible in two narrow cases, and they should be stated as exceptions with an expiry date: a **two-hop chain inside one team's bounded context** where every callee is the same audience anyway, and a **read-only fan-out** where the Token carries a single read Scope and the blast radius of its capture is bounded to reads a user could already perform. Everywhere else, the audience must change.

### Strategy 2 — token exchange (RFC 8693)

Each hop asks the issuer to convert the Token it holds into a new one addressed to the next callee, with Scopes narrowed to what that callee needs and an `act` claim recording the intermediary.

```mermaid
sequenceDiagram
    autonumber
    participant GW as Edge gateway
    participant A as Service A (orders)
    participant STS as Token exchange service<br/>(internal issuer / STS)
    participant B as Service B (payments)
    participant C as Service C (ledger)

    Note over GW,A: ── 🏢 INTERNAL NETWORK — every arrow below crosses a Trust Boundary ──
    GW->>STS: POST /token grant_type=token-exchange<br/>subject_token=<session-derived>, audience=orders-api,<br/>scope="orders:read orders:refund"
    Note over STS: Guard: caller workload (mTLS peer identity) may request<br/>audience=orders-api · requested scope ⊆ subject's privilege
    STS-->>GW: T_A {sub: u_5512, aud: orders-api, scope: orders:read orders:refund,<br/>act: {sub: svc:gateway}, exp: +60s, jti}
    GW->>A: Authorization: Bearer T_A
    Note over A: verify: pinned alg · kid from cached JWKS · iss ·<br/>aud == orders-api · exp on local clock

    A->>STS: POST /token grant_type=token-exchange<br/>subject_token=T_A, audience=payments-api, scope="payments:charge"
    Note over STS: Guard: T_A valid · requested scope ⊆ T_A.scope ∩ subject privilege<br/>· orders-api is permitted to request payments-api<br/>NON-AMPLIFICATION IS ENFORCED HERE, NOT ASSUMED
    STS-->>A: T_B {sub: u_5512, aud: payments-api, scope: payments:charge,<br/>act: {sub: svc:order-service, act: {sub: svc:gateway}}, exp: +60s}
    A->>B: Authorization: Bearer T_B
    Note over B: aud == payments-api ✓ — T_A would have been REJECTED here

    B->>STS: exchange T_B → audience=ledger-api, scope="ledger:append"
    STS-->>B: T_C {sub: u_5512, aud: ledger-api, scope: ledger:append,<br/>act chain depth 3, exp: +60s}
    B->>C: Authorization: Bearer T_C
    Note over C: aud == ledger-api ✓. A Token captured on hop 2<br/>is useless here — different audience, different scope.
    C-->>B: 200
    B-->>A: 200
```

Three things this buys, and one bill it presents.

**Reach is bounded per edge.** `T_B` is accepted only by payments. Capturing it yields exactly one capability — `payments:charge`, for 60 seconds, for one user. That is the smallest blast radius any propagation scheme in this chapter achieves.

**The `act` chain makes the path auditable.** `sub` stays the human throughout, so every downstream [Audit](../../part-2-domain-model/11-audit-log/README.md) record attributes the action to Priya. `act` nests the intermediaries, so the record also answers "through which services." That is the on-behalf-of shape from [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md) — never impersonation, because the intermediary is not hidden.

**Non-amplification becomes an enforced invariant.** The exchange endpoint intersects the requested Scope with the incoming Token's Scope, not merely with the Principal's privilege. Without that intersection, exchange is decoration: a compromised service simply asks for more.

**The bill is one extra round trip and one signing operation per hop.** At an internal fan-out of four and two hops deep, that is a dozen exchanges per user action, each a network call and a KMS signature — and KMS request quotas are a real ceiling ([Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md)). Three mitigations, in order of preference:

- **Cache the exchanged Token by `(subject, audience, scope)` for most of its lifetime.** A 60-second Token reused for 40 seconds across a request's fan-out collapses a dozen exchanges into three or four. The cache key must include the subject, or one user's Token is served to another — the single most dangerous bug available in this area.
- **Size the lifetime to the request, not to the hop.** A Token that lives 60 seconds is reusable for every call to the same audience within one user action.
- **Exchange only at boundaries that matter.** Hops inside one bounded context, one team, and one audience can share a Token. Hops that cross into a higher-value domain — payments, identity, privilege administration — always exchange.

### Strategy 3 — header-based identity forwarding

No Token downstream. The caller states who the user is in a header, and the callee believes it because of where the request came from. This is the **trusted-subsystem** pattern from [Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md) applied to identity propagation.

```mermaid
sequenceDiagram
    autonumber
    participant GW as Edge gateway
    participant A as Service A (orders)
    participant B as Service B (payments)
    participant C as Service C (ledger)
    participant X as Compromised sidecar-less job<br/>on the same network

    Note over GW,A: ── 🏢 INTERNAL NETWORK — no Token crosses any hop below ──
    GW->>A: X-User-Id: u_5512 · X-Tenant: acme · X-Roles: refund_approver
    Note over A: nothing to verify. The header IS the identity.
    A->>B: X-User-Id: u_5512 · X-Tenant: acme · X-Roles: refund_approver
    B->>C: X-User-Id: u_5512 · X-Tenant: acme · X-Roles: refund_approver
    Note over C: authorizes a ledger write for a user it has no evidence exists

    rect rgb(255, 235, 235)
        Note over X,C: the failure — no cryptography to break
        X->>C: X-User-Id: u_0001 · X-Tenant: globex · X-Roles: platform_admin
        Note over C: identical in shape to a legitimate request.<br/>Any SSRF hop, port-forward, debug pod, or<br/>compromised workload asserts any identity.
        C-->>X: 200
    end
```

The pattern is not automatically wrong, and the distinction matters because meshes ship it by default. Two variants that look identical on the wire:

| Variant | What the callee actually has | Verdict |
|---|---|---|
| Caller sets `X-User-Id`, callee reads it | An unauthenticated string | **Never acceptable.** This is the forged-identity-header defect from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) |
| The callee's **sidecar** verified the peer certificate and *it* injected a header naming the verified peer (e.g. `X-Forwarded-Client-Cert`), stripping any inbound copy | A cryptographically-established statement about the **calling workload** | Acceptable *for peer identity*, and still not a statement about the end user |
| The sidecar validated a JWT and injected its claims | A verified statement about the end user — provided nothing can reach the app port without traversing the sidecar | Acceptable as defense in depth, never as the only check, per [Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md) |

The second row is the trusted-subsystem pattern used correctly: the header carries *the caller's* identity, established by mTLS, and the callee authorizes the caller as a peer. The confused-deputy risk enters the moment that same header shape is used to carry *the end user's* identity, because then the callee is authorizing a human's action on the word of a workload — and the workload is obedient, not malicious. A reporting service that accepts `X-User-Id` and runs a query with its own broad database credential is the diagram in [Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md), and the fix there is the fix here: **the propagated Principal must arrive in a form the callee can verify, and it must be the subject of the decision.**

Three non-negotiable rules follow, and they hold regardless of which strategy is chosen:

1. **The edge strips every inbound identity header** before anything reads one. A downstream service cannot distinguish a header the gateway minted from one it forwarded.
2. **Header stripping happens at every ingress**, not only the public one — including the mesh ingress, the internal east-west gateway, and any sidecar that injects verified identity.
3. **No service reads an identity header it did not receive from its own sidecar over loopback**, and even then it verifies the signed assertion rather than the convenience header when one exists.

### The three, side by side

| | **Pass-through** | **Token exchange (RFC 8693)** | **Header forwarding** |
|---|---|---|---|
| What hop N+1 receives | The original Token | A new Token, `aud` = hop N+1, Scope narrowed | An unsigned header (or a sidecar-injected one) |
| Verifiable by the callee | Yes | Yes | Only the sidecar-injected peer-identity variant |
| `aud` changes per hop | No | **Yes** | N/A |
| Reach if captured mid-chain | Every service accepting that audience | One audience, one Scope set, ≤ 60 s | Not applicable — no artifact to capture, which is worse: forgery needs none |
| Scope over the chain's life | Grows monotonically to the union of all needs | Shrinks per hop by construction | Whatever the header says |
| Cost per hop | Zero | One round trip + one signature | Zero |
| Attribution | `sub` only | `sub` + nested `act` chain | Whatever was asserted |
| Amplification prevented | No | **Yes, at the exchange endpoint** | No |
| Verdict | Bounded exception: short chains, one audience, read-only | **Default** | Only for sidecar-verified *peer* identity, never for end-user identity |

### Propagation across non-HTTP hops

A queue, a scheduled job, and a batch import are hops too, and they break every assumption above: there is no synchronous caller to exchange with, and the message may be processed minutes or hours after the Token expired. This is the routine bypass named in [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), and it has two correct answers, chosen by whether the work is the user's or the system's.

```mermaid
flowchart TB
    subgraph SYNC["🏢 INTERNAL — synchronous hop"]
        S1["Caller holds a live Token<br/>→ exchange for the callee's audience"]
    end
    subgraph ASYNC["🏢 INTERNAL — asynchronous hop, the Token will be expired on arrival"]
        Q["Message envelope carries:<br/>· subject reference (sub, tenant)<br/>· the authorization decision already made,<br/>  with its reason and deciding rule<br/>· the originating jti, for correlation<br/>· an envelope signature by the enqueuing service"]
        W1["Option A — deferred human work:<br/>consumer verifies the envelope signature,<br/>RE-RESOLVES the Principal's current claims<br/>from the Grant store, and re-decides.<br/>A revoked Role is honoured."]
        W2["Option B — system work:<br/>consumer constructs an explicit WORKLOAD<br/>Principal with its own narrow Grants.<br/>No human is claimed, so Audit does not<br/>name someone who was asleep."]
        Q --> W1
        Q --> W2
    end
    BAD["❌ Two failure modes:<br/>① embed a live Token in the message —<br/>   it is a bearer credential sitting in a durable queue,<br/>   readable by anything with queue access, and expired by<br/>   the time it is honest<br/>② no Principal at all — 'it is an internal job,<br/>   so it may do anything'"]
    ASYNC -.-> BAD
```

The rule worth stating plainly: **a Token is a request-scoped artifact and must never be persisted into a queue, a database row, or a retry record.** What persists is a *reference* to the subject plus the decision that was made, and the consumer re-derives authority at execution time. That is also why a message replayed three hours later does not resurrect a revoked privilege — the re-resolution step sees current [Grants](../../part-2-domain-model/10-grant-and-delegation/README.md).

## Architecture / Flow

### The exchange service in position

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        BR["Browser / mobile client"]
    end
    subgraph EDGE["🛡️ EDGE / DMZ — boundary ①"]
        GW["Gateway<br/>· strips ALL inbound identity headers<br/>· resolves Session → Principal<br/>· performs the FIRST exchange"]
    end
    subgraph INT["🏢 INTERNAL NETWORK — every service-pair edge is boundary ②"]
        STS["Token exchange service (STS)<br/>· verifies the subject_token<br/>· verifies the CALLER's mTLS peer identity<br/>· enforces audience-request policy<br/>· intersects requested scope with the<br/>  incoming scope AND the Principal's privilege<br/>· signs via KMS, non-exportable key"]
        POL[("Exchange policy:<br/>which SPIFFE ID may request<br/>which audience, with which scopes")]
        JWKS["JWKS endpoint<br/>cached 1 h by every verifier, kid-selected"]
        A["orders-service<br/>local exchange cache, keyed by<br/>(sub, aud, scope)"]
        B["payments-service"]
        C["ledger-service"]
        AUD[("Audit store<br/>records sub + act chain + jti per decision")]
    end

    BR -->|"① Cookie / Bearer — stops at the edge"| GW
    GW -->|"exchange → aud: orders-api"| STS
    GW ==>|"② mTLS + Bearer T_A (aud: orders-api)"| A
    A -->|"exchange T_A → aud: payments-api"| STS
    A ==>|"② mTLS + Bearer T_B (aud: payments-api)"| B
    B -->|"exchange T_B → aud: ledger-api"| STS
    B ==>|"② mTLS + Bearer T_C (aud: ledger-api)"| C
    STS --> POL
    STS --> JWKS
    JWKS -.->|"public keys, cached — the STS is NOT<br/>on the verification path"| A
    JWKS -.->|public keys| B
    JWKS -.->|public keys| C
    A -.-> AUD
    B -.-> AUD
    C -.-> AUD
```

Four properties to read off this diagram:

**The STS is on the *minting* path, not the *verification* path.** Verifiers use cached JWKS. If the STS is unavailable, in-flight requests holding valid Tokens complete and new exchanges fail — the same availability inversion [Part III, Chapter 8](../../part-3-architecture/08-session-vs-token-architecture/README.md) draws for issuers. That is a bounded, survivable degradation, and [Chapter 10](../10-failure-modes-and-fallback/README.md) argues what to do with it.

**Exchange policy is a first-class artifact.** "Which workload may request which audience" is a [Policy](../../part-2-domain-model/06-policy/README.md), versioned and reviewed. Without it, any workload can obtain a Token for any audience, and exchange has bought audience *labels* rather than audience *bounds*.

**The exchange cache lives in the caller, keyed by subject.** It is the mechanism that makes per-hop exchange affordable, and its key is the one place where a mistake leaks one user's authority to another.

**The mTLS layer is still present on every `==>` edge.** Exchange answers *on whose behalf*; it does not answer *which workload*, and [Chapter 2](../02-mtls-and-service-identity/README.md) is about the layer that does.

### One capture, three outcomes

```mermaid
sequenceDiagram
    autonumber
    participant ATT as Attacker with a foothold in orders-service
    participant B as payments-service
    participant C as ledger-service
    participant ADM as identity-service (privilege administration)

    Note over ATT,ADM: ── 🏢 INTERNAL NETWORK — the attacker reads a Token out of a log ──
    Note over ATT: Pass-through — the captured Token has aud: internal
    ATT->>B: Bearer T1
    B-->>ATT: 200 — accepted
    ATT->>C: Bearer T1
    C-->>ATT: 200 — accepted
    ATT->>ADM: Bearer T1 (scope union included admin reads)
    ADM-->>ATT: 200 — the whole graph, as Priya

    Note over ATT: Token exchange — the captured Token has aud: payments-api, scope payments:charge
    ATT->>B: Bearer T_B
    B-->>ATT: 200 — one capability, ≤ 60 s
    ATT->>C: Bearer T_B
    C--xATT: 401 — aud mismatch
    ATT->>ADM: Bearer T_B
    ADM--xATT: 401 — aud mismatch
    ATT->>ATT: exchange T_B for aud: identity-api?
    Note over ATT: refused at the STS — exchange policy does not permit<br/>payments-scoped subject tokens to request identity-api

    Note over ATT: Header forwarding — nothing needs to be captured at all
    ATT->>ADM: X-User-Id: u_0001 · X-Roles: platform_admin
    ADM-->>ATT: 200 — forged, indistinguishable from legitimate
```

The comparison is the chapter's argument in one picture. The same foothold yields the entire internal graph, one 60-second capability, or administrative privilege — determined entirely by which propagation strategy was chosen, and by nothing the attacker did differently.

## Code

The exchange request and its guard, because the intersection rule is the whole security of the scheme and it is faster to read than to describe.

```java
package com.handbook.authzrbac.propagation;

// Called by the STS for every exchange. The caller's identity comes from the
// verified mTLS peer certificate, never from a parameter.
Token exchange(PeerIdentity caller, String subjectToken, String requestedAudience, Set<String> requestedScope) {
    Principal subject = verifier.verify(subjectToken, INTERNAL_ISSUER, /* aud */ caller.audience());

    if (!exchangePolicy.mayRequest(caller.spiffeId(), requestedAudience)) {
        throw new AuthorizationDeniedException("audience_not_permitted");
    }
    // Non-amplification: narrow against the INCOMING carrier, not just the Principal.
    Set<String> granted = intersect(requestedScope, subject.scope(), privilegeOf(subject));
    if (granted.isEmpty()) throw new AuthorizationDeniedException("scope_amplification_refused");

    return issuer.mint(subject.withScope(granted), requestedAudience,
                       /* act */ caller.spiffeId(), Duration.ofSeconds(60));
}
// ...
```

Two deliberate details. `subject.scope()` appears in the intersection, so a hop cannot recover a Scope an earlier hop dropped. And `act` is set from the verified peer identity rather than from anything the caller stated, so the audit chain cannot be authored by the party being audited.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Propagation strategy | Pass-through / exchange per hop / header forwarding | Exchange per hop. Pass-through's Scope set grows to the union of the whole graph and every hop becomes a capture point for all of it. |
| Where pass-through is acceptable | Anywhere latency matters / short same-audience chains and read-only fan-out | Only the latter, declared as an exception. "Latency" is usually solvable by caching the exchanged Token instead. |
| Audience granularity | `aud: internal` / per-service audience / narrowed audience list | Per-service. A narrowed list covering the actual call path is the acceptable compromise. `aud: internal` is an internal omni-credential. |
| Scope narrowing | Grant what the Principal holds / intersect with the incoming carrier | Intersect with the incoming carrier. Otherwise exchange relabels the audience without bounding authority, and a compromised hop simply asks for more. |
| Exchange latency mitigation | Longer Token lifetime / cache by `(sub, aud, scope)` | Cache, keyed on the subject. Lengthening lifetime raises revocation latency for every Token instead of removing a redundant call. |
| Identity headers | Convenient for debugging / stripped at every ingress and never authorized on | Stripped and never authorized on. A forged header requires no cryptographic work and is invisible in the callee's logs. |
| Sidecar-injected identity | Trust it, the mesh verified it / verify the signed assertion in the application too | Verify in the application. The loopback hop and alternate routes bypass the sidecar, per [Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md). |
| Delegation chain depth | Unbounded `act` nesting / bounded at two or three | Bounded. An unbounded chain is unreviewable and inflates every Token on every hop. |
| Async hops | Embed the Token in the message / carry a subject reference and re-resolve | Re-resolve. A Token in a durable queue is a bearer credential at rest, and it is expired by the time it is honest. |
| Attribution model | Impersonation (`sub` becomes the service) / on-behalf-of (`sub` stays the human, `act` names the service) | On-behalf-of. Losing the human in `sub` produces Audit records that answer no question anyone will ask. |

## Interview Angle

- "How does service C know who the user is?" has three answers and only one default. Naming pass-through, RFC 8693 exchange, and header forwarding — and then arguing for exchange on the grounds of audience narrowing rather than on tidiness — is the complete answer.
- The strongest single point available: pass-through forces the Token's Scope set to be the *union* of everything the whole call graph needs, so least privilege degrades monotonically as the graph grows. Most candidates argue about latency instead.
- Expect "isn't an exchange per hop too expensive?" The answer is caching by `(subject, audience, scope)` for most of the Token's lifetime, plus exchanging only at boundaries into higher-value domains — and a warning that the cache key must include the subject.
- Volunteering the non-amplification rule — intersect the requested Scope with the *incoming* Token's Scope, not merely with the Principal's privilege — separates people who have implemented an STS from people who have read about one.
- The `act` claim is worth raising unprompted: `sub` stays the human so the action is attributable, `act` nests the intermediaries so the path is reconstructable, and this is on-behalf-of rather than impersonation.
- Asynchronous hops are a reliable senior probe. A Token embedded in a queue message is a bearer credential at rest that will be expired when it matters, so the envelope carries a subject reference and the consumer re-resolves current Grants.
- A weak answer accepts `X-User-Id` between internal services because "the network is ours." The follow-up is always what reaches the callee without traversing the gateway, and something always does.

## Key Takeaways

- Propagation must preserve four properties: subject fidelity, verifiability by the receiver, bounded reach per hop, and non-amplification along the chain. Each strategy preserves a different subset.
- Pass-through forwards the same bytes to every hop, which forces the Token's Scope to be the union of the whole graph's needs and makes every hop a capture point for all of it. It is a bounded exception, not a default.
- Token exchange (RFC 8693) mints a new Token per hop with a per-callee `aud` and a narrowed Scope, so a Token captured mid-chain buys one capability for one audience for under a minute.
- Non-amplification is enforced at the exchange endpoint by intersecting the requested Scope with the incoming carrier's Scope — not with the Principal's full privilege. Without that intersection, exchange only relabels the audience.
- Exchange cost is managed by caching the result per `(subject, audience, scope)` for most of the Token's lifetime and by exchanging at value boundaries rather than at every hop. The cache key must include the subject.
- Header-based identity forwarding is forgeable by anything that reaches the callee, and it is the confused deputy by construction when the header carries the *end user's* identity. The sidecar-injected *peer* identity variant is legitimate and is a different claim.
- Identity headers are stripped at every ingress, not only the public one, and the application verifies the signed assertion even when a sidecar claims to have done so.
- `sub` stays the human and `act` nests the intermediaries — on-behalf-of, never impersonation — because Audit must answer both "who" and "through what."
- Asynchronous hops carry a subject reference plus the recorded decision, never a live Token, and the consumer re-resolves current Grants at execution time.
- The token exchange service sits on the minting path, not the verification path, so its outage stops new delegation without stopping traffic that already holds valid Tokens.
- Next: [mTLS and Service Identity](../02-mtls-and-service-identity/README.md) — the other half of every hop above, and what it takes to rotate a fleet's worth of certificates without dropping a request.
