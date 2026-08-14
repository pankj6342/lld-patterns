# Layered AuthN/AuthZ Architecture

> The generic shape every authentication- and authorization-aware system converges on: five layers, each authoritative for exactly one thing, and two checks that must never be merged into one.

**Depends on:** [Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Principal](../../part-2-domain-model/02-principal/README.md), [Policy](../../part-2-domain-model/06-policy/README.md)
**Used by:** [UI-to-Service Auth Architecture](../02-ui-to-service-auth-architecture/README.md), [Service-to-Service Auth Architecture](../03-service-to-service-auth-architecture/README.md), [Authorization Middleware and Enforcement Points](../09-authorization-middleware-and-enforcement-points/README.md), [Scaling AuthN/AuthZ Services](../10-scaling-authn-authz-services/README.md), [Part V — PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)
**Trust relationship:** all three. The layers below are the same for UI-to-service, service-to-service, and service-to-external-service traffic; what changes is which Credential arrives at the AuthN layer and which direction the request travels through the stack.

## Core Idea

Every system that authenticates and authorizes settles into five layers: an **edge** that terminates transport and normalizes untrusted input, an **AuthN layer** that turns a [Credential](../../part-2-domain-model/03-credential/README.md) into a [Principal](../../part-2-domain-model/02-principal/README.md), an **AuthZ layer** that evaluates a [Policy](../../part-2-domain-model/06-policy/README.md) against that Principal, an **application layer** that holds the resource-level checks nothing above it can make, and a **data layer** that stores the Identities, [Grants](../../part-2-domain-model/10-grant-and-delegation/README.md), Roles, and Sessions the layers above read.

The layering is not an organizational preference. It falls out of the causal chain in [ARCHITECTURE.md](../../ARCHITECTURE.md): each layer consumes the output of the one before it and cannot be evaluated earlier. The single most important structural property is that **"the Credential was valid" and "the action was permitted" remain two separate, sequentially-ordered checks**, with the Principal as the interface between them — even when one process performs both in the same function call.

## Concept

### The five layers, and what each one is authoritative for

The useful definition of a layer here is not "a deployment unit." It is **the one question this layer is the authority on**, such that no other layer may answer it and every other layer must accept its answer.

| Layer | Authoritative for | Reads | Produces | Must never |
|---|---|---|---|---|
| **Edge / gateway** | What the request *is* — transport, routing, normalization of untrusted headers | Raw bytes from an untrusted party | A normalized request with all forgeable identity headers stripped | Decide fine-grained permissions, or forward a claim it did not verify |
| **AuthN** | Who is calling | A Credential, plus the Credential store, Session store, or an issuer's public keys | A Principal, or a rejection (401) | Decide what the caller may do |
| **AuthZ (PDP)** | Whether an action is permitted | A Principal, an action, a resource reference, environment, and a Policy | Permit / Deny / NotApplicable / Indeterminate, with a reason | Authenticate anything, or fetch the resource itself |
| **Application / business logic** | What the resource *is* and whether this Principal stands in the right relationship to it | The loaded resource, plus the AuthZ layer's decisions | The effect, or a 403 | Skip the resource-level check because a coarse check passed upstream |
| **Data** | The durable truth about Identities, Credentials, Roles, Permissions, Grants, Sessions, and Audit | Nothing — it is the bottom | Rows | Be reachable by a path that bypasses the layers above it |

Two rows carry most of the chapter's weight.

The **AuthZ layer produces a decision, not an effect.** It is a pure function of its inputs ([Policy](../../part-2-domain-model/06-policy/README.md) argues determinism and side-effect-freedom as hard requirements). The place where the decision is *applied* is an Enforcement Point, and Enforcement Points live in the edge, the middleware, and the application layer — never inside the PDP. That separation is what makes the same decision computable at three different depths in the request path, which is the subject of [Chapter 9](../09-authorization-middleware-and-enforcement-points/README.md).

The **application layer is not optional and cannot be moved upward.** The gateway can ask "may a `support_agent` reach `POST /invoices/{id}/refund` at all?" It cannot ask "does invoice `9f2` belong to this Principal's tenant?", because it does not have invoice `9f2` and getting it would mean the gateway becoming the application. This is the structural reason edge-only enforcement is never sufficient, established in [Part I, Chapter 2](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md) and restated as a two-call evaluation shape in [Policy](../../part-2-domain-model/06-policy/README.md).

