# Session vs Token Architecture

> Not "which is better" — that was settled earlier. This is the infrastructure question: which box performs the verification, what that box costs at every node in every region, and what a hybrid actually looks like on a rack diagram.

**Depends on:** [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Session](../../part-2-domain-model/07-session/README.md), [Token](../../part-2-domain-model/08-token/README.md), [UI-to-Service Auth Architecture](../02-ui-to-service-auth-architecture/README.md), [OAuth2/OIDC Flows Deep Dive](../07-oauth2-oidc-flows-deep-dive/README.md)
**Used by:** [Scaling AuthN/AuthZ Services](../10-scaling-authn-authz-services/README.md), [Part IV — Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), [Part IV — Clock Skew and Token Expiry](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md), [Part IV — Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [Part VI — Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md)
**Trust relationship:** UI-to-service primarily — the placement question only becomes interesting when a carrier must be verified by many nodes on behalf of a human. Briefly service-to-service, where the answer is forced: a store reachable by every workload in every region is not a design that survives, so internal carriers are Tokens.

## Core Idea

[Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) established the trade — revocation ease versus verification independence — and [Session](../../part-2-domain-model/07-session/README.md) and [Token](../../part-2-domain-model/08-token/README.md) modelled the two entities. What remains is purely architectural: **a Session puts a stateful store in the request path of every authenticated request, and a Token puts a public key in the memory of every verifier.**

Those two sentences have completely different consequences for horizontal scaling, multi-region topology, failure blast radius, and capacity planning. Almost every real system ends up with a hybrid — stateless verification on the hot path, server-tracked state at a boundary where revocation is enforced — and the interesting design work is choosing *where that boundary sits*.

## Concept

### Where verification physically happens

```mermaid
flowchart TB
    subgraph SESSARCH["Session architecture — verification is a network read"]
        direction LR
        S1["Request arrives<br/>at any node"] --> S2["Read the store<br/>keyed by sid"]
        S2 --> S3[("Session store<br/>SHARED, stateful,<br/>availability-critical")]
        S3 --> S4["Row present, not expired,<br/>not revoked → Principal<br/>materialized from CURRENT state"]
        S5["Properties:<br/>· every node needs a route to the store<br/>· revocation = one write, effective next request<br/>· claims always fresh<br/>· the store is a single shared dependency<br/>· adding nodes adds load to it"]
    end
    subgraph TOKARCH["Token architecture — verification is local computation"]
        direction LR
        T1["Request arrives<br/>at any node"] --> T2["Verify signature<br/>with a cached public key"]
        T2 --> T3["Claims frozen at<br/>minting → Principal<br/>materialized from the PAST"]
        T4[("JWKS<br/>fetched hourly,<br/>cached in memory")] -.->|"not per request"| T2
        T5["Properties:<br/>· no per-request shared dependency<br/>· revocation has no home<br/>· claims stale up to remaining lifetime<br/>· adding nodes adds no load anywhere<br/>· correctness depends on each node's clock"]
    end
```

The asymmetry worth naming precisely: in the Session architecture, **the verifier and the authority are different machines**, so verification is a distributed operation and it inherits the store's latency, availability, and capacity. In the Token architecture, the verifier *is* the authority for the duration of the Token's validity — the issuer delegated that authority at minting time and cannot take it back. Independence at verification time and dependence on the issuer's current state are the same property viewed from two directions.

### Horizontal scaling

| Dimension | Session store lookup | Stateless Token verification |
|---|---|---|
| Cost per request | One network round trip: 0.3–2 ms in-region, plus serialization | One signature verification: ~10–100 µs for `ES256`/`RS256`, no I/O |
| Adding an application node | Adds connections and read load to the store | Adds nothing anywhere |
| Scaling limit | The store: connection count, hot keys, memory, and replication throughput | Effectively none — verification is embarrassingly parallel |
| Sticky sessions needed | **No** — this is the point of an external store, versus in-process sessions | No |
| Write amplification | Sliding expiry implies a write per request unless the touch is made conditional ([Session](../../part-2-domain-model/07-session/README.md)) | None |
| Capacity model | Requests per second × nodes → store IOPS | CPU only, and a rounding error against application work |

Two numbers dominate real deployments. First, **the conditional touch**: naive sliding expiry turns a read-mostly store into a write-heavy one with a per-user hot key, and persisting `last_active_at` only when it would advance by more than 30–60 seconds removes roughly an order of magnitude of writes for accuracy nobody perceives. Second, **connection count**: a few hundred application pods each holding a connection pool to one store is a real operational constraint, usually addressed with a proxy layer, which is another hop and another thing to run.

The scaling conclusion is narrower than "Sessions do not scale." A Session store scales fine to very large single-region deployments; single-digit-millisecond reads against a replicated in-memory store are not the bottleneck in any normal application. What it does not do is scale *across regions* or *across trust domains*, which is the next section and the actual limit.

### Multi-region

This is where the two architectures stop being comparable.

```mermaid
flowchart TB
    subgraph SESSMR["Session per region — the topology problem"]
        subgraph R1["🌍 REGION eu-west"]
            E1["Edge + app nodes"]
            SS1[("Session store<br/>eu-west")]
            E1 --> SS1
        end
        subgraph R2["🌎 REGION us-east"]
            E2["Edge + app nodes"]
            SS2[("Session store<br/>us-east")]
            E2 --> SS2
        end
        SS1 <-.->|"cross-region replication:<br/>50–150 ms one way.<br/>Async → a session created in eu-west<br/>may not exist yet in us-east.<br/>Sync → every login pays the RTT."| SS2
        FAIL["Consequences to choose between:<br/>① Pin the user to their home region<br/>   (GeoDNS / routing header) — failover means re-login<br/>② Replicate asynchronously — a user whose request<br/>   lands in the wrong region during a failover or an<br/>   anycast flap gets a spurious 401<br/>③ Replicate synchronously — login latency includes<br/>   the inter-region RTT, and a partition breaks logins"]
    end
```

```mermaid
flowchart TB
    subgraph TOKMR["Stateless Token — the same topology, no problem"]
        subgraph TR1["🌍 REGION eu-west"]
            TE1["Edge + app nodes<br/>cached JWKS in memory"]
        end
        subgraph TR2["🌎 REGION us-east"]
            TE2["Edge + app nodes<br/>cached JWKS in memory"]
        end
        subgraph TR3["🌏 REGION ap-south"]
            TE3["Edge + app nodes<br/>cached JWKS in memory"]
        end
        ISS["Issuer + JWKS<br/>(may live in one region)"]
        ISS -.->|"public keys, fetched hourly,<br/>not per request"| TE1
        ISS -.->|public keys| TE2
        ISS -.->|public keys| TE3
        NOTE2["A Token minted in eu-west verifies in ap-south<br/>with zero coordination and zero replication.<br/>Costs paid instead:<br/>· revocation must be propagated somehow<br/>· every region's clock must be right<br/>· the issuer's availability limits new LOGINS,<br/>  never existing traffic"]
    end
```

The multi-region comparison is the strongest architectural argument in the whole Session/Token debate, and it is often mis-stated as being about throughput. It is about **coordination**. A Session requires that the authority be reachable from wherever verification happens, so a globally distributed edge either pins users to regions, tolerates replication lag as spurious authentication failures, or pays inter-region latency on the login path. A Token requires only that public keys be distributed, which is a cache-fill problem with an hour-long tolerance.

Note also the failure-blast-radius inversion in that diagram's final box. With Sessions, the store being down means **all authenticated traffic fails**. With Tokens, the issuer being down means **no new logins succeed and all existing traffic continues** — degraded, bounded, and far more survivable during an incident. That difference matters more in practice than the per-request latency difference.

### The hybrid: stateless access Token, server-tracked refresh

The design almost every mature system converges on, and it is not a compromise — it is the correct answer to two different questions asked at two different frequencies.

| | Hot path (every request) | Cold path (every few minutes) |
|---|---|---|
| Carrier | Access Token, JWT, 5–15 minutes, `aud`-scoped | Refresh Token, opaque, single-use, long-lived — **or** a server-side Session record |
| Verification | Signature + claims, locally, no I/O | Store lookup at the issuer only |
| Frequency | Thousands per second per node | One per user per access-Token lifetime |
| Where state lives | Nowhere | One store, in one place, touched rarely |
| What it buys | Verification at every node in every region | Revocation, reuse detection, and **claim re-resolution** |

**Why this is genuinely "the best of both" rather than marketing.** Revocation is enforced at the refresh boundary: terminating the refresh Token (or the Session behind it) caps total remaining access at the access Token's residual lifetime — a bounded, small, *chosen* number — with no per-request lookup anywhere. And because the refresh exchange re-resolves claims from current [Grants](../../part-2-domain-model/10-grant-and-delegation/README.md), a Role revoked five minutes ago is gone from the next access Token without any revocation infrastructure at all.

**The parameter that makes or breaks it is the access-Token lifetime**, because that number *is* the revocation latency and therefore the blast radius:

| Access Token lifetime | Revocation latency | Verdict |
|---|---|---|
| 60 seconds (internal hops) | ≤ 60 s | Correct internally. Also the residual window after a Session is revoked ([Session](../../part-2-domain-model/07-session/README.md)) |
| 5–15 minutes (external clients, mobile) | ≤ 15 min | The standard answer. Refresh traffic is ~1 request per user per 10 minutes, which is negligible |
| 1 hour | ≤ 1 hour | Acceptable for read-only, low-value scopes. Not for anything that moves money or changes privilege |
| 24 hours or more | ≤ 24 hours | The design has no revocation. A terminated administrator retains access for a day |

**When to add a privilege-version check.** For privileged Principals the residual window may still be too long. The cheap mechanism from [Token](../../part-2-domain-model/08-token/README.md) is a `pv` claim compared against a current counter per request: a single tiny keyed read — far cheaper and far more cacheable than a full Session read — that invalidates on *privilege change* rather than requiring an explicit revocation call. That is the honest middle of the spectrum, and it should be described as what it is: stateful verification with self-describing claims. A JWT plus a mandatory per-request lookup is not stateless, and calling it stateless is what leads teams to believe they have removed a dependency they have not removed.

### The full placement spectrum

```mermaid
flowchart LR
    A["Pure Session<br/>store read per request<br/><br/>revocation: 1 request<br/>scaling: store-bound<br/>multi-region: hard"]
    B["Session at the edge,<br/>Token internally<br/><br/>one read at the edge,<br/>none downstream<br/>THE UI-to-service default"]
    C["Stateless access Token<br/>+ stateful refresh<br/><br/>revocation: ≤ token lifetime<br/>scaling: trivial<br/>multi-region: trivial"]
    D["Stateless access Token<br/>+ privilege-version read<br/><br/>revocation: 1 request<br/>one tiny keyed read<br/>for privileged principals"]
    E["Pure stateless Token,<br/>no refresh tracking<br/><br/>revocation: none<br/>acceptable ONLY for<br/>short-lived, low-value scopes"]
    A --> B --> C --> D
    C --> E
```

Positions along the spectrum: **B** for UI-to-service in a single-region or region-pinned deployment, because the edge is the one place a store is genuinely reachable and revocation matters most for humans. **C** for mobile, external API clients, and multi-region. **D** layered onto C for administrative and privilege-minting Principals. **E** only where the Token's blast radius is genuinely small and its lifetime genuinely short.

### Store choice and its failure semantics

The Session store is the one stateful component in this chapter, and its selection is a real architectural decision:

| Option | Read latency | Failure mode | Verdict |
|---|---|---|---|
| Primary relational database | 1–10 ms, competing with application queries | Session loss impossible; but authentication load lands on the most contended component | Only for low-traffic systems |
| In-memory cache, no persistence | 0.2–1 ms | A restart logs out every user simultaneously | Not acceptable — recoverable but loud, and it happens during deploys |
| In-memory cache with persistence and replication | 0.2–1 ms | Failover loses at most a few seconds of sessions | **The standard answer** |
| In-process memory with sticky routing | ~0 | Node loss logs out its users, deploys log out everyone, and load balancing is constrained | Avoid — the constraint outweighs the latency saved |

The important framing: **Session loss is a degradation, not data loss.** Everyone re-authenticates, which is loud, visible, and survivable. Sizing the store for durability-with-replication rather than perfect durability is therefore correct, and it is the reason an in-memory store with persistence beats a relational primary here despite being less durable.

The coupling to accept explicitly: with a Session architecture, the store's availability *is* the application's availability for authenticated traffic. That is the price of immediate revocation, and it should be stated in the design rather than discovered when the cache fails over. [Part IV, Chapter 10](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md) works through what a degraded mode can legitimately look like — and why "serve stale sessions from a local cache" is a different answer for a read endpoint than for a refund endpoint.

## Architecture / Flow

### The two topologies, side by side

```mermaid
flowchart TB
    subgraph A["ARCHITECTURE A — Session store per region"]
        subgraph PUBA["🌐 PUBLIC INTERNET"]
            BRA["Browser, routed by GeoDNS"]
        end
        subgraph RA1["🌍 eu-west"]
            EA1["Edge nodes ×40<br/>each reads the store per request"]
            SA1[("Session store eu-west<br/>in-memory + persistence + replicas")]
            APA1["App nodes ×200"]
            EA1 --> SA1
            EA1 --> APA1
        end
        subgraph RA2["🌎 us-east"]
            EA2["Edge nodes ×40"]
            SA2[("Session store us-east")]
            APA2["App nodes ×200"]
            EA2 --> SA2
            EA2 --> APA2
        end
        BRA -->|"Cookie: __Host-sid"| EA1
        BRA -.->|"failover / anycast flap<br/>lands here instead"| EA2
        SA1 <-.->|"async replication, 50-150 ms<br/>→ a fresh session may 401 in the other region"| SA2
    end
```

```mermaid
flowchart TB
    subgraph B["ARCHITECTURE B — stateless verification anywhere, state only at the refresh boundary"]
        subgraph PUBB["🌐 PUBLIC INTERNET"]
            BRB["Client (mobile / SPA via BFF)"]
        end
        subgraph RB1["🌍 eu-west"]
            EB1["Edge + app nodes<br/>verify locally with cached JWKS<br/>NO store in the request path"]
        end
        subgraph RB2["🌎 us-east"]
            EB2["Edge + app nodes<br/>verify locally with cached JWKS"]
        end
        subgraph RB3["🌏 ap-south"]
            EB3["Edge + app nodes<br/>verify locally with cached JWKS"]
        end
        subgraph HOME["🏢 ONE REGION — the only stateful component"]
            AZ["Authorization server<br/>mints Tokens, KMS-signed"]
            RTS[("Refresh-token store<br/>hashed · single-use · rotation family ·<br/>touched once per user per 10 min")]
            PVS[("Privilege-version counters<br/>tiny keyed reads,<br/>only for privileged principals")]
            JWK["JWKS endpoint"]
            AZ --> RTS
            AZ --> PVS
            AZ --> JWK
        end
        BRB -->|"Authorization: Bearer access-token"| EB1
        BRB -->|"same Token verifies here too"| EB2
        BRB -->|"and here"| EB3
        JWK -.->|"public keys, hourly"| EB1
        JWK -.->|public keys| EB2
        JWK -.->|public keys| EB3
        BRB -.->|"── refresh, once per 10 min ──<br/>the ONLY call that touches state"| AZ
        EB1 -.->|"pv check for admin principals only"| PVS
    end
```

Read the two diagrams as a single argument. Architecture A has a stateful component in the request path of *every* authenticated request, replicated per region, with cross-region consistency as an unavoidable design problem. Architecture B has a stateful component in the path of *one request per user per access-Token lifetime*, in one region, and the hot path touches nothing shared. The refresh call is roughly three orders of magnitude rarer than the requests it enables, which is why concentrating all the state there is the right trade.

What Architecture B gives up is visible too: revocation is bounded by the access-Token lifetime rather than by one request, and every region's clock must be correct or `exp`/`nbf` are evaluated wrongly ([Part IV, Chapter 8](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)).

### One request in each architecture, and one revocation

```mermaid
sequenceDiagram
    autonumber
    participant CL as Client
    participant EA as Edge node, Architecture A
    participant SS as Session store
    participant EB as Edge node, Architecture B
    participant AZ as Authorization server
    participant RTS as Refresh-token store
    participant ADM as Admin

    Note over CL,EA: ── Architecture A: verification is a network read ──
    CL->>EA: GET /invoices Cookie: __Host-sid=8f3a
    EA->>SS: read 8f3a
    SS-->>EA: active · roles resolved from CURRENT state
    Note over EA: conditional touch: persist last_active_at only if<br/>it would advance by more than 60 s
    EA-->>CL: 200

    Note over CL,EB: ── Architecture B: verification is local computation ──
    CL->>EB: GET /invoices Authorization: Bearer <jwt exp +8m>
    Note over EB: verify signature with the cached JWKS key for this kid,<br/>iss, aud, exp/nbf on THIS node's clock.<br/>No network call. Claims are as of minting.
    EB-->>CL: 200

    Note over ADM,SS: ── revocation in A: immediate ──
    ADM->>SS: revoked_at = now, reason = ADMIN_TERMINATED
    CL->>EA: next request with the same sid
    EA->>SS: read 8f3a
    SS-->>EA: revoked
    EA-->>CL: 401 — effective within ONE request, globally

    Note over ADM,RTS: ── revocation in B: bounded, not immediate ──
    ADM->>RTS: revoke the refresh-token family for this subject
    CL->>EB: request with the still-valid access Token
    EB-->>CL: 200 — genuinely valid until exp. This is the residual window.
    CL->>AZ: POST /token grant_type=refresh_token (at exp)
    AZ->>RTS: look up
    RTS-->>AZ: revoked
    AZ-->>CL: 400 invalid_grant → re-authentication required
    Note over CL,AZ: total access after revocation = the access Token's remaining lifetime.<br/>A chosen number — which is why the number is a security parameter.<br/>For privileged principals, add a pv check and it drops to one request.
```

The final note is the chapter's practical conclusion. The hybrid does not eliminate revocation latency; it converts it from an unbounded, unstated property into a bounded, chosen one — and it provides a cheap escalation path (the privilege-version read) for exactly the Principals where the bound is too loose.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| UI-to-service carrier | Session everywhere / Token everywhere / Session at the edge, Token internally | Session at the edge, Token internally. The edge is the one place a store is genuinely reachable, revocation matters most for humans, and an `HttpOnly` cookie is the safest browser storage. Internal hops get short audience-scoped Tokens. |
| Session store technology | Relational primary / in-memory without persistence / in-memory with persistence and replication | In-memory with persistence and replication. Session loss is a degradation, not data loss, so perfect durability is not worth the per-request latency of a relational primary — and no persistence means every restart is a global logout. |
| In-process sessions with sticky routing | Fastest possible read / external store | External store. Sticky routing constrains load balancing, makes deploys log everyone out, and turns node loss into user-visible logout. |
| Sliding-expiry writes | Touch on every request / conditional touch at coarse granularity | Conditional. Per-request writes create a per-user hot key and convert a read-mostly store into a write-heavy one, for accuracy nobody perceives. |
| Multi-region session state | Replicate synchronously / replicate asynchronously / pin users to a home region | Pin users to a home region and accept re-login on failover, *or* move to stateless verification. Async replication produces spurious 401s during exactly the events (failover, anycast flaps) when users are least tolerant. |
| Access Token lifetime | Hours / 5–15 minutes / 60 seconds internally | 5–15 minutes externally, 60 seconds internally. Lifetime is the revocation latency, and refresh traffic at 10 minutes is about one request per user per 10 minutes — negligible against the requests it enables. |
| Revocation for privileged Principals | Rely on the lifetime bound / add a privilege-version check | Add the `pv` check. One tiny keyed read, invalidates on the actual triggering event, and drops the window to a single request — and describe it accurately as stateful verification rather than as stateless. |
| Per-request denylist checks | Add them for safety / only for targeted incident response | Only for targeted response. A mandatory per-request revocation lookup is a Session store with extra cryptography, and pretending otherwise means an unacknowledged dependency in the hot path. |
| Store availability coupling | Treat as acceptable / design a degraded mode | State it in the design. With Sessions, store down means all authenticated traffic fails; with Tokens, issuer down means no new logins and all existing traffic continues. That inversion should be a conscious choice, not a discovery. |
| Service-to-service carrier | Reuse the Session store / Tokens | Tokens. A store reachable by every workload in every region is not a design that survives, and an opaque reference carries nothing a downstream hop can authorize on. |

## Interview Angle

- The question is usually posed as "JWT or session?" and the strong move is to reframe it as a placement question: does verification happen by reading a shared store or by computing locally, and what does each cost at the node count and region count in scope.
- Multi-region is the argument that actually settles it, and most candidates never reach it. A Session requires the authority to be reachable from wherever verification happens, so the options are region pinning, replication lag surfacing as spurious 401s, or inter-region latency on login. A Token needs only cached public keys.
- The failure-blast-radius inversion is high signal: Session store down means all authenticated traffic fails; issuer down means only new logins fail. Naming that unprompted shows the operational consequence has been thought about, not just the happy path.
- Expect "so the hybrid gives you both?" The precise answer is that it converts revocation latency from unbounded and unstated into bounded and chosen, and the boundary where state lives is the refresh exchange — which is also where claims get re-resolved.
- The sliding-write problem is a small detail that reliably indicates production experience: naive `last_active_at` updates make the store write-heavy with a per-user hot key, and the fix is a conditional touch at coarse granularity.
- Volunteering the privilege-version claim for administrative Principals — one tiny keyed read, invalidates on privilege change rather than on an explicit revocation call — is stronger than the standard "we'd maintain a denylist."
- A weak answer is "JWTs, because stateless scales." It skips revocation entirely, and the follow-up ("the user clicks log out — what happens?") has no good answer if the number was never chosen.

## Key Takeaways

- The architectural difference is one sentence each: a Session puts a stateful store in the request path of every authenticated request; a Token puts a public key in every verifier's memory. Everything else follows.
- With a Session, the verifier and the authority are different machines, so verification inherits the store's latency, availability, and capacity. With a Token, the verifier *is* the authority until `exp` — which is the same fact as "the issuer cannot take it back."
- Session stores scale fine within one region. The real limit is coordination across regions: pinning users to a home region, tolerating replication lag as spurious 401s, or paying inter-region latency on login are the only three options.
- Failure blast radius inverts between the two. Session store down means all authenticated traffic fails. Issuer down means no new logins and all existing traffic continues.
- The hybrid — stateless access Token on the hot path, server-tracked refresh Token or Session record at a boundary touched once per lifetime — is the converged answer. The refresh exchange enforces revocation *and* re-resolves claims from current Grants.
- Access-Token lifetime is the revocation latency and therefore a security parameter: 60 seconds internally, 5–15 minutes externally, and anything measured in days is a design with no revocation.
- For privileged Principals, a privilege-version claim compared against a small keyed counter drops the window to one request at a fraction of a Session read's cost — and it is honestly described as stateful verification with self-describing claims.
- A mandatory per-request denylist or introspection check is a Session store with extra cryptography. That is sometimes the right design and must not be called stateless.
- Session loss is a degradation, not data loss, which is why an in-memory store with persistence and replication beats a relational primary here — and why no persistence at all is unacceptable, since every restart becomes a global logout.
- Next: [Authorization Middleware and Enforcement Points](../09-authorization-middleware-and-enforcement-points/README.md) — having settled how the Principal arrives, where the decisions about it are actually applied.
