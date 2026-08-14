# Principal

> The object every Authorization Decision actually reads. Not a user row, not a token — the per-request answer to "who is making this call, with what strength, on whose behalf, and inside which tenant."

**Depends on:** [Entities, Aggregates, Relationships](../01-entities-aggregates-relationships/README.md), [Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md)
**Used by:** [Credential](../03-credential/README.md), [Policy](../06-policy/README.md), [Scope and Claim](../09-scope-and-claim/README.md), [Audit Log](../11-audit-log/README.md), [Part III — Authorization Middleware](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Part IV — Token Propagation](../../part-4-distributed-systems/01-token-propagation-across-services/README.md)
**Trust relationship:** all three — a Principal exists in every one of them, and the three kinds of Principal below map onto the three relationships almost exactly

## Core Idea

A **Principal** is the runtime representation of "who is making this request": an Identity reference plus the Claims resolved about it at Authentication time. It is produced by Authentication, consumed by Authorization, and destroyed when the request ends.

It is the interface between the two halves of the causal chain, and it is a *narrow* interface on purpose. Whatever Authorization needs to know must be on the Principal, because a Policy cannot go back and ask how the login happened. Everything Authentication learned that a Policy might condition on — the factor used, the time of authentication, the tenant, the delegation chain — is either encoded here or permanently unavailable.

## Concept

### Principal is not Identity, and the difference is load-bearing

[Part I, Chapter 2](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md) established the distinction and gave four Principals derived from one human Identity. Part II's job is to say what that means structurally: **Identity is a reference; Principal is a computed claim set with a validity window.**

```mermaid
flowchart LR
    ID["Identity<br/>u_5512 · Priya<br/>permanent, in a registry<br/>this domain does not own"]
    ID --> P1["Principal A<br/>support console session<br/>roles: [support_agent]<br/>amr: [pwd]<br/>tenant: acme"]
    ID --> P2["Principal B<br/>same console, after step-up<br/>roles: [support_agent, refund_approver]<br/>amr: [pwd, webauthn]<br/>elevation grant: g_9f2, exp 15:40"]
    ID --> P3["Principal C<br/>third-party analytics tool<br/>roles: [support_agent]<br/>scopes: [reports.read]<br/>acting_party: client_analytics"]
    P1 --> D["Same Policy, three different<br/>Authorization Decisions on<br/>POST /invoices/7/refund:<br/>deny · permit · deny"]
    P2 --> D
    P3 --> D
```

Principal C is the case that makes the distinction unavoidable. The underlying Identity holds `support_agent`, so a model that resolves roles from the user record grants the analytics tool everything Priya can do. The Scope on the carrier caps it at `reports.read`, and that cap only exists if the Principal is constructed per authentication event rather than looked up per Identity. This is the mechanism behind delegated least privilege, developed in [Scope and Claim](../09-scope-and-claim/README.md).

### What a Principal carries

Seven claim groups. Each is present because some real Policy conditions on it, and a Principal missing one makes that class of Policy unwritable.

| Claim group | Content | The Policy that needs it |
|---|---|---|
| **Identity reference** | `sub` — the stable identifier, plus the Identity's *type* (human, workload, client) | Ownership checks (`resource.owner == principal.sub`); type-conditional rules ("service accounts may not approve refunds") |
| **Tenant** | The tenant or organization this authentication is scoped to — singular, even when the Identity belongs to several | Every tenancy check. Its absence is the cross-tenant leak in [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) |
| **Roles** | Role names resolved from the Identity's active [Grants](../10-grant-and-delegation/README.md) at authentication time, filtered to those valid for this tenant and this auth strength | RBAC checks — the common case |
| **Scopes** | The narrowing attached to *this carrier*, not to the Identity | Delegated-access caps: `reports.read` on a third-party client |
| **Authentication strength** | `amr` (which factors were used), `auth_time`, and whether a step-up occurred | Step-up conditions: "refunds require a phishing-resistant factor within the last 5 minutes" |
| **Carrier reference** | The Session id or the Token's `jti`, plus `exp` | Revocation checks, audit correlation, "terminate everything derived from this Session" |
| **Delegation chain** | Who is acting, on whose behalf, under which [Grant](../10-grant-and-delegation/README.md) — empty for a direct authentication | Impersonation rules ("a support agent impersonating a customer may read, never write"); attributable Audit |

Two claim groups are habitually omitted and both omissions produce a specific, named defect.

**Authentication strength.** Without `amr` and `auth_time`, step-up authentication cannot be enforced at the point of decision — only at the point of login, which is the wrong place, because the sensitive action happens later and possibly hours later. A system that prompts for a security key at login and then trusts the session for eight hours has bought a login ceremony rather than a privilege control.

