# Service-to-Service Auth Architecture

> Two questions that look like one: *which workload is calling*, and *on whose behalf*. Internal architectures that answer only the first lose attribution; ones that answer only the second trust a claim anything on the network could make.

**Depends on:** [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Layered AuthN/AuthZ Architecture](../01-layered-authn-authz-architecture/README.md), [UI-to-Service Auth Architecture](../02-ui-to-service-auth-architecture/README.md), [Token](../../part-2-domain-model/08-token/README.md), [Principal](../../part-2-domain-model/02-principal/README.md)
**Used by:** [Service-to-External-Service Auth Architecture](../04-service-to-external-service-auth-architecture/README.md), [Authorization Middleware and Enforcement Points](../09-authorization-middleware-and-enforcement-points/README.md), [Part IV — Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [Part IV — mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md), [Part IV — Zero Trust Architecture](../../part-4-distributed-systems/03-zero-trust-architecture/README.md), [Part VI — Microservices mTLS + JWT Mesh](../../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md)
**Trust relationship:** service-to-service (internal). One internally-owned workload calling another inside a perimeter the organization controls — where the realistic assumption is that *some* workload will eventually be compromised, and the architecture's job is to keep that from conferring the Privilege of all of them.

## Core Idea

An internal call has to answer two questions, and they need two different mechanisms. **Which workload is calling** is answered by mTLS with a short-lived workload identity certificate — a Credential the infrastructure provisions, rotates hourly, and binds to a process rather than to a string in a config file. **On whose behalf** is answered by a short-lived, internally-signed, audience-scoped [Token](../../part-2-domain-model/08-token/README.md) carrying the original end-user [Principal](../../part-2-domain-model/02-principal/README.md).

Architectures that answer only the first attribute every internal action to a service and force the callee to authorize using the *caller's* authority — the confused deputy. Architectures that answer only the second accept an identity assertion from any party that obtained one. The correct internal architecture runs both layers and authorizes both at the callee, and the reason it needs to is that "the request came from inside the network" is not a Credential at all.

## Concept

### "It is on the internal network" is not authentication

[Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) established this as a rule; this chapter is about what replaces it. Network position fails as a Credential on four axes at once — it cannot be rotated, cannot be revoked, is held identically by every workload on the network including anything an attacker gains a foothold on, and cannot be attributed to a specific caller in [Audit](../../part-2-domain-model/11-audit-log/README.md).

The architectural consequence is concrete rather than philosophical. A perimeter-trust design has exactly one Enforcement Point (the edge) and, past it, a flat space in which any process can call any endpoint as anyone. Three routine events convert that into a breach: an SSRF-able feature that turns a service into the attacker's proxy, an unauthenticated admin or debug endpoint, and a developer's port-forward. Each one produces requests originating *inside* the perimeter, and the perimeter has no vocabulary for refusing them.

What replaces it is two independent mechanisms answering two independent questions. Neither substitutes for the other, and conflating them produces the two classic internal failures.

| Question | Mechanism | If missing |
|---|---|---|
| **Which workload is calling?** | mTLS with a short-lived workload identity certificate, verified against an internal CA | Any process that can reach the port is an accepted caller. Peer authorization ("only `orders` may call `POST /charge`") is unwritable |
| **On whose behalf?** | A short-lived, internally-signed, audience-scoped Token carrying the end-user [Principal](../../part-2-domain-model/02-principal/README.md) | Every downstream Audit entry says `order-service`, no action is attributable to a person, and the callee must authorize against the *caller's* authority — which is the confused deputy |

### Workload identity, and the bootstrap problem

A workload identity is a name the infrastructure assigns to a running process, plus a Credential proving control of it. The SPIFFE convention — `spiffe://<trust-domain>/ns/<namespace>/sa/<service-account>` — is worth adopting even outside SPIFFE tooling, because it encodes trust domain, namespace, and service account into one string that a policy can match on and a certificate SAN can carry.

The hard part is not naming. It is **how a brand-new pod, holding nothing, obtains its first Credential** — the bootstrap problem, and every solution to it is the same shape: some component that *already* has identity vouches for the new workload based on facts the platform can verify independently.

```mermaid
flowchart TB
    subgraph NODE["🖥️ WORKER NODE — the node itself must first be attested"]
        AG["Node agent<br/>(SPIRE agent / mesh agent)<br/>holds a node identity"]
        subgraph POD["Pod — starts with NO credential"]
            APP["Application container"]
            SC["Sidecar proxy<br/>receives the SVID and<br/>terminates mTLS"]
        end
    end
    subgraph CP["🏢 CONTROL PLANE — internal, separately protected"]
        SRV["Identity server<br/>(SPIRE server / mesh CA)"]
        CA["Internal CA<br/>signing key in KMS/HSM,<br/>non-exportable"]
        REG[("Registration entries:<br/>selector → SPIFFE ID")]
    end
    subgraph PLAT["☁️ PLATFORM — the independent source of truth"]
        K8S["Kubernetes API<br/>pod spec, service account,<br/>namespace, labels"]
        IMDS["Cloud instance identity document<br/>(signed by the cloud provider)"]
    end

    AG -->|"① node attestation:<br/>presents the cloud instance identity document"| SRV
    SRV -->|"verifies the document's signature<br/>with the provider's key"| IMDS
    SRV -->|"issues the agent a node SVID"| AG
    SC -->|"② workload attestation:<br/>asks over a local Unix socket —<br/>no network credential involved"| AG
    AG -->|"inspects the caller's PID → cgroup → pod,<br/>then verifies against"| K8S
    AG -->|"③ requests an SVID for the<br/>attested selectors"| SRV
    SRV --> REG
    SRV --> CA
    CA -->|"④ X.509 SVID:<br/>SAN = spiffe://prod/ns/orders/sa/order-svc<br/>lifetime ~1 hour"| AG
    AG -->|"⑤ delivers the SVID + trust bundle<br/>to the sidecar, rotating before expiry"| SC
```

Three properties make this architecture sound, and each has a failure mode when omitted:

**The workload never holds a long-lived secret.** It asks a local agent over a Unix domain socket, and its "proof" is the platform-observable facts about the process — its cgroup, its pod, its service account. There is nothing in the image, nothing in the environment, and nothing in a config map to leak. Systems that instead inject a static shared secret per service have reinvented the API key with all its properties: it appears in CI logs, it is never rotated, and it is identical across environments.

**The trust chain terminates in something the organization did not mint.** Node attestation verifies a cloud-provider-signed instance identity document, so an attacker cannot bootstrap identity by simply running the agent binary somewhere. This is the layer people skip, and skipping it means anyone who can run a pod anywhere can obtain any identity the registration entries allow.

**Certificate lifetimes are ~1 hour and rotation is automatic.** That number is the revocation mechanism. CRL and OCSP are essentially not deployed inside meshes because a one-hour lifetime achieves the same bound with no distribution problem — the revocation-latency reasoning from [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) applied to certificates. A leaked workload key impersonates one workload for less than an hour, and it cannot be used to mint anything else.

### Sidecar architecture: what the mesh does and what it does not

In a sidecar mesh, both peers' proxies terminate TLS, so the application processes exchange plaintext with their own sidecar over loopback. This has a specific consequence that gets missed: **the application does not see the peer certificate.** It sees whatever the sidecar chooses to tell it.

```mermaid
flowchart LR
    subgraph POD1["Pod: order-service"]
        A1["App container<br/>plaintext HTTP over loopback"]
        S1["Sidecar proxy<br/>holds SVID for<br/>spiffe://prod/ns/orders/sa/order-svc"]
        A1 -->|"127.0.0.1 — no TLS, no auth"| S1
    end
    subgraph POD2["Pod: payment-service"]
        S2["Sidecar proxy<br/>holds SVID for<br/>spiffe://prod/ns/payments/sa/payment-svc<br/>· verifies peer chain to mesh CA<br/>· enforces peer authorization<br/>· injects verified peer identity header"]
        A2["App container<br/>· verifies the internal JWT itself<br/>· authorizes the end-user Principal<br/>· resource-level checks"]
        S2 -->|"127.0.0.1 + X-Forwarded-Client-Cert"| A2
    end
    S1 ==>|"mTLS 1.3 — both certs verified against the mesh CA<br/>+ Authorization: Bearer internal-JWT (aud: payments-api)"| S2
    NOTE["⚠️ The loopback hop is unauthenticated.<br/>Anything that executes in the pod —<br/>a compromised app, a debug shell,<br/>a malicious library — can bypass the<br/>sidecar's outbound policy and can talk<br/>directly to the app port, arriving with<br/>no peer identity at all."]
    POD2 -.-> NOTE
```

The division of labour that follows:

| Concern | Sidecar / mesh | Application |
|---|---|---|
| TLS termination and certificate rotation | **Yes** — this is the whole reason it exists | No |
| Verifying the peer's certificate chain and SPIFFE name | **Yes** | No (it cannot — it never sees the cert) |
| Peer authorization ("may `orders` call `POST /charge`") | **Yes** — coarse, uniform, declarative | Optionally, as defense in depth |
| Verifying the internal JWT's signature, `iss`, `aud`, `exp` | Possible, and frequently done at the mesh layer | **Yes** — the application must not assume the mesh did it |
| Authorizing the end-user Principal | No — it has no domain knowledge | **Yes** |
| Resource ownership and tenancy | No | **Yes**, after the resource loads |

The row that causes real incidents is the JWT verification row. A mesh *can* validate a JWT and reject unauthenticated requests, and when it is configured to do so the application is tempted to read the resulting header without checking anything. That is fine right up until the moment a request reaches the app port without traversing the sidecar — a same-pod process, a `kubectl port-forward`, a misconfigured `PeerAuthentication` in permissive mode, or a service exposed by a second route. The rule that survives all of those: **the application verifies the assertion it authorizes on, regardless of what the infrastructure claims to have already done.** Verification is cheap (a signature check against a cached JWKS), and the alternative is an Enforcement Point that can be routed around.

Sidecarless (ambient) deployments move mTLS termination into a per-node proxy, which changes the deployment shape and none of the reasoning above: the peer identity is still established by certificate, the application still cannot see the certificate, and the application still verifies the identity assertion it authorizes on.

### The internal token issuer

The second mechanism is an internal issuer minting short-lived Tokens that carry the end-user Principal. Its architecture is small and its parameters are the interesting part:

| Parameter | Value | Why |
|---|---|---|
| Signing key custody | Non-exportable in KMS or HSM | Possession of this key mints a valid Principal for *any* Identity, accepted by every service that trusts the issuer — the widest blast radius in the architecture ([Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md)) |
| Algorithm | Asymmetric (`ES256`/`RS256`), pinned at every verifier | A shared secret (`HS256`) makes every verifier a minter. Reading `alg` from the header is the algorithm-confusion defect |
| `aud` | One audience per callee, re-minted at each hop | An omni-audience internal Token turns any single compromised service into every service |
| `exp` | 30–60 seconds | It is the residual window after a Session is revoked ([Session](../../part-2-domain-model/07-session/README.md)), and it is short enough that a denylist is unnecessary on the internal path |
| Key distribution | JWKS over HTTP, cached by every verifier, `kid`-selected | Makes rotation an overlap rather than a cutover, and keeps verification free of a per-request issuer dependency |
| Claims | `sub`, `tenant`, `roles`, `scope`, `amr`, `auth_time`, `sid`, `jti`, `pv` | Everything a downstream Policy might condition on, and nothing expanded — [Token](../../part-2-domain-model/08-token/README.md) argues size is paid on every hop |

**Forwarding versus re-minting** is the decision with the largest security delta. Forwarding one Token onward is one fewer network call per hop and means every service holding it can call every service that accepts it. Re-minting per callee costs an issuance call and means a Token stolen from the order service is useless against payments. The position from [Token](../../part-2-domain-model/08-token/README.md) holds at architecture scale: re-mint, and where the latency is genuinely unacceptable, narrow the audience *list* to the actual call path rather than falling back to `aud: internal`. Propagation mechanics, including the OAuth2 token-exchange grant that formalizes it, are [Part IV, Chapter 1](../../part-4-distributed-systems/01-token-propagation-across-services/README.md).

### Why both layers, stated as a matrix

The four combinations, with what each actually permits:

| | **No workload identity** | **mTLS workload identity** |
|---|---|---|
| **No propagated user Principal** | Perimeter trust. Anything on the network calls anything as anyone. | Peer authorization works. Every internal action is attributed to a *service*, so no action is attributable to a person, and the callee must authorize using the caller's authority — the confused deputy by construction. |
| **Propagated user Principal** | The user's identity is asserted over a channel where any party can assert it. A forged `X-User-Id`, or a JWT relayed by a service that had no right to it, is indistinguishable from the real thing. | **Correct.** The certificate answers *which workload*, the Token answers *on whose behalf*, and the callee authorizes both. |

The bottom-left cell is the one that looks safest and is not: teams that propagate a signed JWT but skip mTLS often believe the signature is sufficient. It proves the issuer minted the Token; it does not prove the party presenting it is entitled to. A compromised low-privilege service that captured a Token in a log, or an SSRF hop that can reach the callee, presents a genuinely valid Token. Sender-constrained Tokens (mTLS-bound per RFC 8705, or DPoP per RFC 9449) close exactly this gap by binding the Token to the presenter's key, which is why they are worth deploying on high-value internal hops.

### The trusted subsystem pattern, and its risk

**Trusted subsystem** names an architecture where a downstream component trusts an upstream one to have already done the authorization, and acts using *its own* authority rather than the caller's. A reporting service with broad read credentials, a batch runner, an export service, a webhook dispatcher, an admin API fronted by a low-privilege UI — all trusted subsystems.

It is not automatically wrong. It is the only workable design in three situations:

- **The downstream system has no concept of the end user** — a database, a message broker, an object store. The service's own Credential is the only thing it can present.
- **The operation is genuinely the system's, not a user's** — a nightly reconciliation job, a scheduled export, a retry from a queue where the originating request is long gone.
- **The privilege genuinely belongs to the subsystem** — an encryption service that must access key material no user should ever hold.

The risk is that the *first* case is used as an excuse for a request path that started with a user. When it does, the result is the confused deputy from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md): the deputy is not compromised, it is obedient, and it performs a privileged action for an under-privileged requester because nobody checked the requester's entitlement.

