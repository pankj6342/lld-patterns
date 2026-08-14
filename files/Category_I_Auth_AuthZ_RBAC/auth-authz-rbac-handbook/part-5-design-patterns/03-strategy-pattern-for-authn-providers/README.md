# Strategy Pattern for AuthN Providers

> One interface, many Credential mechanisms, one output shape. The rest of the system receives a Principal and never learns whether a password, an OIDC assertion, an API key, or a client certificate produced it — except through the one claim that says which, because sometimes it must.

**Depends on:** [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Credential](../../part-2-domain-model/03-credential/README.md), [Principal](../../part-2-domain-model/02-principal/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Layered AuthN/AuthZ Architecture](../../part-3-architecture/01-layered-authn-authz-architecture/README.md)
**Used by:** [Chain of Responsibility for Middleware](../04-chain-of-responsibility-for-middleware/README.md), [Adapter Pattern for External IdPs](../07-adapter-pattern-for-external-idps/README.md), [Part VI — Public API Platform with API Keys](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md), [Part VI — Bank-Grade MFA and Step-Up Auth](../../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md)
**Trust relationship:** all three, and this chapter is the one place they meet in a single component. The strategy set spans relationships by construction — password and OIDC serve UI-to-service, mTLS serves internal service-to-service, API keys and HMAC signatures serve service-to-external-service. The per-route mechanism allow-list described below is what stops a mechanism belonging to one relationship from being accepted on a path that belongs to another.

## Core Idea

[Authentication Models](../../part-1-foundations/03-authentication-models/README.md) catalogued seven mechanisms and made the point that they differ mainly in *what an attacker gets when the Credential leaks*. What it did not resolve is the operational consequence: a real system runs several of them **at the same time**, in the same process, on overlapping routes — a browser session for the console, OIDC federation for enterprise tenants, API keys for the public API, mTLS for internal callers, HMAC for a partner's webhooks.

The pre-pattern shape is one `authenticate()` function that grows a branch per mechanism, and the branches leak: each one builds a slightly different notion of "who this is," so downstream code starts asking *how* the caller authenticated in order to know what fields it can read.

The Strategy pattern's contribution here is two-sided, and the second side is the one that matters. **One interface with one implementation per mechanism** is the obvious half. **One output type — a [Principal](../../part-2-domain-model/02-principal/README.md) with a normalized claim set, including an `amr` claim naming the mechanism** — is the half that actually decouples callers, because it means downstream code never branches on mechanism *except* when authentication strength is genuinely part of the Policy.

## Concept

### The pain: a branch per mechanism, and a Principal per branch

```java
// the shape this pattern replaces
Object authenticate(HttpRequest req) {
    if (req.header("Authorization").startsWith("Bearer ")) { /* ... returns a JwtUser */ }
    else if (req.header("X-Api-Key") != null)              { /* ... returns an ApiClient */ }
    else if (req.cookie("sid") != null)                    { /* ... returns a SessionUser */ }
    else if (req.clientCertificate() != null)              { /* ... returns a String spiffeId */ }
    // ...
}
```

Three failures, in increasing order of severity.

**Four output types.** `JwtUser`, `ApiClient`, `SessionUser`, and a bare `String` all mean "who is calling," so every downstream consumer either branches on the type or receives a lowest-common-denominator map. [Principal](../../part-2-domain-model/02-principal/README.md)'s rule — claims are a Principal object, never a raw map passed around by convention — is violated at the source.

**Adding a mechanism edits the dispatcher.** Supporting mTLS on a route where API keys already work means editing a function that four teams depend on, and the edit is in the security-critical path of every request.

**The dispatch order becomes a security decision nobody made.** The function accepts whichever Credential it happens to check first. A request presenting both a valid API key and an expired session cookie authenticates as the API client — which may be exactly wrong for a route where the API key is meant to identify an integration, not a human.

### The interface, and why the return type is a sealed result

```java
sealed interface AuthenticationResult {
    record Success(Principal principal) implements AuthenticationResult {}
    record Failure(String reasonCode) implements AuthenticationResult {}
    record NotAttempted() implements AuthenticationResult {}          // no Credential of my kind present
    record ChallengeRequired(Challenge challenge) implements AuthenticationResult {}  // MFA step, WebAuthn assertion
}
```