**Delegation chain.** Without it, an impersonated session is indistinguishable from the real user's session, and Audit records the wrong actor — the "unattributable actions" failure from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md). The chain is what allows Audit to say "Arun, acting as customer c_88213 under impersonation grant g_4471, changed the shipping address," which is the only version of that sentence anyone can act on.

### What a Principal must never carry

The exclusions are as much of the model as the inclusions:

- **No Credential material.** Not the password, not the private key, not the raw Token. The Principal is the *result* of verifying a Credential; carrying the Credential forward means every downstream component and every log statement handles a live secret.
- **No effective Privilege set.** The Principal carries Roles and Scopes; the union of Permissions they imply is [computed by the Policy evaluation](../06-policy/README.md), not precomputed and attached. Attaching an expanded Permission list makes the Principal large, freezes the Role catalog's contents into every carrier, and means a Role composition change requires re-issuing every Token.
- **No resource attributes.** The Principal describes the caller, never the thing being called. `principal.can_refund_this_invoice` is a decision masquerading as a claim, and it is a decision that cannot be made at authentication time because the invoice is not known yet.
- **No mutable state.** A Principal is a value, constructed once per request and never edited. A middleware that adds a role to the Principal mid-request has created a privilege escalation path with no audit trail.

### Three kinds of Principal

The three map onto the three trust relationships from [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), and they differ in which claim groups are populated at all.

**Human Principal.** Identity is a person. Authentication involved a Credential a human presented, so `amr` is meaningful, step-up is possible, and a Session usually exists. Roles come from Grants tied to employment or account status. Tenant is the organization the human is acting inside for this session — and a human who belongs to three tenants gets three Principals, never one Principal with three tenants, because a tenancy check against a set is a check that cannot fail.

**Workload Principal.** Identity is a service, provisioned by infrastructure: `spiffe://prod/ns/orders/sa/order-svc`. There is no `amr` worth recording beyond "mTLS with a valid mesh certificate," no step-up (nobody to prompt), and no Session — the mutually-authenticated connection is the carrier, plus a short-lived internally-signed Token. Roles are coarse and stable ("may call `POST /charge`"), and the interesting authorization question is usually not about the workload at all but about the end-user Principal it is carrying.

**Machine-to-machine client Principal.** Identity is an *organization's* registered client at a service — an OAuth2 client-credentials caller, an API key holder. There is no user behind it, ever. Its entire privilege surface is the Scope set attached at issuance, and it has no Roles in the RBAC sense because there is no job function to model. Applying human-shaped policy here is the mismatch [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) names: MFA requirements written for humans get applied to a Principal with nobody to challenge, producing an exemption that quietly becomes the norm.

### The contrast that matters: delegated human vs service account

These two look similar in a request log — both are non-interactive, both are long-running, both belong to "a system" rather than a person — and they are opposites in the domain model.

| | **Human via delegated Token** | **Service account** |
|---|---|---|
| Identity | A person (`u_5512`) | A workload or registered client (`svc_nightly_reports`) |
| Who consented | The human, explicitly, at an authorization prompt | An administrator, once, via a [Grant](../10-grant-and-delegation/README.md) |
| Privilege ceiling | `principal_roles ∩ token_scopes` — never more than the human has | Whatever the service account's own Grants confer, independent of any human |
| Effect of the human leaving | Access ends with the Identity's deprovisioning | **Nothing.** The service account outlives them, which is why orphaned service accounts are the classic persistence mechanism |
| `amr` | Inherited from the human's original authentication, and stale by design after refresh | Not applicable; strength is the certificate's or secret's custody |
| Audit subject | The human, plus the acting client — both required | The service account, plus whichever change management authorized it |
| Correct revocation lever | Revoke the delegation Grant (the consent), or the human's Identity | Disable the service account; rotate its Credential |

The design consequence: **a delegated human Principal must intersect with the human's current privilege, and a service account Principal must not pretend to have a human behind it.** Both errors are common. Systems that treat an OAuth2 access token as conferring its scopes absolutely — without intersecting against the underlying Identity's live Grants — keep granting `reports.read` after Priya has left the company, because the Token's scope set says so and nothing re-checks the human. Systems that attach a nominal "owner" human to a service account and audit actions against that human produce records that name someone who was asleep.

## Architecture / Flow

### Construction: three sources, one shape

