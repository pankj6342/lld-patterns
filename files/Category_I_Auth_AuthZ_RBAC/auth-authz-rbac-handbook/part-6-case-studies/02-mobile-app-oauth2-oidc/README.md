# Mobile App OAuth2/OIDC

> A public client with no cookie jar, no secret it can keep, and a clock the organization does not set — and the three things teams get wrong because they reason about it as if it were a browser.

**Depends on:** [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Token](../../part-2-domain-model/08-token/README.md), [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md), [UI-to-Service Auth Architecture](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md), [OAuth2/OIDC Flows Deep Dive](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md), [Clock Skew and Token Expiry](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
**Used by:** [Bank-Grade MFA and Step-Up Auth](../10-bank-grade-mfa-and-step-up-auth/README.md), [SSO Portal for Enterprise](../08-sso-portal-for-enterprise/README.md)
**Trust relationship:** UI-to-service. A human is the Identity being authenticated; the mobile app is a public OAuth2 client running on hardware the organization does not control, possibly rooted, and is trusted with relaying a Credential and storing a Token — never with asserting a claim.

## Core Idea

The mobile configuration of the UI-to-service relationship differs from the browser configuration at four points, and all four follow from one fact: **there is no server-controllable storage on the device.** A browser gives the server an `HttpOnly` cookie jar — a place the server can put a Credential that page scripts cannot read. A native app gives the server nothing; it hands over a Token and hopes the app stores it well.

So the architecture moves the protections that the browser provided for free into explicit design decisions: the OS keychain replaces `HttpOnly`, the system browser replaces the same-origin guarantee, PKCE replaces the client secret, and refresh-token rotation replaces the server's ability to invalidate a cookie by deleting a row. [Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md) established the Authorization Code + PKCE flow itself; this chapter is about the device-side half of it and the two failure modes that only appear on a phone — a keychain item the user can gate with biometrics, and a wall clock the user can set to 2019.

## Concept

### The system

A consumer mobile app for a fitness and nutrition platform: iOS and Android, roughly 3 million monthly actives, backed by a REST API behind a gateway. Authentication is delegated to the organization's own authorization server, which also supports "Sign in with Apple" and "Sign in with Google" as federated upstreams — normalized behind the adapter from [Part V, Chapter 7](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md), so the app sees one issuer regardless of which upstream the human used.

Requirements that shape the design:

- Users must stay logged in for months. Re-authenticating a consumer app weekly measurably loses users.
- Opening the app must feel instant, and must not require a network round trip to show cached content.
- Face ID / fingerprint should protect the app on a shared or stolen phone.
- A user must be able to see their active devices and revoke one from the web account page.
- Coaches can view their clients' logs — a delegation relationship, so scopes and per-resource checks both exist.

"Stay logged in for months" plus "revocable per device" plus "short-lived access Tokens" is the pairing from [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md): a stateless access Token with a 10-minute lifetime for the hot path, and a server-tracked, rotating refresh Token as the durable half that revocation actually operates on.

### The four device-side decisions

| Decision | Browser answer | Mobile answer | What the mobile answer buys |
|---|---|---|---|
| Where the durable Credential lives | `HttpOnly` cookie the server sets | iOS Keychain / Android Keystore, hardware-backed | Per-app OS isolation and non-extractability on a locked device — the property `HttpOnly` provided against script, provided here against other apps and backups |
| Where the Credential is typed | The page's own origin | The **system browser** (`ASWebAuthenticationSession`, Android Custom Tabs), never a WebView | A context the app cannot read, an address bar the user can verify, reusable SSO state, and working origin-bound passkeys |
| How the client authenticates itself to the token endpoint | Client secret, kept server-side | PKCE — proof of possession of a per-request verifier | A binary cannot keep a secret, so the protocol stopped requiring one ([Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)) |
| How the redirect gets back to the app | Same-origin navigation | Claimed HTTPS redirect (Universal Links / App Links), not a custom scheme | A custom scheme can be registered by any app on the device — the authorization code lands in whoever claimed `myapp://` first |

The fourth row is the one most often shipped wrong, because a custom scheme is easier to set up and works in development. A claimed HTTPS redirect is verified by the OS against a file the organization hosts on its own domain, which is what makes the redirect target unforgeable by a second app. PKCE limits the damage — a hijacked code is useless without the verifier — but defence in depth here is cheap and the failure mode is silent.

### Biometric unlock gates local Token use, and asserts nothing to the server

This is the conceptual error worth spending the most words on, because it is committed by teams that otherwise get everything right.

Face ID does not authenticate the human *to the service*. It authenticates the human to the *device*, and the device then permits the app to read a keychain item. The server never sees the biometric, never sees a signature over anything the server chose, and has no way to distinguish "Face ID succeeded" from "the app decided to skip the check." Any claim the app makes about it is a client-supplied claim, which [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) puts firmly on the untrusted side.

```mermaid
flowchart TB
    subgraph DEV["📱 DEVICE — untrusted, organization does not control it"]
        A["App foreground"]
        B{"Keychain item flagged<br/>biometryCurrentSet /<br/>setUserAuthenticationRequired"}
        C["OS presents Face ID / fingerprint"]
        D["OS releases refresh Token to the app process"]
        E["Local gate FAILED —<br/>app has no refresh Token,<br/>shows locked screen"]
        A --> B
        B -->|"OS enforces, not the app"| C
        C -->|success| D
        C -->|"fail / cancel"| E
    end

    subgraph SRV["🏢 SERVICE SIDE — cannot observe anything above this line"]
        F["Token endpoint<br/>sees only: a valid refresh Token was presented"]
        G["Resource service<br/>sees only: a valid access Token with these claims"]
    end

    D -->|"POST /token grant_type=refresh_token"| F
    F --> G

    subgraph SRV2["🏢 WHEN THE SERVICE GENUINELY NEEDS ASSURANCE"]
        H["Server-side step-up:<br/>WebAuthn platform-authenticator ceremony<br/>over a server-chosen challenge<br/>→ verifiable acr / amr claim"]
    end

    G -.->|"sensitive action requires acr high"| H
```

The distinction to hold: **biometric unlock is local access control over a stored Credential; a WebAuthn platform-authenticator ceremony is Authentication.** Both use the same fingerprint sensor, and only the second produces something a server can verify — a signature over a challenge the server issued, bound to the origin, from a key the server registered ([Part I, Chapter 3](../../part-1-foundations/03-authentication-models/README.md)). When this app needs real assurance — changing the account email, revoking another device — it runs the second, and the resulting Principal carries an `amr` the resource service checks. When it merely wants the app to look locked, it uses the first, and claims nothing.

The keychain flag matters more than the code around it. Marking the item as requiring user presence means the *OS* refuses to release the bytes without a biometric match. An app that reads an unflagged keychain item and then calls `LAContext.evaluatePolicy` has written a check that a patched binary removes with a one-instruction change, and the Token was readable the whole time anyway.

### The clock is on the wrong side of the boundary

A phone's wall clock is user-settable and frequently wrong — a manually-set clock, a device that has been off for a week, a traveller's device that has not re-synced. [Part IV, Chapter 8](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md) treats skew generally; the mobile-specific consequence is that **the device's clock must never be the input to a validity decision**.

Two directions of failure, with different symptoms:

- **Device clock is ahead.** The app computes `exp - now < 0` for a Token the server considers perfectly valid, and refreshes constantly — or worse, decides it is logged out and shows a login screen to a user with a working Session. Support tickets read "app keeps logging me out," and nobody connects it to the clock.
- **Device clock is behind.** The app considers an expired Token fresh, sends it, gets a 401, and — if it has no 401-triggered refresh path — surfaces an error instead of recovering. The server is correct here; the app's local optimization was the bug.

The design rules that follow, all of them cheap:

1. Compute Token freshness from `expires_in` measured against a **monotonic** clock started at receipt, not from `exp` against the wall clock. Durations use the monotonic clock, deadlines use the wall clock — the rule from [Part IV, Chapter 8](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md).
2. Treat a 401 with `invalid_token` as authoritative regardless of local arithmetic: refresh once, retry once, and only then surface an error.
3. Refresh proactively at ~75% of the reported lifetime, so the common case never reaches the 401 path.
4. Record the offset between the server's `Date` header and the device clock and ship it as a metric. Skew measured for free is skew that gets diagnosed in an hour instead of a quarter.
5. The app does not validate the access Token's signature. It is not the audience. Local parsing is for showing a display name and deciding what to render, and the resource service's verification is the one that counts.

### Scopes, and where the coach's access is decided

The access Token carries a Scope ([Part II, Chapter 9](../../part-2-domain-model/09-scope-and-claim/README.md)) — `logs:read logs:write meals:read profile` — which narrows what this client may do below what the human could do through the web account page. The Scope is not the Authorization Decision. The resource service still evaluates whether *this* Principal may read *this* log, which for a coach means a relationship check against the coaching Grant ([Part II, Chapter 10](../../part-2-domain-model/10-grant-and-delegation/README.md)).

The mapping worth being explicit about, because collapsing it is how mobile APIs end up over-permissive:

| Layer | Question | Where answered |
|---|---|---|
| Scope on the access Token | What may this *client* do on the user's behalf, at most? | Authorization server, at consent/issuance |
| Permission from Roles | What may this *human* do at all? | RBAC engine, resolved from Grants at Token issuance and re-resolved on every refresh ([Part V, Chapter 1](../../part-5-design-patterns/01-rbac-engine-pattern/README.md)) |
| Resource check | May this Principal touch *this* object? | Resource service, after the load |

Effective Privilege is the intersection of the first two, further constrained by the third — never the union, and never whichever one is convenient to check.

## Architecture / Flow

### Components, with every boundary drawn

```mermaid
flowchart TB
    subgraph DEV["📱 DEVICE — untrusted hardware, possibly rooted"]
        APP["App process<br/>holds: access Token in memory only<br/>never writes it to disk"]
        SB["System browser<br/>ASWebAuthenticationSession / Custom Tabs<br/>app cannot read this context"]
        KC[("OS Keychain / Keystore<br/>refresh Token, hardware-backed,<br/>flagged user-presence-required")]
        ATT["Attestation API<br/>App Attest / Play Integrity<br/>→ a signal, not a Credential"]
    end

    subgraph EDGE["🛡️ EDGE"]
        GW["API Gateway<br/>· validates access Token: signature, iss, aud, exp<br/>· strips inbound X-User-* headers<br/>· rate limits /token and /authorize<br/>· coarse route-level scope check"]
    end

    subgraph INT["🏢 INTERNAL NETWORK"]
        AS["Authorization server<br/>· /authorize, /token, /revoke, /jwks<br/>· PKCE verification<br/>· refresh rotation + family reuse detection<br/>· signs with a KMS-held key"]
        IDP["External IdP adapters<br/>Apple, Google → one normalized issuer<br/>(Part V ch.7)"]
        RS["Resource services<br/>· re-verify the access Token<br/>· resource-level authorization<br/>· never trust the gateway alone"]
        RT[("Refresh-token store<br/>hashed, single-use, family per device")]
        DEVS[("Device registry<br/>one row per install — for the<br/>user-visible device list")]
        AUD[("Audit store")]
    end

    APP -->|"opens /authorize with code_challenge"| SB
    SB -->|"① Credential typed HERE — never in the app"| AS
    APP -->|"② Authorization: Bearer access-token (JWT, 10 min)"| GW
    APP -->|"② POST /token grant_type=refresh_token<br/>+ attestation assertion"| AS
    APP <-->|"read/write refresh Token,<br/>OS-gated by biometry"| KC
    ATT -.->|"device integrity signal"| APP
    GW -->|"mTLS + access Token forwarded<br/>(same audience — no re-mint needed)"| RS
    AS --> RT
    AS --> DEVS
    AS --> IDP
    RS -->|"fetch JWKS, cached by kid"| AS
    AS -.->|"authn, refresh, reuse-detection events"| AUD
    RS -.->|"authz decisions"| AUD
```

Three placement decisions the diagram encodes:

**The access Token never touches disk.** It lives in a process variable with a 10-minute lifetime; on cold start the app reads the refresh Token from the keychain and gets a new one. Persisting the access Token would create a second durable Credential with none of the keychain's protections and no rotation.

**Attestation is drawn as a dotted line into the app, not as an arrow into the gateway's decision.** App Attest and Play Integrity raise the cost of a tampered or emulated client and are worth deploying — as an input to fraud scoring and to rate-limit tiering. They are a statement about the binary and the device, never about the human, and they never license trusting a claim the app supplies.

**The resource services re-verify the access Token even though the gateway already did.** The gateway's check is coarse and its path is bypassable in exactly the ways [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) catalogues; enforcement at the receiving service cannot be routed around. The two checks are not redundant, they are at different depths ([Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)).

### First login, boundaries drawn

```mermaid
sequenceDiagram
    autonumber
    participant APP as App process (public client)
    participant SB as System browser
    participant KC as OS Keychain
    participant AS as Authorization server
    participant GW as Gateway
    participant RS as Resource service
    participant AUD as Audit store

    Note over APP,SB: ══ boundary: the app deliberately cannot observe the browser context ══
    APP->>APP: generate code_verifier + state + nonce<br/>code_challenge = S256(code_verifier)
    APP->>SB: open https://auth.example.com/authorize<br/>?client_id&redirect_uri=https://app.example.com/cb<br/>&code_challenge&code_challenge_method=S256&state&nonce<br/>&scope=openid logs:read logs:write meals:read
    Note over SB,AS: ══ boundary: public internet ══ user sees the real origin
    SB->>AS: GET /authorize
    AS-->>SB: credential prompt — passkey, or a federated IdP button
    SB->>AS: WebAuthn assertion (origin-bound — a WebView could not spoof this)
    Note over AS: Authentication complete → Principal produced.<br/>Grants resolved → roles#59; requested scope intersected with them
    AS->>AUD: authn.success {identity, amr [webauthn], client, device_id}
    AS-->>SB: 302 https://app.example.com/cb?code=...&state=...
    Note over SB,APP: OS-verified claimed HTTPS redirect — not a custom scheme,<br/>so no other installed app can claim this target
    SB-->>APP: authorization code
    Note over APP: verify state equals the value generated above
    APP->>AS: POST /token {code, code_verifier, client_id}<br/>+ App Attest assertion — no client secret exists
    Note over AS: PKCE binding checked (Part III ch.7).<br/>Attestation recorded as a signal, not as a Credential
    AS-->>APP: access Token (JWT, exp 600s, aud=api.example.com)<br/>+ refresh Token (opaque, rotating, family=fam-31)<br/>+ ID Token (consumed once, for identity — not sent to APIs)
    APP->>KC: store refresh Token — user-presence-required, hardware-backed
    Note over APP: start monotonic timer from expires_in.<br/>The device wall clock is NOT used for freshness

    Note over APP,GW: ══ boundary: public internet ══ ordinary API traffic
    APP->>GW: GET /logs?from=2026-08-01<br/>Authorization: Bearer <access_token>
    GW->>GW: verify signature via cached JWKS (kid), iss, aud, exp (±60s leeway)
    GW->>GW: coarse check: scope contains logs:read
    Note over GW,RS: ══ boundary: internal network begins ══ mTLS between hops
    GW->>RS: mTLS + Bearer access-token (aud unchanged — same audience)
    RS->>RS: reconstruct Principal from verified claims,<br/>then resource-level check: rows WHERE owner = sub,<br/>or coach Grant covers this owner
    RS->>AUD: authz.permit {principal, logs:read, owner, rule}
    RS-->>APP: 200 + log entries
```

The ID Token is consumed exactly once, at the end of the token exchange, to learn who logged in. It is not sent to APIs and not stored. Sending an ID Token as a bearer credential to a resource server is the single most common OIDC misuse: its audience is the *client*, so a resource server that accepts it is accepting a Token minted for somebody else's verification — the audience-confusion problem from [Part II, Chapter 8](../../part-2-domain-model/08-token/README.md).

### Cold start, refresh rotation, and a stolen refresh Token

```mermaid
sequenceDiagram
    autonumber
    participant U as Human
    participant APP as App process
    participant KC as OS Keychain
    participant AS as Authorization server
    participant RT as Refresh-token store
    participant AUD as Audit store
    participant ATK as Attacker device

    Note over U,APP: ══ device boundary ══ cold start, three weeks later
    U->>APP: launches app
    APP->>KC: read refresh Token (item requires user presence)
    KC->>U: Face ID prompt — enforced by the OS, not by app code
    U-->>KC: biometric match
    KC-->>APP: refresh Token
    Note over APP: NOTE: nothing about that prompt is visible to the server.<br/>It gated local storage access — it is not an Authentication
    Note over APP,AS: ══ boundary: public internet ══
    APP->>AS: POST /token grant_type=refresh_token {rt-77}
    AS->>RT: look up hash(rt-77)
    RT-->>AS: {family fam-31, superseded=false, device dev-9}
    Note over AS: single-use: mark rt-77 superseded, issue rt-78 in the same family.<br/>Claims RE-RESOLVED from current Grants — a Role revoked<br/>last week is gone from the next access Token
    AS->>AUD: token.refreshed {identity, family fam-31, device dev-9}
    AS-->>APP: new access Token (10 min) + rt-78
    APP->>KC: overwrite stored refresh Token with rt-78

    Note over ATK,AS: ══ boundary: public internet ══ attacker exfiltrated rt-77 earlier
    ATK->>AS: POST /token grant_type=refresh_token {rt-77}
    AS->>RT: look up hash(rt-77)
    RT-->>AS: superseded=true — this value was already consumed
    Note over AS: REUSE DETECTED. Two parties hold values from one family,<br/>so one of them is not the user. Revoke the ENTIRE family
    AS->>RT: revoke family fam-31 (rt-77, rt-78, all descendants)
    AS->>AUD: token.reuse_detected {family fam-31, device dev-9,<br/>attacker ip, ua} — high-severity, alertable
    AS-->>ATK: 400 invalid_grant
    Note over APP: next refresh fails → app clears keychain,<br/>shows full login. Access Tokens already issued<br/>remain valid until exp — bounded at 10 minutes
```

The final note is the honest limitation and belongs in every design review of this shape. Revoking the refresh family stops *future* Token issuance immediately; it does not retract an access Token already in flight. The revocation latency for this architecture equals the access Token lifetime, which is why that number is 10 minutes and not 24 hours. Reducing it further means either a denylist consulted per request or introspection per request, both of which trade the stateless hot path for a lookup — the spectrum in [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md).

Revocation from the web account page ("sign out this iPhone") is the same operation reached from a different door: delete the family bound to that device row, and the app's next refresh fails.

## Code

The clock bug, because it is the one that produces support tickets nobody attributes correctly.

```kotlin
// ❌ WRONG — freshness computed from the DEVICE wall clock against the
// token's exp claim. A phone 20 minutes fast declares valid tokens dead
// and re-authenticates the user constantly; a phone 20 minutes slow sends
// expired tokens and surfaces the resulting 401 as a hard error.
fun isFresh(token: AccessToken): Boolean =
    token.expClaim > System.currentTimeMillis() / 1000     // untrusted clock

// ✅ RIGHT — freshness is a DURATION since receipt, measured on the
// monotonic clock, against the server-reported expires_in. The wall clock
// never enters the decision, and the server's 401 is authoritative.
class TokenHolder(private val token: AccessToken, expiresInSec: Long) {
    private val receivedAt = SystemClock.elapsedRealtime()          // monotonic
    private val refreshAfterMs = (expiresInSec * 1000 * 0.75).toLong()
    fun needsRefresh() = SystemClock.elapsedRealtime() - receivedAt > refreshAfterMs
}
// and, in the transport layer:
//   on 401 with error="invalid_token" → refresh once, retry once, then fail
//   record (serverDateHeader - deviceWallClock) as a metric — free skew telemetry
```

### What a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| **Implicit grant** (`response_type=token`) | Older tutorials, one fewer round trip | The access Token arrives in a URL fragment — logged by intermediaries, in browser history, and exposed to any redirect mishandling. There is no refresh Token, so lifetimes get stretched to compensate. Deprecated for exactly these reasons ([Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)) |
| **Embedded WebView for the login page** | Looks nicer, keeps the user "in app" | The app can read every keystroke, the user has no address bar to verify, SSO state is not shared, and origin-bound passkeys cannot work. Contradicts RFC 8252 |
| Client secret compiled into the binary | The OAuth2 docs mention a secret | It is extractable with `strings`. A public client has no secret — that is the definition, and PKCE is the replacement |
| Refresh Token in `SharedPreferences` / `NSUserDefaults` / a plain file | Simplest API | Readable on a rooted device and often extractable from an unencrypted backup. The keychain is what makes a months-long refresh Token defensible |
| Custom-scheme redirect (`myapp://cb`) | Works immediately in development | Any installed app can register the same scheme and receive the authorization code. Claimed HTTPS redirects are OS-verified against the organization's domain |
| `state` generated but not compared | It "works" without the check | Authorization-response injection: an attacker's code gets exchanged in the victim's app session |
| Treating a successful Face ID prompt as authentication to the server | The same sensor is used for WebAuthn | The server cannot observe it. A patched binary skips it. Only a server-challenged ceremony yields a verifiable `amr` |
| Non-rotating, long-lived refresh Token | Fewer moving parts | Theft is undetectable and unbounded. Rotation with family revocation is what turns a stolen Token into an alert |
| Sending the ID Token to resource APIs | It is a JWT with the user's identity in it | Its audience is the client. A resource server that accepts it accepts a Token minted for a different verifier |
| App-side authorization treated as enforcement | The screen is hidden, so the feature is "off" | The API is callable directly from any HTTP client. Hiding UI is presentation |
| No 401-triggered refresh path | Proactive refresh "should" prevent it | Any clock skew, any suspend/resume gap, any server-side revocation surfaces as a broken app instead of a recovery |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Grant type | Authorization Code + PKCE / Implicit / Resource Owner Password | Code + PKCE. Password grant would put the Credential in the app's own text fields, killing federated login and passkeys and making the app a phishing surface against its own users |
| Credential collection surface | System browser / in-app WebView | System browser. The app must not be able to observe the Credential, and passkeys require a verifiable origin |
| Refresh Token storage | Keychain with user-presence flag / keychain plain / app files | Keychain with the user-presence flag. The OS, not app code, must be the thing that refuses to release the bytes |
| Access Token storage | Memory only / keychain / disk cache | Memory only. It expires in 10 minutes; persisting it creates a second durable Credential with no rotation |
| Access Token lifetime | 10 min / 1 h / 24 h | 10 minutes. Lifetime *is* revocation latency, and the refresh exchange is where claims are re-resolved against current Grants |
| Refresh Token lifetime | Rolling months with rotation / fixed 30 days / non-expiring | Rolling, rotated on every use, absolute cap of 12 months. Consumer retention requires the long tail; rotation is what makes it safe |
| Reuse handling | Ignore / revoke the presented Token / revoke the family | Revoke the family and alert. Two live descendants of one family means one holder is not the user |
| Biometric gate | Server-verified assurance / local keychain gate / both | Local gate for app-open, server-side WebAuthn step-up for sensitive actions. They are different mechanisms and must not be conflated in the Principal's `amr` |
| Token freshness source | Device wall clock vs `exp` / monotonic clock vs `expires_in` | Monotonic against `expires_in`, plus authoritative handling of 401s. The device clock is on the untrusted side of the boundary |
| Clock leeway at the verifier | 0 s / 60 s / 5 min | 60 seconds at the gateway and resource services. Enough for real NTP drift between the organization's own hosts, small enough that it does not meaningfully extend a stolen Token ([Part IV, Chapter 8](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)) |
| Attestation | Treat as Credential / treat as signal / skip | Signal, feeding fraud scoring and rate-limit tiers. Making it a Credential breaks legitimate rooted-device users and still proves nothing about the human |
| Redirect mechanism | Claimed HTTPS / custom scheme / loopback | Claimed HTTPS (Universal Links, App Links). OS-verified against a file the organization hosts |

## Interview Angle

- "Why not the Implicit grant for a mobile app?" and "why not a WebView?" are the two fastest filters. The reasons — Token in a URL fragment with no refresh Token, and a login context the app can fully observe with no verifiable origin — matter more than the conclusions.
- Expect "the app has no client secret, so how does the token endpoint know it is your app?" The honest answer is that it does not, and does not need to: PKCE binds the code to the requester, the redirect is OS-verified, and attestation is a signal. Candidates who invent a secret-keeping scheme for a public client have missed the definition.
- "Is Face ID authentication?" is a genuinely discriminating question. The answer is that it gates local keychain access and produces nothing a server can verify — and that the same sensor used inside a WebAuthn ceremony *does*, because the signature is over a server-chosen challenge.
- "Users report being logged out randomly. Where do you look?" Device clock skew combined with client-side `exp` arithmetic is the answer interviewers hope for, and the fix — monotonic clock, `expires_in`, server-authoritative 401s — is a two-line change that most candidates never reach.
- Naming refresh-token rotation with *family* revocation, rather than just "rotate the token," shows the theft-detection reasoning rather than the ceremony.
- A candidate who forwards the ID Token to APIs has revealed that access Token versus ID Token audience separation is not yet internalized.

## Key Takeaways

- Mobile is the UI-to-service relationship with the browser's free protections removed: the keychain replaces `HttpOnly`, the system browser replaces same-origin Credential collection, PKCE replaces the client secret, and refresh rotation replaces deleting a cookie's server row.
- The refresh Token is the durable Credential and belongs in the OS keychain with a user-presence flag, so the *operating system* refuses to release it — not app code that a patched binary can skip.
- Biometric unlock is local access control over stored bytes. It asserts nothing to the server. Server-verifiable assurance requires a challenge-response ceremony, and only that produces an `amr` a resource service can act on.
- The access Token lives in memory for 10 minutes and never on disk. Its lifetime is the system's revocation latency, and that number is chosen deliberately, not inherited from a default.
- Refresh rotation with family-wide revocation on reuse converts a stolen refresh Token from indefinite silent access into a high-severity alert.
- The device wall clock is untrusted input. Freshness is a duration measured on a monotonic clock against `expires_in`, and a 401 from the server outranks any local arithmetic.
- Scope narrows what the client may do, Roles determine what the human may do, and a resource-level check decides whether this object is in reach. Effective Privilege is the intersection, enforced at the resource service.
- Implicit grant, embedded WebViews, custom-scheme redirects, and unchecked `state` are four independent ways to lose the authorization code or the Credential — all avoidable with settings, not architecture.
- Next: [Microservices mTLS + JWT Mesh](../03-microservices-mtls-jwt-mesh/README.md) — the access Token arrives at the edge and now has to travel three hops inward without becoming a universal internal Credential.
