# Sessions vs Tokens

> One choice — does the verifier look something up, or does it check a signature — and every other property follows from it: revocation, scalability, where verification happens, and what logout actually means.

**Depends on:** [Identity vs Authentication vs Authorization](../02-identity-vs-authentication-vs-authorization/README.md), [Authentication Models](../03-authentication-models/README.md), [Privilege and Least Privilege](../05-privilege-and-least-privilege/README.md)
**Used by:** [Trust Boundaries](../07-trust-boundaries/README.md), [Part II — Session](../../part-2-domain-model/07-session/README.md), [Part II — Token](../../part-2-domain-model/08-token/README.md), [Part III — Session vs Token Architecture](../../part-3-architecture/08-session-vs-token-architecture/README.md), [Part IV — Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
**Trust relationship:** UI-to-service primarily for Sessions; service-to-service and service-to-external-service are almost always Token-based — this chapter argues why that split is correct rather than historical

## Core Idea

Authentication happens once; requests keep arriving. Something must stand in for the Credential on every subsequent request, and there are exactly two shapes for it.

A **Session** is server-held state referenced by an opaque value the client returns. The reference carries no information; all meaning lives on the server, so every request costs a lookup and every revocation costs one write.

A **Token** is a self-contained signed artifact carrying the Principal's claims. The verifier needs no lookup — only a public key — so verification distributes to every node and every hop, and the claims are frozen at issue time. Revocation has no natural home, because the artifact is valid by construction until it expires.

That is the whole tradeoff: **revocation ease versus verification independence**. Every other difference is downstream.

## Concept

### The structural difference

```mermaid
flowchart TB
    subgraph SESS["Session — opaque reference + server state"]
        SC["Client holds:<br/>sid=8f3a...  (random, meaningless)"]
        SS["Server holds:<br/>{sid → principal, roles, tenant,<br/>created_at, last_seen, device, csrf}"]
        SC -->|"every request:<br/>lookup by sid"| SS
        SS -->|"row present and not expired<br/>→ Principal"| SP["Principal materialized<br/>from current server state"]
    end
    subgraph TOK["Token — self-contained signed claims"]
        TC["Client holds:<br/>eyJhbGciOi... containing<br/>{sub, iss, aud, exp, roles, scope}"]
        TK["Verifier holds:<br/>the issuer's public key (JWKS)"]
        TC -->|"every request:<br/>verify signature + claims"| TK
        TK -->|"no I/O, no shared state"| TP["Principal materialized<br/>from claims frozen at issue time"]
    end
```

The phrase that matters in each box is the last one. A Session materializes the Principal from **current** server state — so a Role revoked ten seconds ago is already absent, and disabling the account terminates access immediately. A Token materializes the Principal from **claims as they were when the Token was minted** — so a Role revoked ten seconds ago is still asserted on the wire until the Token expires.

This is not a bug in JWTs. It is the defining property: independence from the issuer at verification time necessarily means independence from the issuer's *current* state.

### Where each is verified

The property with the largest architectural consequence, and the reason the trust relationship decides the choice.

```mermaid
flowchart LR
    subgraph PUB["Public internet"]
        B["Browser"]
    end
    subgraph EDGE["Edge"]
        GW["Gateway"]
    end
    subgraph INT["Internal network"]
        SESSTORE[("Session store<br/>Redis / DB")]
        S1["Service A"]
        S2["Service B"]
        S3["Service C"]
    end

    B -->|"Cookie: sid=opaque"| GW
    GW -->|"lookup sid — network round trip,<br/>availability-critical dependency"| SESSTORE
    GW -->|"Principal as short-lived signed JWT"| S1
    S1 -->|"JWT — verified locally with cached JWKS,<br/>no lookup, no shared dependency"| S2
    S2 -->|JWT| S3
```

A Session requires that every verifier can reach the Session store. That is achievable at one edge inside one network; it is not achievable across nineteen services in three regions, and it is impossible across an organizational boundary. Hence the standard architecture, which is not a compromise but the correct answer to two different problems: **Session at the edge, Token internally**. The Session is exchanged for a short-lived Token exactly once, at the boundary where the topology changes.

The corollary is a rule stated as a defect elsewhere in this book: an opaque Session cookie is never forwarded past the edge. It is meaningless to a service that cannot reach the store, and forwarding it hands every downstream hop a Credential that can act as the user everywhere.

### What logout means

The clearest way to see the difference is to ask what happens when a user clicks "log out."

**Session:** delete the row. The next request presents a `sid` that resolves to nothing and gets a 401. Access ends within one request, globally, with no propagation problem. "Log out of all devices" is `DELETE FROM sessions WHERE principal_id = ?` — one statement.

**Token:** nothing happens on the server, because the server holds nothing. The client is asked to discard the Token. If a copy exists anywhere — in an attacker's possession, in a proxy's cache, in a mobile app's storage, in a log — it remains valid until `exp`. The Token was minted with a promise of validity, and the issuer has no channel to withdraw it.

The available remedies for the Token case, and their honest costs:

| Remedy | Mechanism | Cost |
|---|---|---|
| Short lifetime | Access Token lives 2–15 minutes; a refresh Token (which *is* stateful and revocable) mints replacements | The exposure window is now bounded by lifetime, not eliminated. This is the standard answer and it is a bound, not a fix. |
| Denylist by `jti` | Every verifier checks revoked Token IDs before accepting | Reintroduces the lookup that made Tokens stateless. Cheaper than a Session store (list is small, cacheable, only revocations) but the independence property is gone. |
| Revocation broadcast | Publish revocation events; verifiers maintain a local denylist | Eventual consistency: the window is now propagation lag, not Token lifetime. This is [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), and it is the Event/Notification handbook's delivery problem wearing an auth costume. |
| Version/epoch claim | Token carries `pv: 7`; verifiers compare against the Principal's current privilege version | Requires a fast read of the version per request — a much cheaper lookup than a Session read, and a genuinely good middle ground |
| Key rotation | Rotate the signing key, invalidating every Token signed with it | Blunt: logs out every user at once. Reserved for signing-key compromise. |

The position: **do not choose a stateless Token and then bolt on a denylist without admitting the tradeoff was reversed.** A Token plus a mandatory per-request revocation check is a Session with extra cryptography. That is sometimes the right design — the claims travel with the request, which a Session reference cannot do — but the honest framing is "stateful verification with self-describing claims," not "stateless."

### Revocation latency is a design parameter

Every design has a non-zero window between "access should have ended" and "access actually ends." Making it explicit turns an argument into a decision:

| Design | Revocation latency |
|---|---|
| Session, store read per request | One request (effectively immediate) |
| Session, Principal cached in-process for 30s | ≤ 30 seconds |
| Token, 5-minute lifetime, no denylist | ≤ 5 minutes |
| Token, 30-minute lifetime, no denylist | ≤ 30 minutes |
| Token, 1-hour lifetime + revocation broadcast | ≤ propagation lag (typically seconds) |
| Token, 30-day lifetime, no revocation path | ≤ 30 days — the design has no revocation |
| mTLS workload cert, 1-hour lifetime | ≤ 1 hour (CRL/OCSP rarely deployed inside meshes; short lifetime *is* the mechanism) |

The choice is driven by what the Credential can do, which is the blast-radius reasoning from [Chapter 5](../05-privilege-and-least-privilege/README.md). A read-only analytics Token with a one-hour life is fine. An admin Token with a one-hour life and no revocation path means a fired administrator retains full access for an hour, which for most organizations is unacceptable — so administrative actions get Sessions, or Tokens with a version check, or step-up re-authentication per action.

### Two lifecycles, borrowed vocabulary

A Session and a Token each have their own lifecycle, and this is the one place in Part I where a state diagram is the right tool. The vocabulary is deliberately borrowed from the State-Machine handbook rather than re-derived.

```mermaid
stateDiagram-v2
    [*] --> Active : Authentication succeeds → Session created
    Active --> Active : request within idle timeout<br/>(last_seen refreshed)
    Active --> Elevated : step-up authentication<br/>(amr upgraded, elevation Grant attached)
    Elevated --> Active : elevation expires
    Active --> Expired : idle timeout, or absolute lifetime reached
    Active --> Revoked : logout, admin termination,<br/>password change, credential compromise
    Elevated --> Revoked : logout / admin termination
    Expired --> [*]
    Revoked --> [*]
```

The Session has genuinely reachable states, including revocation as a first-class transition, because the server holds the object and can change it.

```mermaid
stateDiagram-v2
    [*] --> Issued : Authentication (or refresh) → Token minted
    Issued --> Accepted : verifier checks signature, iss, aud, exp/nbf
    Accepted --> Accepted : reused until exp — the issuer<br/>cannot observe or prevent this
    Accepted --> Expired : exp passes (wall clock, per verifier)
    note right of Accepted
        "Revoked" is not reachable from
        inside the Token. It exists only if
        an external denylist, version claim,
        or key rotation is introduced —
        i.e. only by adding state back.
    end note
    Expired --> [*]
```

Two things this pair makes concrete. First, the Token's lifecycle has no revocation transition, which is the entire content of the tradeoff. Second, the Token's `Expired` transition happens *per verifier, on the verifier's clock* — so a node with skewed time either accepts an expired Token or rejects a valid one. Clock skew is not an edge case for stateless verification; it is a correctness dependency, handled in [Part IV, Chapter 8](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md).

### What each artifact can carry

A dimension usually left implicit, and the reason Tokens are not merely "Sessions without the lookup."

An opaque Session reference carries **nothing**. It is a random string. Any party that receives it must resolve it against the store to learn anything, which means it cannot be handed to a party without store access. That is a security property — a leaked reference tells the attacker nothing about the user — and a hard architectural limit.

A Token carries **claims that travel with the request**: `sub`, `roles`, `tenant`, `scope`, `amr`, `exp`, `aud`. This is what makes it usable across trust boundaries. A downstream service five hops in can enforce authorization on the original end user's identity without a call back to the auth service — which is the entire basis of internal identity propagation ([Part IV, Chapter 1](../../part-4-distributed-systems/01-token-propagation-across-services/README.md)).

The `aud` claim is what makes Token-carrying safe, and it is the most frequently omitted check in real systems. A Token minted for the analytics service and accepted by the payments service is a Credential that crossed a boundary it was never scoped for. `aud` narrowing — a distinct Token per audience rather than one omni-Token — is how Token architectures bound blast radius in the way Scopes do for delegation.

### Cookie mechanics, briefly

For UI-to-service, the artifact travels in a cookie, and cookie attributes are part of the security design rather than deployment trivia:

- **`HttpOnly`** — JavaScript cannot read it, so a cross-site scripting flaw cannot exfiltrate it. A Token held in `localStorage` has no equivalent protection: XSS reads it directly. This is the strongest single argument for Sessions in browsers over "JWT in localStorage," and it is frequently reversed in practice by people optimizing for statelessness.
- **`Secure`** — never sent over plaintext HTTP.
- **`SameSite=Lax` or `Strict`** — the browser does not attach it to cross-site requests, which mitigates cross-site request forgery. Because the browser attaches cookies automatically, a cookie-based design *needs* CSRF defense; a design where the client explicitly sets an `Authorization` header does not, since a foreign origin cannot set headers on a cross-site form post. That is the real security tradeoff between the two carriers: cookies need CSRF protection, header-borne Tokens need XSS protection, and the correct answer is a cookie plus CSRF tokens because XSS-driven exfiltration of a durable Credential is worse than a forged single request.
- **Rotate the `sid` on every privilege change** — login, step-up, and logout. A Session identifier that survives login is the session-fixation vulnerability in [Threat Model](../08-threat-model-for-authn-and-authz/README.md).

## Architecture / Flow

### The pairing that resolves the dilemma

Production systems do not choose; they pair a short-lived stateless artifact with a long-lived stateful one:

- **Access Token** — self-contained, 2–15 minutes, verified with no lookup at every hop, `aud`-scoped per service.
- **Refresh Token** — opaque, long-lived, stored server-side, single-use with rotation and reuse detection, verified only by the issuer.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client (browser / mobile)
    participant AS as Auth service
    participant RS as Refresh store
    participant API as Resource service

    Note over C,AS: ── public internet ──
    C->>AS: Credential (password + WebAuthn assertion)
    AS->>RS: persist refresh Token (opaque, hashed, single-use)
    AS-->>C: access Token (JWT, exp 10m, aud=payments)<br/>+ refresh Token (opaque, 30d)
    Note over C,API: ── stateless verification, no auth-service dependency ──
    C->>API: Authorization: Bearer access-token
    Note over API: verify signature via cached JWKS,<br/>check iss, aud=payments, exp, nbf
    API-->>C: 200
    Note over C,AS: ── 10 minutes later, access Token expired ──
    C->>AS: POST /token {grant_type=refresh_token, refresh_token=opaque}
    AS->>RS: look up, check not revoked and not already used
    Note over AS,RS: stateful step: revocation, reuse detection,<br/>and *fresh claim resolution* happen here
    RS-->>AS: valid → rotate (old marked used, new issued)
    AS-->>C: new access Token (claims re-resolved from current state) + new refresh Token
```

Three properties of this arrangement worth naming explicitly:

**Revocation is enforced at the refresh boundary.** Terminating the refresh Token caps total access at the remaining access-Token lifetime — bounded, small, and achieved without any per-request lookup.

**Claims are re-resolved on every refresh.** A revoked Role disappears from the Principal within one refresh interval. This is what makes short access Tokens the practical answer to staleness: the refresh is not just a renewal, it is a re-authorization.

**Refresh Token rotation with reuse detection is the theft signal.** Each refresh invalidates the previous refresh Token. If an old one is presented, either a client raced itself or someone stole it — and the correct response is to revoke the whole family and force re-authentication. This is the one place where a stolen long-lived Credential is reliably *detectable*, which is why single-use rotation is non-negotiable for public clients (RFC 6819, OAuth 2.0 Security BCP).

## Tradeoffs

| Property | Session (server state + opaque reference) | Token (self-contained, signed) |
|---|---|---|
| Verification cost | One store read per request | Signature check, no I/O |
| Verifier dependency | Must reach the Session store | Needs only the issuer's public key (JWKS, cached) |
| Works across an organizational boundary | No | Yes |
| Revocation | Immediate, one write | Not natively possible; requires denylist, version claim, or short lifetime |
| Logout everywhere | One query | Requires propagation to every verifier |
| Claim freshness | Current at every request | Frozen at issue time |
| Carries information to downstream hops | No — reference is meaningless | Yes — claims travel with the request |
| Horizontal scaling | Store becomes a shared, availability-critical dependency | Scales with no coordination |
| Availability coupling | Session store down → all authenticated traffic fails | Issuer down → existing Tokens keep working; only new issuance fails |
| Size on the wire | ~32 bytes | 400 bytes–2 KB per request, per hop |
| Exposure if leaked | Full account access until revoked; reveals nothing about the user | Full access until `exp`; leaks claims to anyone who reads it (signed, not encrypted) |
| Clock dependency | None | `exp`/`nbf` correctness depends on every verifier's clock |
| Browser storage safety | `HttpOnly` cookie — unreadable by XSS | `localStorage` readable by XSS; cookie-borne Tokens regain the protection |
| Natural fit | UI-to-service | Service-to-service, service-to-external-service, mobile/SPA APIs |

Positions:

- **UI-to-service: Session, in an `HttpOnly`, `Secure`, `SameSite` cookie, with CSRF tokens.** Revocation and XSS resistance matter more than avoiding one Redis read, and the read is single-digit milliseconds inside one network. The Backend-for-Frontend pattern ([Part III, Chapter 5](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md)) exists largely to keep this true for single-page applications, holding the Token server-side and giving the browser only a cookie.
- **Service-to-service (internal): Token**, short-lived, internally signed, `aud`-scoped per callee, carried alongside mTLS-verified workload identity. A Session store reachable by every service in every region is not a design that survives contact with scale.
- **Service-to-external-service: Token** (OAuth2 client-credentials) or per-request signature. A Session is not expressible across an organizational boundary, since the external party cannot read the store.
- **Never a long-lived stateless Token for privileged human access.** "30-day JWT for admins, no denylist" means a terminated administrator keeps access for 30 days. If long lifetimes are required operationally, add a privilege-version claim and accept the small lookup.

## Interview Angle

- "JWT or session?" is not answerable without the trust relationship. The strong answer states the relationship first, then picks, then names the cost being accepted. Answering "JWT, because stateless scales" without mentioning revocation is the most common failure on this question.
- The decisive follow-up is always logout: "the user clicks log out — what happens?" For a Session, one delete. For a Token, nothing, and the candidate must then produce short lifetimes, a denylist, or a version claim, and admit each reintroduces state.
- "Where do you store the JWT in a browser?" `localStorage` invites XSS exfiltration; the correct answer is an `HttpOnly` cookie (with CSRF defense) or a BFF that keeps the Token server-side. Candidates who say `localStorage` and stop have not thought about XSS.
- Explaining refresh Token rotation with reuse detection — and that reuse is a *theft signal* that should revoke the whole family — demonstrates having read the OAuth security BCP rather than a tutorial.
- Naming clock skew as a correctness dependency of stateless verification, and `aud` validation as what stops a Token from being replayed against a service it was not minted for, are both high-signal details that almost nobody volunteers.

## Key Takeaways

- One choice drives everything: does the verifier look state up (Session) or check a signature (Token)? Revocation ease and verification independence are the two ends of that trade, and cannot both be maximized.
- A Session materializes the Principal from current server state, so revocation is immediate and claims are always fresh. A Token materializes it from claims frozen at issue time, so claims go stale and revocation has no natural home.
- A Token's lifecycle has no revocation transition. Denylists, privilege-version claims, and revocation broadcasts all work by adding state back — which is a legitimate design, but it must be named as such rather than described as stateless.
- Revocation latency is a design parameter with a number attached. Choose it from blast radius: read-only Tokens can live an hour; administrative access cannot.
- Opaque Session references carry no information and therefore cannot cross a boundary where the store is unreachable. Tokens carry claims, which is why they propagate internally and across organizations — and why `aud` validation is what keeps that propagation bounded.
- The production answer is a pair: a short-lived stateless access Token for per-request verification, plus a long-lived stateful refresh Token where revocation is enforced and claims are re-resolved. Refresh rotation with reuse detection is the one reliable theft signal in the design.
- Cookies need CSRF defense; header-borne Tokens need XSS defense. `HttpOnly` cookies are the safer default for browsers, because XSS exfiltration of a durable Credential is worse than a single forged request.
- Next: [Trust Boundaries](../07-trust-boundaries/README.md) makes the three relationships this chapter has been leaning on fully explicit.

## Further Reading

- RFC 7519 (JSON Web Token) and RFC 8725 (JWT Best Current Practices — algorithm confusion, `alg: none`, mandatory claim validation).
- RFC 6819 (OAuth 2.0 Threat Model) and the OAuth 2.0 Security Best Current Practice — refresh Token rotation, reuse detection, sender-constrained Tokens.
- RFC 6265bis — cookie attributes, `SameSite` semantics.
- RFC 8705 (mutual-TLS-bound access Tokens) and RFC 9449 (DPoP) — making a bearer Token proof-of-possession so a leaked Token is no longer sufficient.
