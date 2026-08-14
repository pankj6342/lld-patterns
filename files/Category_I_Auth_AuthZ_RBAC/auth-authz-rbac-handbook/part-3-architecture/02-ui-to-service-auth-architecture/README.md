# UI-to-Service Auth Architecture

> A human at a client the organization does not control, calling a service it does. Where the Credential is collected, where the carrier is stored, and which of those two decisions actually determines the system's security.

**Depends on:** [Layered AuthN/AuthZ Architecture](../01-layered-authn-authz-architecture/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Session](../../part-2-domain-model/07-session/README.md), [Token](../../part-2-domain-model/08-token/README.md)
**Used by:** [API Gateway and BFF Patterns](../05-api-gateway-and-bff-patterns/README.md), [SSO and Federation](../06-sso-and-federation/README.md), [OAuth2/OIDC Flows Deep Dive](../07-oauth2-oidc-flows-deep-dive/README.md), [Session vs Token Architecture](../08-session-vs-token-architecture/README.md), [Part VI — Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md), [Part VI — Mobile App OAuth2/OIDC](../../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)
**Trust relationship:** UI-to-service. A human is the Identity being authenticated; the client relaying the Credential — browser, single-page app, mobile app — is trusted with nothing and every value it supplies is untrusted input.

## Core Idea

The UI-to-service architecture has exactly three moving parts: **where the Credential is collected**, **which component verifies it and issues a carrier**, and **where the client keeps that carrier between requests**. The first two are usually designed carefully. The third decides whether a cross-site scripting flaw is an annoyance or a full account takeover, and it is routinely chosen for developer convenience.

[Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) argued the Session-versus-Token tradeoff conceptually and [Session](../../part-2-domain-model/07-session/README.md) modelled the entity. This chapter is about *placement*: which box holds the carrier, which boundary it crosses, what the browser will do with it automatically, and what changes when the client is a mobile app with no cookie jar the server can constrain.

## Concept

### Three components, and the boundary each one sits on

```mermaid
flowchart LR
    subgraph PUB["🌐 PUBLIC INTERNET — untrusted client"]
        UI["Credential collection surface<br/>login form · passkey ceremony ·<br/>system browser for OIDC<br/><br/>Runs on hardware and software<br/>the organization does not control"]
    end
    subgraph EDGE["🛡️ EDGE"]
        GWX["Gateway<br/>TLS termination · header stripping ·<br/>rate limiting on the login endpoint"]
    end
    subgraph INT["🏢 INTERNAL"]
        ASX["AuthN service<br/>verifies the Credential,<br/>creates the Session or mints Tokens,<br/>resolves Grants → roles"]
        STORE[("Session store /<br/>refresh-token store")]
    end
    UI -->|"the Credential itself crosses here,<br/>exactly once"| GWX
    GWX --> ASX
    ASX --> STORE
    ASX -->|"the carrier crosses back:<br/>Set-Cookie, or a token pair in the body"| UI
```

The asymmetry in that diagram is the design. The **Credential** crosses the boundary once, at login, and never again. The **carrier** crosses on every subsequent request. So the Credential's exposure is bounded by the login path — which is why login gets rate limiting, breached-password checks, and MFA — and the carrier's exposure is continuous, which is why *where the client stores it* dominates the risk profile after login.

### Where the carrier lives on the client

This is the decision. Four placements, and their properties are not close to equivalent:

| Placement | Readable by injected JavaScript | Sent automatically by the browser | Survives tab close / app restart | Correct for |
|---|---|---|---|---|
| **`HttpOnly` cookie** | **No** | Yes — hence CSRF defense is mandatory | Yes | Browsers, always, when the backend can set cookies for the API's origin |
| `localStorage` / `sessionStorage` | **Yes** — one XSS reads it and exfiltrates it | No | `localStorage` yes, `sessionStorage` per tab | Nothing. See below |
| JavaScript memory (a closure or module variable) | Only within the same page context; lost on reload | No | No — requires a silent re-authentication on every page load | SPAs that cannot use a BFF, as the least-bad option |
| OS keychain / keystore (iOS Keychain, Android Keystore) | N/A — no JS context | No | Yes, and can be hardware-backed and biometric-gated | Mobile and native clients, always |

