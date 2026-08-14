# Proxy Pattern for Gateways

> An API gateway and a service mesh sidecar are the same structural thing: a stand-in that presents the target's interface, intercepts the call to authenticate and coarsely authorize it, and forwards. The caller need not know it is there. The target must never assume nothing else can be.

**Depends on:** [API Gateway and BFF Patterns](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md), [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md), [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md)
**Used by:** [Observer Pattern for Audit Events](../10-observer-pattern-for-audit-events/README.md), [Part VI — Microservices mTLS + JWT Mesh](../../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md), [Part VI — Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md), [Part VII — Common Mistakes](../../part-7-interview-guide/02-common-mistakes/README.md)
**Trust relationship:** service-to-service and UI-to-service, which is where proxies live. A mesh sidecar is the internal case — it terminates mTLS and enforces peer authorization between two internally-owned workloads. An edge gateway is the UI-to-service case — it authenticates a human's carrier and applies coarse route policy before anything internal is touched. Outbound proxies also serve service-to-external-service calls by holding the API key or signing the request so no application process needs the secret, which is a genuine instance of the same pattern and is noted at the end.

## Core Idea

[API Gateway and BFF Patterns](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md) established what belongs at the edge and what cannot. [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md) established that ten thousand workloads hold certificates that expire hourly, and that the interesting engineering is the rotation machinery rather than the handshake. The pain those two chapters leave sitting on the table is the one the proxy pattern answers: **without a stand-in, every application process must implement Credential verification, certificate rotation, trust-bundle refresh, and route policy itself — in nine languages, drifting apart on exactly the checks that matter.**

A proxy is the structural description of the fix. It **presents the target's interface**, so callers address the target and are unaware of the interception. It **holds what the target should not** — the private key, the trust bundle, the JWKS cache. And it **performs [Authentication](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md) and coarse [Authorization](../../part-2-domain-model/06-policy/README.md) before forwarding**, so the target receives requests that have already crossed one verified boundary.

The pattern's discipline is a single asymmetry, and it is where most real deployments go wrong: **transparency is for the caller, never for the target.** A target that treats the proxy's added headers as trustworthy because "we are behind the gateway" has made every path that reaches it directly into an impersonation of the gateway.

## Concept

### What makes it a proxy rather than a middlebox

Three properties, all load-bearing:

**Interface identity.** The proxy accepts what the target accepts and speaks what the target speaks. That is what allows it to be inserted, removed, or replaced without changing callers — and what allows the same application to run behind a sidecar in production and against nothing in a local test.

**Interception before delegation.** Every call passes through the proxy's checks before reaching the target. This is the [PEP](../02-pep-pdp-pip-pap-pattern/README.md) role at a topological rather than a code level: the enforcement is placed on the *network path* instead of inside the process.

**Isolation of what the target must not hold.** This is the most valuable property and the least discussed. The sidecar holds the workload's private key; the application process never reads it, never rotates it, and cannot leak it through a log or a heap dump. [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md)'s hourly rotation becomes an operation on one component that the application is entirely unaware of.

### The four instances of one pattern

| Instance | Stands in for | Intercepts to | Also holds |
|---|---|---|---|
| **Edge API gateway** | Every internal service, behind one hostname | Strip inbound identity headers, resolve Session or validate Token → [Principal](../../part-2-domain-model/02-principal/README.md), apply deny-by-default route policy, rate limit | JWKS cache, session store access, TLS certificates |
| **Mesh sidecar (inbound)** | The local application process | Terminate mTLS, verify the peer certificate against the trust bundle, apply peer authorization policy | The workload private key, the trust bundle |
| **Mesh sidecar (outbound)** | The remote service, from the app's point of view | Originate mTLS, present this workload's identity, enforce egress policy | The same key, and the set of permitted destinations |
| **Outbound egress proxy** | An external third-party API | Attach the API key or compute the HMAC signature over the request | The external Credential, which no application process needs |

The last row is the one teams under-use. Putting a partner's API key in an egress proxy rather than in every service's configuration means the secret has one holder, one rotation procedure, and one audit trail — and an application compromise does not immediately yield the third-party Credential.

The BFF from [API Gateway and BFF Patterns](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md) is deliberately **not** in this table. A BFF aggregates, reshapes responses, and holds the browser's Token so the browser does not — it does not present the target's interface, so it is a distinct component rather than an instance of this pattern.

