# API Gateway and BFF Patterns

> The gateway is where coarse decisions become cheap and uniform. The Backend-for-Frontend is where a powerful Token stops being the browser's problem. Two components, two different jobs, routinely merged into one box labelled "auth."

**Depends on:** [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Layered AuthN/AuthZ Architecture](../01-layered-authn-authz-architecture/README.md), [UI-to-Service Auth Architecture](../02-ui-to-service-auth-architecture/README.md), [Session](../../part-2-domain-model/07-session/README.md), [Token](../../part-2-domain-model/08-token/README.md)
**Used by:** [Authorization Middleware and Enforcement Points](../09-authorization-middleware-and-enforcement-points/README.md), [Scaling AuthN/AuthZ Services](../10-scaling-authn-authz-services/README.md), [Part V — Proxy Pattern for Gateways](../../part-5-design-patterns/09-proxy-pattern-for-gateways/README.md), [Part V — Adapter Pattern for External IdPs](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md), [Part VI — Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md)
**Trust relationship:** UI-to-service primarily — both components exist because the client is untrusted. A note on service-to-service is included at the end: internal (east-west) gateways front service traffic in some architectures, and the reasoning about what may be enforced centrally changes when they do.

## Core Idea

An **API Gateway** is a centralized [Enforcement Point](../../part-1-foundations/07-trust-boundaries/README.md) at the edge. Its authorization mandate is narrow on purpose: it can decide things that depend only on the route and the [Principal](../../part-2-domain-model/02-principal/README.md), because that is all it has. Everything requiring the resource stays in the services.

A **Backend-for-Frontend** is a server-side component owned by one client application, whose auth purpose is a single sentence: **the browser should not hold a Token powerful enough to call the API directly.** The BFF holds the access and refresh Tokens server-side and gives the browser an opaque, `HttpOnly`, revocable Session reference whose only capability is "make requests through the BFF."

They are frequently deployed together and they are not the same component. The gateway is one shared piece of infrastructure enforcing uniform edge policy for every client. A BFF is one per client application, holding that client's Tokens and shaping that client's responses.

## Concept

### What belongs at the gateway, and what cannot

The dividing line is *what the component can see*. A gateway sees the request line, the headers, and the Principal it just established. It does not see the resource, because fetching the resource would make it the application.

| Concern | Gateway | Why |
|---|---|---|
| TLS termination, HSTS, cipher policy | **Yes** | One place to get right, one place to rotate certificates |
| Stripping inbound `X-User-*` / identity headers | **Yes** — and first, before anything reads them | If a client can set the header and the gateway forwards it, the boundary was bypassed by a header |
| Authentication: resolve the Session or validate the Token | **Yes** | One implementation instead of N. It is the layer-2 mandate from [Chapter 1](../01-layered-authn-authz-architecture/README.md) |
| Minting the internal, audience-scoped assertion | **Yes** | The topology changes here: opaque reference in, signed claims out |
| Coarse route-level authorization | **Yes** | Cheap, uniform, and catches route-exposure mistakes services cannot see |
| Rate limiting and quota | **Yes**, and separately configured for auth endpoints | Adjacent concern — see below |
| Request-shape validation, size limits, method allowlists | **Yes** | Reduces what reaches services at all |
| Resource ownership / tenancy checks | **No** | It does not have the resource |
| Amount limits, resource state, "not the creator" conditions | **No** | Same reason |
| Field-level filtering of responses by role | **No** | Requires domain knowledge of the payload; belongs to the service or the BFF |
| Business-rule authorization | **No** | It is not the application |

The row worth stating as an absolute: **a gateway that is the only Enforcement Point produces IDOR on every endpoint with an identifier in its path.** This is not a subtlety, it is arithmetic — the check that would have caught it reads `resource.tenant`, and the gateway has no resource.

### What "coarse" actually means

"Coarse authorization at the edge" is often left vague, which makes it sound like a weaker version of the real check. It is a *different* check with a different purpose. Three concrete kinds:

**Route-to-role gates.** `POST /admin/**` requires the `platform_admin` role; `POST /invoices/*/refund` requires `refund_approver`. These deny traffic that could never succeed, before it consumes internal capacity, and — more importantly — they catch the mistake where a new admin route is deployed and nobody remembers to protect it, because the gateway's default for an undeclared route is deny.

