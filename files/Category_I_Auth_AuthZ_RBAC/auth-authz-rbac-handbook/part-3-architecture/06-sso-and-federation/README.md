# SSO and Federation

> The organization stops verifying Credentials and starts verifying signatures from a party in a different trust domain. That trade buys central lifecycle control for every application at once, and concentrates the blast radius of one compromise into everything federated to it.

**Depends on:** [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md), [UI-to-Service Auth Architecture](../02-ui-to-service-auth-architecture/README.md), [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md)
**Used by:** [OAuth2/OIDC Flows Deep Dive](../07-oauth2-oidc-flows-deep-dive/README.md), [Part V — Adapter Pattern for External IdPs](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md), [Part VI — SSO Portal for Enterprise](../../part-6-case-studies/08-sso-portal-for-enterprise/README.md), [Part VI — Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
**Trust relationship:** UI-to-service, in its enterprise form — a human authenticates at an Identity Provider in one trust domain and is admitted to a Service Provider in another. Federation is also used for *service* identity in some setups: cloud providers accept an OIDC token from a CI system to issue short-lived credentials, which is the same trust structure with a workload as the subject ([Case Study 7](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md)).

## Core Idea

Federation replaces "verify this human's Credential" with "verify this signature from a specific issuer, for a specific audience." The **Identity Provider (IdP)** owns the Identity registry, the Credential store, the authentication ceremony, MFA policy, and the lifecycle. The **Service Provider (SP)** owns the application, its Roles, its Policies, and its resources — and holds no password for anyone.

Two consequences follow immediately and structure the whole chapter. First, `iss` and `aud` validation stop being hygiene and become the entire security of authentication: an assertion accepted without checking *which* issuer minted it and *for whom* lets any trusted issuer authenticate as anyone. Second, the IdP becomes the single most consequential component in the architecture — one IdP compromise is a compromise of every SP federated to it, which is [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md)'s blast-radius reasoning at organizational scale.

## Concept

### Who owns what

The boundary is worth drawing explicitly, because the most common federation design error is an SP that quietly takes ownership of something on the IdP's side of the line, or vice versa.

| Concern | Owner | Note |
|---|---|---|
| Which Identities exist; joiners, movers, leavers | **IdP** | This is the value proposition: deprovisioning once removes access everywhere |
| Credential storage and verification | **IdP** | The SP holds no password digest, which removes a permanent high-value target |
| MFA policy, step-up, phishing resistance | **IdP** | One policy enforced for every federated application |
| Authentication ceremony and its UI | **IdP** | The user's Credential is entered on the IdP's origin — which is what makes origin-bound passkeys work |
| Group / department / employment attributes | **IdP**, asserted as claims | Authoritative *there*, an input here |
| Roles, Permissions, Policies | **SP** | The IdP does not know what `refund_approver` means in this application |
| Mapping IdP groups → SP Roles | **SP** | The translation boundary — see below |
| The application Session after login | **SP** | Its own clock, its own revocation, independent of the IdP's session |
| Resource ownership and tenancy | **SP** | Nothing about federation changes the resource-level check |

The row that gets violated most is the mapping row. An IdP asserting `groups: ["FIN-APAC-SENIOR"]` has stated an organizational fact. Treating that string as an SP Role means the SP's authorization model is now edited by whoever administers groups in the directory, with no review in the SP's change process and no way for the SP to answer "who can refund" without querying the directory. The correct shape is an explicit, versioned mapping owned by the SP — `FIN-APAC-SENIOR → refund_approver` — so the [Grant](../../part-2-domain-model/10-grant-and-delegation/README.md) that exists in the SP is traceable to the assertion that produced it.

### Trust is established at configuration time, not at runtime

This is the property that makes federation tractable and it is easy to miss when reading a flow diagram: the SP and IdP exchange trust material *before* any user logs in, and the runtime flow is just verification against that material.

| Established once | OIDC | SAML 2.0 |
|---|---|---|
| Who the issuer is | `issuer` URL, and the discovery document at `/.well-known/openid-configuration` | `EntityID` in the IdP metadata XML |
| How to verify signatures | JWKS URI, keys fetched and cached, selected by `kid` — rotation is an overlap | X.509 signing certificate embedded in metadata — rotation requires a metadata update on both sides |
| Where responses may be delivered | Registered redirect URIs, matched **exactly** | Assertion Consumer Service URL |
| Who the SP is | `client_id` (+ `client_secret` for confidential clients) | SP `EntityID` and SP metadata |
| What the SP may receive | Allowed scopes | Requested attributes / attribute statements |

Two operational differences fall out. OIDC's JWKS-by-URI makes key rotation a non-event: the IdP publishes a new key, SPs pick it up, and old tokens still verify against the old key until it is retired. SAML's certificate-in-metadata makes rotation a coordinated change across every SP, which is why enterprise SAML certificate expiries reliably cause outages. And exact redirect-URI matching exists because a wildcard or prefix match is an open-redirect-shaped vulnerability: a code delivered to an attacker-controlled path under a matched prefix is a code the attacker redeems.

### SAML versus OIDC, compared directly

Both do the same job. They are not equally pleasant, and the differences are not merely stylistic.

| | **SAML 2.0** | **OIDC (OpenID Connect)** |
|---|---|---|
| The artifact | An **assertion** — an XML document with subject, conditions, attribute statements | An **ID Token** — a compact JWT with registered claims |
| Encoding | XML, base64-encoded in a form field | JSON, base64url, three dot-separated segments |
| Signature | XML-DSig, over a canonicalized subtree — signature may cover the assertion, the response, or both | JWS over the exact bytes of `header.payload` |
| Delivery to the SP | Browser HTTP-POST binding: a self-submitting form posts the assertion to the ACS URL | The browser receives a short authorization `code`, which the SP exchanges server-to-server for tokens |
| Does the credential-bearing artifact pass through the browser? | **Yes** — the assertion itself | **No** (with authorization code) — only a one-time code does |
| Replay defense | `NotBefore`/`NotOnOrAfter` conditions, `InResponseTo`, one-time-use assertion IDs the SP must track | `nonce` bound to the browser session, `state` for CSRF, single-use code with `exp` |
| Discovery / metadata | Metadata XML exchanged, often manually | `/.well-known/openid-configuration`, machine-readable |
| Key rotation | Certificate embedded in metadata — coordinated update | JWKS endpoint — automatic overlap |
| Access to APIs afterwards | Not addressed. SAML authenticates, and API access is a separate problem | Built in: the same flow yields an access Token with Scopes |
| Mobile and native clients | Poor fit — needs a browser POST and gives no API token | Designed for it, with PKCE per RFC 8252 |
| Historic vulnerability surface | Large: XML canonicalization, signature wrapping, XML external entities, assertion-vs-response signing ambiguity | Smaller: mostly implementation errors in claim validation |
| Where it is entrenched | Enterprise: workforce SSO, HR and finance SaaS, universities, government | Modern web, mobile, consumer login, cloud workload federation |
| Logout | Single Logout profile exists and is notoriously unreliable | RP-initiated logout, front-channel and back-channel — also imperfect but simpler |

The position: **OIDC for anything new; SAML because a customer's IdP requires it.**

```mermaid
flowchart TB
    subgraph SAMLP["SAML 2.0 — the credential-bearing artifact traverses the browser"]
        S1["IdP signs the assertion<br/>(XML-DSig over a canonicalized subtree)"]
        S2["🌐 Browser HTTP-POST binding:<br/>a self-submitting form carries<br/>the ASSERTION ITSELF"]
        S3["SP parses the XML and verifies<br/>the signature — over its own view<br/>of the document"]
        S4["⚠️ The gap between the signed view and<br/>the parsed view is where signature<br/>wrapping and canonicalization<br/>attacks live"]
        S1 --> S2 --> S3 --> S4
    end
    subgraph OIDCP["OIDC — only a one-time code traverses the browser"]
        O1["Authorization server stores the code<br/>against client, redirect URI,<br/>PKCE challenge, subject, nonce"]
        O2["🌐 Browser carries a single-use CODE,<br/>valid for seconds, bound to<br/>one redirect URI"]
        O3["SP exchanges the code on a<br/>BACK CHANNEL the browser<br/>cannot observe or modify"]
        O4["✅ Tokens are JWS over exact bytes —<br/>no canonicalization step,<br/>so no gap to attack"]
        O1 --> O2 --> O3 --> O4
    end
```

The reasoning is not aesthetic. SAML's signature model operates over a canonicalized *view* of a document while the SP's parser operates over its own view, and the gap between those two views is what signature-wrapping attacks live in — a class of vulnerability that a compact, byte-exact JWS simply does not have. Add that SAML delivers the credential-bearing artifact through the browser while OIDC's authorization-code flow delivers only a one-time code, and the security argument is one-directional.

That said, an enterprise SaaS product without SAML support loses enterprise deals, so the practical architecture supports both behind one internal interface — the adapter boundary in [Part V, Chapter 7](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md) — so that the rest of the system sees one normalized Principal regardless of which protocol produced it.

### SP-initiated versus IdP-initiated

**SP-initiated** is the default and the safe one. The user arrives at the SP, the SP generates request state, redirects to the IdP, and the IdP's response is *correlated with that state*.

**IdP-initiated** starts at the IdP's application portal: the user clicks a tile and the IdP posts an unsolicited assertion to the SP. It exists because enterprise portals are how many organizations expect their users to reach applications.

The security difference is structural, not incidental:

| | SP-initiated | IdP-initiated |
|---|---|---|
| SP-generated request exists | Yes | **No** |
| CSRF binding (`state`) | Yes | **Impossible** — there is no prior request to bind to |
| Replay binding (`nonce`, `InResponseTo`) | Yes | **Absent** — the assertion cannot reference a request that never happened |
| Login CSRF possible | No | **Yes** — an attacker can cause a victim's browser to be logged in as the attacker's identity, or force a login the user did not intend |
| Deep linking to the originally requested page | Natural, via `state` | Requires a `RelayState` the SP must treat as untrusted input |
| OIDC equivalent | The standard flow | Not part of the specification. "IdP-initiated OIDC" means the IdP redirects to the SP, which then starts a normal SP-initiated flow |

The architectural resolution is the one OIDC bakes in: **IdP-initiated links should land on an SP endpoint that starts a fresh SP-initiated flow**, rather than on an endpoint that accepts an unsolicited assertion. The user experience is identical — one extra redirect nobody perceives — and the flow regains `state`, `nonce`, and replay binding. Where an unsolicited SAML assertion genuinely must be accepted, the compensating controls are a strict `NotOnOrAfter` window (minutes), mandatory tracking of consumed assertion IDs to prevent replay, and treating `RelayState` as an untrusted redirect target validated against an allowlist.

### Two sessions, two clocks

Federation creates a subtlety that causes most of its operational complaints: there are **two independent sessions**.

The **IdP session** is what makes SSO feel like SSO — the second application does not prompt because the IdP already has a session with this browser. The **SP session** is the [Session](../../part-2-domain-model/07-session/README.md) the application creates after consuming the assertion, with its own idle and absolute clocks.

Neither knows much about the other, which produces three real behaviours:

- **Logging out of the SP does not log out of the IdP.** The next click on the portal tile silently re-authenticates. Users read this as "logout is broken." The fix is RP-initiated logout to the IdP's end-session endpoint when a true SSO logout is intended — and being deliberate about when it is, because logging a user out of every federated application because they left one is often also wrong.
- **Disabling the user at the IdP does not end SP sessions.** The IdP prevents new authentications; existing SP sessions run to their own expiry. This is the federation form of revocation latency, and it is bounded by the SP's absolute session lifetime unless the SP subscribes to something better. Back-channel logout (OIDC) and SCIM deprovisioning events are the two mechanisms that close it, and neither is universally deployed — so the honest number for "how fast does deprovisioning take effect" is usually "the SP's session lifetime."
- **Single Logout is unreliable by construction.** Front-channel logout depends on the browser successfully loading a logout URL at every SP the user visited, in a third-party-cookie environment that browsers increasingly restrict. Back-channel logout is server-to-server and works, but requires every SP to implement it. Designing on the assumption that SLO fully works is a mistake; designing short SP absolute sessions for sensitive applications is the durable answer.

### Multi-tenant federation

A SaaS product where each customer brings their own IdP is the configuration where federation's failure modes are sharpest, because now the SP trusts *many* issuers.

Three rules, each of which corresponds to a real breach class:

**`iss` selects the tenant, and the tenant's expected `iss` is pinned.** Accepting an assertion because it came from *some* configured IdP and then reading the tenant from a claim inside it lets tenant A's IdP authenticate as tenant B's user. The mapping is one-directional: tenant → expected issuer → expected signing keys, established at configuration time.

**Email domains are not identity, and email is not an identifier.** Routing a login by email domain is convenient and creates the domain-takeover attack: whoever controls a domain's DNS can, at some IdPs, prove domain ownership and thereby claim every account with that email suffix. And matching users on `email` rather than `sub` is the standard account-takeover vector during a federation migration, because emails change and get reused ([Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md)).

**Just-in-time provisioning is a Grant, not a side effect.** Creating a user record on first federated login is normal and useful. Assigning Roles from asserted groups during that creation, without an explicit mapping owned by the SP, means the customer's directory administrator writes the SP's authorization state. Every JIT-created assignment should be a recorded Grant with a reason naming the assertion and the mapping rule that produced it.

## Architecture / Flow

### Components, with the two trust domains drawn

```mermaid
flowchart TB
    subgraph IDPD["🏛️ IdP TRUST DOMAIN — a different organization or a different security boundary"]
        IDP["Identity Provider<br/>· Identity registry (joiners/movers/leavers)<br/>· Credential store + MFA policy<br/>· authentication ceremony on ITS origin<br/>· signing key (private) in HSM/KMS"]
        DIR[("Corporate directory<br/>users, groups, departments")]
        JWKS["JWKS / metadata endpoint<br/>public keys, kid-selected"]
        IDPS[("IdP session with the browser<br/>— the thing that makes SSO feel like SSO")]
    end

    subgraph PUB["🌐 PUBLIC INTERNET"]
        BR["Browser<br/>carries the user between the two domains.<br/>The only transport between trust domains."]
    end

    subgraph SPD["🏢 SP TRUST DOMAIN — our application"]
        subgraph EDGE["🛡️ EDGE"]
            RP["Relying party / SSO endpoint<br/>· holds client_id + client credential<br/>· validates iss, aud, exp, nonce, signature<br/>· exchanges code server-to-server<br/>· NORMALIZES protocols behind one interface"]
        end
        MAP["Claim → Role mapping<br/>versioned, owned by US<br/>FIN-APAC-SENIOR → refund_approver"]
        AS["AuthN service<br/>creates the SP Session,<br/>records the Grant that the mapping produced"]
        SS[("SP Session store<br/>own idle + absolute clocks,<br/>own revocation")]
        GR[("Grants + Role catalog<br/>SP-owned authorization state")]
        SVC["Business services<br/>resource-level Enforcement Points"]
        AUD[("Audit store<br/>records the issuer, the assertion id,<br/>and the mapping rule applied")]
    end

    BR -->|"① lands here unauthenticated"| RP
    RP -->|"② 302 to IdP /authorize<br/>+ state + nonce + code_challenge"| BR
    BR -->|"── crosses the trust-domain boundary ──"| IDP
    IDP --> DIR
    IDP --> IDPS
    BR -->|"③ 302 back with ?code + state"| RP
    RP -->|"④ back-channel: POST /token<br/>server-to-server, no browser involved"| IDP
    RP -->|"⑤ fetch + cache signing keys by kid"| JWKS
    RP --> MAP
    MAP --> AS
    AS --> SS
    AS --> GR
    RP -.->|"issuer, assertion/token id, claims received"| AUD
    AS -.->|"Grant created by mapping rule X"| AUD
    BR -->|"⑥ ordinary authenticated traffic:<br/>Cookie: __Host-sid (SP session, not the IdP's)"| SVC
```

Five properties this diagram fixes:

**The browser is the only transport between the two trust domains** in the front-channel legs. That is why every front-channel parameter — `state`, `nonce`, `RelayState`, the redirect URI — is untrusted input requiring validation, and why the token exchange in step ④ is deliberately a back-channel call that the browser cannot observe or modify.

**Signing keys are fetched and cached, not configured per token.** The `kid` in the token header selects the key from the cached set, which is what makes IdP key rotation invisible to the SP.

**The claim → Role mapping is an SP-owned artifact between the protocol layer and the authorization state.** It is versioned and reviewed like a Policy, because it *is* one.

**The SP creates its own Session with its own clocks.** The IdP's session is not the SP's session, and the SP's revocation is not the IdP's revocation.

**Audit records the issuer and the mapping rule.** Six months later, "why did this user hold `refund_approver`" must resolve to "assertion from `https://idp.customer.example` at 09:14 carried group `FIN-APAC-SENIOR`, mapping rule v7 granted it" — otherwise a federated Grant is unexplainable.

### SP-initiated OIDC SSO, end to end

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser
    participant SP as Service Provider (our edge)
    participant SS as SP Session store
    participant IDP as Identity Provider (separate trust domain)
    participant JW as IdP JWKS endpoint
    participant SVC as Business service

    Note over BR,SP: ── public internet ── user is not authenticated
    BR->>SP: GET /invoices/9f2
    Note over SP: no SP session → begin SP-initiated flow.<br/>Generate state (CSRF), nonce (replay), code_verifier (PKCE).<br/>Store all three against the browser, plus the originally requested URL.
    SP-->>BR: 302 to IdP /authorize?client_id&redirect_uri<br/>&scope=openid profile email&state&nonce&code_challenge&response_type=code
    Note over BR,IDP: ── 🏛️ CROSSING INTO THE IdP TRUST DOMAIN ──
    BR->>IDP: GET /authorize
    alt IdP already has a session with this browser
        Note over IDP: no prompt — this is what SSO means
    else no IdP session
        IDP-->>BR: credential prompt on the IdP's own origin<br/>(passkey works here because origin binding is intact)
        BR->>IDP: assertion / password + MFA
        Note over IDP: IdP enforces ITS MFA policy, for every federated SP at once
    end
    IDP-->>BR: 302 to our redirect_uri?code=...&state=...
    Note over BR,SP: ── 🏢 BACK INSIDE OUR TRUST DOMAIN ──
    BR->>SP: GET /sso/callback?code&state
    Note over SP: ① state matches the stored value → not login CSRF.<br/>② redirect_uri was registered EXACTLY — no prefix matching.
    Note over SP,IDP: ── back-channel: server to server, the browser cannot see or alter this ──
    SP->>IDP: POST /token {code, code_verifier, client_id, client_assertion}
    IDP-->>SP: {id_token (JWT), access_token, refresh_token?}
    SP->>JW: fetch signing keys (cached, selected by the token's kid)
    JW-->>SP: JWKS
    Note over SP: validate the ID Token — all of these, not some:<br/>signature with PINNED alg + kid · iss == the tenant's expected issuer ·<br/>aud == our client_id · exp/iat within tolerance ·<br/>nonce == the value we generated · sub is the identifier (NOT email)
    Note over SP: Authentication complete → Principal produced.<br/>Nothing is authorized yet.
    SP->>SP: apply the claim→Role mapping:<br/>groups [FIN-APAC-SENIOR] → roles [support_agent, refund_approver]
    SP->>SS: create SP Session — new sid, own idle + absolute clocks,<br/>amr copied from the assertion, credential_ref = the issuer
    SS-->>SP: session created
    SP-->>BR: Set-Cookie: __Host-sid=new#59; HttpOnly#59; Secure#59; SameSite=Lax<br/>+ 302 to the originally requested /invoices/9f2
    Note over BR,SVC: ── ordinary authenticated traffic — the IdP is no longer involved ──
    BR->>SVC: GET /invoices/9f2 with the SP session cookie
    Note over SVC: authorize: capability, then tenancy + ownership after load.<br/>Federation changed WHO authenticated, not what gets authorized.
    SVC-->>BR: 200
```

The last note is the point of drawing the whole thing. Federation changes the left half of the causal chain — Identity, Credential, Authentication — and changes nothing about the right half. The [Principal](../../part-2-domain-model/02-principal/README.md) produced by consuming an assertion is the same kind of object a password login produces, and the resource-level check after loading the invoice is identical.

The validation block is deliberately enumerated rather than summarized. `nonce` unchecked means an ID Token captured from another session can be replayed into this one. `aud` unchecked means an ID Token minted for a *different* SP is accepted here — and in a multi-tenant deployment, `iss` unchecked means one tenant's IdP can authenticate as another tenant's user. These three are the entire security of federated authentication, and each is one line of code that is easy to omit and invisible when omitted.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Protocol for new integrations | SAML / OIDC | OIDC. Byte-exact JWS instead of XML canonicalization removes the signature-wrapping class, only a one-time code passes through the browser, key rotation is automatic via JWKS, and the same flow yields API tokens. Support SAML because customers require it, not because it is a peer. |
| Own the Credential or federate | Own passwords / federate to an IdP | Federate for workforce access without exception — MFA, lifecycle, and deprovisioning become one policy for every application. For consumer products, own the Credential and make it a passkey. |
| Flow initiation | Accept IdP-initiated assertions / redirect portal links into an SP-initiated flow | Redirect into SP-initiated. It regains `state`, `nonce`, and replay binding for the cost of one imperceptible redirect. Where unsolicited SAML must be accepted: minutes-long validity, consumed-assertion-ID tracking, and `RelayState` validated against an allowlist. |
| Redirect URI matching | Prefix or wildcard / exact | Exact. Prefix matching is an open-redirect-shaped hole: a code delivered under a matched path the attacker controls is a code the attacker redeems. |
| Asserted groups | Use them as Roles directly / map them to SP Roles through a versioned mapping | Versioned mapping owned by the SP. Direct use hands the SP's authorization model to whoever administers the customer's directory, with no review and no way to answer "who can refund." |
| Subject identifier | `email` / `sub` | `sub`. Emails change and are reused, and matching on them is the standard account-takeover vector during a federation migration. |
| Multi-tenant issuer trust | Accept any configured IdP, read tenant from a claim / pin tenant → expected `iss` and keys | Pin per tenant. Otherwise one tenant's IdP authenticates as another tenant's user, and the signature is genuinely valid. |
| JIT provisioning | Create the user and assign Roles silently / create the user and record an explicit Grant | Record a Grant naming the assertion and the mapping rule. A federated privilege with no recorded reason is unexplainable at review time. |
| SP session lifetime under federation | Long, since the IdP is authoritative / short for sensitive applications | Short for sensitive applications. IdP-side deprovisioning does not end SP sessions, so the SP's absolute lifetime *is* the deprovisioning latency unless back-channel logout is deployed. |
| Single Logout | Rely on it / design as if it partially fails | Design as if it partially fails. Front-channel logout depends on the browser loading a URL at every SP in a third-party-cookie-restricted environment. Back-channel logout works and requires every SP to implement it. |
| Number of IdPs the SP trusts | One hardcoded / an adapter boundary per provider | Adapter boundary. Enterprise deployments always eventually need a second protocol, a second provider, or a per-tenant issuer. |

## Interview Angle

- "What do you validate on the ID Token?" is the load-bearing question. A complete answer is signature with a pinned algorithm and `kid`, `iss` against the *expected* issuer for this tenant, `aud` against our `client_id`, `exp`/`iat`, and `nonce` against the value we generated — plus the statement that `sub`, not `email`, is the identifier.
- Expect "SAML or OIDC?" The strong answer compares mechanisms rather than eras: XML-DSig over a canonicalized subtree versus JWS over exact bytes, the assertion passing through the browser versus a one-time code, certificate-in-metadata versus JWKS rotation, and no API token versus a built-in access Token.
- IdP-initiated flows are a reliable senior probe. Naming that there is no prior request to bind `state` and `nonce` to, so login CSRF and assertion replay are structurally available, and that the fix is redirecting into an SP-initiated flow, is a strong answer.
- Volunteering the blast radius unprompted — one IdP compromise is every federated application, so the IdP's signing key belongs in an HSM and its administrative access is the most privileged in the organization — connects federation to least privilege correctly.
- The two-sessions problem is where operational experience shows. "The user was disabled in the directory — when do they lose access?" The honest answer is the SP's absolute session lifetime, unless back-channel logout or SCIM deprovisioning is wired up, and most deployments have neither.
- Insisting that asserted groups are mapped to Roles through an SP-owned versioned mapping, rather than used as Roles, shows the ownership boundary is understood. It is also the answer to "how do you handle a customer whose group names are chaotic."
- A weak answer says federation "removes the need to think about authorization." It removes the Credential store. Roles, Policies, tenancy, and ownership checks are all still the SP's, unchanged.

## Key Takeaways

- Federation replaces Credential verification with signature verification, which makes `iss`, `aud`, and `nonce` validation the entire security of authentication rather than a checklist item.
- The IdP owns Identity lifecycle, Credentials, MFA, and the authentication ceremony. The SP owns Roles, Policies, its own Session, and every resource-level check. Asserted groups are an *input* to an SP-owned, versioned mapping — never Roles themselves.
- Trust is established at configuration time (issuer, keys, redirect URIs, client identity) and merely verified at runtime. OIDC's JWKS makes key rotation an overlap; SAML's certificate-in-metadata makes it a coordinated change, which is why SAML certificate expiries cause outages.
- OIDC for anything new: byte-exact JWS instead of XML canonicalization, only a one-time code through the browser, automatic key rotation, and API tokens from the same flow. Support SAML because enterprise customers require it, behind an adapter that normalizes both into one Principal.
- SP-initiated flows can bind `state` and `nonce` to a prior request. IdP-initiated flows cannot, which makes login CSRF and assertion replay structurally available — so portal links should land on an endpoint that starts a fresh SP-initiated flow.
- Redirect URIs are matched exactly. Prefix matching lets a code be delivered to a path the attacker controls.
- There are two sessions with two clocks. SP logout does not log out of the IdP, and IdP deprovisioning does not end SP sessions — so the SP's absolute session lifetime is the real deprovisioning latency unless back-channel logout is deployed. Single Logout is unreliable by construction.
- In multi-tenant federation, `iss` selects the tenant and is pinned per tenant. Reading the tenant from a claim inside a validly-signed assertion lets one customer's IdP authenticate as another's user.
- One IdP compromise is a compromise of everything federated to it — the largest concentration of blast radius in a federated architecture, and the reason the IdP's signing key and administrative access get the strongest controls available.
- Next: [OAuth2/OIDC Flows Deep Dive](../07-oauth2-oidc-flows-deep-dive/README.md) — the flows themselves, in full, including why PKCE is now required even where a client can keep a secret.

## Further Reading

- OpenID Connect Core 1.0 — ID Token validation rules (§3.1.3.7) and the `nonce` requirement.
- OASIS SAML 2.0 Core and the Web Browser SSO Profile; the SAML Security and Privacy Considerations document for the signature-wrapping and canonicalization issues.
- OIDC Back-Channel Logout 1.0 and Front-Channel Logout 1.0 — and RFC 7644 (SCIM) for deprovisioning that does not depend on browser-mediated logout.
- RFC 9068 — JWT profile for OAuth 2.0 access tokens, for the SP that also consumes access Tokens from the same IdP.
