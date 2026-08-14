# Web App Login and Session

> The most-built authentication system in existence, worked end to end: a password, an optional second factor, an opaque cookie, and one authorization check on one page — and the four places teams get it wrong anyway.

**Depends on:** [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Session](../../part-2-domain-model/07-session/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [UI-to-Service Auth Architecture](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md), [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [RBAC Engine Pattern](../../part-5-design-patterns/01-rbac-engine-pattern/README.md)
**Used by:** [Bank-Grade MFA and Step-Up Auth](../10-bank-grade-mfa-and-step-up-auth/README.md), [Admin RBAC Console](../05-admin-rbac-console/README.md)
**Trust relationship:** UI-to-service. A human is the Identity being authenticated; the browser is trusted to relay a Credential and with nothing else, and every value it supplies — form field, header, query parameter, readable cookie — is untrusted input.

## Core Idea

A server-rendered web application with a login form, a session cookie, and role-based page access is the baseline configuration of the causal chain from [ARCHITECTURE.md](../../ARCHITECTURE.md): Identity → Credential → Authentication → Session → Principal → Authorization Decision → Enforcement → Audit. Every link is present, none is distributed, and no token ever leaves the organization's control.

That simplicity is why it is worth working through completely. The interesting content is not the mechanism — [Part III, Chapter 2](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md) already established cookie placement and CSRF architecture — but the four seams where a correct-looking implementation stops being correct: the moment MFA is pending and a half-authenticated Session exists, the moment "remember me" creates a second Credential with a different assurance level, the moment logout has to mean something server-side, and the moment the application decides what the user may see by reading something the user controls.

## Concept

### The system, stated as requirements

An internal-facing invoicing application, roughly 40,000 accounts across 200 customer organizations, served as server-rendered HTML with progressive enhancement. Requirements that bear on authentication:

- Password login, with TOTP or WebAuthn as an optional second factor that some organizations mandate for their members.
- A "remember me" option, because users complain about daily re-login on their own laptops.
- Three Roles that matter for this walkthrough: `viewer` (read invoices), `approver` (approve invoices up to a limit), `finance_admin` (issue refunds).
- Refunds are the sensitive action. Everything else is ordinary.
- Sessions must be revocable immediately — support needs to be able to end a session while a user is on the phone.
- Every authentication attempt and every privilege change must be reconstructible six months later.

Nothing here calls for tokens. There is one client type, one origin, one backend, and a hard requirement for immediate revocation — which is the exact profile that [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) resolves in favour of a server-held Session referenced by an opaque cookie. The `Session` entity's field set, its two clocks, and its identifier rotation rules come from [Part II, Chapter 7](../../part-2-domain-model/07-session/README.md) unchanged, and are not re-derived here.

### The three states of a login, and why the middle one is a Session

The naive model of login is binary: unauthenticated, then authenticated. MFA breaks that, because after a correct password and before a correct second factor the request has a state that is neither. It has to be stored somewhere across at least one round trip, and the two wrong places are the client and a global cache keyed by username.

The correct answer is that it is a Session — a real row in the Session store, with `amr: ["pwd"]`, a short absolute expiry of two to five minutes, and a flag saying the Authentication is incomplete. It is created by the password verification step and it authorizes exactly one thing: presenting a second factor. It is not a Principal yet, because [Part I, Chapter 2](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md)'s rule holds — Authentication has not completed, so no Principal exists, so no Authorization Decision can be evaluated.

```mermaid
stateDiagram-v2
    [*] --> Anonymous: first visit — pre-login sid issued
    Anonymous --> MfaPending: password verified — amr [pwd]
    Anonymous --> Anonymous: password wrong — attempt counter++
    Anonymous --> Locked: threshold exceeded
    MfaPending --> Active: second factor verified — sid ROTATED, amr [pwd, otp]
    MfaPending --> Anonymous: absolute expiry 3 min — no factor presented
    Anonymous --> Active: password verified, no MFA required for this org
    Active --> Active: request within idle window — last_seen bumped
    Active --> IdleExpired: 30 min without a request
    Active --> AbsoluteExpired: 12 h since auth_time
    Active --> Revoked: user logout, support-initiated kill, password change
    IdleExpired --> [*]
    AbsoluteExpired --> [*]
    Revoked --> [*]
    Locked --> [*]
```

Two transitions in that diagram carry the security content. `MfaPending → Active` **rotates the session identifier**, because privilege changed — the rule from [Part II, Chapter 7](../../part-2-domain-model/07-session/README.md), and the reason session fixation does not work here. And `Active → Revoked` is reachable from three different triggers, which is what makes the "immediate revocation" requirement satisfiable at all: revocation is a delete against one store, not a distributed retraction problem. That is the whole advantage a Session has over a Token, and it is spent the moment anything downstream caches a decision — see [Part IV, Chapter 6](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md) for when that begins to matter.

### "Remember me" is a second Credential, not a longer Session

The single most common way this feature is built wrong is by setting the absolute expiry of the Session to 30 days. That converts one cookie theft into a month of access, defeats the absolute clock that exists specifically to bound that, and makes `auth_time` meaningless for anything that wants to know how recently the human proved anything.

The correct shape is a separate artifact with a separate lifecycle:

| | Session cookie | Remember-me cookie |
|---|---|---|
| Cookie name | `__Host-sid` | `__Host-rmb` |
| Value | Opaque reference to the Session row | `selector.validator` — selector indexes the row, validator is compared against its hash |
| Lifetime | Idle 30 min / absolute 12 h | 30 days absolute, single-use |
| What presenting it achieves | Continues an existing Authentication | Performs a **new** Authentication, producing a new Session |
| `amr` of the resulting Principal | `["pwd","otp"]` | `["cookie"]` — deliberately weaker |
| On use | `last_seen` bumped | Row consumed, replaced, family recorded |
| On theft detection | Delete the row | Delete the whole family, and every Session derived from it |

The `amr` row is the load-bearing one. A Session resurrected from a remember-me cookie is a real Authentication of a real Identity — the person holds a device-bound secret this application issued — but it is a *weaker* one, because no human interaction occurred and the secret has been sitting on a laptop for three weeks. That is expressible: refunds require `amr` containing a human-interactive factor and an `auth_time` within 10 minutes, which is [Part I, Chapter 5](../../part-1-foundations/05-privilege-and-least-privilege/README.md)'s just-in-time elevation applied to one endpoint, and is developed as a full design in [Bank-Grade MFA and Step-Up Auth](../10-bank-grade-mfa-and-step-up-auth/README.md).

Single-use with family tracking is the same reuse-detection mechanism as rotating refresh Tokens ([Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)), for the same reason: a stolen remember-me cookie and the legitimate one cannot both be used, so the second use is a theft signal rather than a silent parallel session.

### The Principal is built from Grants, at Session creation and at nothing else

`Principal { sub, tenant, roles, permissions, amr, auth_time, session_id }` is assembled by resolving the Identity's active Grants through the Role catalog — [Part II, Chapter 10](../../part-2-domain-model/10-grant-and-delegation/README.md) for what a Grant is and how expiry and revocation filter it, [Part V, Chapter 1](../../part-5-design-patterns/01-rbac-engine-pattern/README.md) for the three-stage resolution (Grants → Roles → transitive Role closure → Permission set).

The design question is *when*. Three options, and this system takes the third:

- **Resolve on every request** from the database. Correct and expensive: an extra query plus a hierarchy walk on every page view.
- **Freeze the Permission set into the Session row at login.** Fast, and wrong for this system — a Role revoked by an administrator stays in force until the user's Session expires, up to 12 hours, which no one will accept when the reason for revoking was an offboarding.
- **Resolve on every request, from a cache keyed by `(identity_id, grant_version)`,** where `grant_version` is bumped by any privilege change for that Identity. Cache hit rate is effectively 100%, and a privilege change invalidates by changing the key rather than by deleting anything. This is the version-claim mechanism from [Part IV, Chapter 9](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), and it is worth adopting even in a single-service application because it makes "revocation is immediate" true without making it expensive.

The Permission set never goes into the cookie. The cookie is an opaque reference and nothing else, which is what makes the client-supplied-role mistake below structurally impossible rather than merely discouraged.

### Enforcement runs at two depths, and the second one is not optional

The refund page needs both a capability check and a resource check, and they cannot be merged, because the first can be evaluated before the resource is loaded and the second cannot. [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) develops the three depths in general; this system uses two of them:

1. **Route-level, in the middleware chain** ([Part V, Chapter 4](../../part-5-design-patterns/04-chain-of-responsibility-for-middleware/README.md)): does the Principal hold `invoice:refund` at all? Deny-by-default — a route with no declared Permission requirement fails to start, rather than serving unprotected.
2. **Resource-level, after the load**: does *this* invoice belong to the Principal's tenant, is it in a refundable state, and is its amount within the Principal's approval limit? A Permission is an (action, resource-type) pair ([Part II, Chapter 5](../../part-2-domain-model/05-permission/README.md)) — it says nothing about *which* invoice, and treating it as though it does is the IDOR class, worked in detail in [Multi-Tenant SaaS Authorization](../06-multi-tenant-saas-authorization/README.md).

The UI's role — hiding the refund button from a `viewer` — is presentation, not enforcement. It is worth doing so the interface is not full of buttons that produce 403s, and it is worth stating in a design review that it is not a control, because the endpoint is reachable with `curl` regardless.

## Architecture / Flow

### Components, with the boundaries drawn

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET — untrusted"]
        BR["Browser<br/>holds: __Host-sid opaque cookie<br/>plus __Host-rmb if remember-me chosen<br/>trusted with: relaying a Credential"]
        AUTHR["Authenticator<br/>TOTP app or WebAuthn platform key"]
    end

    subgraph EDGE["🛡️ EDGE — TLS termination, boundary ① crossed here"]
        LB["Reverse proxy<br/>· HSTS, TLS 1.3<br/>· strips inbound X-User-* and X-Role-*<br/>· per-account + per-IP rate limits on<br/>  /login, /mfa/verify, /password/reset"]
    end

    subgraph APP["🏢 APPLICATION TIER — one deployable, many instances"]
        MW["Middleware chain<br/>1 resolve sid → Session<br/>2 verify CSRF against session secret<br/>3 build Principal from Grants<br/>4 route-level Permission check"]
        H["Page + action handlers<br/>resource-level checks after load"]
        RE["RBAC engine<br/>Grants → Roles → Permission set<br/>cached by identity_id + grant_version"]
    end

    subgraph DATA["🗄️ DATA TIER"]
        CS[("Credential store<br/>Argon2id digests,<br/>WebAuthn public keys, TOTP seeds")]
        SS[("Session store<br/>sid, identity_id, amr, auth_time,<br/>idle + absolute clocks, csrf_secret")]
        RMB[("Remember-me store<br/>selector → validator hash,<br/>family id, single-use")]
        GR[("Grants + Role catalog")]
        AUD[("Audit store<br/>append-only, separate retention")]
    end

    BR -->|"① POST /login form-encoded credential<br/>over TLS, exactly once per Authentication"| LB
    BR -->|"① Cookie: __Host-sid + X-CSRF-Token<br/>on every subsequent request"| LB
    AUTHR -.->|"user transcribes OTP<br/>or signs a WebAuthn challenge"| BR
    LB --> MW
    MW --> H
    MW --> RE
    MW --> SS
    MW --> RMB
    RE --> GR
    H --> CS
    MW -.->|"authn outcome, factor, device, ip"| AUD
    H -.->|"authz decision, deciding rule, resource id"| AUD
```

One boundary, crossed twice with two different artifacts, is the entire trust topology of this system. That is why it is the right first case study and the wrong mental model for every subsequent one: [Microservices mTLS + JWT Mesh](../03-microservices-mtls-jwt-mesh/README.md) has the same single human boundary plus a boundary between every pair of internal components, and the answers stop transferring.

Note what is *not* in the diagram: no gateway-minted internal JWT, because there is no second internal hop to mint one for. The cookie is resolved in-process. Adding a token layer here would be cost without benefit — the argument in [Part III, Chapter 8](../../part-3-architecture/08-session-vs-token-architecture/README.md).

### Login with MFA, end to end

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (untrusted)
    participant LB as Reverse proxy (edge)
    participant MW as Middleware chain
    participant AS as AuthN handler
    participant CS as Credential store
    participant SS as Session store
    participant AUD as Audit store

    Note over BR,LB: ══ boundary ① public internet ══ TLS 1.3 + HSTS
    BR->>LB: GET /login (Cookie: __Host-sid=anon-7f2)
    LB->>MW: forward, inbound X-User-* headers stripped
    MW-->>BR: login form + X-CSRF-Token bound to anon session secret

    BR->>LB: POST /login {email, password, csrf, remember_me=on}
    LB->>LB: rate-limit check: per-account, per-IP, global
    LB->>AS: forward
    AS->>CS: fetch Argon2id digest + mfa_required for this Identity
    CS-->>AS: digest, mfa_enrolled=totp
    Note over AS: verify password against digest — constant-time compare.<br/>Authentication is NOT complete — no Principal exists yet
    AS->>SS: INSERT session {state: mfa_pending, amr [pwd],<br/>absolute_exp = now + 3 min}
    AS->>AUD: authn.factor_verified {identity, factor: pwd, ip, ua}
    AS-->>BR: 200 /mfa page<br/>Set-Cookie __Host-sid=mfa-9c1 · HttpOnly · Secure · SameSite=Lax · Path=/

    BR->>LB: POST /mfa/verify {otp: 402 118, csrf}
    LB->>AS: forward
    AS->>SS: read session mfa-9c1 — must be state mfa_pending and unexpired
    AS->>CS: fetch TOTP seed + last_used_counter
    Note over AS: verify OTP in a ±1 step window#59; reject replay of<br/>the same counter — an OTP is single-use per counter
    Note over AS,SS: ── Authentication complete — a Principal now exists ──
    AS->>SS: DELETE mfa-9c1 + INSERT sid=a1b2 {state: active,<br/>amr [pwd, otp], auth_time=now, idle 30m, absolute 12h,<br/>csrf_secret} — ONE transaction
    AS->>SS: INSERT remember_me {selector, hash(validator), family=f1}
    AS->>AUD: authn.success {identity, amr [pwd,otp], session a1b2, device}
    AS-->>BR: 302 /invoices<br/>Set-Cookie __Host-sid=a1b2 (HttpOnly, Secure, SameSite=Lax)<br/>Set-Cookie __Host-rmb=sel.val (HttpOnly, Secure, SameSite=Lax, 30d)

    Note over BR,LB: ══ boundary ① again — authenticated request ══
    BR->>LB: POST /invoices/9f2/refund {amount: 4200, csrf: t7k2}
    LB->>MW: forward
    MW->>SS: resolve sid a1b2
    SS-->>MW: active, idle window ok, csrf_secret, amr, auth_time
    Note over MW: CSRF verified against the Session secret at the SAME<br/>enforcement point that resolved the Session
    MW->>MW: build Principal — Grants resolved via RBAC engine,<br/>cache key (identity_id, grant_version)
    Note over MW: route-level check: does Principal hold invoice:refund?
    MW->>AS: permitted at route level → invoke handler
    AS->>AS: load invoice 9f2, then resource-level check:<br/>tenant matches · state = settled · amount ≤ approval limit
    AS->>AUD: authz.permit {principal, invoice:refund, 9f2,<br/>rule: finance_admin+limit, session a1b2}
    AS-->>BR: 302 /invoices/9f2 (refund recorded)
```

Four details in that sequence are the ones reviewers should look for, and each is a rule from earlier chapters rather than something invented here:

**The `mfa_pending` Session is a real Session with a three-minute absolute clock.** Not a signed cookie carrying "password ok," not a cache entry keyed by email. If it is a client-held artifact, the second-factor requirement is bypassable by whoever can mint that artifact — and a signed cookie saying `mfa_passed=false` is exactly as forgeable as its signing key is leakable.

**Identifier rotation on MFA completion is atomic.** Two simultaneously valid identifiers for one Session is session fixation, not a rollout strategy — the sentence is [Part III, Chapter 2](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md)'s and it applies verbatim.

**CSRF verification happens at the same Enforcement Point that resolves the Session.** A request whose Session was resolved but whose CSRF token was not checked has already been treated as authenticated; separating the two invites an endpoint that skips the second.

**The refund is authorized twice, at two depths, and audited once with the deciding rule recorded.** "Permitted" is not a useful Audit entry. "Permitted because `finance_admin` grants `invoice:refund` and 4200 ≤ the 10000 limit on Grant `g-882`" answers the question an auditor will actually ask ([Part II, Chapter 11](../../part-2-domain-model/11-audit-log/README.md)).

### Remember-me resurrection, and logout

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (untrusted)
    participant MW as Middleware chain
    participant SS as Session store
    participant RMB as Remember-me store
    participant AUD as Audit store

    Note over BR,MW: ══ boundary ① ══ 14 hours later — absolute expiry passed
    BR->>MW: GET /invoices (Cookie: __Host-sid=a1b2 + __Host-rmb=sel.val)
    MW->>SS: resolve a1b2
    SS-->>MW: absent — absolute expiry reached, row reaped
    MW->>RMB: look up selector
    RMB-->>MW: {hash(validator), family f1, consumed=false}
    Note over MW: constant-time compare hash(presented validator).<br/>If consumed=true → THEFT: revoke family f1 and<br/>every Session derived from it, force full re-login
    MW->>RMB: mark consumed + INSERT replacement {new selector, new validator, family f1}
    MW->>SS: INSERT sid=c3d4 {state: active, amr ["cookie"],<br/>auth_time=now, absolute 12h}
    MW->>AUD: authn.success {identity, amr [cookie], via: remember_me, family f1}
    MW-->>BR: 200 /invoices + Set-Cookie both cookies rotated

    Note over BR,MW: refund attempted on the resurrected Session
    BR->>MW: POST /invoices/9f2/refund
    MW->>MW: route check: holds invoice:refund ✓<br/>assurance check: amr ["cookie"] lacks a human-interactive factor ✗
    MW->>AUD: authz.deny {reason: insufficient_amr, required: pwd|webauthn}
    MW-->>BR: 401 + step-up challenge (see case study 10)

    Note over BR,MW: explicit logout
    BR->>MW: POST /logout {csrf}
    MW->>SS: DELETE sid=c3d4
    MW->>RMB: DELETE family f1 — every device-bound validator in it
    MW->>AUD: authn.logout {identity, session c3d4, scope: this_device}
    MW-->>BR: 302 / + Set-Cookie __Host-sid=deleted Max-Age=0<br/>+ Set-Cookie __Host-rmb=deleted Max-Age=0
```

Logout is a server-side state change on two stores. Clearing the cookies is a courtesy to the browser; if the Session row survived, an attacker holding a copy of the cookie value is still logged in. The `Max-Age=0` arrow is the least important part of that step, and in a surprising number of implementations it is the only part.

The `amr ["cookie"]` denial is the payoff for having modelled remember-me as a separate Credential. A design that implemented it as a 30-day Session cannot express this rule at all, because there is nothing in the Session to distinguish "typed a password and an OTP eleven hours ago" from "presented a cookie that has been on a laptop for three weeks."

## Code

The naive role check and its fix, because this is the mistake that survives code review most often — it looks like it is reading server state, and it is reading the request.

```java
// ❌ WRONG — the Principal is assembled from client-controlled input.
// The "role" cookie was set by the server at login, so it looks trustworthy.
// It is not HttpOnly-protected against the *user*: cookies are editable by
// the person holding the browser. curl -b 'role=finance_admin' is the exploit.
String role = request.getCookie("role");                 // client-supplied
if ("finance_admin".equals(role)) { refundService.refund(invoiceId, amount); }

// ❌ ALSO WRONG — same defect, different channel. A hidden form field, an
// X-Role header, or a `roles` array in a JSON body are identical in kind.
if (request.getParameter("is_admin") != null) { /* ... */ }

// ✅ RIGHT — the cookie carries an opaque reference and nothing else.
// Roles are resolved server-side from Grants, per request, and the check
// consults the Principal the middleware produced.
Session session = sessionStore.resolve(request.cookie("__Host-sid"))   // server state
        .orElseThrow(AuthenticationFailedException::new);
Principal principal = rbacEngine.principalFor(session);                // Grants → Roles
if (!principal.permissions().contains("invoice:refund")) {
    throw new AuthorizationDeniedException("missing invoice:refund");
}
// ... resource-level check still required after the invoice is loaded
```

The general rule the fix instantiates: **a claim is trustworthy in proportion to who could have written it.** A cookie the server set is still a cookie the user can rewrite, because [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) puts the browser on the untrusted side and makes no exception for values that originated on the trusted side. Signing the role cookie makes the forgery harder and the design no better: it introduces a second source of truth for privilege that goes stale the instant an administrator revokes a Grant.

### What else a naive implementation gets wrong

| Mistake | Why it looks reasonable | What it actually costs |
|---|---|---|
| Role or tenant read from a cookie, hidden field, or header | The server set it, so it feels like server state | Privilege escalation by editing a request. The escalated Principal is fully audited as legitimate |
| Permission set frozen into the Session at login | One resolution instead of one per request | Revocation latency equals Session lifetime. An offboarded employee keeps access for up to 12 hours |
| "Remember me" implemented as a 30-day Session | Fewer moving parts | One cookie theft is a month of access, `auth_time` becomes meaningless, and step-up rules cannot be expressed |
| Logout deletes the cookie only | The user is visibly logged out | Anyone holding a copy of the cookie value remains logged in. There is no logout |
| MFA state in a client-held signed cookie | Stateless, scales trivially | The second factor is bypassable by anyone who can forge or replay that cookie — including the user who wants to skip it |
| No session identifier rotation on login | Nothing appears broken | Session fixation: an attacker who plants a known pre-login identifier inherits the authenticated Session |
| CSRF token issued but verified in the handler | The check exists | The next endpoint someone writes will not call it. Verification belongs beside Session resolution |
| Authorization enforced by hiding the button | The UI looks correct | The endpoint is reachable directly. A hidden button is not an Enforcement Point |
| `Domain=.example.com` on the Session cookie | Convenient for the marketing subdomain | Every subdomain, including third-party-hosted ones, is now in the Session cookie's blast radius |
| Audit written as an application log line | It is in the logs | Unsearchable, unretained, and mixed with debug output. Audit is a separate store with separate retention ([Part II, Chapter 11](../../part-2-domain-model/11-audit-log/README.md)) |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Carrier | Server-held Session + opaque cookie / self-contained JWT in a cookie | Session. Immediate revocation is a stated requirement, there is one service, and the Session store read is already needed for CSRF. A JWT here buys statelessness nobody asked for and costs revocation |
| Permission resolution timing | Per request from DB / frozen at login / per request from a version-keyed cache | Version-keyed cache. Makes immediate revocation true without paying for it on every page view |
| Where the Permission set lives | In the cookie / in the Session row / recomputed | Recomputed. Anything in the cookie is client-editable; anything frozen in the Session row is stale |
| `SameSite` | `Lax` + CSRF token / `Strict` | `Lax` plus synchronizer token. `Strict` breaks invoice links sent by email, which is a primary workflow. `Strict` would be correct for the admin console ([case study 5](../05-admin-rbac-console/README.md)) |
| Remember-me | Long Session / separate single-use rotating Credential / none | Separate Credential with `amr ["cookie"]`. Preserves the absolute clock and makes assurance-based denial expressible |
| MFA enforcement point | Per-organization policy / global mandate / per-user opt-in | Per-organization policy, evaluated at Authentication time, with the resolved requirement stored on the Identity so it cannot be skipped by hitting a different endpoint |
| Idle vs absolute expiry | Idle only / absolute only / both | Both. Idle bounds an unattended browser, absolute bounds a stolen cookie. Neither substitutes for the other |
| Session store | In-process memory / sticky sessions / shared store | Shared store, replicated. In-process memory makes revocation per-instance and horizontal scaling a correctness problem, not a capacity one ([Part III, Chapter 8](../../part-3-architecture/08-session-vs-token-architecture/README.md)) |
| Failed-login response | "Wrong password" / "Invalid email or password" | Generic message, uniform timing, but a *specific* Audit entry. The user learns nothing; the incident responder learns everything |
| Lockout | Hard lock after N failures / progressive delay + risk signals | Progressive delay plus per-IP and global limits. A hard per-account lock is a denial-of-service primitive against known usernames |

## Interview Angle

- The question behind "design login for a web app" is whether the candidate names a Session store and a revocation path unprompted. Reaching for a JWT in `localStorage` for a single-service server-rendered app is the answer that ends the discussion early.
- "Where does MFA state live between the password step and the OTP step?" is the sharpest probe in this area. A Session row with a three-minute absolute expiry is the answer; a client-held signed cookie is the common wrong one, and the follow-up is "so what stops the user from minting it themselves?"
- Expect "how would you implement remember me?" The strong answer separates it from the Session, makes it single-use with family-based theft detection, and — the senior detail — assigns the resulting Principal a weaker `amr` so sensitive actions still require a real factor.
- Volunteering that the session identifier rotates atomically on privilege change, and naming session fixation as the attack, is a reliable differentiator.
- "How do you know a Role revocation took effect immediately?" tests whether the Permission set was frozen into the Session. The version-keyed cache answer shows the candidate has thought about the cost of being correct, not just about being correct.
- A candidate who says "and the UI hides the button" without adding "which is not the control" has revealed where they think authorization lives.

## Key Takeaways

- One trust boundary, crossed by two different artifacts: the Credential once at login, the opaque Session cookie on every request afterwards. Everything else in this system follows from that asymmetry.
- The half-authenticated state between password and second factor is a Session with a three-minute clock, not a client-held artifact. No Principal exists until Authentication completes, so no Authorization Decision can be evaluated in that window.
- "Remember me" is a separate, single-use, rotating Credential producing a Session with a deliberately weaker `amr` — never a longer Session. That is what keeps the absolute clock meaningful and makes assurance-based denial possible.
- Roles come from Grants resolved server-side per request, cached by `(identity_id, grant_version)`. Nothing about privilege is ever read from the request, including from a cookie the server itself set.
- Enforcement runs at two depths: route-level capability in the middleware chain, resource-level tenancy, state, and limit checks after the load. The second is where IDOR lives and it cannot be hoisted into the first.
- Logout is a delete against the Session store and the remember-me family. Clearing cookies is cosmetic.
- CSRF verification is co-located with Session resolution so a new endpoint cannot be born unprotected.
- Audit records the deciding rule, not just the outcome, and lives in a separate store from application logs.
- Next: [Mobile App OAuth2/OIDC](../02-mobile-app-oauth2-oidc/README.md) — the same trust relationship with no cookie jar the server can constrain, and therefore a different answer at almost every step.