The `localStorage` row deserves the flat position rather than a balanced comparison. A durable bearer Credential in `localStorage` is readable by any script that executes in the page — including a compromised npm dependency, a tag-manager snippet, a browser extension with page access, or a reflected-XSS payload — and exfiltration is silent, instant, and gives the attacker a Credential usable from their own machine for the carrier's full lifetime. An `HttpOnly` cookie under the same XSS is still abusable, but only *through the victim's browser*, for as long as the page is open, subject to the server's rate limits and anomaly detection. That is a categorically smaller blast radius, and the difference is one boolean cookie attribute.

The counterargument usually raised is that cookies are vulnerable to CSRF while `Authorization` headers are not. That is true and it is the wrong comparison: CSRF costs the attacker one forged request they cannot read the response to, and it is fully mitigated by `SameSite` plus a CSRF token. XSS-driven exfiltration of a durable Credential costs the victim their account. **Cookies need CSRF defense, header-borne Tokens need XSS defense, and only one of those two failure modes is survivable.**

### Cookie architecture

The attributes are architecture, not deployment trivia, because each one restricts a specific boundary crossing:

- **`HttpOnly`** — removes the script-read path.
- **`Secure`** — the cookie never crosses a plaintext hop. With HSTS, the browser will not even attempt one.
- **`SameSite=Lax`** — the browser withholds the cookie on cross-site subrequests and on cross-site non-idempotent navigations, which eliminates the classic form-post CSRF. `Strict` additionally withholds it on top-level cross-site navigation, which breaks inbound links from email and chat, so `Lax` plus a CSRF token is the defensible default and `Strict` is reserved for administrative surfaces where inbound deep links are unwelcome anyway.
- **`Path` and `Domain` scoping** — a cookie set for `.example.com` is sent to every subdomain, including the marketing site, the status page, and whatever a partner runs on `partner.example.com`. Any of those with an XSS or an open redirect becomes a path to the Session cookie's automatic attachment. Host-only cookies (no `Domain` attribute, ideally with the `__Host-` name prefix, which the browser enforces as host-only, `Secure`, and `Path=/`) are the correct default, and subdomain sharing should be a deliberate, argued exception.

**CSRF architecture** has two viable shapes and one common non-shape:

| Shape | Where the secret lives | Verification | Notes |
|---|---|---|---|
| Synchronizer token | `csrf_secret` on the Session row ([Session](../../part-2-domain-model/07-session/README.md)) | Server compares a per-session (or per-form) token from a header or body against the Session's secret | Strongest. Requires the Session store read, which a Session design does anyway |
| Double-submit cookie | A random value in a second, *readable* cookie | Server compares the readable cookie's value to the same value echoed in a header | No server state, but relies on an attacker being unable to set cookies on the site's domain — which a subdomain XSS or a network-position attacker can sometimes do |
| "We check the `Origin` header" | Nowhere | Server rejects requests whose `Origin`/`Referer` is foreign | A useful *additional* layer, not sufficient alone: some legitimate requests omit both, and blanket-allowing the missing case reopens the hole |

The architectural placement matters more than the choice: **CSRF verification belongs at the same Enforcement Point that resolves the Session**, because a request whose Session was resolved but whose CSRF token was not checked has already been treated as authenticated. Doing it in the gateway or the session middleware — before any handler runs — is what makes it impossible for a new endpoint to be born unprotected.

### Mobile and native clients

The browser's cookie jar is a server-controllable store with `HttpOnly` semantics. A native app has no equivalent, so the architecture changes in four places:

**The carrier is a bearer Token in an `Authorization` header,** because there is no cookie the server can constrain and no automatic attachment. The consequence is inverted: CSRF disappears (a foreign origin cannot make the app set a header), and XSS is replaced by device-compromise and app-storage risk.

**Storage is the OS keystore, not app-local files.** iOS Keychain and Android Keystore give hardware-backed protection, optional biometric gating, and per-app isolation enforced by the OS rather than by the app. A refresh Token in `SharedPreferences`, `NSUserDefaults`, or a plain file is readable on a rooted or jailbroken device and often by backup extraction; in the keystore it is not, and the difference is what makes a long-lived refresh Token acceptable on mobile at all.

**The Credential is collected in the system browser, not an in-app WebView.** This is the rule from RFC 8252 (OAuth 2.0 for Native Apps), and its reasoning is architectural: a WebView is controlled by the app, so the app can read what the user types, and the user has no address bar to verify the origin against. Using the system browser (`ASWebAuthenticationSession`, Android Custom Tabs) means the Credential is entered in a context the app cannot inspect, the origin is visible to the user, existing SSO cookies in the system browser are reusable, and passkeys — which are origin-bound and therefore useless in a spoofable context — work correctly.

**The app is a public client, so PKCE is mandatory.** A native binary cannot hold a secret, which is why the authorization-code interception attack exists and why the proof-key exchange replaced client-secret proof for these clients. Full treatment in [Chapter 7](../07-oauth2-oidc-flows-deep-dive/README.md).

What is *not* different: the app is still an untrusted client. App attestation (Play Integrity, App Attest) raises the cost of a tampered or emulated client and is worth deploying, but it is a signal about the app binary and the device, not a Credential for the human, and it never justifies trusting a claim the app supplies about identity, role, price, or tenant.

### Single-page applications: the three real options

An SPA served from one origin and calling an API on another is where the storage question actually gets argued, because the convenient answer is the bad one.

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET — browser"]
        A["Option A — Token in localStorage<br/>❌ readable by any injected script<br/>❌ durable Credential, exfiltrable silently<br/>✅ trivially easy<br/>Verdict: not acceptable for a durable carrier"]
        B["Option B — access Token in JS memory only,<br/>refresh via a HttpOnly cookie to the auth server<br/>⚠️ access Token exposed to XSS but short-lived<br/>✅ refresh Token unreachable from script<br/>❌ silent re-auth on every page load<br/>Verdict: acceptable when a BFF is impossible"]
        C["Option C — BFF holds all Tokens server-side,<br/>browser holds only a HttpOnly session cookie<br/>✅ no Token in the browser at all<br/>✅ revocation is a server-side delete<br/>❌ one more deployable, and it must scale with traffic<br/>Verdict: the default for first-party SPAs"]
    end
    subgraph SRV["🏢 SERVER SIDE"]
        BFF["BFF — same site as the SPA:<br/>holds access + refresh Tokens,<br/>maps cookie → Token, adds it outbound"]
    end
    C --> BFF