```mermaid
sequenceDiagram
    autonumber
    participant U as Low-privilege user (browser)
    participant GW as Gateway
    participant RS as Report service<br/>(broad DB credentials — a trusted subsystem)
    participant DB as Data store

    Note over U,GW: ── public internet ──
    U->>GW: POST /reports {query: all_invoices, tenant: globex}
    GW->>RS: mTLS + internal JWT {sub: u_9001, tenant: acme, roles: [viewer]}
    rect rgb(255, 235, 235)
        Note over RS: ❌ Broken: authenticates the caller ✓,<br/>never checks whether u_9001 is entitled to tenant globex.<br/>Runs the query with its OWN broad credential.
        RS->>DB: SELECT ... WHERE tenant = 'globex'
        DB-->>RS: every invoice for globex
        RS-->>U: 200 — the deputy's Privilege, not the caller's
    end
    rect rgb(235, 245, 235)
        Note over RS: ✅ Correct: the propagated Principal is the subject of<br/>the decision. tenant in the request must equal<br/>principal.tenant, and report:read must be held.
        RS->>RS: decide(principal, report:read, {tenant: globex})
        Note over RS: Deny — reason tenant_mismatch, audited
        RS-->>U: 403
    end
```

The three architectural controls that keep a trusted subsystem honest:

1. **The propagated Principal is the subject of the decision, always** — never the subsystem's own identity, except for operations that genuinely originate with the subsystem.
2. **Every caller-supplied parameter that selects a scope is treated as untrusted** — `tenant`, `account_id`, `query`, `path`, `url`. A trusted subsystem that accepts a caller-supplied *destination* is also an SSRF pivot.
3. **The subsystem's own Credential is narrowed as far as the platform allows** — per-tenant credentials where possible, structural tenant scoping in the data-access layer where not, so that omitting the predicate fails closed rather than returning everything. This is [Part IV, Chapter 7](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md).

## Architecture / Flow

### The mesh, end to end

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        BR["Browser"]
    end
    subgraph EDGE["🛡️ EDGE / DMZ"]
        IGW["Ingress gateway<br/>terminates public TLS,<br/>strips inbound identity headers,<br/>resolves the Session,<br/>obtains the first internal Token"]
    end
    subgraph MESH["🏢 INTERNAL NETWORK — service mesh, mTLS between every pair"]
        subgraph P1["Pod: order-service"]
            SC1["sidecar"]
            AP1["app"]
        end
        subgraph P2["Pod: payment-service"]
            SC2["sidecar"]
            AP2["app"]
        end
        subgraph P3["Pod: ledger-service"]
            SC3["sidecar"]
            AP3["app"]
        end
        ISS["Internal token issuer<br/>mints aud-scoped JWTs, exp 60s,<br/>signs via KMS"]
        JWKS["JWKS endpoint<br/>cached by every verifier, kid-selected"]
        CA["Mesh CA / SPIRE server<br/>issues ~1h SVIDs, rotates automatically"]
        POL["Mesh policy store<br/>peer authorization rules:<br/>which SPIFFE ID may call which route"]
        AUD[("Audit store")]
    end

    BR -->|"Cookie: __Host-sid=opaque"| IGW
    IGW -->|"mint aud: orders-api"| ISS
    IGW ==>|"mTLS + Bearer JWT (aud: orders-api)"| SC1
    SC1 --> AP1
    AP1 -->|"re-mint aud: payments-api"| ISS
    AP1 --> SC1
    SC1 ==>|"mTLS + Bearer JWT (aud: payments-api)"| SC2
    SC2 --> AP2
    AP2 -->|"re-mint aud: ledger-api"| ISS
    AP2 --> SC2
    SC2 ==>|"mTLS + Bearer JWT (aud: ledger-api)"| SC3
    SC3 --> AP3
    CA -.->|"SVID + trust bundle, rotated hourly"| SC1
    CA -.->|SVID| SC2
    CA -.->|SVID| SC3
    POL -.->|"peer authorization rules"| SC2
    POL -.->|"peer authorization rules"| SC3
    JWKS -.->|"public keys, cached"| AP1
    JWKS -.->|public keys| AP2
    JWKS -.->|public keys| AP3
    AP2 -.->|"decision + reason + BOTH identities"| AUD
    AP3 -.->|"decision + reason + BOTH identities"| AUD
