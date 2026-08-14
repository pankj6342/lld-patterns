# Adapter Pattern for External IdPs

> Onboarding the second enterprise customer's Identity Provider must be a configuration row and one small class, not a fork of the login path. The adapter is the seam that makes that true — and the mapping of their groups to your Roles is deliberately not part of it.

**Depends on:** [SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md), [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Principal](../../part-2-domain-model/02-principal/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Strategy Pattern for AuthN Providers](../03-strategy-pattern-for-authn-providers/README.md)
**Used by:** [Part VI — SSO Portal for Enterprise](../../part-6-case-studies/08-sso-portal-for-enterprise/README.md), [Part VI — Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md), [Part VI — CI/CD Pipeline Service Accounts](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md), [Part VII — Common Mistakes](../../part-7-interview-guide/02-common-mistakes/README.md)
**Trust relationship:** primarily UI-to-service, in its enterprise form — a human authenticates at an Identity Provider in another organization's trust domain and is admitted here. The integration itself is **service-to-external-service**: fetching metadata and JWKS from a party the organization does not operate, on infrastructure it does not control. The same adapter shape also serves workload federation, where a CI system's OIDC token is exchanged for short-lived credentials ([Case Study 7](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md)).

## Core Idea

[SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md) established the trade: the organization stops verifying Credentials and starts verifying signatures from a party in a different trust domain, buying central lifecycle control and concentrating blast radius. What it did not address is the shape of the code once there are **eleven** such parties — three on OIDC, six on SAML, one on a legacy LDAP directory, and one enterprise whose Azure tenant emits groups as a URL to fetch rather than as a claim.

The pain is specific and commercially visible: a sales cycle stalls because supporting the prospect's IdP is a two-week engineering project. That happens when provider variance is handled by branching inside the login path, so each new provider adds branches to code every existing customer depends on.

The Adapter pattern's contribution is one interface — external assertion in, a normalized internal claim set out — with one implementation per provider *protocol*, and per-provider variance expressed as **configuration data rather than code**. The pattern's second and less obvious contribution is a boundary: the adapter normalizes *shape*, and it does not decide *privilege*. Group-to-[Role](../../part-2-domain-model/04-role/README.md) mapping is tenant configuration evaluated after the adapter returns, which is what keeps onboarding a customer out of the deployment pipeline entirely.

## Concept

### Three axes of variance, and only one of them belongs in code

| Axis | What varies | Where it belongs |
|---|---|---|
| **Protocol** | OIDC (JSON, JWT, JWKS, discovery document) vs SAML 2.0 (XML, signed assertions, entity metadata, HTTP-POST binding) vs LDAP (a bind operation and a directory search, with no assertion at all) | **Code** — one adapter class per protocol. There are three or four protocols in the world, not eleven |
| **Claim naming and location** | `email` vs `mail` vs `userPrincipalName`; `groups` as an array, as a space-delimited string, or as a URL to fetch; `sub` vs SAML `NameID` with five format variants | **Configuration** — a per-provider claim map. This is the axis that fools teams into writing a class per customer |
| **Lifecycle** | JIT provisioning on first login vs SCIM push vs nightly LDAP sync; deprovisioning that works vs deprovisioning that does not exist | **A separate component** — the adapter authenticates; provisioning and deprovisioning are their own path |

The middle row is where the pattern earns its keep. Eleven providers with eleven claim layouts, handled as eleven classes, is eleven pieces of code to test and deploy. Handled as one OIDC adapter plus eleven configuration rows, onboarding is a data change and the code path being exercised is the one already in production for ten other customers.

The third row deserves its own warning. **Federated authentication does not deprovision.** When an employee is disabled at the IdP, nothing tells this system — the next login simply fails, while any live [Session](../../part-2-domain-model/07-session/README.md) here continues. SAML Single Logout is unreliable in practice, and OIDC back-channel logout is only as good as the IdP's implementation. The honest design uses short local Sessions for federated Principals plus SCIM deprovisioning where available, and states the residual window explicitly ([Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)).

### The adapter's contract: normalize shape, assert nothing new