### Why AuthN and AuthZ are separate layers even when they are the same process

A very common deployment collapses AuthN and AuthZ into one library, one middleware chain, one service. That is frequently correct as *packaging* and never correct as *modelling*. Five independent reasons, each of which produces a real architectural consequence:

**They consume different inputs from different stores.** AuthN reads Credential digests, Session rows, or an issuer's JWKS. AuthZ reads the Role/Permission catalog, Grants, resource attributes, and Policy bundles. These are different datasets with different owners, different change cadences, and different consistency requirements — the Catalog/Instance/Carrier grouping from [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md). A component that reads both has two dependency sets, and its availability is the product of theirs.

**They have different cardinality per request.** Authentication happens **once** per request (or zero times, when a Token is verified from cache with no I/O). Authorization happens **once per action, and at least twice per request** on any endpoint that touches a specific resource: once for the capability before the resource is known, once for ownership and tenancy after it is loaded. A design that treats them as one step gets called once, which means the second authorization call does not exist — and the resource-level check is precisely the one that was missing.

**They fail differently and must produce different responses.** AuthN failure is 401: the caller is unknown, and a different Credential could help. AuthZ failure is 403: the caller is known and retrying will never help. Merging the layers produces the two symptomatic bugs from [Part I, Chapter 2](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md) — a 401 on a permission failure, sending clients into an unwinnable re-authentication loop, and a 403 on a missing Credential, hiding from the client that logging in would fix it.

**They scale differently.** Authentication is expensive and rare: an Argon2 verification is deliberately slow, a Session store read is a network hop, a JWKS fetch is cached for hours. Authorization is cheap and constant: a set-membership test against claims already on the Principal, executed on every request in the system. The performance profiles are opposite, which means they want different caches, different capacity models, and different latency budgets — the argument developed in [Chapter 10](../10-scaling-authn-authz-services/README.md).

**They change for different reasons, at different rates.** A new authentication method (passkeys, a new enterprise IdP, a new mTLS trust domain) changes the AuthN layer and must not touch a single Policy. A new Role, a new Permission, a tightened refund limit changes the AuthZ layer and must not touch login. Systems that merged them discover this when adding an IdP requires editing authorization code, or when a Policy change requires redeploying the login path.

The mechanical form of the separation is the [Principal](../../part-2-domain-model/02-principal/README.md): AuthN's only output, AuthZ's only view of the caller. Everything AuthN learned that a Policy might condition on — `amr`, `auth_time`, tenant, the delegation chain — is encoded there or permanently lost, because the AuthZ layer cannot look back and ask how authentication happened.

### The two checks are sequential, and the order is not reversible

```mermaid
flowchart LR
    subgraph C1["Check 1 — Authentication (once)"]
        A["Credential arrives:<br/>Session cookie · Bearer Token ·<br/>client certificate · HMAC signature"]
        A --> B["Verify: digest / signature with<br/>PINNED alg + key / cert chain,<br/>plus iss, aud, exp, nbf,<br/>revocation state"]
        B --> P["Principal<br/>{sub, type, tenant, roles,<br/>scopes, amr, auth_time, carrier}"]
    end
    subgraph C2["Check 2 — Authorization (once per action, ≥ twice per resource request)"]
        P --> D1["2a. Capability:<br/>may this Principal perform<br/>invoice:refund at all?"]
        D1 --> LOAD["resource loaded by the<br/>application layer"]
        LOAD --> D2["2b. This resource:<br/>tenant match · ownership ·<br/>amount · state · amr freshness"]
    end
    B -.->|"fails"| X1["401 Unauthorized<br/>'we do not know who you are'"]
    D1 -.->|"denies"| X2["403 Forbidden"]
    D2 -.->|"denies"| X3["403 Forbidden<br/>audited with reason"]
    D2 --> OK["effect performed,<br/>decision + reason audited"]
```

The claim this diagram makes precisely: **passing check 1 authorizes nothing.** A verified signature establishes that a Token was minted by the holder of a specific key, for a specific audience, within a specific window, and has not been revoked. That is a complete answer to "who is this" and a null answer to "may they do this." The layered architecture exists so that the null answer cannot be mistaken for a permit, because the permit has to come from a different layer that has not been consulted yet.

And check 2 cannot be hoisted above the resource load. `2b` reads `resource.tenant`, `resource.owner`, `resource.state`, and `resource.amount`. No layer above the application has those values. Any architecture diagram that shows all authorization happening at the gateway has either omitted `2b` or omitted the fact that its endpoints do not have per-resource semantics — and the former is by far the more common.