```

The reasoning behind option C is one sentence: **the browser does not need to hold a powerful Token if a server-side component can hold it and give the browser a scoped-down session instead.** The Token that can call the payments API stays on a server the organization controls, and the artifact in the browser is an opaque, `HttpOnly`, revocable Session reference whose only capability is "make requests through the BFF." That collapses the XSS-exfiltration class and restores instant revocation, at the cost of a stateful component in the request path. The pattern is developed fully in [Chapter 5](../05-api-gateway-and-bff-patterns/README.md).

Option B is the honest fallback when no BFF can exist — a static-hosted SPA with no server tier of its own. Keeping the access Token in memory means XSS can steal at most a short-lived Token and cannot persist across a reload, and keeping the refresh Token in an `HttpOnly`, path-scoped cookie readable only by the token endpoint means the durable half is unreachable from script.

### Logout architecture, per client type

Logout is where the three placements diverge most visibly, and it is the fastest test of whether the architecture is coherent:

| Client | What logout must do | What it cannot do |
|---|---|---|
| Browser + Session cookie | Delete the Session row, revoke derived refresh Tokens, clear the cookie with `Max-Age=0` | Retract internal Tokens already minted from that Session — bounded by their 60-second lifetime ([Session](../../part-2-domain-model/07-session/README.md)) |
| Browser + BFF | Same as above; the browser never held a Token to discard | — |
| SPA holding Tokens directly | Revoke the refresh Token server-side, discard the access Token client-side | Invalidate the access Token, which stays valid until `exp` regardless of what the client does |
| Mobile app | Revoke the refresh Token, delete both from the keystore, and — for federated login — hit the IdP's end-session endpoint if a true SSO logout is wanted | Guarantee anything about a copy already exfiltrated |

The line that matters in every row: **logout is a server-side state change, and any design where logout is only a client-side deletion has no logout.** A design whose access Tokens are long-lived has, in effect, chosen a logout latency equal to that lifetime, and the number should be stated deliberately rather than discovered during an incident.

## Architecture / Flow

### Component architecture across all three client types

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET — untrusted clients"]
        BR["Server-rendered web app<br/>carrier: HttpOnly Session cookie"]
        SPA["Single-page app<br/>carrier: HttpOnly cookie to its BFF"]
        MOB["Mobile app<br/>carrier: Bearer access Token,<br/>refresh Token in OS keystore"]
    end

    subgraph EDGE["🛡️ EDGE / DMZ"]
        GW["API Gateway<br/>· TLS termination + HSTS<br/>· strips inbound X-User-* headers<br/>· rate limits /login, /token, /mfa<br/>· CSRF check co-located with session resolution"]
        BFF["BFF for the SPA<br/>holds access + refresh Tokens server-side<br/>issues the browser an opaque session cookie<br/>(ch.5)"]
    end

    subgraph INT["🏢 INTERNAL NETWORK"]
        AS["AuthN service<br/>· password / passkey verification<br/>· MFA and step-up<br/>· Session creation + identifier rotation<br/>· Token minting (KMS-signed)"]
        CS[("Credential store<br/>Argon2 digests, WebAuthn public keys,<br/>TOTP seeds")]
        SS[("Session store<br/>in-memory + persistence + replication")]
        RT[("Refresh-token store<br/>hashed, single-use, rotation family")]
        GR[("Grants + Role catalog")]
        SVC["Business services<br/>resource-level Enforcement Points"]
        AUD[("Audit store")]
    end

    BR -->|"Cookie: __Host-sid=opaque + X-CSRF-Token"| GW
    SPA -->|"Cookie: __Host-bff_sid=opaque"| BFF
    MOB -->|"Authorization: Bearer access-token (JWT, 10 min)"| GW
    BFF -->|"Authorization: Bearer access-token<br/>(never seen by the browser)"| GW
    GW -->|"resolve Session / validate Token"| AS
    AS --> CS
    AS --> SS
    AS --> RT
    AS --> GR
    MOB -.->|"POST /token grant_type=refresh_token<br/>(rotating, single-use)"| AS
    BFF -.->|"refresh on behalf of the browser"| AS
    GW -->|"internal JWT, aud per callee, exp 60s"| SVC
    AS -.->|"authn attempts, factor used, device"| AUD
    SVC -.->|"authz decisions + reasons"| AUD
```

Four placement decisions the diagram encodes:

**The mobile app talks to the same gateway as the browser, with a different carrier.** There is no separate "mobile API." The gateway normalizes both into the same internal assertion, so business services never learn which client type a request came from — and therefore cannot accidentally trust one more than the other.

**The BFF sits at the edge, not inside the SPA's origin as a library.** It is a server-side component with its own session store, and its outbound calls carry the access Token the browser never sees.