Four outcomes rather than "Principal or exception," for the same reason [Policy](../../part-2-domain-model/06-policy/README.md) has four decision outcomes. `NotAttempted` is structurally distinct from `Failure`: "there is no client certificate on this connection" must not consume a rate-limit budget or emit a failed-authentication Audit event, while "the certificate is expired" must do both. `ChallengeRequired` is what keeps multi-step ceremonies (a second factor, a WebAuthn assertion, a device-code poll) inside the strategy rather than as a special case in the dispatcher.

`Failure` carries a **reason code for Audit, not for the response body**. [Authentication Models](../../part-1-foundations/03-authentication-models/README.md)'s enumeration concern applies: the caller receives an indistinguishable 401 whether the Identity does not exist, the password is wrong, or the account is locked; the [Audit](../../part-2-domain-model/11-audit-log/README.md) record receives the precise reason, which is what makes credential-stuffing patterns legible.

### Selection is by presentation shape, constrained by an allow-list

The dispatcher's job is to pick a strategy. Two rules make that safe, and both are about *not* trusting the caller.

**Never let the request name its own strategy.** A parameter like `?auth_method=api_key` or a body field selecting the mechanism is a downgrade attack surface: the attacker picks the weakest mechanism the server supports. Selection is derived from what is *presented* — a `Bearer` prefix, a session cookie, a verified peer certificate on the connection — and nothing else.

**Constrain the accepted set per route, not globally.** This is the rule that is almost always missing, and it is the one that keeps the three trust relationships from bleeding into each other:

| Route class | Mechanisms allowed | Mechanisms that must be refused, and why |
|---|---|---|
| `/console/**` (human, browser) | Session cookie, OIDC-issued access Token | API key — an integration Credential must not be usable to drive a human console, or a leaked key inherits every UI capability |
| `/api/v1/**` (public API) | API key, OAuth2 client-credentials Token | Session cookie — accepting cookies here is the CSRF surface, and a browser-driven cross-site request becomes an API call |
| `/internal/**` (service-to-service) | mTLS peer identity, internally-signed Token | Everything external. An external Credential accepted on an internal route erases the boundary [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) exists to draw |
| `/webhooks/{partner}` | HMAC signature over the raw body | Everything else — there is no Principal to speak of on this path, only a verified sender ([Part III, ch.4](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)) |
| `/admin/**` | Session cookie **with** a phishing-resistant `amr` | Anything that cannot carry an `amr` claim, which is most machine Credentials |

The allow-list is a property of the route's declaration, enforced alongside the permission declaration from [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), and it is **deny-by-default**: a route that declares no mechanism set accepts nothing.

### Trying strategies in sequence: legitimate, with one hazard

When more than one mechanism is allowed on a route, the dispatcher tries the applicable ones and takes the first `Success`. That is a [Chain of Responsibility](../04-chain-of-responsibility-for-middleware/README.md) over strategies, and it is fine — with one hazard worth naming.

**Accepting the first success means accepting the weakest allowed mechanism.** If a route allows both a cookie Session and an API key, an attacker with a leaked key gets in even though the intended human path has MFA behind it. Two defenses, and the first is better: keep the allowed set per route narrow enough that all its members are equivalent in strength, and where they cannot be, express the strength requirement as a Policy condition on `amr` rather than as an ordering in the dispatcher. Ordering is invisible; an `amr` condition is a reviewable rule.

**A `Failure` from one strategy does not fall through to another.** If a `Bearer` Token is present and invalid, the answer is 401 — not "try the cookie next." Falling through turns an expired-token error into a silent identity switch, and produces requests attributed to whichever Credential happened to still be valid.

### Normalizing the output: the point of the whole exercise

Every strategy produces the same [Principal](../../part-2-domain-model/02-principal/README.md), and the normalization work differs sharply per mechanism:

| Strategy | Identity comes from | Claims resolved by the strategy | `amr` recorded |
|---|---|---|---|
| Password | Local Credential store lookup | Local Grants → Roles | `pwd`, plus `otp` or `webauthn` after a challenge |
| OIDC federation | `sub` + `iss` from a verified ID Token, mapped to a local Identity ([Adapter](../07-adapter-pattern-for-external-idps/README.md)) | Local Grants, plus group claims mapped to local Roles | Whatever the IdP asserted, translated — never invented |
| API key | Key ID → client record | The client's Scopes; usually **no** Roles | `apikey` (and no human factors, ever) |
| mTLS | Verified peer certificate's SPIFFE ID or SAN | Workload Grants ([mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md)) | `mtls` |
| Internal signed Token | `sub` from a verified internal Token, with `act` if delegated | Claims carried in the Token, re-verified | Propagated from the original authentication |

Two normalization rules matter more than the table.