```

Four things to read off this diagram:

**Every pair of pods is a Trust Boundary, not just the edge.** There are as many mTLS handshakes as there are call edges, and each callee independently verifies both layers. Nothing is trusted because it is inside `MESH`.

**The audience changes at every hop.** Three hops, three audiences, three minting calls. A Token captured between `order-service` and `payment-service` cannot be used against `ledger-service`.

**The JWKS is cached at every app, and the CA distributes a trust bundle to every sidecar.** Neither the issuer nor the CA is in the per-request path. That is what keeps internal authentication from making the issuer an availability-critical dependency of all traffic — the failure mode [Chapter 10](../10-scaling-authn-authz-services/README.md) treats.

**Audit records both identities.** `payment-service` writes "caller `spiffe://prod/ns/orders/sa/order-svc`, on behalf of `u_5512`, decision permit, reason X." Either one alone answers the wrong question.

### One internal call, both layers verified

```mermaid
sequenceDiagram
    autonumber
    participant OA as order-service app
    participant OS as order sidecar
    participant PS as payment sidecar
    participant PA as payment-service app
    participant ISS as Internal token issuer
    participant PDP as PDP
    participant AUD as Audit store

    Note over OA: holds an internal JWT with aud: orders-api,<br/>and the end-user Principal it carries
    OA->>ISS: exchange: mint Token for aud=payments-api,<br/>same sub, Scope narrowed to what payments needs
    Note over ISS: Guard: caller workload permitted to request this audience,<br/>requested Scope ⊆ the Principal's privilege
    ISS-->>OA: JWT {sub: u_5512, tenant: acme, roles, amr,<br/>aud: payments-api, exp: +60s, jti, pv: 7}
    OA->>OS: plaintext over loopback (no auth on this hop)

    Note over OS,PS: ── internal network — Trust Boundary between these two pods ──
    OS->>PS: TLS 1.3 ClientHello + client cert<br/>(SAN: spiffe://prod/ns/orders/sa/order-svc)
    PS-->>OS: ServerHello + server cert<br/>(SAN: spiffe://prod/ns/payments/sa/payment-svc)
    Note over OS: the CALLER verifies the callee too —<br/>this is what defeats a rogue endpoint answering the service name
    Note over PS: verify chain to mesh CA, check SAN against<br/>the peer authorization rule for POST /charge
    alt peer not permitted
        PS--xOS: RST — connection refused at the mesh layer,<br/>the app never sees the request
    end
    OS->>PS: POST /charge + Authorization: Bearer <jwt aud=payments-api>
    PS->>PA: forward + X-Forwarded-Client-Cert (verified peer identity)
    Note over PA: verify the JWT ITSELF — pinned alg, cached JWKS by kid,<br/>iss, aud=payments-api, exp on the local clock, pv current.<br/>Do not assume the sidecar did it: a same-pod process<br/>or a port-forward arrives without one.
    PA->>PDP: decide(caller=order-svc, action=charge:create)
    PDP-->>PA: Permit — peer-level capability
    PA->>PDP: decide(principal=u_5512, action=invoice:refund,<br/>resource=invoice 9f2, attributes={refund_limit})
    PDP-->>PA: Permit (reason: within_limit_settled_not_creator)
    PA->>AUD: caller SPIFFE ID + end-user Principal +<br/>decision + reason + jti
    PA-->>PS: 200
    PS-->>OS: 200 (mTLS)
```