**The refresh-token store is separate from the Session store.** They have different lifetimes, different access patterns, and different revocation semantics: the refresh store holds hashed, single-use values with a rotation family per client, and reuse detection there is the theft signal from [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md).

**Rate limiting lives at the edge and is targeted at authentication endpoints specifically.** `/login`, `/token`, `/mfa/verify`, and password-reset are the endpoints where credential stuffing and password spraying land, and they need per-account, per-source, and global limits — a different configuration from ordinary API rate limits, which is why [Chapter 5](../05-api-gateway-and-bff-patterns/README.md) treats rate limiting as adjacent to authorization rather than part of it.

### Login to authenticated request, browser, boundaries drawn

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (untrusted)
    participant GW as Gateway (edge)
    participant AS as AuthN service
    participant CS as Credential store
    participant SS as Session store
    participant SVC as Business service
    participant AUD as Audit store

    Note over BR,GW: ── public internet ── TLS + HSTS
    BR->>GW: GET /login (pre-login Cookie: __Host-sid=old-anon)
    GW-->>BR: login page + WebAuthn challenge (random, single-use)
    BR->>GW: POST /login {credentialId, clientDataJSON, signature}
    Note over GW: strip every inbound X-User-* header before routing
    GW->>AS: authenticate (gateway workload authenticates itself)
    AS->>CS: fetch registered public key for this credentialId
    CS-->>AS: public key + sign counter
    Note over AS: verify signature, challenge is the one issued and unused,<br/>origin and rpIdHash match EXACTLY<br/>→ Authentication complete, Principal produced
    AS->>SS: DELETE old-anon sid + INSERT new sid — one transaction
    Note over AS,SS: two simultaneously valid identifiers for one Session<br/>is session fixation, not a rollout strategy
    SS-->>AS: session {sid, credential_id, amr [webauthn], idle 30m,<br/>absolute 12h, csrf_secret}
    AS->>AUD: authn success (identity, credential used, device, ip)
    AS-->>GW: Principal + new sid + CSRF token
    GW-->>BR: Set-Cookie: __Host-sid=new#59; HttpOnly#59; Secure#59; SameSite=Lax#59; Path=/<br/>+ CSRF token in the response body

    Note over BR,GW: ── authenticated request, same public internet ──
    BR->>GW: POST /invoices/9f2/refund<br/>Cookie: __Host-sid=new + X-CSRF-Token: t7k2
    GW->>AS: resolve sid
    AS->>SS: read session
    SS-->>AS: active + csrf_secret
    Note over AS: CSRF token verified against the Session's secret<br/>at the SAME point the Session is resolved
    AS->>AS: resolve active Grants → roles [support_agent, refund_approver]
    AS-->>GW: Principal {sub, tenant, roles, amr, auth_time}
    Note over GW,SVC: ── internal network begins — the cookie stops HERE ──
    GW->>SVC: mTLS + Authorization: Bearer internal-JWT<br/>{sub, roles, tenant, amr, aud: payments-api, exp 60s}
    Note over SVC: verify signature/iss/aud/exp → reconstruct the Principal,<br/>then authorize: capability, then tenancy + ownership after load
    SVC->>AUD: decision + reason + deciding rule
    SVC-->>GW: 200
    GW-->>BR: 200