### Transparency, and its one deliberate exception

```mermaid
flowchart TB
    subgraph GOOD["✅ Transparent to the caller"]
        C1["Caller addresses billing-service<br/>by its normal name"]
        P1["Proxy intercepts:<br/>verifies peer identity ·<br/>applies route policy"]
        T1["Target receives a request<br/>that looks ordinary"]
        C1 --> P1 --> T1
    end
    subgraph BAD["❌ Transparent to the target — the defect"]
        T2["Target reads X-Principal-Id and TRUSTS it<br/>because 'we are behind the sidecar'"]
        B1["⚠️ Anything that reaches the target directly<br/>is now the gateway: a debug route, a legacy<br/>load balancer, an SSRF hop, a pod-IP call,<br/>a colocated compromised container"]
        T2 --> B1
    end
    subgraph FIX["✅ The correct target behaviour"]
        T3["Target requires a SIGNED assertion from the proxy<br/>and verifies it — the identity header is data<br/>until its signature checks out"]
        T4["Target binds its listener to LOOPBACK only,<br/>so the sidecar is the only reachable path<br/>into the process"]
        T5["Target still performs its own resource-level<br/>decision, because the proxy never saw the resource"]
    end
    BAD --> FIX
```

The three lines in the fix box are the chapter's operational content, and the second one is the sharpest because it is a one-line configuration mistake with a total consequence: **an application that binds `0.0.0.0` instead of `127.0.0.1` has published a bypass of its own sidecar.** Everything the mesh was configured to enforce — peer identity, route policy, mTLS — becomes optional for any caller that can reach the pod address. This is the bypass arrow from [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), reduced to a listener address.

The first line is the [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) rule applied to the proxy-to-target hop: a claim crossing a boundary must be independently verifiable by its receiver. A plain `X-User-Id` header is not verifiable. A short-lived assertion signed by the proxy is, and the target verifies it with the same machinery it uses for any other Token.

### What a proxy can and cannot decide

This is the [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) visibility table, restated as a property of proxies specifically, because a proxy's blindness is structural rather than incidental:

| Can decide | Cannot decide |
|---|---|
| Is a Credential present, well-formed, and valid (signature, `iss`, `aud`, `exp`) | Whether the Principal owns the resource the request names |
| Which peer workload is calling, cryptographically | Whether the amount is within a limit |
| Whether this route is declared at all — deny-by-default routing | Whether the resource is in a permitted state |
| Coarse gates: required Role, Scope, `amr` for a route prefix | Which of a list endpoint's rows the caller may see |
| Rate limits and request budgets | Whether the specific record belongs to the caller's tenant |

The line is the same one everywhere in this book: **the proxy never sees the resource.** It has an identifier in a path segment, and an identifier is not ownership. A gateway rule matching `/invoices/{id}` cannot know who owns invoice `9f2`, and configuring the gateway to fetch it in order to find out converts the proxy into a second data-access layer with a time-of-check-to-time-of-use gap.

The corollary is a position: **business rules must not be encoded at a proxy.** A gateway rule that claims "refunds over ₹50,000 require a controller" is a rule with no access to the amount, so it is enforced against whatever the request body happens to say — which is a lie that looks enforced and drifts from the real rule in the service.

### The proxy is itself a Principal, and must not become a deputy

A sidecar has its own workload Identity, its own certificate, and its own [Grants](../../part-2-domain-model/10-grant-and-delegation/README.md). Two consequences:

**It must not authorize downstream calls using its own identity.** The end user's Principal is propagated and the decision is evaluated against it, per [Token Propagation](../../part-4-distributed-systems/01-token-propagation-across-services/README.md). A proxy that drops the user's carrier and calls onward as itself is the confused deputy in its purest form — and a mesh makes this easy to do accidentally, because the mTLS identity is present and sufficient to get the connection accepted.

**Its own privilege is a blast radius.** A proxy that can reach every service, holds every workload's egress policy, and terminates every connection is one of the highest-value targets in the architecture. Its Grants are narrow, its configuration changes are audited, and its ability to *mint* identity assertions is the specific capability to guard: a compromised gateway that can sign Principal assertions can impersonate any user to any service.