```mermaid
flowchart LR
    subgraph EXT["🌍 THIRD-PARTY TRUST DOMAINS — one per customer, not operated here"]
        G["Google Workspace<br/>OIDC · discovery · JWKS<br/>sub · email · hd · groups absent"]
        O["Okta<br/>SAML 2.0 · signed XML assertion<br/>NameID emailAddress ·<br/>attribute statements"]
        AZ["Entra ID<br/>OIDC · groups may arrive as a<br/>URL to fetch when the list is large"]
        LD["Legacy LDAP directory<br/>bind plus search · no assertion ·<br/>memberOf DNs"]
    end
    subgraph BND["🛡️ ADAPTER LAYER — the boundary where foreign shapes stop"]
        A1["OidcAdapter"]
        A2["SamlAdapter"]
        A3["LdapAdapter"]
        CFG["Per-provider configuration (data)<br/>· issuer · JWKS or signing certs · entityID<br/>· expected audience · clock-skew tolerance<br/>· claim map: subject, email, groups, name<br/>· whether groups need a second fetch"]
    end
    NORM["ExternalIdentityAssertion — the normalized output<br/>· issuer (the trust anchor that vouched)<br/>· externalSubject (STABLE, opaque, from the IdP)<br/>· email (informational only)<br/>· externalGroups: raw, UNTRANSLATED strings<br/>· assertedFactors (amr) — only what was actually asserted<br/>· assertedAt · expiresAt"]
    MAP["Tenant-scoped mapping configuration<br/>externalGroup → local Role<br/>— DATA, per tenant, reviewable,<br/>audited, and NOT adapter code"]
    PRIN["Principal<br/>local Identity · tenant ·<br/>role-scope pairs · amr"]
    G --> A1
    AZ --> A1
    O --> A2
    LD --> A3
    CFG -.-> A1
    CFG -.-> A2
    CFG -.-> A3
    A1 --> NORM
    A2 --> NORM
    A3 --> NORM
    NORM --> MAP --> PRIN
```

Two design rules are drawn into that diagram, and both are frequently violated.

**The adapter emits raw external group names, untranslated.** If the adapter maps `okta-group-finance-admins` to the local Role `finance_controller`, then a customer's reorganization is a code change here. Emitting the raw strings and translating them through per-tenant mapping data makes onboarding and re-mapping a configuration operation — and makes the mapping reviewable and auditable as the privilege decision it actually is.

**The adapter asserts only what the IdP asserted.** `assertedFactors` is transcribed, never inferred. An adapter that reports `webauthn` because the customer's contract says they enforce passkeys has fabricated the evidence every step-up Policy depends on, per [Strategy Pattern](../03-strategy-pattern-for-authn-providers/README.md).

### Identity linking: `(issuer, subject)`, never email

The single most consequential detail in federation, and it is a two-line decision with a large blast radius.

The local Identity is keyed on **the pair `(issuer, externalSubject)`**. Email is stored as an attribute and never used as the join key. Four reasons:

- **Email is mutable.** A name change reassigns `priya.sharma@customer.com`, and a key on email silently rebinds the local Identity to a different person's login.
- **Email is reassignable.** Enterprises hand a departed employee's address to their replacement, who then inherits their local Identity, Grants, and history.
- **Email is not unique across issuers.** Two federated tenants can both assert the same address, and a key on email merges two different people.
- **Some issuers do not assert it at all**, or assert an unverified value, which turns the key into attacker-controlled input.

The corollary is that **an unverified email claim must never auto-link to an existing local account.** "There is already an account with this email, so this is that person" is account takeover expressed as a convenience feature — an attacker registers at a permissive IdP with a victim's address and federates into the victim's account. Linking an existing local account to a new external Identity is a deliberate, verified, audited operation.

For SAML specifically, the `NameID` format matters: a persistent, opaque identifier is the correct choice, and `emailAddress` format — which many IdPs default to — imports every problem above into the field that is supposed to be the stable key. Where a customer's IdP can only emit an email-format NameID, the pair `(issuer, NameID)` is still the key, and the risk is that the IdP's own reassignment of that address is indistinguishable from a rename. That is a real residual risk worth writing down in the tenant's onboarding record rather than pretending away.

### Trust configuration is established at configuration time

[SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md)'s rule — trust is established when the integration is configured, not at runtime — determines what the adapter is allowed to do while handling a request:

| Configured ahead of time (trusted input) | Never accepted from the request |
|---|---|
| Issuer identifier, entity ID | An `iss` value that decides which keys to use |
| JWKS URI or pinned signing certificates | A `jku`/`x5u` header pointing at a key location |
| Expected audience for assertions here | An audience the assertion claims for itself, unchecked |
| Clock-skew tolerance, per provider | An `exp` interpreted with unbounded leniency |
| The tenant this issuer maps to | A tenant claim in the assertion, trusted as-is |

The last row is the multi-tenant federation trap: if the assertion's tenant claim decides which tenant the Principal lands in, then a customer's IdP can mint Principals in *another* customer's tenant. The mapping from issuer to tenant is configuration this system owns, and an assertion whose issuer is not configured for the claimed tenant is refused.