The two `decide` calls are the architectural point. The first is about the *workload* and could plausibly have been enforced entirely in the sidecar. The second is about the *human*, needs domain data, and could only ever happen in the application. Both are authorization; neither is redundant with the other; and the second one is the one that makes the refund attributable to Priya rather than to `order-service`.

## Code

The callee's two checks, because the shape of the pairing is faster to read than to describe.

```java
package com.handbook.authzrbac.internal;

// Called once per inbound internal request, before any handler runs.
Decision authorizeInboundCall(PeerIdentity peer, String bearerToken, String operation) {
    // Layer 1 — which workload. The peer identity comes from the verified certificate,
    // never from a header the caller could have set itself.
    if (!peerPolicy.mayInvoke(peer.spiffeId(), operation)) {
        return new Decision.Deny("peer_not_permitted", List.of("peer-policy"));
    }

    // Layer 2 — on whose behalf. Verified here even if the mesh claims to have done it,
    // because a same-pod process or a port-forward bypasses the mesh entirely.
    Principal principal = internalTokenVerifier.verify(
            bearerToken,
            /* expectedIssuer */ INTERNAL_ISSUER,
            /* expectedAudience */ MY_AUDIENCE);   // pinned alg + kid from cached JWKS

    // Authentication is complete. Nothing is permitted yet — the resource-level
    // decision happens in the handler, after the resource is loaded.
    return pdp.decide(principal, operation, Optional.empty());
}
// ...
```