**`amr` is asserted, never inferred or upgraded.** A strategy records the factors that were actually verified. An OIDC strategy that maps a partner IdP's unknown assertion to `amr: [webauthn]` because the tenant is expected to enforce passkeys has fabricated evidence, and every downstream step-up Policy is now decorative. Federation's honest position, per [SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md), is that the assertion is what the IdP said and no more.

**Principal type is part of the normalized shape.** `HUMAN`, `WORKLOAD`, `CLIENT` — an API-key strategy produces a `CLIENT` Principal with Scopes and no Roles, and it must not be shaped to look like a human so that human-oriented Policy accidentally applies to it.

### Strategy, Adapter, and Chain: three patterns, three jobs

These get conflated, and the distinction is operational rather than academic:

- **Strategy (this chapter)** selects among *mechanisms* — password vs mTLS vs API key. One interface, one implementation per mechanism, selection by presentation.
- **[Adapter](../07-adapter-pattern-for-external-idps/README.md)** normalizes among *providers of the same mechanism* — Google OIDC vs Okta SAML vs a legacy LDAP directory, all producing the same Principal. An adapter usually sits *inside* one strategy: the "federated" strategy holds a registry of per-IdP adapters.
- **[Chain of Responsibility](../04-chain-of-responsibility-for-middleware/README.md)** sequences *stages* — parse, verify, load Principal, check permission. The strategy dispatcher is one link in that chain, not the chain itself.

A system that builds only the strategy layer ends up with a `GoogleAuthStrategy` and an `OktaAuthStrategy` that are 90% identical OIDC code, which is the signal the adapter split was missed.

### What strategies must not own

| Not the strategy's job | Whose job |
|---|---|
| Deciding what the Principal may do | The PDP ([ch.2](../02-pep-pdp-pip-pap-pattern/README.md)) — a strategy that returns "authenticated and authorized" has merged the two steps the whole book separates |
| Issuing the Session or Token | The Session/Token issuer, after a `Success`. A strategy authenticates; it does not mint carriers |
| Rate limiting and lockout | The pipeline, uniformly. Per-strategy counters miss password spraying across accounts ([Audit Log](../../part-2-domain-model/11-audit-log/README.md)) |
| Emitting the authentication Audit event | The pipeline, via [Observer](../10-observer-pattern-for-audit-events/README.md) — otherwise every new strategy re-implements the record and one of them omits failures |

## Architecture / Flow

### Dispatch, with the boundaries the strategies span

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        BR["Browser — cookie"]
        MOB["Mobile — Bearer Token"]
        EXT["Partner integration — API key / HMAC"]
    end
    subgraph MESH["🏢 INTERNAL NETWORK"]
        SVC["Peer workload — mTLS + internal Token"]
    end
    subgraph EDGE["🛡️ AUTHENTICATION STAGE (edge or service middleware)"]
        RT["Route declaration:<br/>allowed mechanism set — deny by default"]
        DIS["Dispatcher<br/>· selects by what is PRESENTED<br/>· never by a request parameter<br/>· intersects with the route's allowed set"]
        subgraph STRAT["Strategy registry — one per mechanism"]
            S1["SessionCookieStrategy"]
            S2["BearerTokenStrategy"]
            S3["FederatedOidcStrategy<br/>(holds per-IdP adapters — ch.7)"]
            S4["ApiKeyStrategy"]
            S5["MtlsPeerStrategy"]
            S6["HmacWebhookStrategy"]
        end
        NORM["Normalization<br/>· one Principal shape<br/>· type: HUMAN | WORKLOAD | CLIENT<br/>· amr: what was actually verified<br/>· tenant resolved · Grants resolved"]
    end
    OUT["Principal<br/>— everything downstream sees only this"]
    BR --> RT
    MOB --> RT
    EXT --> RT
    SVC --> RT
    RT --> DIS
    DIS --> S1
    DIS --> S2
    DIS --> S3
    DIS --> S4
    DIS --> S5
    DIS --> S6
    S1 --> NORM
    S2 --> NORM
    S3 --> NORM
    S4 --> NORM
    S5 --> NORM
    S6 --> NORM
    NORM --> OUT
    NOTE["Adding a seventh mechanism:<br/>one new class plus one route-declaration edit.<br/>Zero changes downstream of Principal."]
    OUT --- NOTE
