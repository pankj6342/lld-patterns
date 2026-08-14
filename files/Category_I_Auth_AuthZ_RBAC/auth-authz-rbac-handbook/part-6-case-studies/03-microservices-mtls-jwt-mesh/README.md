# Microservices mTLS + JWT Mesh

> One customer request, four services, seven Trust Boundary crossings — and the two questions every internal hop must answer separately: which workload is calling, and on whose behalf.

**Depends on:** [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Token](../../part-2-domain-model/08-token/README.md), [Service-to-Service Auth Architecture](../../part-3-architecture/03-service-to-service-auth-architecture/README.md), [Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md), [Zero Trust Architecture](../../part-4-distributed-systems/03-zero-trust-architecture/README.md), [Proxy Pattern for Gateways](../../part-5-design-patterns/09-proxy-pattern-for-gateways/README.md), [Delegation and Impersonation Pattern](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md)
**Used by:** [Multi-Tenant SaaS Authorization](../06-multi-tenant-saas-authorization/README.md), [Generic Authorization Engine](../12-generic-authorization-engine/README.md)
**Trust relationship:** service-to-service (internal). The human's Authentication happened at the edge and is not repeated; every hop past the gateway authenticates a *workload* with a short-lived X.509 certificate and carries the human's Principal as a separately-verified, audience-restricted assertion.

## Core Idea

An internal call has two independent questions, and answering only one is the defining defect of this relationship. **Which workload is calling** is answered by mTLS with a short-lived workload certificate. **On whose behalf** is answered by a signed, audience-restricted JWT carrying the end-user Principal. [Part III, Chapter 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md) established why both layers are required; [Part IV, Chapter 1](../../part-4-distributed-systems/01-token-propagation-across-services/README.md) established the three propagation strategies and why token exchange is the strong one.

This chapter is the two of them wired together on one real request path, with the failure it exists to prevent named precisely: a service that authenticates its caller correctly, loses the end user in the process, and then makes an Authorization Decision on its own identity. That is the confused deputy, and it converts a low-privilege user's access to one service into that service's full privilege everywhere downstream.

## Concept

### The system and the request

A retail platform. The request under examination is a single customer action — applying a promotional code to a cart and re-pricing it — which happens to traverse the maximum number of hops in the architecture:

```
Browser → Gateway → cart-service → pricing-service → inventory-service
                                 ↘ (async) fulfillment-service
```

Four services, a gateway, a service mesh with per-pod sidecars, an internal token exchange service, and a Kafka hop at the end. Roughly 200 services in the platform overall; this path is representative rather than exceptional.

The Principal originates at the edge: a customer authenticated by session cookie, resolved to `Principal { sub: cust-88213, tenant: retail-uk, roles: [customer], scopes: [cart:write], amr: [pwd], auth_time }`. Everything after the gateway is about carrying that Principal inward *without* turning it into a credential that any holder can use anywhere.

### Two layers, two questions, verified independently at every hop

| | Layer 1 — workload identity | Layer 2 — user context |
|---|---|---|
| Artifact | X.509 leaf certificate, SAN `spiffe://prod/ns/pricing/sa/pricing-svc` | JWT signed by the internal issuer |
| Lifetime | ~1 hour, auto-rotated | 60 seconds, minted per hop |
| Who issues it | Mesh CA, on workload attestation | Token exchange service (RFC 8693) |
| Who verifies it | The callee's sidecar, against the trust bundle | The callee's application, against JWKS |
| Question answered | Is `cart-service` allowed to call `POST /price`? | May `cust-88213` re-price *this* cart? |
| If it leaks | One workload impersonated until cert expiry | One user's context, at one audience, for 60 seconds |
| If the *issuing key* leaks | Any workload impersonated — mesh-wide | Any Principal minted, including admins — platform-wide |

The last row is the blast-radius asymmetry that decides where each key lives. A leaf certificate's private key never leaves the sidecar's memory and expires in an hour, so revocation lists are unnecessary — lifetime *is* the revocation mechanism ([Part IV, Chapter 2](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md)). The internal JWT signing key is the single highest-value secret in the architecture and lives in a KMS that performs the signing operation without ever releasing the key material ([Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md)).