### Layer boundaries are not the same as Trust Boundaries

This is the distinction that decides where verification is re-performed, and it is easy to lose when a layered diagram is drawn as five neat stacked rectangles.

A **layer boundary** is a separation of responsibility. A **[Trust Boundary](../../part-1-foundations/07-trust-boundaries/README.md)** is a line across which a claim stops being believed. They coincide sometimes and diverge often:

| Boundary between | Layer boundary? | Trust Boundary? | Consequence |
|---|---|---|---|
| Untrusted client → edge | Yes | **Yes** | Everything from the client is untrusted input. Identity headers are stripped, not forwarded. |
| Edge → AuthN service | Yes | Yes, in both directions | The edge authenticates itself to the AuthN service (it is a workload calling a workload), and the AuthN service's answer is signed so the edge's downstream peers can verify it independently. |
| AuthN middleware → AuthZ check, same process | Yes | **No** | Same memory, same process. The Principal is passed as a value, no signature needed. This is the one place a claim legitimately crosses without re-verification. |
| Edge → business service, different pod | Yes | **Yes** | The internal assertion is a signed, audience-scoped Token, verified by the receiver. An unsigned `X-User-Id` header is never sufficient here. |
| Business service → PDP as a network call | Yes | Yes | The service authenticates to the PDP and the PDP's response is trusted only because the channel is mutually authenticated. |
| Business service → data layer | Yes | Yes | The service's database Credential is a Privilege the authorization model does not see — the implicit capability from [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md). |

The row worth dwelling on is the third. Inside one process, the AuthN → AuthZ handoff is a function argument, and demanding a cryptographic proof there would be theatre. The moment those two layers are separated into different processes, that same handoff becomes a boundary crossing and the Principal must travel as a signed assertion. **Which layers are co-deployed determines which layer boundaries are also Trust Boundaries** — which is why "co-deployed" and "same layer" are different statements, and why the modelling must stay separate even when the packaging does not.

### How the layering instantiates per trust relationship

Same five layers, different Credentials entering and different depths reached.

| | **UI-to-service** | **Service-to-service (internal)** | **Service-to-external-service** |
|---|---|---|---|
| Entry point into the stack | Edge gateway from the public internet | The callee's sidecar or middleware, from inside the perimeter | *Outbound* — the stack is traversed in reverse, and the external party runs its own five layers |
| AuthN layer input | Session cookie, or an OIDC-issued access Token | Peer certificate (workload identity) **plus** an internally-signed Token carrying the end-user Principal | Nothing inbound. Outbound, the organization's Credential is fetched from a secret manager |
| Principal produced | Human Principal with `amr`, `auth_time`, tenant | Two Principals: the calling workload's, and the propagated end user's | A client Principal at the *provider*, whose claims the organization does not control |
| AuthZ layer questions | Capability, tenancy, ownership, step-up freshness | "May this workload call this operation" **and** "may the propagated end-user Principal do this" | Ours: "may this internal Principal trigger this outbound call." Theirs: opaque |
| Data layer touched | Session store, Grant store, Role catalog | Role catalog, Policy bundle, and the mesh CA's trust bundle | Secret manager, plus an egress allowlist |
| Where it is drawn | [Chapter 2](../02-ui-to-service-auth-architecture/README.md) | [Chapter 3](../03-service-to-service-auth-architecture/README.md) | [Chapter 4](../04-service-to-external-service-auth-architecture/README.md) |

The inbound/outbound asymmetry in the third column is the reason that relationship is so frequently mis-designed. For UI-to-service and service-to-service, the architecture is about *verifying* claims arriving at the layers. For service-to-external-service, the architecture is about *custody* — which layer holds the organization's Credential, how it got there, and making sure nothing that authenticates inside the perimeter leaks outward. There is no PDP involved in the outbound direction on our side beyond "is this service permitted to make this call at all," and the provider's authorization model is not ours to design.

### The four inversions that break the layering

Each of these appears in real systems, each looks locally reasonable, and each removes the property the layering exists to provide.

**The gateway decides everything.** All authorization is expressed as route-level rules at the edge, so `2b` never happens. Result: IDOR on every endpoint with a resource identifier in its path — the highest-frequency authorization breach class in [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md).