```

The single most important arrow in this diagram is the one that does not exist: the Session cookie never appears after the gateway. It is opaque, so it is meaningless to a service that cannot reach the Session store, and forwarding it would hand every internal hop a Credential able to act as the user across the entire application surface — the boundary rule from [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md).

Second: notice that the pre-login anonymous session identifier is deleted in the same transaction that creates the authenticated one. Rotation on privilege change is what closes session fixation, and doing it non-atomically produces two valid references to one Session, which is the vulnerability rather than the fix.

### Mobile login, drawn separately because it is a different trust shape

```mermaid
sequenceDiagram
    autonumber
    participant APP as Mobile app (public client)
    participant SB as System browser (ASWebAuthenticationSession / Custom Tab)
    participant KS as OS keystore
    participant AS as Authorization server
    participant API as Resource service

    Note over APP,SB: ── the app deliberately cannot see this context ──
    APP->>APP: generate code_verifier (random),<br/>code_challenge = S256(code_verifier)
    APP->>SB: open /authorize?client_id&redirect_uri&code_challenge&state&nonce
    Note over SB,AS: ── public internet ── user sees the real origin in the address bar
    SB->>AS: GET /authorize
    AS-->>SB: credential prompt (passkey — origin-bound, so a WebView could not spoof it)
    SB->>AS: assertion
    AS-->>SB: 302 to app redirect URI with ?code=...&state=...
    SB-->>APP: authorization code (via claimed https redirect, not a custom scheme)
    Note over APP: verify state matches the value sent
    APP->>AS: POST /token {code, code_verifier, client_id} — no client secret exists
    Note over AS: bind: S256(code_verifier) must equal the stored code_challenge.<br/>A malicious app that intercepted the code lacks the verifier
    AS-->>APP: access Token (JWT, 10 min) + refresh Token (opaque, rotating) + ID Token
    APP->>KS: store refresh Token — hardware-backed, biometric-gated
    Note over APP,API: ── ordinary API traffic ──
    APP->>API: Authorization: Bearer access-token
    API-->>APP: 200
    Note over APP,AS: ── 10 minutes later ──
    APP->>KS: read refresh Token
    APP->>AS: POST /token grant_type=refresh_token
    Note over AS: single-use: rotate, and if a superseded refresh Token<br/>is ever presented, revoke the whole family — the theft signal
    AS-->>APP: new access Token (claims re-resolved from CURRENT Grants) + new refresh Token