Key rotation is the operational half. JWKS is refreshed on an unknown `kid` with negative caching, per [Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md); SAML signing certificates usually rotate by a human emailing a new one, which is why the configuration holds a *set* of valid certificates with overlap windows rather than a single value.

### The provider that is not a federation: LDAP

An LDAP adapter is included deliberately because it breaks the pattern's symmetry in an instructive way. There is no signed assertion — the system performs a bind with the user's password, which means **it handles the Credential itself**. That single difference changes the security properties completely: this system is now in the password-handling business for that customer, the directory is a synchronous availability dependency of login, and no factors beyond `pwd` are available.

The adapter still normalizes to the same `ExternalIdentityAssertion`, which is what lets everything downstream stay uniform. But the honest framing is that the LDAP adapter implements a *different trust relationship* wearing the same interface, and its `assertedFactors` will only ever be `["pwd"]`. Uniform output does not make the mechanisms equivalent, and a Policy requiring a phishing-resistant factor will correctly refuse every LDAP-authenticated Principal.

### Adapter, Strategy, and where each lives

[Strategy Pattern](../03-strategy-pattern-for-authn-providers/README.md) selects among *mechanisms*; adapters normalize among *providers*. Structurally, the adapters live inside the federated strategy:

```mermaid
flowchart TB
    D["Dispatcher — selects a STRATEGY by what is presented"]
    S1["SessionCookieStrategy"]
    S2["ApiKeyStrategy"]
    S3["FederatedStrategy"]
    R["Adapter registry — selects an ADAPTER by tenant / home-realm discovery"]
    A1["OidcAdapter + config for Google"]
    A2["OidcAdapter + config for Entra ID"]
    A3["SamlAdapter + config for Okta"]
    A4["LdapAdapter + config for a legacy directory"]
    D --> S1
    D --> S2
    D --> S3 --> R
    R --> A1
    R --> A2
    R --> A3
    R --> A4
    N["Adding customer twelve on Okta SAML:<br/>one configuration row plus one mapping table.<br/>Zero new classes, zero deployments."]
    R --- N
```

A codebase with `GoogleLoginStrategy` and `OktaLoginStrategy` as siblings of `ApiKeyStrategy` has flattened this hierarchy, and the symptom is two near-identical OIDC implementations that drift — one gets an `aud` check fix and the other does not.

## Architecture / Flow

### Two protocols, one output

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (public internet)
    participant SP as This system (Service Provider)
    participant AD as Adapter layer
    participant IDP as Customer IdP (third-party trust domain)
    participant MAP as Tenant mapping config
    participant AUD as Audit store

    Note over BR,SP: ── case A: OIDC tenant ──
    BR->>SP: GET /login?tenant=acme
    SP->>AD: adapter for tenant acme
    AD-->>SP: OidcAdapter + configured issuer, JWKS, audience
    SP-->>BR: 302 to IdP authorize endpoint (state + PKCE + nonce)
    Note over BR,IDP: ── crosses into the customer's trust domain ──
    BR->>IDP: authenticate (this system never sees the Credential)
    IDP-->>BR: 302 back with code
    BR->>SP: GET /callback?code=...&state=...
    SP->>IDP: token exchange (back channel, server to server)
    IDP-->>SP: ID Token (signed) + access token
    SP->>AD: normalize(ID Token)
    Note over AD: verify signature against CONFIGURED JWKS ·<br/>iss matches config · aud matches config ·<br/>exp/nbf within configured skew · nonce matches
    AD-->>SP: ExternalIdentityAssertion { issuer, externalSubject 1187…,<br/>email informational, externalGroups [g-fin-admins],<br/>assertedFactors [pwd, mfa] }
    SP->>MAP: tenant acme: g-fin-admins → ?
    MAP-->>SP: Role finance_controller (scope tenant:acme)
    SP->>AUD: AUTHN_SUCCESS · issuer · external subject · mapped Roles
    Note over SP: local Identity resolved by (issuer, externalSubject) —<br/>never by email

    Note over BR,SP: ── case B: SAML tenant, same output type ──
    BR->>SP: POST /saml/acs (SAMLResponse, HTTP-POST binding)
    SP->>AD: normalize(SAMLResponse)
    Note over AD: verify XML signature against CONFIGURED certs ·<br/>Destination · InResponseTo · Conditions/AudienceRestriction ·<br/>NotBefore/NotOnOrAfter · assertion id replay cache
    AD-->>SP: ExternalIdentityAssertion { issuer, externalSubject NameID,<br/>externalGroups [Finance-Admins], assertedFactors [pwd] }
    SP->>MAP: tenant globex: Finance-Admins → ?
    MAP-->>SP: Role finance_controller (scope tenant:globex)
    Note over SP: identical downstream path. The Principal factory,<br/>the Session issuer, and every Policy are protocol-blind.