A Principal is built by Authentication, from exactly one of three inputs, and the differences are entirely in freshness.

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser
    participant GW as Edge gateway
    participant AS as Auth service
    participant GS as Grant store
    participant SVC as Business service

    Note over BR,GW: ── public internet ──
    BR->>GW: GET /invoices/9f2 + Cookie: sid=opaque
    GW->>AS: resolve sid
    AS->>GS: active Grants for identity u_5512, tenant acme
    Note over GS: Grants filtered: expires_at > now,<br/>revoked_at is null, tenant matches
    GS-->>AS: roles [support_agent]
    AS-->>GW: Principal { sub, type: human, tenant: acme,<br/>roles, amr: [pwd, webauthn], auth_time,<br/>session_ref: sid, exp }
    Note over GW,SVC: ── internal network begins ──
    GW->>SVC: request + Authorization: Bearer internal-JWT<br/>(same Principal, signed, aud: invoices, exp 60s)
    Note over SVC: verify signature, iss, aud, exp<br/>→ reconstruct the identical Principal
    SVC->>SVC: Authorization: Policy evaluated against Principal
```

Three construction paths, three freshness profiles:

| Source | Roles come from | Freshness | Where it happens |
|---|---|---|---|
| Session lookup | The Grant store, read now | Current at every request | Edge, once per request |
| Token verification | Claims frozen when the Token was minted | Stale by up to the Token's remaining lifetime | Every hop, no I/O |
| mTLS peer certificate | The certificate's SAN/SPIFFE ID plus a caller policy | Current as of certificate issuance (~1 hour) | Sidecar, per connection |

The middle row is the whole of the [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md) tradeoff restated as a construction step. It also explains why the gateway is the right place to build the Principal once and forward it as a signed assertion: the expensive, fresh construction happens at one boundary, and the cheap, verifiable reconstruction happens at every hop. What must never happen is a downstream service *composing* a Principal from unsigned headers a peer supplied — the forged-identity-header defect from [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md). Every hop reconstructs the Principal by verifying a signature, never by reading a header.

### Consumption: what a decision reads

```mermaid
flowchart LR
    subgraph P["Principal (immutable, per request)"]
        A["sub · type · tenant"]
        B["roles"]
        C["scopes"]
        D["amr · auth_time"]
        E["session_ref / jti · exp"]
        F["delegation chain"]
    end
    subgraph DEC["Authorization Decision"]
        G1["Role check:<br/>does any Role grant<br/>invoice:refund?"]
        G2["Scope cap:<br/>does this carrier<br/>permit invoice:refund?"]
        G3["Tenancy:<br/>principal.tenant ==<br/>resource.tenant?"]
        G4["Ownership / relationship"]
        G5["Strength:<br/>amr includes webauthn,<br/>auth_time within 5 min?"]
        G6["Delegation rule:<br/>impersonated Principals<br/>are read-only"]
    end
    B --> G1
    C --> G2
    A --> G3
    A --> G4
    D --> G5
    F --> G6
    G1 --> R["Permit / Deny + reason"]
    G2 --> R
    G3 --> R
    G4 --> R
    G5 --> R
    G6 --> R
    R --> AU["Audit: Principal + decision +<br/>reason + Grant id"]
```

Six independent checks, all reading the same immutable value, all able to deny. The Scope cap and the Role check are separate gates rather than one merged set, because they answer different questions and intersect: a Role says what the Identity may do, a Scope says what this carrier may do, and a permit requires both. [Policy](../06-policy/README.md) makes the composition rule explicit.

## Code

The record shape, because it is faster than three paragraphs describing field names. Java 21 conventions per [BOOK_STYLE_GUIDE.md §6](../../BOOK_STYLE_GUIDE.md).

```java
package com.handbook.authzrbac.principal;