**Scope gates.** A [Token](../../part-2-domain-model/08-token/README.md) whose `scope` lacks `invoices:write` cannot reach any write route on invoices. This is enforceable at the edge because Scope is a claim on the carrier and needs no resource. It is *also* enforced at the service, because the gateway sees the route and the service sees the operation, and [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md) makes the resource server authoritative.

**Authentication-strength gates.** A route can require that `amr` includes a phishing-resistant factor and `auth_time` is recent. Enforcing at the edge means a step-up-required route cannot be reached at all without step-up, which is a strictly better experience than reaching the handler and failing there.

What makes all three legitimate: each is a function of `(route, Principal)` only. The moment a rule needs a resource attribute, it belongs downstream. The way this is stated as a design rule: **the gateway enforces the intersection of every possible request to that route** — the conditions that hold regardless of which resource is named.

```mermaid
flowchart TD
    R["A candidate authorization rule"]
    R --> Q1{"Does evaluating it require<br/>the resource — its tenant, owner,<br/>state, amount, or relationships?"}
    Q1 -->|Yes| SVC["→ Business logic.<br/>The gateway has no resource,<br/>and fetching one would make it<br/>the application."]
    Q1 -->|No| Q2{"Does it require knowing WHICH<br/>handler runs and what permission<br/>that operation declares?"}
    Q2 -->|Yes| MW["→ Service middleware.<br/>A route is a string — the gateway<br/>cannot see the resolved method."]
    Q2 -->|No| Q3{"Is it a function of<br/>(route, Principal) alone?"}
    Q3 -->|Yes| GW2["→ Gateway.<br/>route→role · scope · amr freshness ·<br/>peer identity. Cheap, uniform,<br/>and denies before internal<br/>capacity is consumed."]
    Q3 -->|No| REV["The rule is under-specified.<br/>Name the missing input first —<br/>it decides the layer."]
```

### Deny-by-default routing is the gateway's highest-value property

A gateway with an explicit route table where each route declares its required Principal properties, and where an *undeclared* route is refused, converts the most common authorization defect from silent to impossible-to-deploy. [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) names the missing permission check as accounting for a large share of real API breaches precisely because it is invisible in testing — the happy path works. Deny-by-default at the edge is one of two structural controls that surface it (the other is the same discipline in middleware, [Chapter 9](../09-authorization-middleware-and-enforcement-points/README.md)).

It has a cost worth naming: every genuinely public route must be declared public. Teams find that annoying for about a week and then find a route that was accidentally exposed.

### Rate limiting is adjacent, not part of authorization

These are conflated constantly, and separating them cleanly matters because they behave differently under every dimension that counts:

| | Authorization | Rate limiting |
|---|---|---|
| Question answered | May this Principal do this? | Has this *source* done too much, too fast? |
| Subject | An authenticated Principal | Often an unauthenticated source: IP, ASN, device, or a username being guessed |
| Input data | Policy, claims, resource attributes | Counters in a shared, fast, expiring store |
| Correct response | 403 (or 401 if unauthenticated) | 429 with `Retry-After` |
| Failure mode when wrong | Silent over-permission | Loud degradation for legitimate users |
| When it must work | Every request, always correct | Best-effort is often acceptable; approximate counting is fine |
| Where it belongs | Edge (coarse) + service (fine) | Edge, primarily |

The overlap that creates the confusion is that rate limiting is the *only* defense against attacks on the authentication endpoint itself. Credential stuffing and password spraying are not authorization failures — every individual request is a legitimately-formed login attempt — and no Policy can stop them. They are stopped by per-account limits with backoff, per-source limits, and global anomaly detection on aggregate failure rates, because per-account counters do not see spraying and per-source counters do not see a distributed attack ([Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)).

So: the gateway does both, with different configurations for `/login`, `/token`, `/mfa/verify`, and password reset than for ordinary API routes. But they are separate mechanisms with separate data stores and separate failure semantics, and a design that treats "rate limiting" as a checkbox next to "auth" has usually configured neither correctly.

### The gateway's own risks

Centralizing an Enforcement Point creates three risks that must be designed against rather than accepted:

**It can be bypassed.** Any second path into the services — direct pod addressing, a legacy load balancer, a debug route, a message-queue producer feeding the same pipeline, an SSRF hop — makes every gateway check optional. This is the boundary-erasure pattern from [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), and the mitigation is not "prevent all second paths" (nobody succeeds at that) but **enforcement at the receiving service in addition to the edge**, plus mesh policy that refuses unauthenticated peers.

**It is a high-value compromise.** The gateway holds TLS private keys, sees every request in plaintext, and holds or can request the ability to mint internal assertions. Its blast radius is the whole surface it fronts, so it gets the same treatment as the internal issuer: minted assertions signed by a KMS-held key rather than a local one, minimal privilege for its own workload identity, and a small, audited configuration surface.

**It becomes a coupling point.** A gateway that hardcodes one identity provider's token format, one claim naming convention, or one session mechanism makes adding a second IdP a gateway change. The structural answer is an adapter boundary inside the gateway, with each provider's quirks isolated behind one interface — [Part V, Chapter 7](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md), and the gateway-as-proxy shape in [Part V, Chapter 9](../../part-5-design-patterns/09-proxy-pattern-for-gateways/README.md).

### The BFF, developed

The BFF exists because of one fact established in [Chapter 2](../02-ui-to-service-auth-architecture/README.md): every place a browser can durably store a Token is readable by injected script, and the alternative — keeping it only in memory — costs a silent re-authentication on every page load. A server-side component sidesteps the dilemma entirely by not giving the browser a Token at all.

**What the BFF holds:**

| Held by the BFF, server-side | Held by the browser |
|---|---|
| Access Token (short-lived, scoped for downstream APIs) | An opaque session identifier in an `HttpOnly`, `Secure`, `SameSite`, host-only cookie |
| Refresh Token (long-lived, rotating, single-use) | A CSRF token, readable, echoed in a header |
| The mapping cookie → Token set | Nothing else. No JWT, no claims, no scopes |
| Its own session store, with revocation | — |

**What that buys, precisely:**

- **XSS cannot exfiltrate a durable Credential.** The worst an injected script achieves is issuing requests through the BFF from the victim's browser while the page is open — subject to the BFF's rate limits and anomaly detection, and stopped the moment the Session is revoked.
- **Revocation is a server-side delete again.** The browser's carrier is a Session, so [Session](../../part-2-domain-model/07-session/README.md)'s entire lifecycle — including a reachable `Revoked` state and "log out everywhere" as one statement — applies to a Token-based downstream architecture.
- **The browser's capability is narrowed to the BFF's surface.** The Token in the BFF may carry `invoices:read invoices:write payments:write`; what the browser can do is call the specific endpoints the BFF exposes. This is scope-down by construction: the BFF is a deliberately smaller API than the sum of its downstreams.
- **Token handling gets written once, on a server.** Refresh, rotation, reuse detection, clock skew, and JWKS caching are handled in one server-side component rather than in JavaScript across three client builds.

**What it costs, honestly:** a stateful component in the hot path that must scale with user traffic (not with backend traffic), a session store with the availability coupling that implies ([Chapter 8](../08-session-vs-token-architecture/README.md)), an extra network hop of latency, and one deployable per client application — because a BFF shared between the web app and the mobile app is not a BFF, it is a gateway with a session store, and it will accumulate the union of both clients' needs.

**One BFF per client application** is the rule that keeps the pattern useful. The web SPA's BFF and the mobile app's BFF have different session semantics (cookie versus keystore-held Token), different aggregation needs, and different release cadences. Merging them re-creates the general-purpose backend the pattern was meant to avoid.