### Failure behaviour: fail closed, and know what that costs

A proxy in the request path is an availability dependency, and the honest accounting is:

| Failure | Behaviour | Consequence |
|---|---|---|
| Sidecar crashed | The pod serves nothing (loopback-only binding means there is no other path) | Fail-closed by construction — the correct outcome, and it makes the sidecar's own reliability a hard dependency |
| Sidecar cannot refresh its certificate | Connections fail as the certificate expires, per [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md) | An hour-long fuse on a rotation outage, which is why rotation is a monitored control loop rather than a cron job |
| Gateway cannot reach the JWKS endpoint | Tokens signed with an unknown `kid` are rejected | Negative caching plus refresh-on-unknown-`kid` bounds it; a wholesale JWKS outage denies all traffic |
| Gateway cannot reach the PDP for route policy | Deny | Correct, and the reason it must be recorded as `Indeterminate` rather than as a permission denial |
| Trust bundle distribution stalls | New CA-signed peers are rejected | The half of rotation that is easy to forget, and it fails asymmetrically: old peers keep working while new ones cannot join |

The pattern's cost is stated plainly: inserting a proxy makes a *new* component's availability a precondition for every request. That is a good trade when it removes Credential handling from nine application codebases, and a bad one when the proxy exists only to add a header.

## Architecture / Flow

### mTLS termination at a sidecar, as the concrete instance

```mermaid
sequenceDiagram
    autonumber
    participant CA as Caller app (order-service)
    participant CS as Caller sidecar (outbound proxy)
    participant SS as Callee sidecar (inbound proxy)
    participant AP as Callee app (billing-service)
    participant PDP as PDP
    participant AUD as Audit store

    Note over CA,CS: ── inside one pod: loopback only ──
    CA->>CS: plain HTTP to billing-service/refunds<br/>+ Authorization: Bearer <end-user Token><br/>(the app holds NO key and knows of NO proxy)
    Note over CS,SS: ── internal network: the boundary the mesh protects ──
    CS->>SS: mTLS ClientHello + client cert<br/>SPIFFE ID spiffe://acme/ns/orders/sa/order-service
    SS-->>CS: server cert (verified against the trust bundle by CS)
    Note over SS: verifies: chain to a trusted CA · not expired ·<br/>SAN matches an expected identity · revocation by SHORT LIFETIME
    SS->>PDP: may order-service call POST /refunds on billing-service?
    PDP-->>SS: Permit (peer authorization — coarse, no resource)
    SS->>AUD: peer authorization decision (caller workload, route, result)
    Note over SS: forwards, and ADDS a signed assertion of the verified<br/>peer identity — a header, but a signed one
    SS->>AP: plain HTTP on loopback + Bearer <end-user Token><br/>+ X-Peer-Assertion (signed by the mesh)
    Note over AP: ⚠️ the app STILL verifies:<br/>· the end-user Token's signature, iss, aud, exp<br/>· the peer assertion's signature<br/>because a direct caller could have set the header
    AP->>PDP: decide(end-user Principal, refund:create, loaded resource)
    PDP-->>AP: Permit / Deny with reason
    AP->>AUD: authorization decision · end-user subject · calling workload
    AP-->>SS: 200
    SS-->>CS: 200 (mTLS)
    CS-->>CA: 200
    Note over CA,AP: Two identities travelled: the WORKLOAD (proved by certificate,<br/>verified at the sidecar) and the END USER (carried in the Token,<br/>verified by the app). The proxy answers 'which workload',<br/>never 'on whose behalf'.
```

The closing note is what keeps the sidecar from being mistaken for complete authorization. The mesh proves *which workload* is calling. It says nothing about *whose* action this is, and it cannot: the end-user Principal is in the carrier, and the decision that matters — against the loaded resource — happens in the application, which is the only participant that will ever see the resource.