// Immutable, constructed once per request by Authentication, read by Authorization.
public record Principal(
    String subject,               // stable Identity reference — never a display name
    SubjectType type,             // HUMAN | WORKLOAD | CLIENT — policies condition on this
    String tenantId,              // exactly one; a multi-tenant human gets one Principal per tenant
    Set<String> roles,            // resolved from active Grants; NOT expanded into permissions
    Set<String> scopes,           // narrowing attached to this carrier; empty means "not scope-limited"
    Set<String> authMethods,      // amr: pwd, totp, webauthn, mtls
    Instant authenticatedAt,      // for step-up freshness checks
    CarrierRef carrier,           // sessionId or jti + exp — for revocation and audit correlation
    Optional<Delegation> actingAs // present only when this Principal acts on another's behalf
) {
    public enum SubjectType { HUMAN, WORKLOAD, CLIENT }

    // who is acting, on whose behalf, justified by which Grant
    public record Delegation(String actorSubject, String onBehalfOfSubject, String grantId) {}
    // ...
}
```

Three deliberate choices in twenty lines. `roles` holds names, not an expanded Permission set, so a Role composition change takes effect without re-issuing carriers. `tenantId` is singular, so a tenancy check cannot be accidentally satisfied by set membership. `actingAs` is `Optional` rather than a nullable pair of strings, so the delegation-rule branch in a Policy is impossible to forget silently.

## Data Shape

There is no `principals` table, and this is the most important schema statement in Part II. A Principal is materialized per request and discarded; the durable entities behind it are `identities` (an external reference), `grants` (why it holds what it holds), and `sessions` or `issued_tokens` (which carrier produced it).

What *is* persisted is the Principal *as recorded in Audit*: a denormalized snapshot on each `audit_events` row — `subject`, `subject_type`, `tenant_id`, `roles` (as issued at that moment), `amr`, `carrier_ref`, `acting_as`. The denormalization is intentional and is the one place duplication is correct in this domain: an Audit record must remain readable after the Role has been renamed, the Grant revoked, and the Session deleted. A record that says "roles: see grants table" answers nothing six months later.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Roles vs expanded Permissions on the Principal | Carry Role names / carry the full Permission union | Role names. Expansion inflates every Token, freezes the Role catalog into every carrier, and forces re-issuance on any composition change. Expand at decision time, where the catalog is cached anyway. |
| Tenant cardinality | One Principal with a set of tenants / one Principal per tenant | One per tenant. A tenancy check against a set is a check that always passes, and it is the cross-tenant leak in disguise. Switching tenants is a new authentication event, and should be audited as one. |
| Where the Principal is constructed | Once at the edge, forwarded as a signed assertion / independently at each service | Once at the edge, forwarded signed, *verified* at every hop. Per-service construction duplicates the Grant-store dependency into every service; trusting an unsigned hop is the forged-header defect. |
| Freshness of Roles | Resolved per request from the Grant store / frozen at authentication | Frozen with a short carrier lifetime for the common path; re-resolved at refresh and for privilege-minting actions. State the staleness bound rather than implying zero. |
| Delegation representation | A boolean `impersonating` flag / a full actor-plus-grant chain | Full chain. The flag cannot answer "on whose behalf, authorized by what," which are the two questions an incident asks first. |
| Mutability | Enrichable during the request / immutable value | Immutable. A Principal that middleware can add roles to is an escalation path with no audit trail. |
| Anonymous callers | A null Principal / an explicit anonymous Principal | Explicit anonymous Principal with no roles and no scopes. A null forces every check site to handle absence, and one site will handle it by skipping the check. |

## Interview Angle

- "What's in the object your authorization check reads?" is the fastest test of whether the Authentication/Authorization seam is understood. A complete answer names identity reference, type, tenant, roles, scopes, `amr` with `auth_time`, carrier reference, and the delegation chain — and explains that a Policy conditioning on anything absent from that list is unwritable.
- Volunteering that there is no `principals` table, because a Principal is per-request, distinguishes people who have modelled this from people who have drawn an ER diagram of a user-roles join.
- Expect "the same user needs different access in the admin console than in the mobile app." The answer is two Principals from one Identity, differing in roles, scopes, and `amr` — not a second user record and not a role named `mobile_user`.
- The service-account contrast is a reliable senior probe: "how is a nightly job's identity different from a user's OAuth token?" The differences to name are who consented, whether the privilege ceiling intersects with a human's current Grants, and what happens when that human leaves — nothing, for the service account, which is why orphaned service accounts are a persistence mechanism.
- Naming `amr` and `auth_time` as Principal claims, and connecting them to step-up enforced at the *action* rather than at login, is a detail almost nobody volunteers and it directly implies having built a privileged-access flow.
- A weak answer describes the Principal as "the decoded JWT." That conflates the carrier with its payload, and it breaks immediately for Session-based and mTLS-based authentication, where there is no JWT and a Principal still exists.

## Key Takeaways

- A Principal is the per-request, immutable claim set that Authentication produces and Authorization consumes. It is never persisted; one Identity yields many Principals.
- It carries seven claim groups: identity reference and type, tenant, roles, scopes, authentication strength (`amr` + `auth_time`), carrier reference, and delegation chain. A Policy cannot condition on anything not encoded here, because Authorization cannot look back at how authentication happened.
- It must not carry Credential material, an expanded effective-Privilege set, resource attributes, or any mutable state.
- Human, workload, and machine-to-machine client Principals populate different claim groups. `amr` and step-up exist only for humans; Scopes are the entire privilege surface of an M2M client; workload Principals matter mostly as carriers of an end-user Principal.
- A delegated human Principal is capped by `roles ∩ scopes` and dies with the human's Identity. A service account Principal has its own Grants and survives every human — which is why it is the standard persistence mechanism after a compromise.
- Construct the Principal once at the edge from fresh Grant data, forward it as a short-lived signed assertion with a per-callee audience, and *verify* it at every hop. Never compose a Principal from unsigned peer headers.
- Tenant is singular. A Principal carrying a set of tenants converts every tenancy check into a check that passes.
- Next: [Credential](../03-credential/README.md) — the thing that had to be verified before any of this existed.