```

### Two mechanisms, one output — and where they stop being interchangeable

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (public internet)
    participant PT as Partner service (external)
    participant AU as Authentication stage
    participant SR as Strategy registry
    participant PDP as PDP
    participant H as Handler
    participant AUD as Audit store

    Note over BR,AU: ── case A: human, UI-to-service ──
    BR->>AU: POST /console/invoices/9f2/refund + Cookie: sid=opaque
    AU->>SR: route allows [cookie, oidc-token] — cookie presented
    SR-->>AU: Success — Principal { sub u_5512, type HUMAN,<br/>tenant acme, roles [(refund_approver, tenant:acme)],<br/>amr [pwd, webauthn], auth_time 14:02 }
    AU->>AUD: AUTHN_SUCCESS (mechanism cookie, amr pwd+webauthn)
    AU->>H: request + Principal
    H->>PDP: decide(principal, invoice:refund, resource)
    PDP-->>H: Permit — rule requires amr ∋ phishing-resistant factor
    H-->>BR: 200

    Note over PT,AU: ── case B: external client, service-to-external-service, same action ──
    PT->>AU: POST /api/v1/invoices/9f2/refund + X-Api-Key: ak_live_...
    AU->>SR: route allows [apikey, client-credentials] — key presented
    SR-->>AU: Success — Principal { sub cl_8830, type CLIENT,<br/>tenant acme, roles [], scopes [invoices.refund],<br/>amr [apikey] }
    AU->>AUD: AUTHN_SUCCESS (mechanism apikey)
    AU->>H: request + Principal
    H->>PDP: decide(principal, invoice:refund, resource)
    PDP-->>H: Deny (reason step_up_required — amr has no<br/>phishing-resistant factor for amounts over 25000)
    H->>AUD: AUTHZ_DENY with reason and deciding rule
    H-->>PT: 403
    Note over H,PDP: The handler branched on NOTHING. Both cases handed it a Principal.<br/>The strength difference lives in one Policy condition on amr —<br/>which is exactly where it is reviewable.
```

The final note is the pattern's payoff stated as an outcome rather than a structure. The handler is mechanism-blind, and yet the system still distinguishes a passkey-backed human from a leaked API key — because the distinction was normalized into a claim instead of being left as a type difference the handler would have to interrogate.

## Code

Interface first, then two implementations with everything mechanism-specific elided.

```java
package com.handbook.authzrbac.authn;

public interface AuthenticationStrategy {
    String mechanism();                                    // 'apikey', 'mtls', 'cookie' — the amr value, and the allow-list key
    boolean canAttempt(RequestContext ctx);                // is a Credential OF MY KIND present? cheap, no I/O
    AuthenticationResult authenticate(RequestContext ctx);  // never returns a partially-built Principal
}

final class ApiKeyStrategy implements AuthenticationStrategy {
    public String mechanism() { return "apikey"; }
    public boolean canAttempt(RequestContext ctx) { return ctx.header("X-Api-Key").isPresent(); }

    public AuthenticationResult authenticate(RequestContext ctx) {
        var presented = ctx.header("X-Api-Key").orElseThrow();
        return keys.findByPrefix(ApiKeys.prefixOf(presented))                 // lookup by id, never by the secret
            .filter(k -> ApiKeys.constantTimeEquals(k.hash(), ApiKeys.hash(presented)))
            .filter(ApiKeyRecord::isActive)
            .<AuthenticationResult>map(k -> new Success(Principal.client(
                    k.clientId(), k.tenantId(), k.scopes(), List.of("apikey"))))  // CLIENT: scopes, no roles
            .orElse(new Failure("api_key_invalid_or_revoked"));                   // precise for Audit, opaque to the caller
    }
}

final class MtlsPeerStrategy implements AuthenticationStrategy {
    public String mechanism() { return "mtls"; }
    public boolean canAttempt(RequestContext ctx) { return ctx.verifiedPeerCertificate().isPresent(); }
    // ... SPIFFE ID from the SAN, workload Grants resolved, Principal.workload(..., List.of("mtls"))
}
```