### The topology, with both proxy roles and the bypass paths

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        BR["Browser / mobile"]
    end
    subgraph EDGE["🛡️ EDGE — protective proxy #1"]
        GW["API gateway<br/>· strips inbound identity headers FIRST<br/>· Session or Token → Principal<br/>· deny-by-default route policy<br/>· coarse role, scope, amr gates<br/>· mints a SIGNED Principal assertion"]
    end
    subgraph INT["🏢 INTERNAL NETWORK"]
        subgraph POD1["Pod: order-service"]
            SC1["sidecar<br/>holds the private key ·<br/>originates and terminates mTLS"]
            APP1["app — binds 127.0.0.1 only"]
        end
        subgraph POD2["Pod: billing-service"]
            SC2["sidecar<br/>verifies peer cert ·<br/>peer authorization policy"]
            APP2["app — binds 127.0.0.1 only<br/>· re-verifies the carrier<br/>· resource-level decision"]
        end
        EG["Egress proxy — protective proxy #2<br/>holds the third-party API key<br/>so no app process does"]
    end
    subgraph EXT["🌍 THIRD PARTY"]
        PP["Payment processor"]
    end
    BR --> GW --> SC1
    SC1 --> APP1
    APP1 --> SC1
    SC1 -->|mTLS| SC2 --> APP2
    APP1 --> EG --> PP
    B1["⚠️ bypass: direct pod IP, legacy load balancer,<br/>debug route, SSRF hop"]
    B2["⚠️ bypass defeated: app binds loopback,<br/>so the sidecar is the only path in"]
    B1 -.->|"would skip SC2 if the app<br/>listened on 0.0.0.0"| APP2
    B2 -.-> APP2
```

Two placements this argues for. The gateway **strips inbound identity headers before anything reads them**, because the header it will later add is indistinguishable from one an attacker sent. And the egress proxy is drawn as a peer of the ingress proxies, because the same pattern applied outbound is what keeps an external Credential out of every application process.

## Code

A proxy is mostly configuration, not application code. The two shapes worth writing down are the structural identity of interface, and the verification the target performs on the proxy's assertion.

```java
package com.handbook.authzrbac.proxy;

// Interface identity: the caller depends on this and cannot tell which implementation it holds.
public interface RefundApi {
    RefundResult create(RefundCommand command);
}

// Protective proxy: same interface, checks, then delegates. In production this shape is a
// network hop (sidecar or gateway) rather than a class — the structure is identical.
final class AuthorizingRefundProxy implements RefundApi {
    private final RefundApi target;
    private final PolicyDecisionPoint pdp;
    // ...
    public RefundResult create(RefundCommand command) {
        Principal caller = PrincipalContext.require();                     // no anonymous default
        Decision d = pdp.decide(coarseRequest(caller, "refund:create"));   // NO resource — the proxy has none
        if (!(d instanceof Decision.Permit)) throw new AuthorizationDeniedException(reasonOf(d));
        return target.create(command);                                     // the target still checks the resource
    }
}