**The application layer authenticates.** A business service accepts a raw password, or resolves a Session, or reads `X-User-Id` from a peer and builds a Principal from it. Now the AuthN layer is not authoritative, there are N implementations of Credential verification, and the forged-identity-header defect is available to anything that can reach the service.

**The PDP reads the resource.** To answer `2b` without the application passing attributes in, the PDP fetches the invoice itself. It now needs data access to every domain, becomes a second application layer, and stops being replayable — losing shadow evaluation, capability queries, and incident reconstruction, per [Policy](../../part-2-domain-model/06-policy/README.md).

**The data layer is reachable directly.** An analytics job, an admin console, or a migration script connects to the database with broad Credentials and bypasses all four layers above. Every Policy is now advisory. This is the implicit-capability problem: the runtime's Credential is a Privilege the authorization model never sees.

The pattern in all four is the same and it is worth naming as one rule: **a layer that answers a question it is not authoritative for creates a second, unenforced path to the same effect.**

## Architecture / Flow

### The layered architecture, with boundaries drawn

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET — untrusted"]
        BR["Browser / mobile app<br/>holds a Session cookie or an access Token"]
        EXTC["External API client<br/>holds a client-credentials Token"]
    end

    subgraph EDGE["🛡️ EDGE / DMZ — layer 1"]
        GW["API Gateway<br/>· TLS termination<br/>· strips all inbound X-* identity headers<br/>· rate limiting (adjacent, not AuthZ)<br/>· coarse route-level Enforcement Point"]
    end

    subgraph INT["🏢 INTERNAL NETWORK"]
        subgraph L2["Layer 2 — AuthN"]
            AS["Auth service / internal IdP<br/>· verifies Credentials<br/>· resolves Sessions<br/>· mints audience-scoped Tokens<br/>· signs with a KMS-held key"]
            IDP["External IdP<br/>(OIDC / SAML) —<br/>separate trust domain,<br/>see ch.6"]
        end
        subgraph L3["Layer 3 — AuthZ"]
            PDP["Policy Decision Point<br/>· pure function of<br/>Principal × action × resource ×<br/>environment × Policy version<br/>· returns Permit / Deny /<br/>NotApplicable / Indeterminate + reason"]
            PB["Policy bundle distribution<br/>versioned, atomically activated"]
        end
        subgraph L4["Layer 4 — Application / business logic"]
            SVC1["Order service<br/>Enforcement Point: capability check<br/>+ ownership/tenancy AFTER load"]
            SVC2["Payment service<br/>Enforcement Point: capability +<br/>amount + state + amr freshness"]
        end
        subgraph L5["Layer 5 — Data"]
            CRED[("Credential store<br/>digests, public keys")]
            SESS[("Session store<br/>Redis + persistence")]
            GRANTS[("Grants · Roles ·<br/>Permissions catalog")]
            DOM[("Domain data<br/>invoices, orders")]
            AUD[("Audit store<br/>append-only")]
        end
    end

    BR -->|"Cookie: sid=opaque + CSRF token"| GW
    EXTC -->|"Authorization: Bearer client-credentials-token"| GW
    GW -->|"resolve Session / validate Token"| AS
    AS -->|"OIDC code exchange, JWKS"| IDP
    AS --> CRED
    AS --> SESS
    AS -->|"resolve active Grants → roles"| GRANTS
    GW -->|"request + Authorization: Bearer internal-JWT<br/>{sub, roles, tenant, amr, aud: orders, exp 60s}"| SVC1
    SVC1 -->|"mTLS + re-minted JWT, aud: payments"| SVC2
    SVC1 -->|"decide(principal, action, resource)"| PDP
    SVC2 -->|"decide(principal, action, resource)"| PDP
    PB --> PDP
    PDP -->|"expanded permissions, cached with TTL"| GRANTS
    SVC1 --> DOM
    SVC2 --> DOM
    AS -.->|"authn attempts"| AUD
    PDP -.->|"decisions + reasons + policy version"| AUD
    GRANTS -.->|"privilege changes, transactionally"| AUD