Three deliberate details. `peer` is derived from the certificate and is not a parameter a caller controls. `expectedAudience` is this service's own audience, so a Token minted for another callee is rejected here rather than accepted and puzzled over later. And the function returns after the *capability* decision, explicitly leaving the resource-level decision to the handler — the two-call shape from [Policy](../../part-2-domain-model/06-policy/README.md).

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Basis of internal trust | Network perimeter / shared secret per service / mTLS workload identity | mTLS workload identity. A shared secret is an API key with extra steps: it lands in CI logs, is never rotated, and is usually identical across environments. The perimeter is defense in depth and not an authentication mechanism. |
| Who carries the end-user identity | Nothing (each service re-derives) / unsigned headers / signed audience-scoped Token | Signed Token. Unsigned headers are forgeable by anything that reaches the callee, and re-deriving requires every service to depend on the Session store. |
| Both layers or one | mTLS only / JWT only / both | Both. mTLS alone loses attribution and forces the callee to authorize with the caller's authority. JWT alone accepts a valid Token from any party that obtained it. |
| Token audience | One internal audience / re-mint per callee / narrowed audience list | Re-mint per callee. Where per-hop minting latency is genuinely unacceptable, a narrowed audience list covering the actual call path — never `aud: internal`. |
| JWT verification location | Mesh only / application only / both | Application always, mesh additionally. The mesh check is uniform and declarative and can be bypassed by anything that reaches the app port. |
| Certificate lifetime | Days with CRL/OCSP / ~1 hour with automatic rotation | ~1 hour, rotated automatically. Short lifetime *is* the revocation mechanism, which is why revocation lists are effectively absent from meshes. |
| Internal signing key | On-host key file / KMS or HSM, non-exportable | KMS/HSM. This key mints any Principal for every service that trusts the issuer — the widest blast radius in the architecture, and the least detectable compromise, because the Tokens are genuinely valid. |
| Service accounts | One per environment, shared / one identity per workload | One per workload. A shared account's effective Privilege is the union of every consumer's needs and no action is attributable to a specific workload. |
| Internal endpoints exempt from auth | Health checks, metrics, admin, debug / no exemptions | No exemptions. Each exemption is full capability one network hop away, and SSRF is the mechanism that makes that hop reachable from the internet. |
| Sender-constrained internal Tokens | Bearer everywhere / mTLS-bound or DPoP on high-value hops | Sender-constrained on high-value hops. It removes the property that mere possession suffices, which is the root of the whole replay class. |
| Trusted subsystem acting on its own authority | Wherever convenient / only where the operation genuinely originates with it | Only where it genuinely originates with it. Otherwise the propagated Principal is the subject of the decision, or the subsystem is a standing escalation path. |