// What the TARGET must do, and the line that is usually missing:
Principal fromProxy(HttpRequest r) {
    var assertion = r.header("X-Peer-Assertion").orElseThrow(MissingAssertion::new);
    return assertions.verify(assertion)        // signature, issuer = the mesh, aud = this service, exp seconds
                     .toPrincipal();           // an UNVERIFIED header is data, never an identity
}
// ...
```

Three things those lines fix. The proxy's decision request carries no resource, which encodes its structural blindness rather than leaving it to a comment. The target verifies the assertion's signature, audience, and expiry, so a header set by a direct caller is worthless. And `PrincipalContext.require()` throws instead of returning an anonymous Principal, because an anonymous default is how a protective proxy quietly permits unauthenticated traffic when the upstream stage is misconfigured.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Where Credential verification lives | In every application process / in a proxy | In a proxy, for uniformity across languages. Nine implementations drift on exactly the checks that matter, and only one of them will get the `aud` fix. |
| Private key custody | The application process / the sidecar | The sidecar. The app cannot leak, mishandle, or fail to rotate a key it never reads, and hourly rotation becomes invisible to it. |
| Target's trust in proxy headers | Trust because it is behind the proxy / verify a signed assertion | Verify. An unverified identity header makes every direct path into the target an impersonation of the proxy. |
| Application listener address | `0.0.0.0` for convenience / loopback only | Loopback. One character is the difference between a mesh that enforces policy and a mesh that suggests it. |
| Business rules at a proxy | Encode them centrally for uniformity / keep them in the service | In the service. A proxy has no resource and no amount, so a business rule there is enforced against the request body and drifts from the real rule. |
| Resource-level checks | The gateway can do it by fetching the resource / only the service can | Only the service. Fetching at the proxy creates a second data-access layer, a double read, and a time-of-check-to-time-of-use gap. |
| Proxy failure | Fail open to protect availability / fail closed | Fail closed, and accept that the proxy's own reliability is now a hard dependency. Loopback binding makes this automatic for sidecars. |
| Downstream identity | The proxy calls onward as itself / the end-user Principal is propagated | Propagate. A proxy calling onward as itself is the confused deputy, and a mesh makes it easy to do by accident because the workload identity alone gets the connection accepted. |
| Outbound third-party Credentials | Configured in each service / held by an egress proxy | Egress proxy. One holder, one rotation, one audit trail, and an application compromise does not hand over the partner's key. |
| Number of proxy hops | Add proxies freely for separation / each hop justified by what it isolates | Justified. Each hop adds latency, an availability dependency, and a place where the identity can be dropped. A proxy that only adds a header is not worth the hop. |
| Assertion lifetime | Long-lived internal service tokens / seconds-long, audience-bound assertions | Seconds and audience-bound. A captured assertion should be useless before it can be replayed, and bound to one service so it cannot walk the graph. |
| BFF classification | A kind of proxy / a distinct component | Distinct. It reshapes responses and holds the browser's Token rather than presenting the target's interface. |

## Interview Angle

- The framing that lands: a gateway and a sidecar are the same pattern at different depths, and the pattern's real value is custody — the proxy holds the key, the trust bundle, and the JWKS cache so nine application codebases do not.
- The single highest-signal sentence is the asymmetry: transparent to the caller, never trusted by the target. Followed by the concrete consequence — an unverified `X-User-Id` makes every direct path an impersonation of the gateway.
- Loopback binding is a small, checkable detail that shows operational experience. Binding `0.0.0.0` behind a sidecar is a self-inflicted bypass of the entire mesh policy.
- Expect "isn't the gateway enough?" The structural answer is that a proxy never sees the resource, so it cannot decide ownership, tenancy, amount, or state — and the identifier in the path is not ownership.
- Volunteering that the sidecar proves *which workload* while the carrier proves *on whose behalf*, and that both must be verified by the application, separates candidates who have run a mesh from those who have read the marketing.
- The egress-proxy instance is an underused answer to "where do you keep the payment processor's API key" — one holder, one rotation, one audit trail, and an app compromise does not yield the secret.
- A weak answer treats the proxy as a security boundary that makes downstream checks unnecessary. The follow-up is always "what reaches the target without going through it," and in a real system something always does.

## Key Takeaways

- A proxy presents the target's interface, intercepts to authenticate and coarsely authorize, and forwards. An API gateway, a mesh sidecar in both directions, and an egress proxy are four instances of one structure.
- Its most valuable property is custody: the private key, the trust bundle, the JWKS cache, and third-party Credentials live in the proxy, so hourly certificate rotation is invisible to the application and a secret has one holder.
- Transparency is for the caller only. The target verifies a signed, short-lived, audience-bound assertion from the proxy — an unverified identity header turns every direct path into an impersonation of the proxy.
- Bind the application listener to loopback. An application listening on all interfaces behind a sidecar has published a bypass of every policy the mesh enforces.
- A proxy never sees the resource, so ownership, tenancy, amount, and state are structurally beyond it. A path identifier is not ownership, and fetching the resource at the proxy creates a double read and a time-of-check-to-time-of-use gap.
- Business rules do not belong at a proxy. Without the resource, such a rule is enforced against the request body and drifts from the rule the service actually applies.
- The proxy is itself a Principal with its own Grants, and it must propagate the end user rather than calling onward as itself — a mesh makes the confused-deputy shortcut easy because the workload identity alone gets the connection accepted.
- Fail closed, and price it: inserting a proxy makes a new component's availability a precondition for every request. Certificate rotation, trust-bundle distribution, JWKS refresh, and PDP reachability are each a way for the proxy to deny everything.
- The mesh answers "which workload is calling." The carrier answers "on whose behalf." Both are verified, by different components, and neither substitutes for the resource-level decision in the application.
- Next: [Observer Pattern for Audit Events](../10-observer-pattern-for-audit-events/README.md) — recording what all of these Enforcement Points decided, without any of them knowing who is listening.