```

Five properties this diagram fixes for the rest of Part III:

**Layer 1 strips before it forwards.** The gateway removes every inbound identity header, then adds one it minted. Downstream services cannot distinguish a header their peer forged from one the gateway created, so the only safe design is that the assertion is signed and its provenance is verifiable — which is why the arrow into the order service carries a JWT, not a header pair.

**Layer 2 is the only writer of Principals.** Nothing below it constructs a Principal from raw input. Services reconstruct it by verifying a signature, which is a different operation from building one.

**Layer 3 has no data path to domain data.** The PDP reads the Role/Permission catalog (its own Catalog dependency) and receives resource attributes from its caller. The absence of an arrow from `PDP` to `DOM` is deliberate and is the difference between a PDP and a second application.

**Layer 4 holds two Enforcement Points, not one.** The capability check and the post-load resource check are separate calls into layer 3, both from layer 4.

**Layer 5 is written to by layer 2 and layer 4 only, and audited by three layers.** Audit is fed by authentication outcomes, authorization decisions, and privilege changes — the five sources named in [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) — and privilege changes are the one class whose Audit write is transactional rather than buffered.

### One request through all five layers

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser
    participant GW as Edge gateway (L1)
    participant AS as Auth service (L2)
    participant SS as Session store (L5)
    participant PS as Payment service (L4)
    participant PDP as PDP (L3)
    participant DB as Domain data (L5)
    participant AUD as Audit store (L5)

    Note over BR,GW: ── public internet ── untrusted client
    BR->>GW: POST /invoices/9f2/refund<br/>Cookie: sid=8f3a + X-CSRF-Token
    Note over GW: strip every inbound X-User-* header FIRST,<br/>before anything reads them
    GW->>AS: resolve sid (workload-authenticated call)
    AS->>SS: read session 8f3a
    SS-->>AS: active, amr [pwd, webauthn], auth_time 14:03, tenant acme
    AS-->>GW: Principal {sub: u_5512, type: HUMAN, tenant: acme,<br/>roles: [support_agent, refund_approver], amr, auth_time}
    Note over GW: AuthN complete. Nothing is permitted yet.
    GW->>PDP: coarse: may this Principal reach<br/>POST /invoices/*/refund at all?
    PDP-->>GW: Permit (reason: role_refund_approver)
    Note over GW,PS: ── internal network begins ──
    GW->>PS: mTLS (gateway workload cert)<br/>+ Authorization: Bearer internal-JWT (aud: payments-api, exp 60s)
    Note over PS: verify signature with pinned alg + cached JWKS,<br/>iss, aud=payments-api, exp on local clock<br/>→ reconstruct the SAME Principal
    PS->>PDP: decide(principal, invoice:refund, resource=null)
    PDP-->>PS: Permit (capability exists)
    PS->>DB: load invoice 9f2
    DB-->>PS: {tenant: acme, amount: 42000, state: SETTLED, created_by: u_7781}
    PS->>PDP: decide(principal, invoice:refund, resource=invoice 9f2,<br/>attributes: {refund_limit: 50000})
    Note over PDP: tenant match ✓ · amount ≤ limit ✓ · state SETTLED ✓<br/>· not the creator ✓ · amr includes webauthn within 5 min ✓
    PDP-->>PS: Permit (reason: within_limit_settled_not_creator,<br/>deciding rules A+D, bundle v41)
    PS->>DB: write refund
    PS->>AUD: principal + action + resource + decision +<br/>reason + deciding rules + bundle hash
    PS-->>GW: 200
    GW-->>BR: 200
```

The two PDP calls from the payment service are the shape [Policy](../../part-2-domain-model/06-policy/README.md) established, drawn here at architectural scale. The gateway's PDP call is a *third* decision, and it is not redundant with either: it is cheap, it happens before any internal resource is touched, and it catches the class of mistake where an endpoint is exposed to a role that should never reach it. Why three coexisting checks are complementary rather than duplicative is [Chapter 9](../09-authorization-middleware-and-enforcement-points/README.md).