```

The replay cache on the SAML path is worth calling out: a signed assertion is a bearer artifact, and without recording seen assertion identifiers for their validity window, a captured POST body can be replayed. OIDC's `nonce` plus PKCE covers the equivalent risk on the other path. These are protocol-specific obligations, which is exactly why they live inside the protocol adapter and not in shared code.

### What crosses the boundary, and what must not

```mermaid
flowchart TB
    subgraph IN["Crosses inward from the IdP — verified, then normalized"]
        I1["A signed assertion: subject, groups,<br/>asserted factors, validity window"]
    end
    subgraph STOP["Stops at the adapter — never propagates inward"]
        X1["The IdP's XML or JWT structure"]
        X2["The IdP's group naming"]
        X3["The IdP's error taxonomy"]
        X4["Any key location the assertion names itself"]
        X5["Any tenant claim the assertion makes about itself"]
    end
    subgraph OUTB["Never crosses outward to the IdP"]
        O1["Local Role names or Permissions —<br/>the IdP has no business knowing<br/>our privilege model"]
        O2["Local Session or Token material"]
    end
    subgraph LOCAL["Local, and authoritative here"]
        L1["issuer → tenant mapping"]
        L2["externalGroup → Role mapping, per tenant"]
        L3["Grants, and everything Part II models"]
    end
    I1 --> LOCAL
    STOP -.->|"normalized away or refused"| LOCAL
    NOTE["The rule: what the IdP asserts is an INPUT to local privilege,<br/>never a statement of it. Group claims are evidence,<br/>and the mapping is the decision."]
    LOCAL --- NOTE
```

## Code

The interface, then one adapter with the protocol details elided.

```java
package com.handbook.authzrbac.federation;

public record ExternalIdentityAssertion(
    String issuer,                    // the configured trust anchor that vouched
    String externalSubject,           // STABLE and opaque — half of the local Identity's key
    Optional<String> email,           // informational; NEVER a linking key
    List<String> externalGroups,      // RAW provider strings, deliberately untranslated
    List<String> assertedFactors,     // transcribed from the assertion, never inferred
    Instant assertedAt, Instant expiresAt
) {}

public interface IdentityProviderAdapter {
    String protocol();                                     // 'oidc' | 'saml2' | 'ldap'
    ExternalIdentityAssertion normalize(RawAssertion raw, ProviderConfig config)
            throws AssertionVerificationException;         // verification happens HERE, against config
}

final class OidcAdapter implements IdentityProviderAdapter {
    public String protocol() { return "oidc"; }

