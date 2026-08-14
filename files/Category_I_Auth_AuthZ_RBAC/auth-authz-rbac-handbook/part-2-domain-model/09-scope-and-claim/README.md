# Scope and Claim

> A Claim is anything an issuer asserts about a Principal. A Scope is the one Claim that *subtracts*: it caps what this particular carrier may exercise of a privilege the Principal already has. Scope never grants.

**Depends on:** [Token](../08-token/README.md), [Principal](../02-principal/README.md), [Permission](../05-permission/README.md), [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md)
**Used by:** [Grant and Delegation](../10-grant-and-delegation/README.md), [Domain Model Consolidated](../12-domain-model-consolidated/README.md), [Part III — OAuth2/OIDC Flows Deep Dive](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md), [Part III — Service-to-External-Service](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [Part VI — Public API Platform with API Keys](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
**Trust relationship:** all three — Scopes are most visible in the delegated UI-to-service and service-to-external-service cases, and internal service-to-service Tokens carry them too, narrowed per hop

## Core Idea

A **Claim** is a fact asserted about a [Principal](../02-principal/README.md) by whoever issued the carrier — `sub`, `tenant`, `roles`, `amr`, `auth_time`. A **Scope** is a Claim with a specific job: it narrows what the carrier's bearer may do, deliberately to less than the underlying Principal could do through a [Session](../07-session/README.md).

The distinction from [Permission](../05-permission/README.md) is the trip-up this chapter exists to remove, and it can be stated in one line: **a Permission describes what the Principal's privilege includes; a Scope describes how much of that privilege this carrier is allowed to exercise. Effective capability is the intersection, and a Scope naming something the Principal does not hold grants nothing at all.**

## Concept

### Claim: an assertion, not a fact

Every value a carrier presents about its subject is a Claim, and the word is chosen precisely: it is *claimed*, by an issuer, and it is worth exactly as much as the trust placed in that issuer plus the verification performed. `tenant: acme` in a [Token](../08-token/README.md) is not knowledge that the caller belongs to Acme — it is the issuer's assertion that it believed so at minting time.

Four claim categories, distinguished by who can validate them and how they go wrong:

| Category | Examples | Source of truth | Failure mode |
|---|---|---|---|
| **Identity** | `sub`, `email`, `preferred_username`, `spiffe_id` | The identity registry | An email claim treated as an identifier: emails change and are reused, so `sub` is the only stable key. Matching users on `email` is how account takeover happens during a federation change |
| **Authorization** | `roles`, `scope`, `entitlements` | [Grants](../10-grant-and-delegation/README.md) at authentication time | Stale by design once frozen into a Token; the revocation gap |
| **Context** | `amr`, `auth_time`, `acr`, `sid`, `ip` | The authentication event | Absent, so step-up-conditional [Policies](../06-policy/README.md) cannot be written |
| **Delegation** | `act` (actor), `may_act`, `azp` (authorized party), `client_id` | The delegation [Grant](../10-grant-and-delegation/README.md) | Absent, so an impersonated call is indistinguishable from the real user's and [Audit](../11-audit-log/README.md) names the wrong actor |

Three rules govern Claims in this model, and each prevents a specific real defect.

**A Claim is trusted only as far as its issuer, and only after `iss` is validated.** This is why a signature check alone is insufficient: the signature proves *some* trusted issuer minted it, and `iss` proves *which*. In a federated deployment where each tenant brings its own IdP, an unvalidated `iss` lets any tenant's IdP assert any tenant's user.

**Custom Claims are namespaced.** `https://handbook.example/roles` rather than `roles`, per [BOOK_STYLE_GUIDE.md §5](../../BOOK_STYLE_GUIDE.md). A bare `roles` claim collides the instant two issuers are in play and there is no way to determine whose assertion survived the merge.

**A Claim is an input to a decision, never the decision.** `roles: [admin]` in a Token is not permission to do anything; it is a fact a [Policy](../06-policy/README.md) may condition on. This is [Part I, Chapter 2](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md)'s conflation restated at the claim level, and it is why an expanded Permission list does not belong in a Token: it looks like a decision and invites being treated as one.

### Scope: the Claim that subtracts

A Scope is a Claim whose semantics are subtractive. Every other Claim describes the Principal; a Scope describes a *limit* on the carrier.

```mermaid
flowchart TB
    subgraph U["The underlying Principal's privilege — from Grants and Roles"]
        P1["invoice:read"]
        P2["invoice:list"]
        P3["invoice:refund"]
        P4["ticket:read"]
        P5["ticket:comment"]
        P6["customer:read"]
        P7["report:read"]
    end
    subgraph SC["Scope on the third-party analytics client's Token"]
        S1["reports:read"]
        S2["invoices:read"]
    end
    U --> INT["Effective capability of THIS carrier<br/>= Principal privilege ∩ Scope<br/><br/>= { invoice:read, report:read }<br/><br/>Five capabilities the human has<br/>are unreachable through this Token."]
    SC --> INT
    INT --> NOTE["Add settlement:read to the Scope and<br/>nothing changes: the human never held it,<br/>so the intersection is still empty there.<br/>Scope cannot grant."]
```

The intersection semantics are the whole mechanism, and both directions matter:

**A narrow Scope reduces.** The analytics tool holds a Token derived from Priya's Identity and can read reports and individual invoices. It cannot refund, cannot enumerate invoices, cannot touch tickets — even though Priya can do all three. This is delegated [least privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md) in its purest form, and it is the reason OAuth2 exists: before it, delegating access to a third party meant handing over the password, which delegates *everything*, forever, unrevocably.

**A broad Scope does not increase.** A client that requests `admin:everything` and is issued a Token carrying that string gains nothing, because the intersection with the human's privilege is unchanged. This property is what makes Scope safe to expose in a request parameter that an untrusted client controls — and it is also the property most often broken in implementation, by services that authorize on the Scope claim *alone* without intersecting against the subject's current privilege. That mistake means an old Token keeps working after the human's Role was revoked, and keeps working after the human left the company, because the Token says `invoices:read` and nothing re-checks the human.

### Scope versus Permission, stated precisely

| | **Permission** | **Scope** |
|---|---|---|
| What it describes | A capability the Principal's Identity possesses | A ceiling on what this carrier may exercise |
| Direction | Additive — Roles and Grants union together | Subtractive — intersects with the above |
| Attached to | The Identity, via a [Role](../04-role/README.md) or a direct [Grant](../10-grant-and-delegation/README.md) | The [Token](../08-token/README.md), fixed at issuance |
| Chosen by | An administrator, through a governed process | Requested by the client, consented to by the resource owner, capped by client registration |
| Lifetime | As long as the Grant | As long as the Token, and re-requested at each refresh |
| Granularity | Fine — the enforcement vocabulary (`invoice:refund`) | Coarse — a human must read it on a consent screen (`invoices:read`) |
| Audience | Internal: Policy authors, admin consoles, auditors | External: third-party developers and end users |
| Can it grant? | Yes — that is its purpose | **No.** Never. It can only remove |
| Revoked by | Removing the Grant | Revoking the consent Grant, or the Token expiring |

The granularity row is the practical reason the two vocabularies are deliberately different rather than one list used twice. A Permission vocabulary is optimized for enforcement precision and may run to hundreds of entries. A Scope vocabulary is read by a human on a consent screen deciding whether to trust an application, and a consent screen listing forty-one scopes gets approved without being read — which destroys the only control the mechanism has. Coarse scopes are a *feature*, and the mapping from `invoices:read` to the five Permissions it covers lives in the authorization server's configuration.

The corollary anti-pattern: a Scope per Permission. It produces `invoice:read`, `invoice:list`, `invoice:export`, `invoice:annotate` on a consent screen where `invoices:read` would have done, and it makes the scope vocabulary a breaking-change surface as wide as the Permission catalog.

### OAuth2 scope strings, the canonical example

Scope strings are space-delimited, opaque to the protocol, and meaningful only to the authorization server and resource server that agree on them. Conventional shapes:

- `read:invoices` / `write:invoices` — verb-first, the most common convention in scope strings even where the Permission catalog is `resource:action` (a deliberate inconsistency, since the audiences differ)
- `invoices.read` — dot-delimited, common in Google and Microsoft APIs
- `https://api.example.com/invoices.read` — URI-form, used where scope names must be globally unambiguous across many resource servers

Three scopes are special and worth knowing by name because they are protocol-level rather than application-level:

| Scope | Meaning |
|---|---|
| `openid` | Requests OIDC behaviour — the authorization server must return an ID Token. Without it, the flow is plain OAuth2 authorization and no authentication receipt is issued |
| `profile`, `email`, `address`, `phone` | Standard OIDC claim bundles: requesting them adds the corresponding Claims to the ID Token or userinfo response. These scopes gate *claims*, not actions — a useful reminder that Scope narrows access to data as well as to operations |
| `offline_access` | Requests a refresh Token, i.e. the ability to keep acting after the user closes the browser. It is the highest-consequence scope on most consent screens and is usually presented in the least alarming way |

`offline_access` deserves the emphasis. Every other scope bounds *what*; this one bounds *for how long*, converting a session-length delegation into an indefinite one. It is the time dimension of least privilege ([Part I, Chapter 5](../../part-1-foundations/05-privilege-and-least-privilege/README.md)) exposed as a single checkbox, and a design that grants it by default has surrendered that dimension.

### Where a Scope comes from: four narrowings, none of them optional

A Token's Scope is the result of four successive restrictions, and every one of them must be enforced server-side.

```mermaid
sequenceDiagram
    autonumber
    participant CL as Third-party client (untrusted)
    participant AS as Authorization server
    participant RO as Resource owner (the human)
    participant GS as Grant store
    participant RS as Resource server

    Note over CL,AS: ── public internet ──
    CL->>AS: authorize?scope=reports:read invoices:read admin:everything
    Note over AS: ① Cap by client registration:<br/>this client is registered for reports:read, invoices:read.<br/>admin:everything is DROPPED, not an error
    AS->>RO: consent screen — "Analytics Co wants to read your reports and invoices"
    RO-->>AS: approves reports:read only
    Note over AS: ② Cap by consent: the resource owner's grant is authoritative.<br/>Recorded as a delegation Grant, revocable independently
    AS->>GS: resolve the human's CURRENT privilege
    GS-->>AS: roles [support_agent] → includes report:read, invoice:read
    Note over AS: ③ Cap by the subject's own privilege:<br/>a Scope can never exceed it
    AS-->>CL: access Token { sub: u_5512, scope: "reports:read",<br/>act: client_analytics, aud: reports-api }
    CL->>RS: Authorization: Bearer <token>
    Note over RS: ④ Cap at enforcement: required Permission must be in<br/>BOTH the Scope and the subject's live privilege.<br/>Scope alone is never sufficient
    RS-->>CL: 200 reports
```

Narrowing ① is why an untrusted client can be allowed to name its own scopes: the registration is the ceiling and the request is a preference. Narrowing ② is the consent [Grant](../10-grant-and-delegation/README.md), which is the entity that makes "revoke this app's access" possible without touching the human's own Roles. Narrowing ③ is what keeps a delegated Token from outliving its subject's privilege. Narrowing ④ is the one implementations skip, and skipping it silently converts the Scope from a cap into a grant.

### The exception: client-credentials has no intersection

In an OAuth2 client-credentials flow there is no human. The Principal is a machine-to-machine client ([Principal](../02-principal/README.md)), it has no [Roles](../04-role/README.md) because it has no job function, and its **Scope is its entire privilege surface** rather than a cap on something larger.

This changes the reasoning in two ways. There is nothing to intersect against, so a scope that is too broad *is* an over-privileged Principal — the over-scoped API key from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), with no second gate behind it. And there is no consent step, so the only control is issuance-time scoping by whoever registers the client. The design response is one client per integration per environment, scoped to exactly the operations that integration performs, with the scope set reviewed as a privilege grant rather than as configuration — which is what it is.

### Anti-patterns

| Symptom | Why it is wrong |
|---|---|
| Authorizing on Scope alone | Converts a cap into a grant. The Token keeps working after the subject's Role is revoked and after they leave the organization |
| One Scope per Permission | Consent screens nobody reads, and a public vocabulary as wide as the internal enforcement catalog |
| Scopes named after Roles (`scope=admin`) | A Role is a bundle assigned to an Identity; a Scope caps a carrier. `scope=admin` asserts a bundle the client may not be entitled to and is meaningless to intersect |
| `scope=*` or a scope granted by default | Removes the mechanism entirely while leaving its appearance in place |
| `offline_access` granted implicitly | Converts a session-length delegation into an indefinite one, silently |
| Trusting `email` as the subject identifier | Emails change and are reused; only `sub` is stable. This is the standard account-takeover vector during a federation migration |
| Scope validated at the gateway only | The gateway sees the route, not the resource. Scope must also be checked where the [Permission](../05-permission/README.md) is enforced |

## Data Shape

Scopes are a small published vocabulary plus two relationships: what a client may ever ask for, and what a resource owner actually approved.

```
scopes                         -- published vocabulary; coarse by design, read by humans
  name          text PK        -- 'reports:read', 'offline_access'
  display_text  text           -- exactly what the consent screen shows; this IS the control
  permissions   text[]         -- the Permission set this scope may unlock, on intersection
  is_sensitive  bool           -- offline_access, write scopes: require explicit, unbundled consent

client_allowed_scopes          -- narrowing ①: the registration ceiling
  client_id     text FK
  scope         text FK
  PRIMARY KEY (client_id, scope)

-- narrowing ②, the consent, is a Grant row and lives in `grants` (Chapter 10):
--   grants { subject: u_5512, grantee_client: client_analytics,
--            scope: 'reports:read', granted_at, expires_at, revoked_at, reason: 'user_consent' }
```

One paragraph on the shape. `display_text` is stored rather than generated because the consent screen's wording is the entire user-facing control, and it must be reviewable and stable — a scope whose display text is derived from its name produces screens that say `offline_access`, which communicates nothing. `permissions` is the mapping that keeps the two vocabularies decoupled at their respective granularities, and it is a *may-unlock* list rather than a grant list because the intersection with the subject's privilege still applies. Consent deliberately lives in `grants` rather than in a `consents` table of its own: it is an auditable, time-boundable, revocable record of why a party holds something, which is exactly the [Grant](../10-grant-and-delegation/README.md) definition, and putting it there means "everything Priya has delegated to third parties" is the same query as "everything Priya has been granted."

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Scope granularity | Mirror the Permission catalog / a coarse separate vocabulary | Coarse and separate. Scope strings are read by humans on consent screens; a forty-one-item screen is approved unread, which removes the mechanism's only control. |
| Enforcement | Scope alone / Permission alone / intersection | Intersection, always. Scope alone lets a delegated Token outlive the subject's privilege; Permission alone ignores the delegation ceiling entirely. |
| Where Scope is checked | Gateway / resource server / both | Both, with the resource server authoritative — the gateway sees the route, not the resource. |
| Scope naming | Reuse `resource:action` from Permissions / verb-first `read:invoices` | Verb-first for scopes, `resource:action` for Permissions. The inconsistency is deliberate and signals that the two vocabularies have different audiences and are versioned separately. |
| Consent storage | A dedicated consent table / a Grant row | A Grant row. Consent is a revocable, time-boundable record of why a party holds privilege — the Grant definition exactly — and unifying them makes "what has this user delegated" one query. |
| `offline_access` | Granted with the rest / separately consented | Separately, prominently. It converts a bounded delegation into an unbounded one, and it is the time dimension of least privilege exposed as a checkbox. |
| Downscoping on internal hops | Forward the same Scope set / narrow per hop | Narrow. The payments service does not need the read scopes the caller held, and a re-minted Token is the natural place to drop them. |
| Subject identifier in Claims | `email` (convenient, human-readable) / `sub` | `sub`. Emails change and get reused, and matching on them is the standard account-takeover vector in a federation migration. |
| Client-credentials scope | Reuse the delegated scope set / a separately reviewed narrow set per client | Separate and narrow, one client per integration per environment. With no human behind it there is nothing to intersect against, so the scope set *is* the privilege and must be reviewed as one. |

## Interview Angle

- "What's the difference between a scope and a permission?" is asked frequently and answered badly. The precise answer: a Permission is what the Identity's privilege includes and is additive; a Scope is what this carrier may exercise of it and is subtractive; effective capability is the intersection; and a Scope naming something the subject lacks grants nothing.
- The follow-up that separates levels: "so if the token says `scope=invoices:refund`, can it refund?" Only if the subject *also* currently holds `invoice:refund`. Authorizing on Scope alone is why a delegated Token keeps working after the user's Role was revoked — and after the user left.
- Volunteering that Scope vocabularies are deliberately coarser than Permission vocabularies, because a human reads them on a consent screen, shows the mechanism is understood as a *user-facing control* rather than as a string comparison.
- `offline_access` is a good detail to name unprompted: it is the one scope that extends duration rather than breadth, and granting it by default silently converts session-length delegation into indefinite delegation.
- "Why is it safe for an untrusted client to request its own scopes?" tests whether the four narrowings are understood — registration ceiling, consent, subject privilege, enforcement-time intersection — and whether the candidate knows that unrequestable scopes are dropped rather than rejected.
- Naming client-credentials as the exception where Scope is the entire privilege, with no intersection available, connects Scope to the over-scoped-API-key threat and to the one-client-per-integration rule.
- A weak answer treats Claims as facts. They are assertions by an issuer, worth what `iss` validation and issuer trust make them worth — which is exactly why signature-only verification is insufficient in a federated deployment.

## Key Takeaways

- A Claim is an issuer's assertion about a Principal, in four categories: identity, authorization, context, and delegation. It is worth what the issuer is trusted for, after `iss` is validated, and it is an input to a decision rather than a decision.
- Custom Claims are namespaced. Bare claim names collide the moment two issuers are federated, with no way to tell whose assertion survived.
- A Scope is the one subtractive Claim: it caps what this carrier may exercise. Effective capability is `Principal privilege ∩ Scope`.
- Scope never grants. A Scope naming a capability the subject does not hold changes nothing — which is what makes it safe for an untrusted client to request its own scopes.
- Authorizing on Scope alone converts the cap into a grant, and produces delegated Tokens that outlive the subject's Roles and the subject's employment.
- Scope vocabularies are deliberately coarser than Permission vocabularies, because a human reads them on a consent screen. A scope per Permission destroys the consent mechanism while preserving its appearance.
- A Scope survives four narrowings — client registration, resource-owner consent, the subject's current privilege, and enforcement-time intersection — and the last is the one implementations skip.
- `offline_access` narrows duration rather than breadth: it is the only scope that converts a bounded delegation into an unbounded one, and it belongs on its own consent line.
- Client-credentials is the exception: with no human behind the Principal there is nothing to intersect against, so the Scope set *is* the privilege and must be reviewed as a grant rather than as configuration.
- Next: [Grant and Delegation](../10-grant-and-delegation/README.md) — the record of *why* a Principal holds a Role or a Scope, and what it means to act on another's behalf.