```

The refresh exchange is doing two jobs, and only one of them is obvious. It renews the access Token, and it **re-resolves the claims** against the current Grant store — so a Role revoked five minutes ago is gone from the next access Token without any revocation machinery. That is what makes a 10-minute access Token an acceptable answer to staleness, and it is why the refresh boundary is the natural place to enforce revocation for the whole relationship.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Browser carrier storage | `HttpOnly` cookie / `localStorage` / JS memory | `HttpOnly` cookie. XSS exfiltration of a durable Credential is unsurvivable; CSRF is one forged request and is fully mitigable. The comparison is not symmetric and should not be presented as a preference. |
| SPA architecture | Tokens in the browser / BFF holding Tokens server-side | BFF for first-party SPAs. The browser gets an opaque revocable session cookie and never holds a Token capable of calling an API directly. Fall back to access-Token-in-memory plus `HttpOnly` refresh cookie only when no server tier can exist. |
| `SameSite` value | `Lax` / `Strict` / `None` | `Lax` plus a CSRF token for general surfaces; `Strict` for administrative consoles where inbound deep links are unnecessary. `None` requires `Secure` and a specific cross-site reason — it is not a default. |
| Cookie scope | Host-only (`__Host-` prefix) / `Domain=.example.com` | Host-only. A domain-wide Session cookie is automatically attached to every subdomain, so any subdomain XSS or open redirect becomes a Session-cookie problem. |
| CSRF mechanism | Synchronizer token against the Session secret / double-submit cookie / `Origin` checks alone | Synchronizer token, verified at the same Enforcement Point that resolves the Session, so a new endpoint cannot be born unprotected. `Origin` checking is a useful additional layer, never the only one. |
| Mobile Credential collection | In-app WebView / system browser | System browser. A WebView is inspectable by the app, gives the user no verifiable origin, cannot reuse SSO state, and breaks origin-bound passkeys. |
| Mobile carrier storage | App files / OS keystore | OS keystore, hardware-backed, biometric-gated for high-value apps. A refresh Token outside the keystore is extractable from a rooted device or a backup. |
| Access Token lifetime for UI clients | Hours (fewer refreshes) / 5–15 minutes | 5–15 minutes. Lifetime *is* the revocation latency, and the refresh exchange is where claims get re-resolved — a long lifetime buys nothing except a longer window of stale privilege. |
| App attestation | Treat as a Credential / treat as a signal | Signal. It says something about the binary and the device, nothing about the human, and it never licenses trusting a client-supplied claim about identity, role, tenant, or price. |
| Client-supplied claims | Convenient for tenant or role / never trusted | Never trusted, and stripped at the edge so no downstream service can be confused about their provenance. Mass assignment is this rule being violated in the request body rather than in a header. |

## Interview Angle

- "Where do you store the JWT in a browser?" is the highest-frequency question in this area, and `localStorage` is the answer that ends the line of questioning badly. The strong answer is an `HttpOnly` cookie or a BFF, plus the reason: XSS exfiltration of a durable Credential versus one forged CSRF request is not a symmetric trade.
- Volunteering the BFF unprompted, with its purpose stated as "the browser should not hold a Token powerful enough to call the API directly," is a senior signal. So is naming its cost — a stateful component in the hot path that must scale with user traffic.
- Expect "why does a cookie need CSRF protection but a bearer header does not?" Because the browser attaches cookies automatically to cross-site requests and a foreign origin cannot set an `Authorization` header. Getting the *mechanism* right, not just the conclusion, is what is being tested.
- On mobile, three details separate levels: system browser rather than WebView (with the reason — inspectable context, no verifiable origin, breaks passkeys), OS keystore rather than app storage, and PKCE because a public client cannot hold a secret.
- Session identifier rotation on login, done atomically, is a reliable probe for session fixation awareness. Two simultaneously valid identifiers for one Session is the bug, not a migration path.
- Naming what logout *cannot* do — retract an access Token already minted, retract internal Tokens already in flight — and giving the bounding number (token lifetime, 60-second internal audiences) reads as operational experience rather than diagram experience.
- A weak answer treats the mobile app as more trusted than the browser because "we wrote it." It runs on hardware the organization does not control, possibly rooted, and every value it sends is untrusted input.

## Key Takeaways

- Three moving parts: where the Credential is collected, which component verifies it and issues the carrier, and where the client stores that carrier. The Credential crosses once; the carrier crosses on every request, so its storage dominates the post-login risk.
- `HttpOnly` cookies for browsers, OS keystore for native apps, and nothing durable in `localStorage`. The XSS-versus-CSRF comparison is not symmetric: one loses the account, the other loses one forged request.
- Cookie attributes are architecture. `HttpOnly` removes the script path, `Secure` removes the plaintext hop, `SameSite=Lax` removes form-post CSRF, and host-only scoping removes every subdomain from the blast radius.
- CSRF verification belongs at the same Enforcement Point that resolves the Session, so an endpoint cannot be created without it.
- For SPAs, a BFF holding the Tokens server-side and issuing the browser an opaque session cookie is the default; access-Token-in-memory plus an `HttpOnly` refresh cookie is the fallback when no server tier exists.
- Mobile changes four things: bearer header instead of cookie, OS keystore instead of a server-constrained jar, system browser instead of WebView, and PKCE because the client cannot hold a secret. It does not change the fact that the client is untrusted.
- The Session cookie stops at the edge. It is exchanged there for a short-lived, audience-scoped signed assertion, because an opaque reference is meaningless to a service that cannot reach the Session store.
- The refresh exchange does two jobs: it renews the access Token and it re-resolves claims against current Grants. That is why short access-Token lifetimes are the practical answer to stale privilege.
- Logout is a server-side state change. A design where logout only clears client storage has no logout, and its real logout latency equals its access-Token lifetime.
- Next: [Service-to-Service Auth Architecture](../03-service-to-service-auth-architecture/README.md) — the same layers with no human, no cookie, and no one to challenge.