Also note what the browser's cookie does **not** do: it does not appear after the gateway. The opaque Session reference is exchanged for a signed, audience-scoped, 60-second assertion at exactly the boundary where the topology changes from "one edge that can reach the Session store" to "many services that cannot." That exchange is the architectural content of [Chapter 8](../08-session-vs-token-architecture/README.md).

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| AuthN and AuthZ packaging | One service / separate services / one library, two modules | Separate *modules* always, separate *services* when their scaling or ownership genuinely diverges. Co-deployment is a packaging choice; merging the models is a defect that removes the second authorization call. |
| PDP location | In-process library with distributed Policy bundles / a central authorization service | In-process for hot paths, with versioned bundles distributed and atomically activated. A network call per decision is a latency and availability tax on every request in the system ([Chapter 10](../10-scaling-authn-authz-services/README.md)). A central service is right only for rules needing data only it holds. |
| Where the Principal is built | Once at the edge, forwarded signed / independently at every service | Once at the edge, forwarded as a short-lived audience-scoped signed assertion, *verified* at every hop. Per-service construction duplicates the Session-store dependency into every service and multiplies the ways it can be got wrong. |
| Coarse checks at the edge | Skip them, since services check anyway / keep them | Keep them. They are nearly free, they deny obviously-wrong traffic before it consumes internal capacity, and they catch route exposure mistakes services cannot see. They are not a substitute for the resource-level check. |
| Resource attributes for the PDP | The PDP fetches what it needs / the caller resolves and passes them in | Passed in. It keeps the PDP deterministic and replayable, keeps its dependency count visible, and stops it from becoming a second application layer with data access to every domain. |
| Decision result type | Boolean / permit-deny / four outcomes with reasons | Four outcomes with reasons, propagated to Audit. Indeterminate is what distinguishes a dependency outage from a Policy change, and conflating them means the outage is diagnosed hours late. |
| Data-layer access | Services share one broad Credential / one narrowly-scoped Credential per service, plus structural tenant scoping | Per-service, narrow, with tenant scoping enforced in the data-access layer so omitting it fails closed. A service's database Credential is Privilege the Policy cannot see. |
| Layer count in small systems | Collapse to two (app + data) / keep five conceptually | Keep five conceptually even in a monolith. The layers are questions, not processes, and the second authorization call is the one that disappears when the questions are merged. |

## Interview Angle

- Asked to "draw the architecture," the strongest opening is the five layers with their authoritative questions, followed immediately by the statement that authorization happens twice and the second time is after the resource loads. Candidates who draw gateway → service → database and put "auth" as a box on the gateway have described the defect this chapter exists to prevent.
- "Your middleware validated the JWT — is the request allowed?" No. The output of validation is a Principal, and a Policy has not been evaluated yet. This is the highest-frequency probe in the entire subject and it is testing exactly the layer separation.
- Volunteering *why* AuthN and AuthZ stay separate — different stores, different per-request cardinality, different status codes, opposite performance profiles, different change cadence — is much stronger than asserting that they are "separate concerns."
- Expect "can we just do all the authorization at the gateway? It's simpler." The answer names the resource-level check: the gateway does not have the resource, and fetching it would make the gateway the application. Then note that gateway checks are still worth keeping, for a different class of mistake.
- Distinguishing layer boundaries from Trust Boundaries is a senior signal. Inside one process the Principal is passed as a value; the moment the layers are separate processes, the same handoff needs a signature and an audience.
- Naming the four inversions — gateway decides everything, application authenticates, PDP reads the resource, data layer reachable directly — gives a fast review checklist and shows the layering is understood as a set of invariants rather than a drawing.

## Key Takeaways

- Five layers, each authoritative for one question: edge (what the request is), AuthN (who is calling), AuthZ (whether it is permitted), application (what the resource is and whether the Principal stands in the right relation to it), data (the durable truth).
- The Principal is the sole interface between the AuthN and AuthZ layers. Anything a Policy needs to know about how authentication happened must be encoded there, because the AuthZ layer cannot look back.
- "The Credential was valid" and "the action was permitted" are two sequential checks. Passing the first authorizes nothing, and the second cannot be hoisted above the resource load because it reads resource attributes.
- Authorization runs at least twice per resource-bearing request: a capability check before the resource is known, and an ownership/tenancy check after it is loaded. Merging AuthN and AuthZ into one step is how the second one stops existing.
- Layer boundaries and Trust Boundaries are different lines. Co-deployed layers pass the Principal as a value; separated layers must pass it as a signed, audience-scoped assertion the receiver verifies.
- The PDP computes decisions and never applies them or fetches resources. Enforcement Points apply decisions and live in the edge, middleware, and application layer.
- The same five layers serve all three trust relationships. Inbound relationships are about verifying arriving claims; the service-to-external-service relationship is about *custody* of the organization's Credential and ensuring nothing internal leaks outward.
- Four inversions break the layering — the gateway deciding everything, the application authenticating, the PDP reading resources, and direct data-layer access — and all four create a second, unenforced path to the same effect.
- Next: [UI-to-Service Auth Architecture](../02-ui-to-service-auth-architecture/README.md) instantiates these layers for the relationship with an untrusted client and a human behind it.