Three details are load-bearing. `canAttempt` answers "is a Credential of my kind present," which is what makes `NotAttempted` cheap and keeps a missing certificate from being recorded as a failed authentication. The API-key lookup is by key **prefix/id** with a constant-time comparison of the hash — the secret is never a lookup key and never compared with `equals`. And `Principal.client(...)` produces a `CLIENT`-typed Principal carrying Scopes and no Roles, so the shape itself prevents an integration Credential from being treated as a person.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Dispatch input | A request parameter naming the mechanism / the shape of what is presented | Presented shape only. A caller-selected mechanism is a downgrade attack the server implemented for the attacker. |
| Allowed mechanisms | One global set / declared per route, deny by default | Per route. It is the only control that stops an API key from driving a human console or a cookie from reaching a public API. |
| Multiple applicable strategies | First success wins / keep the allowed set strength-equivalent and express strength as an `amr` Policy condition | The latter. Dispatcher ordering is invisible to review; an `amr` condition is a reviewable rule. |
| A strategy's `Failure` | Fall through to the next strategy / stop with 401 | Stop. Falling through turns an expired Credential into a silent identity switch. |
| Return type | `Principal` or throw / sealed result with four outcomes | Sealed result. `NotAttempted` must not consume lockout budget or emit failure Audit events, and `ChallengeRequired` keeps MFA inside the strategy. |
| Failure detail | Return the precise reason / opaque 401 with a precise Audit record | Opaque outward, precise inward. Distinguishable failures are an enumeration oracle; the Audit record is where stuffing patterns become visible. |
| `amr` for federated logins | Infer from tenant configuration / record only what the IdP asserted | Only what was asserted. Inferred factors make every step-up Policy decorative. |
| Per-IdP variation | One strategy per IdP / one federated strategy holding adapters | Adapters inside one strategy. Otherwise `GoogleAuthStrategy` and `OktaAuthStrategy` are 90% duplicated OIDC code. |
| Principal shape per mechanism | A mechanism-specific type each / one Principal with a `type` and `amr` | One shape. Multiple output types push mechanism-awareness into every downstream consumer, which is the coupling the pattern exists to remove. |
| Rate limiting and lockout | Inside each strategy / in the pipeline, uniformly | Pipeline. Per-strategy counters cannot see spraying across accounts, and each new strategy would re-implement the control. |
| Session/Token issuance | Inside the successful strategy / after it, in one issuer | After. A strategy that mints carriers duplicates lifetime, binding, and rotation rules per mechanism. |

## Interview Angle

- The distinguishing answer to "we need to support SSO as well as passwords" is not "add a branch" but "one strategy interface, one normalized Principal, and a per-route allow-list of accepted mechanisms." The allow-list is the half candidates omit, and it is the security half.
- Volunteering the downgrade risk — that a caller-chosen mechanism, or a broad allowed set, means the attacker picks the weakest available Credential — is a strong signal.
- `NotAttempted` versus `Failure` is a precision detail with operational consequences: a missing Credential of one kind must not increment lockout counters or pollute failed-authentication metrics used to detect stuffing.
- Expect "how does the rest of the system know the caller used a passkey rather than a password?" The answer is `amr` on the Principal plus a Policy condition, not a type check — and the crucial rider is that `amr` is only ever what was actually verified.
- Distinguishing Strategy (mechanisms) from Adapter (providers of one mechanism) from Chain (pipeline stages), and noting that adapters live inside the federated strategy, shows the three patterns were understood as different jobs rather than as synonyms.
- A weak answer has each strategy also decide authorization or issue the Session. Both merge steps the causal chain keeps separate, and the second duplicates carrier lifetime rules per mechanism.

## Key Takeaways

- One interface per mechanism, selection by what is presented, and one normalized Principal out. The normalization is the decoupling — multiple output types push mechanism-awareness into every caller.
- The request never names its own mechanism. Selection is derived from the presented Credential and intersected with a per-route allow-list that denies by default.
- The per-route allow-list is where the three trust relationships are kept apart: an API key must not drive a human console, a cookie must not be accepted on a public API, and no external Credential is accepted on an internal route.
- Trying several allowed strategies and taking the first success accepts the weakest allowed mechanism. Keep the allowed set strength-equivalent, and express strength requirements as `amr` Policy conditions rather than as dispatcher ordering.
- A `Failure` stops the pipeline; it never falls through to another strategy, which would silently switch identities.
- The result type has four outcomes. `NotAttempted` keeps a missing Credential out of lockout counters and failure metrics; `ChallengeRequired` keeps MFA and WebAuthn ceremonies inside the strategy.
- Failures are opaque to the caller and precise in [Audit](../../part-2-domain-model/11-audit-log/README.md). Distinguishable 401s are an enumeration oracle.
- `amr` records only factors actually verified. Inferring a stronger factor from tenant configuration makes every step-up Policy decorative.
- Strategies authenticate and nothing else: no authorization, no carrier issuance, no rate limiting, no Audit writing. Each of those belongs to one shared component so a new mechanism cannot omit it.
- Next: [Chain of Responsibility for Middleware](../04-chain-of-responsibility-for-middleware/README.md) — the pipeline this dispatcher is a single link in, and how the links after it stay separable.
