# OAuth2/OIDC Flows Deep Dive

> Four grants worth knowing, two worth refusing, and one distinction — ID Token versus access Token — that decides whether an API is authenticating the right party. This is the chapter every other chapter links to instead of re-explaining a flow.

**Depends on:** [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Token](../../part-2-domain-model/08-token/README.md), [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md), [SSO and Federation](../06-sso-and-federation/README.md)
**Used by:** [Session vs Token Architecture](../08-session-vs-token-architecture/README.md), [Service-to-External-Service Auth Architecture](../04-service-to-external-service-auth-architecture/README.md), [Part IV — Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [Part VI — Mobile App OAuth2/OIDC](../../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md), [Part VI — Third-Party API Integration](../../part-6-case-studies/04-third-party-api-integration/README.md)
**Trust relationship:** UI-to-service primarily — the authorization-code, refresh, and OIDC flows all exist to authenticate a human at an untrusted client. The client-credentials grant belongs to service-to-external-service and is developed in [Chapter 4](../04-service-to-external-service-auth-architecture/README.md); it appears here only to be contrasted, because conflating it with the code grant is the most common structural error in this area.

## Core Idea

OAuth2 is a **delegation** protocol: it exists so a client can act on a resource owner's behalf with less privilege than the resource owner has, without ever holding the resource owner's Credential. OIDC is a thin **authentication** layer on top, adding one artifact — the ID Token — that tells the *client* who signed in, how, and when.

Four parties, and keeping them distinct is most of the subject: the **resource owner** (usually a human), the **client** (the application acting on their behalf), the **authorization server** (which authenticates the resource owner and issues Tokens), and the **resource server** (the API that verifies Tokens and holds the resources). The flows differ only in how the client gets a Token from the authorization server, and each difference exists because of a specific attack.

## Concept

### Confidential versus public clients

This one classification determines which flows are available and why PKCE exists.

A **confidential client** can keep a secret because it runs on infrastructure the organization controls — a server-side web application, a BFF, a backend service. A **public client** cannot: a mobile app's binary is extractable, a single-page application's JavaScript is readable, a desktop app ships on the user's machine. Its "client secret" is a decoration.

The consequence: a public client cannot prove it was the party that started a flow. That gap is exactly what the authorization-code interception attack exploits, and PKCE is the replacement proof.

### Authorization Code + PKCE

The default flow, and the only one that should be used for a human-facing client of any kind.

**The shape.** The client redirects the browser to the authorization server. The user authenticates *there*, on the authorization server's own origin. The authorization server redirects back with a short-lived, single-use `code`. The client exchanges that code, over a back channel the browser cannot observe, for tokens.

**Why the code exists at all.** It splits the flow into a front channel (through the browser, visible in URLs, in history, in referrer headers, in server logs) and a back channel (server-to-server, TLS, no intermediary). The valuable artifact — the access Token — only ever traverses the back channel. The front channel carries a code that is single-use, short-lived (seconds to a minute), and bound to one redirect URI.

**What PKCE adds.** Proof Key for Code Exchange (RFC 7636): before redirecting, the client generates a high-entropy random `code_verifier` and sends only its hash, `code_challenge = BASE64URL(SHA256(code_verifier))`, with `method=S256`. At exchange time it presents the `code_verifier`. The authorization server hashes it and compares. A party that intercepted the code cannot redeem it, because it does not have the pre-image.

```mermaid
flowchart LR
    subgraph ATT["The attack PKCE removes — authorization code interception"]
        A1["Public client starts a flow"]
        A2["Malicious app registered for<br/>the same custom URL scheme,<br/>or a compromised network hop,<br/>or a referrer leak,<br/>captures ?code=..."]
        A3["Without PKCE: the attacker POSTs<br/>the code to /token. The client secret<br/>is either absent (public client) or<br/>extracted from the binary.<br/>→ tokens issued to the attacker"]
        A4["With PKCE: the attacker POSTs the code<br/>but has no code_verifier.<br/>SHA256(nothing) ≠ stored challenge.<br/>→ exchange refused"]
        A1 --> A2 --> A3
        A2 --> A4
    end
```

**Why PKCE is now required even for confidential clients.** The OAuth 2.0 Security Best Current Practice and OAuth 2.1 both mandate it universally, and the reasoning is not "confidential clients might leak their secret." It is that PKCE defends a *different* property: it binds the code to the specific flow instance, which defeats **code injection**. In that attack, an attacker obtains a code from their own legitimate flow and injects it into a victim's session — the victim's client then exchanges the attacker's code and ends up holding tokens for the attacker's account (or, in some product designs, links the attacker's identity into the victim's session). A client secret does not prevent this, because the victim's client is the legitimate holder of the secret and performs the exchange willingly. PKCE does, because the victim's client has its own `code_verifier` and the injected code was bound to the attacker's challenge.

So the current-practice rule is flat: **PKCE with `S256` on every authorization-code flow, confidential or not.** `plain` is permitted by the RFC only for clients that cannot compute SHA-256 and is not a real case in modern platforms.

**`state` is not PKCE and does not replace it.** `state` is an opaque value the client generates, sends, and verifies on return; its job is CSRF protection on the callback — proving that this response corresponds to a flow *this browser session* started. PKCE proves that this exchange is performed by the party that started the flow. Two different bindings, both required. Where the authorization server supports it, `nonce` (OIDC) covers a third: binding the ID Token to this flow so a token captured elsewhere cannot be replayed in.

### Client Credentials

Covered fully in [Chapter 4](../04-service-to-external-service-auth-architecture/README.md). It appears here to be contrasted, because the two grants are structurally opposite:

| | **Authorization Code + PKCE** | **Client Credentials** |
|---|---|---|
| Who is authenticated | A human, at the authorization server | The client application only |
| Resource owner present | Yes | **No** — the client *is* the subject |
| Consent | Yes, and revocable independently | None. An administrator configured it once |
| Browser / redirect | Required | Meaningless — there is no user agent |
| `sub` of the access Token | The human | The client |
| Scope semantics | A **cap** on privilege the human already holds — the intersection from [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md) | The **entire** privilege surface, nothing to intersect against |
| Refresh Token | Yes | No — re-request instead, the Credential is always available |
| Trust relationship | UI-to-service | Service-to-external-service (or internal) |

The error worth naming: using client credentials for a flow that has a user, by having the backend call the API with its own Credential and pass a user identifier as a parameter. That is the trusted-subsystem/confused-deputy pattern from [Chapter 3](../03-service-to-service-auth-architecture/README.md) applied across an organizational boundary, and it means the provider's authorization decisions are made against the wrong subject.

### Refresh Token flow

The access Token is deliberately short-lived — minutes — so the refresh flow is what makes that survivable.

**What it does, beyond renewal.** The refresh exchange is a *re-authorization*: the authorization server re-resolves claims from current [Grants](../../part-2-domain-model/10-grant-and-delegation/README.md), re-checks that the client's consent has not been revoked, re-applies the four scope narrowings, and re-checks that the subject's Identity is still enabled. This is why short access Tokens are the practical answer to stale privilege ([Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md)): a Role removed five minutes ago is absent from the next access Token with no revocation infrastructure at all.

**Rotation with reuse detection is non-negotiable for public clients.** Each refresh invalidates the presented refresh Token and issues a new one. If a superseded refresh Token is ever presented, either a client raced itself or someone stole it — and the correct response is to revoke the entire family and force re-authentication. This is the one place in the whole architecture where a stolen long-lived Credential is *reliably detectable*, and it is the reason a refresh Token belongs in the [Credential](../../part-2-domain-model/03-credential/README.md) model rather than the Token model: hashed at rest, single-use, rotated.

**Sender constraint is strictly better where available.** RFC 8705 (mTLS-bound Tokens) and RFC 9449 (DPoP) bind a Token to a key the client holds, so possession of the Token alone is insufficient. For a public client with no secret, DPoP is the mechanism that turns a bearer refresh Token into a proof-of-possession artifact.

### The two grants to refuse

**Implicit grant (`response_type=token`).** The authorization server returns the access Token directly in the redirect URI fragment — no code, no back channel. It existed because browsers once could not make cross-origin requests to a token endpoint. Why it is deprecated:

- The access Token traverses the **front channel**: it lands in the URL fragment, and therefore in browser history, in referrer headers under some conditions, in extensions with page access, and in any logging that captures URLs.
- There is **no client authentication and no PKCE binding**, so a leaked or injected response is directly usable.
- It cannot issue a refresh Token safely, which forces long-lived access Tokens — the exact opposite of the current design direction.
- CORS has been universally available for a decade, so the constraint that motivated it no longer exists.

The replacement for a browser app is authorization code with PKCE, or better, a [BFF](../05-api-gateway-and-bff-patterns/README.md) that keeps the Token server-side entirely.

**Resource Owner Password Credentials grant (`grant_type=password`).** The client collects the user's username and password and posts them to the token endpoint. Why it is worse than it looks:

- It **puts the user's password back in the client's hands**, which is the single thing OAuth2 was created to stop. Every client becomes a party that has seen a reusable Credential.
- It is **incompatible with everything modern**: MFA has no prompt to render, passkeys have no origin to bind to, step-up cannot be requested, risk-based challenges cannot be presented, and federation cannot be redirected to.
- It **trains users to type their password into arbitrary applications**, which is the behaviour phishing depends on.
- The client cannot distinguish "wrong password" from "MFA required" without protocol extensions that defeat the point.

It survives in first-party mobile apps that wanted to avoid a browser redirect. The correct answer to that desire is the system browser flow from [Chapter 2](../02-ui-to-service-auth-architecture/README.md), which is now a better user experience anyway because it reuses existing SSO state and supports passkeys. OAuth 2.1 removes both grants from the specification.

**Device Authorization Grant (RFC 8628)** deserves one line so it is not confused with the above: for input-constrained devices (TVs, CLIs), the device displays a code and the user completes authentication on a *different* device's browser. It is a legitimate current flow, and it is what a CLI should use rather than prompting for a password.

### OIDC on top: ID Token versus access Token

Adding `openid` to the scope makes the authorization server return an **ID Token** alongside the access Token. The distinction is the highest-frequency source of real production defects in this area, and [Token](../../part-2-domain-model/08-token/README.md) states it in domain terms; the architectural form:

| | **ID Token** | **Access Token** |
|---|---|---|
| Audience (`aud`) | The **client** (`client_id`) | The **resource server** |
| Presented to | Nobody — consumed by the client that requested it | The API, on every call |
| Answers | "Who signed in, with what factors, when?" | "May this bearer perform this operation?" |
| Format | Always a JWT | JWT or opaque, at the authorization server's discretion |
| Carries Scope | No | Yes |
| Correct use | Establish the client's local session and populate the UI | Authorize API calls |
| Lifetime | Minutes; used once at sign-in | Minutes, refreshed |

**An ID Token is not an API credential.** A resource server that accepts one has accepted a Token minted for a *different* audience, which means its `aud` validation is either absent or wrong. It also carries no Scope, so there is no delegation ceiling on the request at all — the client's narrowing has been bypassed entirely. The pattern appears most often in mobile and SPA integrations where the ID Token is the first JWT a developer sees and it happens to contain the user's identifier.

The mirror error is using an access Token to determine who signed in. An opaque access Token has no claims to read, a JWT access Token's claims are for the resource server's benefit, and neither is guaranteed to describe the authentication event. The client learns who signed in from the ID Token, or from the userinfo endpoint.

**`nonce` is the ID Token's binding.** The client generates it, sends it in the authorization request, and requires the returned ID Token's `nonce` claim to match. Without that check an ID Token obtained elsewhere can be injected into this flow — the OIDC-level equivalent of code injection.

### Grant selection

```mermaid
flowchart TD
    S{"Is there a human<br/>whose privilege is being<br/>delegated?"}
    S -->|No| CC["**Client Credentials**<br/>Scope IS the privilege surface.<br/>Prefer private-key JWT or mTLS<br/>client authentication over a shared secret.<br/>→ ch.4"]
    S -->|Yes| B{"Can the client render<br/>a browser?"}
    B -->|No — TV, CLI, kiosk| DEV["**Device Authorization Grant**<br/>user completes auth on another<br/>device's browser. Never collect<br/>a password on the device."]
    B -->|Yes| C{"Is there a server-side<br/>component we control?"}
    C -->|Yes| BFF["**Authorization Code + PKCE**,<br/>tokens held by the BFF,<br/>browser gets an HttpOnly session cookie<br/>→ ch.5"]
    C -->|"No — native app or<br/>static SPA"| PUB["**Authorization Code + PKCE**,<br/>public client, system browser,<br/>refresh Token rotating in the OS keystore<br/>or an HttpOnly cookie<br/>→ ch.2"]
    NEVER["❌ Implicit — access Token in the front channel,<br/>no PKCE binding, no safe refresh<br/>❌ Password grant — client sees the password,<br/>breaks MFA, passkeys, step-up, and federation<br/>Both removed in OAuth 2.1"]
```

## Architecture / Flow

### Parties and their trust domains

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        UA["User agent (browser)<br/>the ONLY front-channel transport.<br/>Everything it carries is untrusted input<br/>and visible in URLs and history."]
    end
    subgraph CD["🏢 CLIENT'S TRUST DOMAIN"]
        CL["Client<br/>confidential: holds client credential + code_verifier<br/>public: holds only code_verifier<br/>· generates state, nonce, code_verifier<br/>· validates state, nonce, aud on return<br/>· consumes the ID Token, never forwards it to an API"]
    end
    subgraph AZD["🏛️ AUTHORIZATION SERVER'S TRUST DOMAIN"]
        AZ["Authorization server<br/>· authenticates the resource owner<br/>· renders consent<br/>· applies the four scope narrowings<br/>· mints ID + access + refresh Tokens<br/>· signs with an HSM/KMS-held key"]
        RO["Resource owner<br/>authenticates HERE, on this origin —<br/>which is why origin-bound passkeys work"]
        ST[("Grants, consents,<br/>refresh-token families")]
        JW["JWKS endpoint<br/>public keys, kid-selected, cached by verifiers"]
    end
    subgraph RSD["🏦 RESOURCE SERVER'S TRUST DOMAIN"]
        RS["Resource server (API)<br/>· verifies the ACCESS Token only<br/>· aud must equal ITS identifier<br/>· intersects Scope with the subject's<br/>  CURRENT privilege<br/>· resource-level checks after load"]
    end

    UA -->|"① front channel: /authorize + state + nonce + code_challenge"| AZ
    RO --- AZ
    AZ --> ST
    UA -->|"② front channel: ?code + state — single-use, seconds"| CL
    CL -->|"③ back channel: /token + code + code_verifier<br/>the browser cannot observe or alter this"| AZ
    AZ -->|"④ ID Token (aud: client) + access Token (aud: API) + refresh Token"| CL
    CL -->|"⑤ Authorization: Bearer access-token — NEVER the ID Token"| RS
    RS -->|"⑥ fetch + cache signing keys by kid"| JW
    CL -->|"⑦ refresh: rotating, single-use,<br/>reuse revokes the family"| AZ
```

Three properties the diagram is drawn to make legible:

**Three separate trust domains, and the browser is the only thing crossing two of them.** That is why front-channel parameters are validated on return rather than trusted, and why the token exchange is deliberately moved off the browser.

**The ID Token's arrow stops at the client.** There is no arrow from the client to the resource server carrying an ID Token, and its absence is the point.

**The resource server never talks to the authorization server per request.** It caches JWKS. That is what keeps the authorization server out of the hot path — the scaling property [Chapter 10](../10-scaling-authn-authz-services/README.md) develops. If the access Token is opaque instead, an introspection call per request reappears, which is the stateful-verification trade from [Chapter 8](../08-session-vs-token-architecture/README.md).

### Authorization Code + PKCE, end to end

```mermaid
sequenceDiagram
    autonumber
    participant RO as Resource owner (human)
    participant BR as Browser (front channel)
    participant CL as Client
    participant AZ as Authorization server
    participant JW as JWKS endpoint
    participant RS as Resource server (API)

    Note over CL: code_verifier = 43+ chars from a CSPRNG<br/>code_challenge = BASE64URL(SHA256(code_verifier))<br/>state = random (CSRF) · nonce = random (ID Token binding)<br/>All three stored against this browser session.
    Note over BR,CL: ── public internet ──
    BR->>CL: GET /login
    CL-->>BR: 302 to authorization server:<br/>/authorize?response_type=code&client_id&redirect_uri<br/>&scope=openid%20invoices.read&state&nonce<br/>&code_challenge&code_challenge_method=S256
    Note over BR,AZ: ── 🏛️ CROSSING INTO THE AUTHORIZATION SERVER'S TRUST DOMAIN ──
    BR->>AZ: GET /authorize
    AZ->>RO: authenticate on THIS origin (passkey — origin-bound)
    RO-->>AZ: assertion
    AZ->>RO: consent: "this app wants to read your invoices"
    RO-->>AZ: approve
    Note over AZ: store the code against: client_id, redirect_uri,<br/>code_challenge, subject, approved scope, nonce.<br/>Apply narrowings: client registration ∩ consent ∩ subject privilege.
    AZ-->>BR: 302 to redirect_uri?code=SplxlO&state=...
    Note over BR,CL: ── 🏢 BACK IN THE CLIENT'S TRUST DOMAIN ──<br/>the code is in a URL — history, referrer, logs — hence single-use and seconds-long
    BR->>CL: GET /callback?code&state
    Note over CL: ① state matches the stored value → this response<br/>belongs to a flow THIS session started (CSRF closed)
    Note over CL,AZ: ── back channel: server to server, TLS, no browser ──
    CL->>AZ: POST /token<br/>grant_type=authorization_code&code&redirect_uri<br/>&code_verifier=<pre-image>&client_id (+ client auth if confidential)
    Note over AZ: ② code is unused and unexpired<br/>③ redirect_uri matches the one in the authorize request EXACTLY<br/>④ SHA256(code_verifier) == stored code_challenge → the exchanger<br/>   is the party that started the flow (interception + injection closed)
    AZ-->>CL: {id_token (aud: client_id), access_token (aud: invoices-api,<br/>exp 600, scope "invoices.read"), refresh_token (opaque, rotating)}
    CL->>JW: fetch signing keys (cached, selected by kid)
    JW-->>CL: JWKS
    Note over CL: validate the ID TOKEN: signature with pinned alg + kid,<br/>iss == expected issuer, aud == our client_id, exp/iat,<br/>nonce == the value we generated, sub is the identifier (not email).<br/>→ Authentication established for the CLIENT. Nothing is authorized yet.
    CL->>CL: create the client's own session (HttpOnly cookie, or keystore on mobile)
    Note over CL,RS: ── 🏦 API CALLS — access Token only ──
    CL->>RS: GET /invoices/9f2<br/>Authorization: Bearer <access_token>
    Note over RS: validate the ACCESS Token: signature, iss,<br/>aud == invoices-api, exp/nbf on the local clock.<br/>Then AUTHORIZE: required permission must be in BOTH<br/>the Scope AND the subject's live privilege — Scope alone is a cap, not a grant.<br/>Then tenancy + ownership AFTER the resource loads.
    RS-->>CL: 200
    CL-->>BR: rendered page
```

Two validation blocks, deliberately separated. The client validates the ID Token because the ID Token is addressed to the client. The resource server validates the access Token because that one is addressed to it. Neither validates the other's artifact, and a design where the resource server reads the ID Token has crossed those wires.

And step 20's note is the intersection rule from [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md) restated where it is enforced: authorizing on `scope` alone converts the cap into a grant, and produces a delegated Token that keeps working after the human's Role was revoked and after the human left.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Grant for a human-facing client | Implicit / password / authorization code + PKCE | Authorization code + PKCE, always. Implicit puts the access Token in the front channel with no binding; the password grant hands the client a reusable human Credential and breaks MFA, passkeys, step-up, and federation. |
| PKCE for confidential clients | Optional, they have a secret / mandatory | Mandatory. It defends code injection, which a client secret cannot: the victim's client legitimately holds the secret and performs the exchange willingly. `S256` only. |
| `state` versus PKCE | Either is enough / both required | Both. `state` binds the callback to this browser session (CSRF). PKCE binds the exchange to the party that started the flow. Different bindings, different attacks. |
| Where a browser app's Tokens live | In the browser / in a BFF | BFF. Then the browser holds an `HttpOnly` session cookie and the flow's confidential-client properties are genuinely available ([Chapter 5](../05-api-gateway-and-bff-patterns/README.md)). |
| Access Token format | JWT verified locally / opaque with introspection | JWT where many verifiers must work without a shared dependency; opaque where the issuer is reachable and immediate revocation matters more. A JWT plus mandatory per-request introspection is stateful verification with self-describing claims — a fine design, but name it accurately. |
| Access Token lifetime | Hours / 5–15 minutes | 5–15 minutes. Lifetime *is* the revocation latency, and refresh is where claims get re-resolved, so a longer life buys only a longer window of stale privilege. |
| Refresh Token handling | Long-lived and reusable / single-use with rotation and reuse detection | Rotation with reuse detection, and a superseded Token revokes the whole family. It is the only reliable theft signal in the design. |
| Bearer versus sender-constrained | Bearer everywhere / DPoP or mTLS binding on high-value APIs | Sender-constrained where clients can hold a key. It removes the property that possession alone suffices, which is the root of the replay class. |
| ID Token at the API | Accept it, it identifies the user / reject it | Reject. Its `aud` is the client, it carries no Scope, and accepting it means `aud` validation is broken by design. |
| Redirect URI matching | Prefix / exact | Exact, and re-checked at the token endpoint against the value used in the authorize request. |
| Subject identifier | `email` / `sub` | `sub`. Emails change and get reused, and matching on them is the standard account-takeover vector in a federation migration. |
| CLI and TV clients | Prompt for a password / device authorization grant | Device authorization grant. A CLI that collects a password has re-created the password grant with extra steps. |

## Interview Angle

- "Why does the authorization-code flow use a code instead of returning the token?" The answer is the front-channel/back-channel split: the code is single-use, short-lived, and bound to a redirect URI, and the valuable artifact never traverses a channel that logs URLs and keeps history.
- "PKCE — why, and why even for confidential clients?" Two answers, and the second is the differentiator: interception (a public client cannot prove it started the flow) and **injection** (an attacker's code exchanged by the victim's client, which a client secret does not prevent because the victim's client holds the secret legitimately).
- Being able to say what `state`, `nonce`, and PKCE each bind — callback to browser session, ID Token to this flow, exchange to the flow's initiator — separates memorization from understanding. Candidates frequently claim `state` makes PKCE unnecessary.
- The ID Token trap is common and specific: "the mobile app sends us the ID Token and we validate it." Wrong, with a precise reason — its `aud` is the client, it carries no Scope, and accepting it means audience validation is broken by design.
- Volunteering that the refresh exchange re-resolves claims, so a revoked Role disappears within one refresh interval, connects the flow to revocation architecture and explains why short access Tokens are sufficient rather than merely fashionable.
- Naming both deprecated grants with the *mechanism* of their weakness — access Token in the URL fragment with no binding, and a client holding a reusable human Credential — is stronger than saying "they're deprecated."
- A weak answer describes OAuth2 as an authentication protocol. It is delegated authorization; OIDC is the authentication layer added on top, and the ID Token is the only artifact that answers "who signed in."

## Key Takeaways

- OAuth2 delegates authority with less privilege than the resource owner holds, without the client ever seeing the resource owner's Credential. OIDC adds one artifact — the ID Token — that tells the client who signed in, how, and when.
- Four parties: resource owner, client, authorization server, resource server. Public clients cannot keep a secret, which is why they cannot prove they started a flow and why PKCE exists.
- Authorization code splits the flow into a front channel (browser, URLs, history — carries only a single-use code) and a back channel (server-to-server — carries the Tokens). That split is the flow's central security property.
- PKCE with `S256` on every authorization-code flow, confidential clients included. It defends interception *and* code injection, and a client secret cannot defend the latter.
- `state`, `nonce`, and PKCE bind three different things: the callback to this browser session, the ID Token to this flow, and the token exchange to the flow's initiator. All three are required and none substitutes for another.
- The refresh flow is a re-authorization: claims are re-resolved from current Grants, consent is re-checked, and the four scope narrowings are re-applied. Rotation with reuse detection makes a stolen refresh Token detectable, which is the design's only reliable theft signal.
- Implicit and password grants are removed in OAuth 2.1 for mechanical reasons: the access Token traverses the front channel with no binding, and the client holds a reusable human Credential that breaks MFA, passkeys, step-up, and federation.
- Client credentials has no user, no consent, and no browser, and its Scope set is the entire privilege surface rather than a cap — the contrast that matters when choosing between grants ([Chapter 4](../04-service-to-external-service-auth-architecture/README.md)).
- ID Token audience is the client; access Token audience is the API. A resource server that accepts an ID Token has broken `aud` validation and discarded the Scope ceiling at the same time.
- At the resource server, a permission must be in **both** the Scope and the subject's current privilege. Authorizing on Scope alone converts a cap into a grant.
- Next: [Session vs Token Architecture](../08-session-vs-token-architecture/README.md) — where verification physically happens, and what that costs at multi-region scale.

## Further Reading

- RFC 6749 (OAuth 2.0), RFC 6750 (bearer token usage), RFC 7636 (PKCE), RFC 8628 (device authorization grant).
- OAuth 2.0 Security Best Current Practice, and the OAuth 2.1 draft — universal PKCE, removal of implicit and password grants, exact redirect-URI matching, refresh-token rotation.
- OpenID Connect Core 1.0 §3.1.3.7 — ID Token validation, including the `nonce` requirement.
- RFC 9449 (DPoP) and RFC 8705 (mTLS-bound access tokens) — sender-constrained Tokens.
- RFC 9068 — JWT profile for OAuth 2.0 access tokens, for interoperable claim expectations at resource servers.