**What a BFF is not:** it is not a place to put authorization decisions that belong to the services. It legitimately performs coarse checks (is this Session's Principal allowed to call this BFF endpoint at all) and legitimately filters response fields for its client, and it must not become the only place a permission is enforced — because the downstream API is still reachable by other callers, including the mobile app's BFF and internal services.

### Gateway and BFF together

| Function | Gateway | BFF |
|---|---|---|
| Instances | One shared edge for all clients | One per client application |
| Owns TLS termination for the public edge | Yes | Behind the gateway, or beside it |
| Holds Tokens on behalf of a client | No | **Yes** — this is its purpose |
| Holds session state | Usually not (it delegates to the AuthN service) | **Yes** — cookie → Token mapping |
| Authorization scope | Coarse, route-level, uniform across clients | Coarse, endpoint-level, specific to its client |
| Response shaping and aggregation | No | **Yes** — one client-shaped call fanning out to several services |
| Knows anything about the domain | No | A little, deliberately — it is owned by the client team |

The composition that works: the gateway fronts everything and does uniform edge concerns; the BFF sits behind it (or beside it, as its own routed backend) and owns the client's Token custody and response shape; the services own everything resource-level. Each is one team's responsibility and none is the only Enforcement Point.

### Note on service-to-service

Internal (east-west) gateways exist and the reasoning shifts in one specific way. An internal gateway can enforce peer-level policy uniformly — which service may call which route — which is the same job a mesh sidecar does declaratively, so deploying both means choosing which one is authoritative rather than layering them casually. What does *not* change is that an internal gateway still cannot see the resource, so the end-user-level and resource-level decisions still live in the callee. And an internal gateway that terminates mTLS centralizes the peer identity: services behind it can no longer distinguish their callers, which trades away exactly the property [Chapter 3](../03-service-to-service-auth-architecture/README.md) built. Sidecars are the better answer for east-west traffic for that reason.

## Architecture / Flow

### Gateway plus BFF plus downstream services

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET — untrusted clients"]
        SPA["Web SPA<br/>holds: __Host-bff_sid cookie only.<br/>No Token, ever."]
        MOB["Mobile app<br/>holds: Bearer access Token,<br/>refresh Token in OS keystore"]
        EXT["External API client<br/>holds: client-credentials Token"]
    end

    subgraph EDGE["🛡️ EDGE / DMZ"]
        GW["API Gateway — centralized Enforcement Point<br/>· TLS termination + HSTS<br/>· STRIPS all inbound X-User-* headers first<br/>· AuthN: resolve Session / validate Token<br/>· coarse AuthZ: route→role, scope, amr gates<br/>· deny-by-default routing: undeclared route = refuse<br/>· rate limiting (separate config for /login, /token)<br/>· mints internal assertion, aud per callee, exp 60s"]
        BFF["BFF for the web SPA<br/>· owns the browser Session (cookie → Token map)<br/>· holds access + refresh Tokens server-side<br/>· refreshes on the browser's behalf<br/>· CSRF verification co-located with session resolution<br/>· aggregates + shapes responses for THIS client"]
        BSS[("BFF session store<br/>opaque sid → Token set,<br/>revocable by one write")]
    end

    subgraph INT["🏢 INTERNAL NETWORK"]
        AS["AuthN service / authorization server<br/>Session store, Token minting (KMS-signed), JWKS"]
        INV["Invoice service<br/>Enforcement Point: capability,<br/>then tenancy + ownership after load"]
        PAY["Payment service<br/>Enforcement Point: capability, amount,<br/>state, amr freshness"]
        CUS["Customer service"]
        PDP["PDP"]
        AUD[("Audit store")]
    end

    SPA -->|"Cookie: __Host-bff_sid + X-CSRF-Token"| GW
    MOB -->|"Authorization: Bearer access-token"| GW
    EXT -->|"Authorization: Bearer client-credentials-token"| GW
    GW -->|"routed: SPA traffic only"| BFF
    BFF --> BSS
    BFF -->|"refresh on behalf of the browser<br/>(rotating, single-use)"| AS
    GW -->|"validate Token / resolve Session"| AS
    BFF -->|"Authorization: Bearer access-token<br/>— the browser never saw this"| INV
    BFF --> CUS
    GW -->|"internal JWT, aud: payments-api, exp 60s"| PAY
    GW -->|"internal JWT, aud: invoices-api"| INV
    INV --> PDP
    PAY --> PDP
    INV -.->|"decisions + reasons"| AUD
    PAY -.->|"decisions + reasons"| AUD
    GW -.->|"authn outcomes, rate-limit rejections"| AUD
```

Four placements this argues for:

**The gateway strips before it routes.** Header stripping is the first thing in the chain, ahead of authentication, because a middleware that reads `X-User-Id` before stripping happens has already been fooled.

**The BFF is behind the gateway, not in front of it.** The gateway's uniform concerns — TLS, rate limits, header hygiene — apply to SPA traffic too, and duplicating them in the BFF means two implementations that drift.

**The BFF's outbound Token never reaches the browser and never leaves the internal side.** The one artifact crossing to the browser is an opaque session identifier.

**Services enforce regardless of which path reached them.** The invoice service is called by both the BFF and the gateway, so its checks cannot assume anything about the caller's upstream. That is the property that keeps the gateway from being a single point of bypass.

### A BFF request, including a refresh, with boundaries drawn

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (SPA)
    participant GW as Gateway (edge)
    participant BFF as BFF (edge)
    participant BSS as BFF session store
    participant AS as Authorization server
    participant INV as Invoice service
    participant PDP as PDP

    Note over BR,GW: ── public internet ── browser holds ONLY an opaque cookie
    BR->>GW: GET /bff/invoices/9f2<br/>Cookie: __Host-bff_sid=7c1a + X-CSRF-Token: k92
    Note over GW: strip inbound X-User-* · rate limit · route declared → allowed
    GW->>BFF: forwarded (mTLS, gateway workload identity)
    BFF->>BSS: read session 7c1a
    BSS-->>BFF: {principal_ref, access_token (exp in 30s), refresh_token, csrf_secret}
    Note over BFF: CSRF token verified against the Session's secret,<br/>at the same point the Session is resolved
    alt access Token expired or near expiry
        Note over BFF,AS: ── internal ── the browser is not involved in this at all
        BFF->>AS: POST /token grant_type=refresh_token (single-use)
        Note over AS: rotate: old refresh Token marked used.<br/>Presentation of a superseded one revokes the family — the theft signal.<br/>Claims are RE-RESOLVED from current Grants here.
        AS-->>BFF: new access Token (exp 10m) + new refresh Token
        BFF->>BSS: update the session's Token set
    end
    Note over BFF,INV: ── internal network ──
    BFF->>INV: GET /invoices/9f2<br/>Authorization: Bearer <access_token> (mTLS peer identity: bff-web)
    Note over INV: verify signature/iss/aud/exp → Principal reconstructed.<br/>Nothing is permitted yet.
    INV->>PDP: decide(principal, invoice:read, resource=null)
    PDP-->>INV: Permit — capability exists
    INV->>INV: load invoice 9f2
    INV->>PDP: decide(principal, invoice:read, resource={tenant, owner})
    PDP-->>INV: Permit (reason: tenant_match_owner)
    INV-->>BFF: 200 full invoice payload
    Note over BFF: shape for THIS client: drop internal fields,<br/>aggregate the customer name from another service if needed
    BFF-->>GW: 200 client-shaped payload
    GW-->>BR: 200
```

Three things this sequence makes concrete. The refresh happens entirely server-side, so the browser never observes a Token, never implements rotation logic, and cannot leak a refresh Token — the whole point of the pattern. The BFF's session read is on the hot path, which is the cost being paid, and it is the same cost a plain Session architecture pays. And the invoice service performs both authorization calls exactly as it would for any other caller: the BFF's presence changes Token custody, not the enforcement model.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Authorization at the gateway | All of it / none of it / coarse only | Coarse only: route-to-role, scope, and `amr` gates — functions of `(route, Principal)`. Resource-level checks stay in services because the gateway has no resource. |
| Undeclared routes at the gateway | Pass through / refuse | Refuse. Deny-by-default routing converts the most common authorization defect from silent to undeployable, at the cost of declaring public routes explicitly. |
| Where the internal assertion is minted | At the gateway / at each service | At the gateway, signed with a KMS-held key, audience-scoped per callee, seconds of lifetime. One expensive fresh construction, many cheap verifications. |
| Gateway as the only Enforcement Point | Acceptable if the network is closed / never | Never. A second path always appears, and every check at the edge becomes optional the moment it does. Enforce at the receiving service as well. |
| Rate limiting placement | Inside the authorization layer / a separate edge concern | Separate mechanism, separate store, separate response code — co-located at the gateway with distinct configuration for authentication endpoints, which are the ones under credential-stuffing pressure. |
| SPA Token custody | Browser holds Tokens / BFF holds Tokens | BFF for first-party SPAs. It removes the XSS-exfiltration class and restores server-side revocation, at the cost of a stateful hop scaling with user traffic. |
| BFF granularity | One shared BFF for all clients / one per client application | One per client application. A shared BFF accumulates the union of every client's needs and becomes the general-purpose backend the pattern exists to avoid. |
| BFF placement relative to the gateway | In front / behind | Behind. The gateway's uniform concerns apply to SPA traffic too, and duplicating them produces two implementations that drift apart. |
| BFF as an authorization layer | Enforce there and trust it downstream / enforce there *and* downstream | Both, with downstream authoritative. The downstream API has other callers, so a permission enforced only in the BFF is not enforced. |
| Gateway coupling to an IdP | Configure the one provider directly / adapter boundary per provider | Adapter boundary. Otherwise adding a second identity provider is a gateway change, and enterprise deployments always eventually need a second one. |
| East-west traffic | Internal gateway / mesh sidecars | Sidecars. An internal gateway that terminates mTLS centralizes peer identity, so callees can no longer distinguish their callers — which discards the property peer authorization depends on. |

## Interview Angle

- "Where do you put the authorization check — gateway or service?" The expected answer is both, with the reason stated as capability: the gateway can evaluate anything that is a function of route and Principal, and nothing that needs the resource. Candidates who pick one location have not separated the two questions.
- Deny-by-default routing is a high-signal detail. Saying that an undeclared route is refused, and that this is what makes a forgotten permission check undeployable rather than merely unlikely, shows the failure mode is understood as silent.
- Volunteering that the gateway must strip inbound identity headers *before* anything reads them is a small detail that reliably distinguishes people who have built this.
- Expect "why do you need a BFF if you already have a gateway?" They solve different problems: the gateway enforces uniform edge policy for all clients, the BFF holds one client's Tokens so the browser does not have to. Naming Token custody as the BFF's purpose, rather than "aggregation," is the stronger answer.
- The BFF's costs should be volunteered, not conceded: a stateful component scaling with user traffic, a session store with availability coupling, an extra hop, and one deployable per client.
- Rate limiting versus authorization is worth separating explicitly — different subject (source versus Principal), different store (counters versus Policy), different response (429 versus 403), and rate limiting is the *only* defense against credential stuffing because every individual login attempt is well-formed.
- A weak answer treats the gateway as a security boundary that makes downstream checks unnecessary. The follow-up is always "what if something reaches the service without going through it," and the honest answer is that something eventually does.

## Key Takeaways

- The gateway is a centralized Enforcement Point whose authorization mandate is exactly what can be decided from `(route, Principal)`: route-to-role gates, scope gates, and authentication-strength gates. Anything needing the resource is downstream, because the gateway has no resource.
- A gateway that is the only Enforcement Point produces IDOR on every endpoint with an identifier in its path. Enforcement at the receiving service is what survives a bypass path, and a bypass path always appears.
- Deny-by-default routing — an undeclared route is refused — is the gateway's highest-value property, because it turns the silent missing-permission-check defect into a deployment failure.
- Header stripping happens first in the chain, ahead of authentication. Anything that reads a client-supplied identity header before stripping has already been fooled.
- Rate limiting is adjacent to authorization, not part of it: different subject, different data store, different response code, different correctness requirement. It is also the only defense against credential stuffing, which no Policy can stop.
- The gateway's own risks are bypass, compromise, and IdP coupling. The mitigations are downstream enforcement, KMS-held signing keys with minimal gateway privilege, and an adapter boundary per identity provider.
- A BFF exists so the browser does not hold a Token capable of calling the API. The browser gets an opaque `HttpOnly` session cookie; the BFF holds the access and refresh Tokens, refreshes on the browser's behalf, and restores server-side revocation.
- One BFF per client application. A shared BFF accumulates every client's needs and becomes the general-purpose backend the pattern was meant to avoid.
- The BFF changes Token custody, not the enforcement model: downstream services perform the same two authorization calls for BFF traffic as for any other caller, because they have other callers.
- Next: [SSO and Federation](../06-sso-and-federation/README.md) — what changes when the party that authenticates the human is a separate trust domain the organization does not run.