    public ExternalIdentityAssertion normalize(RawAssertion raw, ProviderConfig cfg) {
        var claims = jwt.verify(raw.idToken(), keys.forIssuer(cfg.issuer()))   // keys from CONFIG, not from the token
            .requireIssuer(cfg.issuer())
            .requireAudience(cfg.audience())
            .requireNonce(raw.expectedNonce())
            .withSkew(cfg.clockSkewTolerance());
        return new ExternalIdentityAssertion(
            cfg.issuer(),
            claims.stringClaim(cfg.claimMap().subject()),        // per-provider claim NAMES are data
            claims.optionalString(cfg.claimMap().email()),
            cfg.groupsNeedFetch() ? graph.fetchGroups(claims) : claims.stringList(cfg.claimMap().groups()),
            claims.stringList("amr"),                            // whatever the IdP said, and nothing else
            claims.issuedAt(), claims.expiresAt());
    }
}
// ...
```

Four details are the whole pattern. Keys come from `cfg`, never from the assertion, which is what closes the "signed by a key the attacker chose" hole. Claim *names* are configuration, so a new provider with `mail` instead of `email` is a row rather than a class. `externalGroups` leaves the adapter untranslated. And `amr` is transcribed with no enrichment, so downstream step-up Policy is evaluating evidence rather than optimism.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Unit of implementation | One adapter per customer / one per protocol plus configuration | Per protocol. There are three or four protocols and an unbounded number of customers; per-customer classes make onboarding a deployment. |
| Group-to-Role mapping | Inside the adapter / per-tenant mapping data evaluated after it | Data, outside. Otherwise a customer's reorganization is a code change here, and the privilege decision is invisible to review and Audit. |
| Local Identity key | Email / `(issuer, externalSubject)` | The pair. Email is mutable, reassignable, non-unique across issuers, and sometimes unverified or absent. |
| Auto-linking on matching email | Convenient account merging / a deliberate verified operation | Deliberate. Auto-linking on an unverified claim is account takeover offered as a feature. |
| Key material | Fetched from a location the assertion names / configured per provider | Configured. An assertion that chooses its own verification key verifies itself. |
| Tenant resolution | From a claim in the assertion / from the configured issuer-to-tenant mapping | Configured mapping. Otherwise one customer's IdP can mint Principals in another customer's tenant. |
| `amr` handling | Enrich from what the customer's contract promises / transcribe only | Transcribe. Inferred factors make every step-up Policy decorative. |
| SAML NameID format | Whatever the IdP defaults to / require a persistent opaque identifier | Persistent and opaque, with the email-format case documented as a residual risk in the tenant's onboarding record. |
| Replay protection | Rely on the signature / assertion-id replay cache for SAML, nonce plus PKCE for OIDC | Explicit, per protocol, inside the adapter. A signed assertion is a bearer artifact. |
| Provisioning | JIT on first login only / JIT plus SCIM where available | Both, and state the deprovisioning gap: federated authentication does not revoke live local Sessions, so those Sessions are short for federated Principals. |
| LDAP integration | Treat it as one more federation / treat it as a distinct trust relationship behind the same interface | Same interface, different properties. This system handles the password, the directory becomes a login availability dependency, and only `pwd` is ever asserted. |
| Error normalization | Surface the provider's error to the user / normalized typed failures with provider detail in Audit | Normalized. Provider error strings are an information leak and an unstable contract; the Audit record keeps the detail needed to debug an integration. |

## Interview Angle

- The framing that scores: one adapter per protocol, per-provider variance as configuration, and provider-specific group names translated by tenant-scoped mapping data. The last clause is what makes onboarding a customer a data change, which is the actual business requirement.
- Keying the local Identity on `(issuer, subject)` rather than email, with the four reasons, is the single highest-signal detail in the chapter. Volunteering the auto-link-on-email takeover path strengthens it further.
- Expect "how do you handle key rotation for eleven IdPs?" JWKS refresh on unknown `kid` with negative caching for OIDC, and a *set* of valid signing certificates with overlap windows for SAML because rotation there is a human process.
- The deprovisioning gap is a strong unprompted observation: disabling a user at the IdP does not end their live Session here, SAML Single Logout is unreliable, so federated Sessions are short and SCIM is used where available.
- Naming the multi-tenant trap — an assertion's own tenant claim deciding tenancy — shows the configuration-time trust rule was internalized rather than recited.
- Treating the LDAP case honestly (this system handles the password, so it is a different trust relationship behind the same interface) is a better answer than pretending uniform output implies uniform security.
- A weak answer proposes a class per customer IdP. The follow-up is commercial rather than technical: what happens on the eleventh customer, and who tests the ten paths nobody is exercising?

## Key Takeaways

- One adapter per protocol, not per customer. Protocol variance is code; claim naming, key material, audience, skew, and group location are configuration.
- The adapter normalizes shape and asserts nothing new. Raw external group names leave the adapter untranslated, and `amr` is transcribed exactly as received.
- Group-to-Role mapping is tenant-scoped data evaluated after the adapter. That placement is what keeps customer onboarding out of the deployment pipeline and makes the privilege decision reviewable and auditable.
- The local Identity is keyed on `(issuer, externalSubject)`. Email is mutable, reassignable, non-unique across issuers, and sometimes unverified — and auto-linking on it is account takeover.
- Verification keys, expected audience, clock skew, and the issuer-to-tenant mapping all come from configuration. An assertion may never choose its own key location or declare its own tenant.
- Replay protection is protocol-specific and lives in the adapter: an assertion-id cache for SAML, nonce plus PKCE for OIDC.
- Federated authentication does not deprovision. Disabling a user at the IdP does not end their live local Session, so federated Sessions are short, SCIM is used where available, and the residual window is written down.
- LDAP behind the same interface is a different trust relationship: this system handles the password, the directory becomes a login availability dependency, and only `pwd` is ever asserted.
- Adapters live inside the federated strategy from [ch.3](../03-strategy-pattern-for-authn-providers/README.md). Sibling `GoogleStrategy`/`OktaStrategy` classes are the symptom of a missed split, and they drift apart on exactly the checks that matter.
- Next: [Specification Pattern for Policy Rules](../08-specification-pattern-for-policy-rules/README.md) — composing the conditions that the claims arriving through this boundary are finally evaluated against.