## Interview Angle

- "How do you secure service-to-service calls?" — "they are in a VPC" is the answer the question is hunting for. The complete answer is two layers with two questions: mTLS workload identity for *which workload*, a signed audience-scoped Token for *on whose behalf*, plus an authorization check at the callee for both.
- The bootstrap question is a strong differentiator: "how does a fresh pod get its first credential?" Naming node attestation against a cloud-signed instance identity document, then workload attestation over a local socket against platform-observable facts, shows the chain has been thought through rather than assumed.
- Expect "the mesh already validates the JWT, why check it again in the app?" Because a same-pod process, a port-forward, a permissive-mode misconfiguration, or a second route reaches the app port without the sidecar. Enforcement placed on a path can be routed around.
- Volunteering that certificate *lifetime* is the revocation mechanism inside a mesh — and that this is why CRL and OCSP are essentially absent there — is a detail that reliably reads as operational experience.
- The confused deputy is the highest-value thing to be able to explain here, because it is invisible in a review of any single service: each service behaves correctly and the composition is the flaw. The fix is naming the propagated Principal as the subject of the decision.
- "What happens if your internal signing key leaks?" should lead directly to: any Principal, including admins, accepted everywhere that trusts the issuer — therefore KMS custody, rotation with overlapping keys, per-audience narrowing, and 60-second lifetimes.
- A weak answer treats the internal JWT as an authorization decision because it contains roles. It is a set of claims that a Policy at the callee must still evaluate, and the resource-level half of that evaluation happens after the resource loads.

## Key Takeaways

- Network position fails as a Credential on all four axes — unrotatable, unrevocable, universally held, unattributable — so an internal architecture needs two mechanisms answering two questions instead.
- mTLS with short-lived workload identity answers *which workload is calling*. A short-lived, internally-signed, audience-scoped Token answers *on whose behalf*. Neither substitutes for the other, and a design with only one has a named, predictable failure.
- Workload identity is bootstrapped by attestation, not by secrets: the node proves itself with a cloud-provider-signed identity document, the workload proves itself over a local socket against platform-observable facts, and the resulting certificate lives about an hour.
- Certificate lifetime is the revocation mechanism inside a mesh, which is why revocation lists are effectively absent there.
- The application cannot see the peer certificate, so the mesh owns transport identity and peer authorization while the application owns JWT verification, end-user authorization, and resource-level checks. The application verifies the assertion it authorizes on even when the mesh claims to have done so, because the loopback hop and alternate routes bypass the sidecar.
- Re-mint the internal Token with a new audience at every hop. One omni-audience Token converts any single compromised service into every service.
- A valid signature does not prove the presenter is entitled to present it. Sender-constrained Tokens (mTLS-bound, DPoP) close that gap on high-value internal hops.
- The trusted subsystem pattern is legitimate when the downstream system has no concept of the end user, or when the operation genuinely originates with the subsystem. Used anywhere else it is the confused deputy, and the fix is to make the propagated Principal the subject of the decision.
- Audit must record both identities — the calling workload and the propagated end-user Principal — or the record answers no question anyone will ask.
- Next: [Service-to-External-Service Auth Architecture](../04-service-to-external-service-auth-architecture/README.md) — the same rigour applied where the far side is not ours and its authorization model is not negotiable.