### Why the edge Token is not forwarded

The customer's access Token (or resolved session) has audience `api.example.com` and, if forwarded unchanged, becomes a universal internal credential: any of the 200 services that receives it can present it to any other service and be accepted as the customer. One compromised service becomes every service.

Token exchange fixes this by making the assertion *narrow in three dimensions at once*, re-minted at each hop:

- **`aud`** — the specific callee, so `pricing-service` cannot replay the Token it received into `payment-service`.
- **`scope`** — monotonically narrowing. `cart-service` receives `cart:write` and requests `pricing:compute` for the next hop, never a superset.
- **`exp`** — 60 seconds, which is a generous bound on an internal RPC and a hostile one on a replay attempt.

Plus one dimension that *widens* rather than narrows, and is the reason the delegation chain stays legible: **`act`**, the actor claim. It names the workload doing the calling while `sub` continues to name the human. Two fields, never one — the rule from [Part V, Chapter 6](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md). A Token with `sub: cust-88213, act: {sub: spiffe://prod/ns/cart/sa/cart-svc}` says exactly what is true: the cart service is acting on the customer's behalf. Collapsing that into either field alone loses either accountability or authority.

### The confused deputy

The mistake does not look like a mistake. It looks like a service being a good citizen about its own credentials: `pricing-service` calls `inventory-service` over mTLS with its own valid workload certificate, the mesh policy permits that edge, and the callee — seeing a certificate it recognizes — performs the reservation. Every component behaved correctly, and the composition is a privilege-escalation primitive. The two code paths are contrasted in the [Code](#code) section below.

What the wrong version actually grants: any user who can reach *any* endpoint on `pricing-service` — including an unauthenticated health-adjacent endpoint, an SSRF, or a low-privilege customer path — can cause inventory reservations that no Policy ever evaluated against a human. `inventory-service`'s Audit records `pricing-svc` as the actor, so the reservation is attributable to a deployment rather than to a person, and the incident review has nothing to work with.

The general statement, worth memorizing because it recurs in every distributed authorization design: **a service must never widen privilege by substituting its own identity for its caller's.** A proxy that does this stops being a proxy and becomes a deputy ([Part V, Chapter 9](../../part-5-design-patterns/09-proxy-pattern-for-gateways/README.md)).

There is one legitimate exception, and it must be explicit rather than accidental: a background job with no originating user — nightly reindexing, reconciliation — runs as a service Principal with its own narrow Role, and its Audit entries say so. The test is whether the *absence* of a user was designed or merely happened. Absence is not equality ([Part V, Chapter 6](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md)).

### What the sidecar does, and what it must not be asked to do

The mesh sidecar ([Part V, Chapter 9](../../part-5-design-patterns/09-proxy-pattern-for-gateways/README.md)) owns exactly three things on this path: it terminates and originates mTLS, it enforces workload-level allow-lists (`cart-svc` may call `pricing-svc` on `POST /price` and nothing else), and it emits per-connection telemetry naming both peers.

It must not be asked to make user-level Authorization Decisions. It cannot see whether cart `c-771` belongs to `cust-88213`, because that requires loading the cart. Pushing resource-level checks into the mesh is the same error as pushing them into the gateway, and it fails for the same reason ([Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)): the decision needs data the enforcement layer does not have.

The corollary is the boundary that surprises people: **the sidecar and the application are separated by a Trust Boundary too.** They communicate over localhost, and the application must not accept identity claims that arrive as plain headers from that channel unless it can verify the sidecar is the only thing that can write them. In practice the application verifies the user JWT itself rather than trusting `x-forwarded-user` from its own sidecar, because a compromised process in the same pod, or a mistakenly-exposed container port, otherwise becomes an identity-forgery primitive.

## Architecture / Flow

### The mesh, with every boundary drawn

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        BR["Browser<br/>Cookie: __Host-sid (opaque)"]
    end

    subgraph EDGE["🛡️ EDGE — boundary ① terminated here"]
        GW["API Gateway<br/>· resolves Session → Principal<br/>· strips ALL inbound identity headers<br/>· coarse route authorization<br/>· requests the FIRST internal assertion"]
    end

    subgraph MESH["🏢 INTERNAL MESH — a Trust Boundary between every pair"]
        subgraph P1["pod: cart-service"]
            SC1["sidecar<br/>cert: spiffe://prod/ns/cart/sa/cart-svc"]
            A1["cart-service app<br/>verifies user JWT itself"]
        end
        subgraph P2["pod: pricing-service"]
            SC2["sidecar<br/>cert: spiffe://prod/ns/pricing/sa/pricing-svc"]
            A2["pricing-service app"]
        end
        subgraph P3["pod: inventory-service"]
            SC3["sidecar<br/>cert: spiffe://prod/ns/inventory/sa/inventory-svc"]
            A3["inventory-service app"]
        end
        STS["Token exchange service (RFC 8693)<br/>· verifies the presented Token<br/>· narrows aud + scope, sets act<br/>· signs via KMS, exp 60s"]
        CA["Mesh CA<br/>issues 1h leaf certs on<br/>workload attestation"]
        KMS["KMS / HSM<br/>holds the internal signing key —<br/>signs, never releases"]
        JWKS["JWKS endpoint<br/>public keys by kid, cached by every service"]
        KAF[("Kafka<br/>cart.repriced topic")]
        FUL["fulfillment-service<br/>async consumer"]
        AUD[("Audit store<br/>every hop: workload + end-user Principal")]
    end

    BR -->|"① Cookie — stops at the edge, never forwarded inward"| GW
    GW -->|"exchange: session Principal → JWT<br/>aud=cart-service, scope=cart:write"| STS
    GW -->|"② mTLS + Bearer JWT {sub: cust-88213, act: gateway,<br/>aud: cart-service, exp 60s}"| SC1
    SC1 --> A1
    A1 -->|"exchange: aud=pricing-service, scope=pricing:compute"| STS
    A1 -->|"② mTLS + Bearer JWT {sub: cust-88213, act: cart-svc,<br/>aud: pricing-service}"| SC2
    SC2 --> A2
    A2 -->|"exchange: aud=inventory-service, scope=inventory:read"| STS
    A2 -->|"② mTLS + Bearer JWT {sub: cust-88213, act: pricing-svc,<br/>aud: inventory-service}"| SC3
    SC3 --> A3
    A1 -->|"② publish CartRepriced<br/>+ authorization_context {sub, tenant, decision_id}"| KAF
    KAF --> FUL
    CA -.->|"leaf cert + trust bundle,<br/>rotated hourly"| SC1
    CA -.-> SC2
    CA -.-> SC3
    STS --> KMS
    STS --> JWKS
    A1 -.->|"verify JWT via cached JWKS"| JWKS
    A2 -.-> JWKS
    A3 -.-> JWKS
    A1 -.-> AUD
    A2 -.-> AUD
    A3 -.-> AUD
    GW -.-> AUD
```

Four structural decisions the diagram encodes:

**The session cookie stops at the gateway and is exchanged for an assertion whose audience is the very next hop.** Not "the internal API," not "all services" — `cart-service`. That single field is what prevents lateral movement with a captured Token.

**The token exchange service is a separate component, not a library.** It holds no key material of its own; it calls the KMS to sign. Centralizing it means the narrowing rules — which audiences a given caller may request, which scopes may be requested for which audience — are one enforceable configuration rather than 200 independent implementations, each of which can request `aud: *`.

**Every application verifies the JWT itself, in addition to its sidecar verifying the peer certificate.** The sidecar's verification does not carry information about the human; the application's does not carry information about the workload. Neither substitutes for the other.

**The Kafka hop carries an authorization context, not a Token.** Discussed below — this is where naive designs quietly break.

### The full request, seven boundary crossings

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser
    participant GW as Gateway
    participant STS as Token exchange
    participant C as cart-service
    participant P as pricing-service
    participant I as inventory-service
    participant AUD as Audit store

    Note over BR,GW: ══ crossing 1 ══ public internet → edge
    BR->>GW: POST /carts/c-771/apply-promo {code: SUMMER20}<br/>Cookie: __Host-sid=a1b2 + X-CSRF-Token
    GW->>GW: resolve Session → Principal {sub: cust-88213, tenant: retail-uk,<br/>roles [customer], amr [pwd]} · strip inbound X-* headers
    GW->>GW: coarse route check: role customer may POST /carts/*/apply-promo

    Note over GW,STS: ══ crossing 2 ══ edge → internal (mTLS, gateway workload cert)
    GW->>STS: POST /token grant_type=token-exchange<br/>subject_token=<edge assertion> audience=cart-service<br/>scope=cart:write
    STS->>STS: verify subject token · check gateway may request<br/>audience cart-service · sign via KMS
    STS-->>GW: JWT {sub: cust-88213, act: {sub: gateway}, aud: cart-service,<br/>scope: cart:write, tenant: retail-uk, exp: +60s, jti}

    Note over GW,C: ══ crossing 3 ══ mTLS ClientHello + gateway cert / server cert
    GW->>C: POST /carts/c-771/apply-promo<br/>Authorization: Bearer <JWT aud=cart-service>
    Note over C: sidecar verified peer cert = gateway workload ✓<br/>app verifies JWT: sig via JWKS(kid), iss, aud=self, exp ±60s leeway
    C->>C: load cart c-771 → resource check:<br/>cart.owner == sub ✓ · cart.tenant == tenant claim ✓
    C->>AUD: authz.permit {sub: cust-88213, act: gateway, cart:write, c-771}

    Note over C,STS: ══ crossing 4 ══ narrowing for the next hop
    C->>STS: token-exchange · audience=pricing-service · scope=pricing:compute
    Note over STS: requested scope must be a subset of what the platform<br/>allows cart-service to request — narrowing is enforced HERE
    STS-->>C: JWT {sub: cust-88213, act: {sub: cart-svc}, aud: pricing-service,<br/>scope: pricing:compute, exp: +60s}

    Note over C,P: ══ crossing 5 ══ mTLS (cart-svc cert) + narrowed JWT
    C->>P: POST /price {cart, promo: SUMMER20}<br/>Authorization: Bearer <JWT aud=pricing-service>
    Note over P: verify peer cert ✓ (mesh policy: cart-svc→pricing-svc allowed)<br/>verify JWT ✓ · authorize: promo SUMMER20 applies to tenant retail-uk<br/>and to role customer — NOT decided from the caller's identity

    Note over P,I: ══ crossings 6 and 7 ══ exchange, then mTLS to inventory
    P->>STS: token-exchange · audience=inventory-service · scope=inventory:read
    STS-->>P: JWT {sub: cust-88213, act: {sub: pricing-svc}, aud: inventory-service}
    P->>I: GET /stock?skus=...<br/>Authorization: Bearer <JWT aud=inventory-service>
    Note over I: verify both layers · authorize read for tenant retail-uk
    I->>AUD: authz.permit {sub: cust-88213, act: pricing-svc, inventory:read}
    I-->>P: stock levels
    P-->>C: repriced cart
    C-->>GW: 200
    GW-->>BR: 200

    Note over AUD: one decision_id correlates all four services' entries:<br/>"cust-88213 repriced c-771, via gateway→cart→pricing→inventory"
```

The `act` claim changing at each hop while `sub` stays fixed is the diagram's central content. At the inventory service, the question "who is doing this?" has two correct answers simultaneously — the customer, and the pricing service acting for them — and both are recorded. An architecture that keeps only the first cannot answer "which service made this call," and one that keeps only the second cannot answer "for which customer," which is the question every incident review starts with.

Note also what the pricing service does *not* do: it does not decide the promo is applicable because a trusted internal caller asked. It evaluates the promo against the *propagated* tenant and role. That is the confused-deputy defence expressed as ordinary business logic.

### The asynchronous hop, where Token propagation stops working

`cart-service` publishes `CartRepriced` to Kafka. `fulfillment-service` consumes it — possibly 200 milliseconds later, possibly four hours later after a consumer outage and a backlog replay.

Putting the 60-second JWT in a message header is the obvious move and it is wrong in both directions:

- If the consumer **validates `exp`**, every message delivered after 60 seconds fails authorization, and a backlog replay fails entirely. Correctness is now coupled to queue lag.
- If the consumer **skips `exp`**, the Token has become an unexpiring bearer credential sitting in a topic with a seven-day retention, readable by anyone who can read the topic.

[Part IV, Chapter 1](../../part-4-distributed-systems/01-token-propagation-across-services/README.md) resolves this: past the synchronous boundary, propagate an **authorization context**, not a Credential.

```mermaid
flowchart LR
    subgraph SYNC["🏢 SYNCHRONOUS PATH — Tokens live here"]
        C["cart-service<br/>authorization ALREADY decided:<br/>decision_id d-4471, permit"]
    end
    subgraph BUS["📨 MESSAGE BUS — no Credential may be stored here"]
        K[("cart.repriced<br/>event: {cart_id, tenant, sub,<br/>decision_id: d-4471, occurred_at}<br/>no Token, no cookie, no signature to replay")]
    end
    subgraph ASYNC["🏢 ASYNCHRONOUS CONSUMER"]
        F["fulfillment-service<br/>runs as its OWN service Principal<br/>with Role fulfillment_worker<br/><br/>· authorizes the WORK against that Role<br/>· uses sub + tenant as data for scoping<br/>  and for Audit attribution<br/>· re-checks tenant against the cart it loads"]
    end
    C -->|"publish — mTLS to the broker,<br/>workload-authenticated"| K
    K -->|"consume — mTLS, workload-authenticated"| F
    F -.->|"audit: acted for sub, under<br/>fulfillment_worker, tracing to d-4471"| AUDX[("Audit store")]
```

The consumer's authority comes from its own narrow Role, not from a Token that used to belong to a customer. The customer's identity travels as *data* — enough to scope the work, enough to attribute the Audit entry, and useless as a Credential to anyone who reads the topic. The `decision_id` links the async work back to the synchronous decision that authorized it, which is what preserves the audit chain across the boundary where the Token could not go.

### Failure modes on this path

| Dependency fails | Behaviour | Why |
|---|---|---|
| Token exchange service unavailable | The calling service fails the request closed (503) | An internal call with no user context is either an unauthorized call or a confused deputy. Neither is an acceptable degradation ([Part IV, Chapter 10](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)) |
| JWKS endpoint unavailable | Verification continues from the cached key set | Keys rotate with overlap and `kid` selection makes staleness safe; caching JWKS with a long TTL and a background refresh is the designed behaviour, not a fallback ([Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md)) |
| Mesh CA unavailable | Existing certificates keep working until expiry, then connections fail | ~1 hour of grace. The CA is not on the request path, only on the rotation path ([Part IV, Chapter 2](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md)) |
| Trust bundle rotation half-applied | Some peers reject some peers | The classic mesh outage: the *bundle* must be distributed before the new issuing key is used. Overlap, in both directions, is the mechanism |
| A service's clock drifts +3 minutes | It rejects every 60-second Token it receives | Which is why leeway is 60 s, skew is monitored per host, and 60-second lifetimes require the platform's clocks to actually be synchronized ([Part IV, Chapter 8](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)) |

## Code

The confused deputy and its fix, because the wrong version is what a careful engineer writes when they are thinking about their own service's credentials rather than about their caller's.

```java
// ❌ CONFUSED DEPUTY — pricing-service calls inventory-service with its own
// workload identity and no propagated user context. The call is perfectly
// authenticated: mTLS succeeds, the certificate is valid, the mesh policy
// allows pricing → inventory. And it is a privilege-escalation primitive.
inventoryClient.reserve(sku, qty);           // caller identity = pricing-svc only

// inventory-service, receiving it:
if (peerCertificate.spiffeId().equals("spiffe://prod/ns/pricing/sa/pricing-svc")) {
    reservationService.reserve(sku, qty);    // "a trusted service asked" → do it
}

// ✅ RIGHT — the user context travels with the call, is verified independently
// of the transport, and the callee authorizes BOTH layers.
var downstream = tokenExchange.exchange(incomingUserToken,
        /* audience */ "inventory-service", /* scope */ "inventory:reserve");
inventoryClient.reserve(sku, qty, downstream);

// inventory-service:
Principal user = jwtVerifier.verify(bearer);           // iss, aud, exp, sig
requireCallerWorkload("pricing-svc");                  // layer 1: who is calling
requirePermission(user, "inventory:reserve", sku);     // layer 2: on whose behalf
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| Trusting network position — "it is inside the VPC" | The perimeter feels like a boundary | Network position cannot be rotated, revoked, or attributed, and every workload holds it identically |
| Accepting `X-User-Id` from a peer | The gateway "already authenticated" the user | Anything that can reach the callee can set the header. Unsigned identity is not identity |
| Forwarding the edge Token unchanged to every hop | It is the simplest propagation | A universal internal Credential: one compromised service becomes all of them |
| One `aud: internal` for all services | Re-minting per callee looks like overhead | Removes the only field that prevents lateral movement with a captured Token |
| Dropping the user context and authorizing on the service's identity | The service does hold a valid identity | The confused deputy. Reachability of one service becomes its full downstream privilege |
| Overwriting `sub` with the calling service | One identity field is simpler | The human disappears from the Audit trail at the first hop |
| Omitting `act` | `sub` seems sufficient | "Which service did this" is unanswerable, and Policies cannot condition on service-mediated access |
| Authenticating internal calls but not authorizing them | "It is a trusted service" | Any caller that passes mTLS can invoke any operation the callee exposes |
| Resource-level checks pushed into the mesh or the gateway | Centralized enforcement looks cleaner | Neither can load the resource, so ownership and tenancy cannot be evaluated there |
| Application trusting `x-forwarded-user` from its own sidecar | It arrives over localhost | A second process in the pod, or an exposed container port, becomes an identity-forgery primitive |
| Internal signing key in application config or an image | It needs to be reachable at runtime | The largest blast radius in the architecture: minting any Principal, accepted everywhere |
| Internal Token lifetime measured in hours | Fewer exchange calls | A captured Token stays useful long after the request that carried it |
| Putting the user Token in a Kafka message header | It worked synchronously | Either queue lag breaks authorization, or a Credential now sits in a topic with a seven-day retention |
| Failing open to the service's own identity when the exchange service is down | It preserves availability | The confused deputy, deployed deliberately as a resilience feature |
| Rotating the mesh issuing key before distributing the new trust bundle | Rotation is one step in the runbook | Peers reject peers. The classic mesh outage, and it is an ordering bug |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Workload authentication | Network position / shared secret per environment / mTLS with per-workload certs | mTLS with per-workload certs. A shared secret makes every compromise unattributable and every rotation a platform-wide coordination event |
| Certificate lifetime | Days with CRL/OCSP / ~1 hour with automated rotation | 1 hour, auto-rotated. Lifetime replaces revocation infrastructure entirely |
| User-context propagation | Forward the edge Token / token exchange per hop / signed identity headers | Token exchange. Forwarding creates a universal internal credential; signed headers are a workable variant but re-implement half of JWT badly |
| Audience scoping | One `aud: internal` / per-callee `aud` | Per-callee. This is the only field that prevents one compromised service from reaching all others as the user |
| Internal Token lifetime | 60 s / 5 min / match the user's access Token | 60 s. Long enough for an RPC with retries, short enough that replay requires being on the wire right now |
| Where the exchange happens | In-process library / central exchange service | Central service. Narrowing rules must be enforceable and auditable in one place, and the signing key must be reachable by one component |
| Actor representation | Overwrite `sub` with the service / keep `sub`, add `act` | `sub` plus `act`. Two fields, never one — overwriting loses the human, omitting `act` loses which service acted |
| Resource-level authorization | At the gateway / at the sidecar / in the receiving service | In the receiving service, after the load. Only it can see whether cart `c-771` belongs to `cust-88213` |
| Async propagation | Token in a message header / authorization context + consumer's own Role | Context plus consumer Role. A Token in a durable topic is a stored Credential with a seven-day retention |
| Sidecar-to-app trust | App trusts `x-forwarded-user` from its sidecar / app verifies the JWT | App verifies. Localhost is a channel, not an authenticator, and a second process in the pod is a real threat |
| Signing key custody | In application config / in a secret manager / in KMS-HSM with sign-only access | KMS with sign-only access. This key's leak means minting any Principal platform-wide — the largest blast radius in the architecture |
| Exchange-service outage | Fail open with the caller's own identity / fail closed | Fail closed. Failing open *is* the confused deputy, deployed deliberately |

## Interview Angle

- "How do services authenticate to each other?" answered with "they're in the same VPC" ends the topic. The expected answer names two layers and says what each one answers — and volunteering that both are needed, with the two failure modes of having only one, is the senior signal.
- The confused deputy is the highest-value thing to be able to describe from memory: a service that authenticates its caller, drops the user context, and then authorizes on its own identity. Being able to state what it grants — any reachable endpoint on the deputy becomes the deputy's full downstream privilege — matters more than naming it.
- Expect "why not just forward the user's JWT to every service?" The answer is audience: a Token accepted everywhere makes one compromised service equivalent to all of them, and re-minting per callee costs one call to an exchange service.
- "How do you propagate identity over Kafka?" is the question that separates people who have built this. Tokens do not survive queue lag in either direction, so the answer is an authorization context plus the consumer's own Role, with a `decision_id` preserving the audit chain.
- "What if the token exchange service is down?" Fail closed. A candidate who suggests falling back to the service's own identity has just described deploying the confused deputy as a resilience feature.
- Naming the sidecar-to-application boundary — and refusing to trust `x-forwarded-user` from localhost — is a detail that reliably distinguishes operators from diagrammers.

## Key Takeaways

- Every internal hop answers two questions with two artifacts: mTLS with a short-lived workload certificate for *which workload*, and a signed, audience-restricted JWT for *on whose behalf*. Neither substitutes for the other and both are verified by the callee.
- The user's edge Token never travels inward unchanged. Token exchange re-mints it per hop, narrowing `aud` to the specific callee, narrowing `scope` monotonically, and holding `exp` at 60 seconds.
- `sub` names the human and `act` names the calling workload, at every hop. Overwriting `sub` with the service loses accountability; omitting `act` loses which component acted.
- The confused deputy is a service substituting its own identity for its caller's. It converts reachability of one service into that service's full downstream privilege, and it makes every resulting Audit entry attributable to a deployment rather than a person.
- The sidecar owns mTLS and workload-level allow-lists. It cannot make resource-level decisions, because it cannot load the resource — and the application must not trust identity headers arriving from it over localhost.
- Certificate lifetime is the revocation mechanism at layer 1; audience plus 60-second expiry is the containment mechanism at layer 2. The internal signing key's leak is the platform's largest single blast radius, so it lives in a KMS that signs without releasing.
- Tokens do not cross asynchronous boundaries. Past the queue, propagate an authorization context as data and let the consumer act under its own narrow Role, linking back by `decision_id`.
- Fail closed when the exchange service is unavailable. Falling back to the caller's own identity is the confused deputy chosen on purpose.
- Next: [Third-Party API Integration](../04-third-party-api-integration/README.md) — the same platform's outward-facing boundary, where nothing that authenticates internally may cross.
