# Token

> A signed value that has left the building. Its lifecycle is the Session's minus exactly one transition, and every technique for adding that transition back works by reintroducing the state a Token was chosen to avoid.

**Depends on:** [Credential](../03-credential/README.md), [Session](../07-session/README.md), [Principal](../02-principal/README.md), [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md)
**Used by:** [Scope and Claim](../09-scope-and-claim/README.md), [Grant and Delegation](../10-grant-and-delegation/README.md), [Part III — OAuth2/OIDC Flows Deep Dive](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md), [Part IV — Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [Part IV — Clock Skew and Token Expiry](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md), [Part VI — Mobile App OAuth2/OIDC](../../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)
**Trust relationship:** service-to-service and service-to-external-service primarily; also UI-to-service for mobile and native clients. A Token is the only Carrier that crosses a boundary where the [Session](../07-session/README.md) store is unreachable.

## Core Idea

A **Token** is a self-contained, portable artifact — usually signed — carrying a [Principal](../02-principal/README.md)'s [Claims](../09-scope-and-claim/README.md), verifiable by a party that never contacted the issuer. [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) argued why that property is worth its cost; this chapter models the entity.

The modelling consequence stated in [Chapter 1](../01-entities-aggregates-relationships/README.md) is the frame for everything below: **a minted Token belongs to no aggregate.** The system holds no copy it controls, so no invariant can be maintained over it. Every field is fixed at minting, every verifier decides independently, and the only mutable state associated with it lives somewhere else entirely — a denylist row, a privilege-version counter, a rotated signing key.

## Concept

### Structure

Three base64url segments joined by dots: header, payload, signature. The header names the algorithm and key; the payload carries the claims; the signature covers the first two.

```json
// payload of an internal access Token — decoded, illustrative
{
  "iss": "https://auth.handbook.example",        // who minted it — MUST be validated
  "sub": "u_5512",                               // the Identity reference
  "aud": "payments-api",                         // who it is FOR — MUST be validated, per callee
  "exp": 1786512060,                             // expiry, seconds since epoch (60s from iat here)
  "iat": 1786512000,
  "jti": "01JW3K8QZ4",                           // unique id — denylist key, replay guard, audit correlation
  "scope": "invoices:read invoices:refund",      // what THIS carrier may do
  "https://handbook.example/tenant": "acme",     // custom claims are namespaced, per §5 of the style guide
  "https://handbook.example/roles": ["support_agent", "refund_approver"],
  "https://handbook.example/amr": ["pwd", "webauthn"],
  "https://handbook.example/sid": "8f3a...",     // the Session that authorized this Token
  "https://handbook.example/pv": 7               // privilege version — the cheap revocation lever
}
```

Two things about this payload that are design decisions rather than syntax. It is **signed, not encrypted** — anyone who obtains it reads every claim, so a Token is never a place to put anything confidential, and "tenant" and "roles" being visible is accepted rather than overlooked. And custom claims are **namespaced** rather than bare, because a bare `roles` claim collides the moment two issuers are federated and there is no way to tell whose `roles` won.

The one field with no semantic content is the most operationally useful: `jti`. It is the denylist key, the replay guard for single-use tokens, and the correlation identifier that ties a request in one service's logs to the [Audit](../11-audit-log/README.md) record in another. A Token minted without a `jti` cannot be revoked individually and cannot be traced.

Registered claims, per RFC 7519, and what each is actually for:

| Claim | Meaning | If unvalidated |
|---|---|---|
| `iss` | Issuer | A staging issuer's Token, or another tenant's federated IdP, is accepted in production |
| `sub` | Subject — the Identity reference | Not a validation target; it is the answer |
| `aud` | Intended recipient | The analytics service's Token is replayed against payments — the confused-deputy variant from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) |
| `exp` | Expiry | A six-month-old Token still works; logout and session expiry are fiction |
| `nbf` | Not-before | Pre-dated Tokens are accepted early |
| `iat` | Issued-at | Cannot compute Token age independently of `exp`, so freshness policies ("re-authenticated within 5 minutes") are unenforceable |
| `jti` | Unique identifier | No individual revocation, no replay detection, no cross-service correlation |

The complete verification list — signature with a *pinned* algorithm and key, `iss`, `aud`, `exp`/`nbf`, and revocation state — is all Authentication. [Part I, Chapter 2](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md) owns the argument that passing all five authorizes nothing, and it is not repeated here beyond the reminder that the Principal produced by verification is the *input* to a decision that has not yet been made.

### Three kinds of Token, and the one that is routinely misused

| | **Access Token** | **Refresh Token** | **ID Token (OIDC)** |
|---|---|---|---|
| Presented to | Resource servers (APIs) | Only the issuer's token endpoint | Nobody — consumed by the client that requested it |
| Answers | "may this bearer do this?" | "mint me a new access Token" | "who signed in, how, and when?" |
| Audience | The resource server (`aud: payments-api`) | The authorization server | The **client application** (`aud: <client_id>`) |
| Format | JWT or opaque reference | Opaque, high-entropy, stored hashed | Always a JWT |
| Lifetime | 2–15 minutes (seconds internally) | Days to months, single-use with rotation | Minutes; used once at sign-in |
| Revocable | Not natively | Yes — it is server-side state | Irrelevant; never presented for access |
| Really a | Token | **[Credential](../03-credential/README.md)** — verified against server state, hashed at rest, rotatable | Authentication *receipt* |

The misuse worth naming explicitly, because it appears in production regularly: **an ID Token is not an API credential.** Its audience is the client application, not any API, so a resource server that accepts it has accepted a Token minted for someone else — which means `aud` validation was either absent or wrong. It also carries no [Scope](../09-scope-and-claim/README.md), so a service that authorizes on an ID Token has no delegation ceiling at all. The correct reading: the ID Token tells the *client* that sign-in happened and with what factors; the access Token is what goes to APIs. Full OIDC flow treatment, including `nonce` and the code exchange, is [Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md).

The second row deserves its own statement: a refresh Token behaves as a Credential in every respect that matters, and modelling it as one — hashed at rest, single-use, rotated on each exchange, with reuse detection revoking the whole family — is what produces the correct handling described in [Credential](../03-credential/README.md) and [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md).

### Structured versus opaque

Not every Token is a JWT. An **opaque (reference) Token** is a random string the issuer resolves internally, and the resource server validates it by calling the issuer's introspection endpoint (RFC 7662). This is a Token in the OAuth2 sense and a [Session](../07-session/README.md) in this book's sense: verification requires a lookup, revocation is immediate, and claims are current.

The choice follows the boundary, exactly as it does for Sessions:

- **Opaque** where the verifier can cheaply reach the issuer and revocation matters more than independence — public API platforms issuing Tokens to external clients, where the issuer *is* the resource server's organization.
- **Structured (JWT)** where verification must happen at many hops with no shared dependency — internal service-to-service propagation.

The honest framing for a hybrid ("JWT plus mandatory introspection or denylist check on every request") is the one from [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md): that is stateful verification with self-describing claims. It is frequently the right design, and calling it stateless is what leads teams to believe they have avoided a dependency they have not avoided.

### Lifecycle

A Token's lifecycle is a state machine, and this chapter uses the same borrowed vocabulary as [Session](../07-session/README.md) — the **State-Machine and Lifecycle handbook**'s **State**, **Transition**, and **Guard** — for the same reason [ARCHITECTURE.md](../../ARCHITECTURE.md) gives: it is the correct model and re-deriving it would be duplication. The difference from the Session's machine is structural and is the point of drawing it.

```mermaid
stateDiagram-v2
    [*] --> Minted : issuance<br/>[Guard: Session active OR Credential verified;<br/>requested audience permitted;<br/>requested Scope ⊆ Principal's privilege]<br/>Action: sign; record jti, aud, exp, sid
    Minted --> Accepted : a verifier validates it<br/>[Guard: signature with PINNED alg + key,<br/>iss matches, aud matches THIS service,<br/>nbf ≤ now < exp on the VERIFIER's clock]
    Accepted --> Accepted : reused, at any hop, any number of times.<br/>The issuer cannot observe or prevent this.
    Accepted --> Expired : exp passes — independently, per verifier, per clock
    Minted --> Expired : never presented
    Expired --> [*]

    note right of Accepted
        There is no Revoked State here.
        The Token is not inside any aggregate,
        so no transition can be applied to it.
        Revocation exists only if external state
        is added back: a jti denylist, a privilege
        version compared per request, or signing-key
        rotation. Each of those transitions belongs
        to a DIFFERENT entity, not to the Token.
    end note
```

Three differences from the [Session](../07-session/README.md)'s machine, each with a consequence:

**No `Revoked` transition.** The Session's machine has one because the server holds the object. The Token's does not because the object is gone. This is not an omission to be fixed within the diagram — it is the tradeoff, drawn.

**`Expired` fires per verifier, on the verifier's clock.** A Session expires once, according to the store's clock. A Token expires N times, according to N clocks, which means a node with skewed time either accepts an expired Token or rejects a valid one. Clock skew is a correctness dependency of stateless verification rather than an edge case, and it is [Part IV, Chapter 8](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md).

**`Accepted → Accepted` is unobservable to the issuer.** The Session's self-transition is a write the server sees, which is what makes `last_active_at`, anomaly detection, and idle timeout possible. A Token's reuse produces no signal at the issuer at all, so "this Token has been used from four countries" is a question only the verifiers can answer, and only if they emit it.

### Putting revocation back, and what each option actually costs

| Mechanism | State added | Revocation latency | Cost |
|---|---|---|---|
| Short lifetime (baseline) | None | ≤ remaining lifetime | The exposure window is bounded, not closed. Internal audiences take 60 seconds; external access Tokens 5–15 minutes |
| `jti` denylist | A revocation set every verifier consults | One propagation interval | Reintroduces a lookup — cheap, since the set holds only revocations and is small and cacheable, but the independence property is gone |
| Privilege version (`pv`) claim | One counter per Principal, read per request | One request | The best middle ground: a tiny keyed read instead of a full Session read, and it invalidates on *privilege change* rather than requiring explicit revocation |
| Revocation broadcast | A subscription per verifier plus a local denylist | Propagation lag (seconds) | The Event/Notification handbook's delivery problem wearing an auth costume — [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md) |
| Signing-key rotation | None new | Immediate | Blunt: invalidates every Token signed with that key at once. Reserved for key compromise |
| Sender-constrained Tokens (mTLS-bound, DPoP) | A key per client | Does not revoke — prevents replay | A stolen Token is useless without the client's key. Orthogonal to revocation and strictly better where clients can hold a key |

The privilege-version row is the one most worth adopting and least often mentioned. Bumping `pv` on the Principal whenever a [Grant](../10-grant-and-delegation/README.md) changes, and comparing the Token's `pv` against the current value per request, converts an unbounded staleness window into a one-request one — at the cost of a single-key read that caches far better than a Session lookup. It also revokes for the *right reason*: a role change should invalidate stale claims automatically, without anyone remembering to call a revocation API.

### Audience scoping and re-minting

`aud` is the field that keeps Token propagation bounded, and the rule from [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) is a domain rule here: **a Token is re-minted with a new audience at each hop, never forwarded onward unchanged.**

```mermaid
flowchart LR
    S["Session at the edge"] -->|"mint aud: orders-api, exp 60s"| T1["Token A"]
    T1 --> OS["Order service<br/>verifies aud = orders-api"]
    OS -->|"mint aud: payments-api, exp 60s,<br/>same sub, Scope narrowed"| T2["Token B"]
    T2 --> PS["Payment service<br/>verifies aud = payments-api"]
    OS -.->|"❌ forwarding Token A onward"| BAD["Any service holding Token A<br/>could call any service that accepts it.<br/>One omni-audience Token turns any single<br/>compromised service into every service."]
```

Re-minting costs an issuance call per hop and buys the property that a Token stolen from one service is useless against another. The alternative — one omni-audience internal Token — is the internal equivalent of an over-scoped API key. Where per-hop minting latency is unacceptable, the compromise is audience *lists* narrowed to the actual call path rather than a wildcard, which is worse than re-minting and much better than `aud: internal`.

### Size is a real constraint

Every claim is paid for on every request, on every hop. A Token carrying an expanded Permission list, a full user profile, and a group membership array reaches several kilobytes, exceeds default header limits in proxies (commonly 4–8 KB), and multiplies across fan-out. This is the concrete reason [Principal](../02-principal/README.md) carries Role *names* rather than expanded Permissions: the expansion happens once at the decision point against a cached catalog, not once per hop on the wire.

## Architecture / Flow

Minting and verification across two boundaries, with the issuance record that makes revocation and audit possible.

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser
    participant GW as Edge gateway
    participant AS as Auth service (issuer)
    participant KMS as KMS (private key, non-exportable)
    participant IT as issued_tokens (metadata only)
    participant OS as Order service
    participant PS as Payment service

    Note over BR,GW: ── public internet ──
    BR->>GW: GET /invoices/9f2 + Cookie: sid=8f3a
    GW->>AS: mint internal Token for this Session, aud=orders-api
    Note over AS: Guard: Session active, not revoked,<br/>Scope ⊆ Principal's privilege
    AS->>KMS: sign(header.payload)
    KMS-->>AS: signature — the private key never leaves KMS
    AS->>IT: record { jti, sub, aud, exp, sid, pv } — NOT the Token itself
    AS-->>GW: access Token (JWT, exp 60s)
    Note over GW,OS: ── internal network ──
    GW->>OS: Authorization: Bearer <jwt aud=orders-api>
    Note over OS: verify: pinned alg + kid from cached JWKS,<br/>iss, aud=orders-api, nbf/exp on local clock,<br/>pv matches current → Principal reconstructed
    OS->>AS: mint Token for aud=payments-api (re-mint, not forward)
    AS-->>OS: access Token (exp 60s, Scope narrowed)
    OS->>PS: Authorization: Bearer <jwt aud=payments-api>
    Note over PS: same verification, different audience.<br/>A Token stolen from OS is useless here.
    PS-->>OS: 200
```

Three things this flow encodes. The private key never leaves the KMS, so a compromised auth-service host cannot mint Tokens after eviction — the widest blast radius in the architecture, per [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), and the subject of [Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md). Verifiers use a **cached JWKS** selected by the header's `kid`, which is what makes key rotation an overlap rather than a cutover and what keeps verification free of a per-request issuer dependency. And `issued_tokens` records metadata, never the Token: storing the artifact would be storing a live bearer Credential for no benefit, since the metadata is what revocation and audit actually need.

## Data Shape

Two structures, both small, and both about Tokens rather than *being* Tokens.

```
issued_tokens                  -- issuance metadata; the Token itself is NEVER stored
  jti          text PK
  identity_id  uuid FK
  session_id   text FK NULL    -- the Session that authorized it; NULL for client-credentials
  audience     text            -- one row per audience: re-minting is visible here
  scope        text            -- what this carrier was capped at
  issued_at    timestamptz
  expires_at   timestamptz
  privilege_ver int             -- pv at minting; compared against current on verification

token_denylist                 -- only revocations, so it stays small and cacheable
  jti          text PK
  revoked_at   timestamptz
  reason       text            -- LOGOUT | SESSION_REVOKED | CREDENTIAL_COMPROMISED | ADMIN
  expires_at   timestamptz     -- evict once past the Token's own exp; the list self-prunes
```

The one paragraph of justification: `issued_tokens` exists so that "which Tokens did this Session authorize, for which audiences, and are any still valid" is answerable — the cascade question from [Session](../07-session/README.md) — and so that an unusual audience pattern is visible as data. `token_denylist` is deliberately a *revocation* list rather than a validity list: it holds only exceptions, so it is orders of magnitude smaller than a Session store, it caches well at every verifier, and every row can be evicted the moment the Token would have expired anyway. A design that instead lists valid Tokens has rebuilt the Session store with extra cryptography.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Structured vs opaque | JWT everywhere / opaque with introspection / hybrid | JWT for internal propagation where no shared dependency is tolerable; opaque for external API platforms where the issuer is reachable and revocation matters more. A hybrid is fine, provided it is called stateful verification rather than stateless. |
| Signing algorithm | `HS256` shared secret / `RS256`/`ES256` asymmetric | Asymmetric, always, when more than one party verifies. A shared secret makes every verifier a minter ([Credential](../03-credential/README.md)). Pin the algorithm at the verifier and never read it from the header. |
| Access Token lifetime | Minutes / hours / days | Seconds internally (60s per hop), minutes externally (5–15). Lifetime *is* the revocation latency and therefore *is* the blast radius; it is not a performance knob. |
| Revocation approach | Short lifetime only / denylist / privilege version | Short lifetime as the floor; privilege version for anything privileged, because it invalidates on the actual triggering event and costs one small keyed read. Explicit denylists for targeted incident response. |
| Audience | One internal audience / re-mint per callee | Re-mint. A universally accepted internal Token turns any single compromised service into every service. |
| Claim contents | Everything a service might need / the minimum plus references | Minimum. Expanded Permission sets, profiles, and group arrays blow past proxy header limits and multiply on every hop; expand from a cached catalog at the decision point instead. |
| Storing minted Tokens | Persist for revocation and audit / persist metadata only | Metadata only. Storing the artifact creates a store of live bearer Credentials with no added capability. |
| Bearer vs sender-constrained | Bearer (simple) / mTLS-bound or DPoP | Sender-constrained for high-value APIs and internal hops where clients can hold a key. It removes the property that possession alone is sufficient, which is the root of the entire replay class. |
| Refresh Token handling | Long-lived and reusable / single-use with rotation and reuse detection | Single-use with rotation. Reuse is the one reliable theft signal in the whole design, and detecting it must revoke the family. |

## Interview Angle

- "What do you validate on a JWT?" has a complete answer — pinned algorithm and key, `iss`, `aud`, `exp`/`nbf`, revocation state — and a required follow-on: all five are Authentication, and the Principal they produce has been authorized for nothing.
- The lifecycle contrast is the highest-value thing to say. The Token's state machine has no `Revoked` transition because the Token is not inside any aggregate the system controls, and every remedy (denylist, `pv`, broadcast, key rotation) works by adding state back somewhere else. Candidates who claim JWTs are "stateless and revocable" have not held both halves at once.
- Volunteering the privilege-version claim as the middle ground — one small keyed read, invalidates automatically on any Grant change, bounds staleness to a single request — is a strong differentiator over the standard "we'd use a denylist" answer.
- ID Token misuse is a reliable trap: "the mobile app sends us the ID Token, we validate it, done." Wrong, and the reason is precise — its `aud` is the client, it carries no Scope, and accepting it means `aud` validation is broken by design.
- Naming `aud` re-minting per hop, rather than forwarding one internal Token, connects Token to [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) and pre-empts "so any service can call any other with that token?"
- Two details almost nobody raises: `exp` is evaluated on each verifier's own clock, making skew a correctness dependency rather than an operational nuisance; and Tokens are signed, not encrypted, so every claim is readable by anyone who obtains one.
- A weak answer treats a refresh Token as a longer access Token. It is a Credential: hashed at rest, single-use, rotated, with reuse detection revoking the family.

## Key Takeaways

- A minted Token belongs to no aggregate. Its claims are frozen, each verifier decides independently, and the system holds nothing it can change — which is the whole content of the [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md) tradeoff.
- Its lifecycle — Minted → Accepted → Expired — has no `Revoked` transition. Denylists, privilege-version claims, revocation broadcasts, and key rotation all add that transition back by adding state to a *different* entity.
- `Expired` fires once per verifier on that verifier's clock, so clock skew is a correctness dependency of stateless verification. And `Accepted → Accepted` is invisible to the issuer, so a Token's reuse produces no signal where it was minted.
- Registered claims each defend something specific: `iss` against foreign issuers, `aud` against cross-service replay, `exp`/`nbf` against stale and pre-dated use, `jti` against untraceable and unrevocable Tokens. Custom claims are namespaced to survive federation.
- Access, refresh, and ID Tokens are three different entities. An ID Token is an authentication receipt addressed to the *client* and is never an API credential; a refresh Token is a Credential and should be modelled as one.
- Re-mint per audience at each hop. One omni-audience internal Token converts any single compromised service into every service.
- Token size is paid on every hop: carry Role names and references, not expanded Permission sets and profiles.
- Persist issuance metadata (`jti`, `aud`, `exp`, session ref, `pv`), never the Token. A denylist holds only revocations, so it stays small, caches well, and self-prunes at `exp`.
- Next: [Scope and Claim](../09-scope-and-claim/README.md) — what a Token's bearer may do, and why that is not the same question as what the Principal may do.
