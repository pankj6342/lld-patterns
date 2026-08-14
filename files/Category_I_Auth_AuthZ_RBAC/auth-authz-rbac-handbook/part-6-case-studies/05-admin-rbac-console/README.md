# Admin RBAC Console

> The most privileged screen in the organization: a UI whose only function is to change who can do what — and the two controls without which it is a privilege-escalation tool with a login page.

**Depends on:** [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md), [Role](../../part-2-domain-model/04-role/README.md), [Permission](../../part-2-domain-model/05-permission/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Audit Log](../../part-2-domain-model/11-audit-log/README.md), [Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Delegation and Impersonation Pattern](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md)
**Used by:** [Multi-Tenant SaaS Authorization](../06-multi-tenant-saas-authorization/README.md), [Generic Authorization Engine](../12-generic-authorization-engine/README.md)
**Trust relationship:** UI-to-service, internal admin tooling. Humans employed by the organization, at browsers the organization also does not control, calling the one service whose write operations change every other service's Authorization Decisions.

## Core Idea

An admin console for Roles, Permissions, and Grants is the **PAP** from [Part V, Chapter 2](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md) with a user interface bolted on. That framing carries the whole chapter: the PAP is the most privileged component in an authorization architecture, because every Enforcement Point in every service ultimately obeys what it wrote. A defect here is not a bug in one screen — it is a bug in every Authorization Decision the platform will make afterwards.

Two properties separate a real console from a CRUD form over a `grants` table. **No Principal may increase its own effective Privilege**, and **every privilege change is an Audit event carrying who, what, why, and under whose approval.** Everything else in this chapter — the hierarchy editor, the effective-permission preview, time-bounded Grants, impersonation — is either an application of those two or a usability affordance that prevents the mistakes they exist to catch.

## Concept

### The system

An internal console at `admin.example.com` used by roughly 60 people: platform engineers, security engineers, support leads, and tenant-facing account managers. It manages:

- The **Role catalog** — definitions, hierarchy, and the Permission set each Role composes ([Part II, Chapter 4](../../part-2-domain-model/04-role/README.md)).
- **Grants** — who holds which Role, in which scope (global, tenant, or resource), until when ([Part II, Chapter 10](../../part-2-domain-model/10-grant-and-delegation/README.md)).
- **Support access** — time-bounded impersonation of a customer user for troubleshooting.

It does *not* manage Permission definitions at runtime. Permissions are declared in code alongside the endpoints that enforce them and shipped as a build artifact, because a Permission that exists in a database but is checked nowhere is a lie, and a Permission checked in code but absent from the database is an outage. The console's catalog is populated from that artifact at deploy time — the declaration-as-build-artifact position from [Part V, Chapter 5](../../part-5-design-patterns/05-decorator-for-permission-checks/README.md).

### The console's own Authentication is stricter than everything it manages

The console is on a separate hostname for a reason that is not cosmetic: cookie isolation. A Session cookie scoped host-only to `admin.example.com` is unreachable from an XSS on `app.example.com`, from the marketing site, and from anything a partner runs on a sibling subdomain. Sharing a cookie domain across the product and its admin console puts the admin Session in the blast radius of every subdomain the organization owns ([Part III, Chapter 2](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md)).

| Property | Product app ([case study 1](../01-web-app-login-and-session/README.md)) | This console |
|---|---|---|
| Required factor | Password, MFA optional per organization | WebAuthn only — no password fallback, no TOTP, no SMS |
| `SameSite` | `Lax` — invoice links from email must work | `Strict` — no legitimate inbound deep links exist |
| Absolute Session lifetime | 12 hours | 60 minutes |
| Idle timeout | 30 minutes | 10 minutes |
| Remember me | Yes, weaker `amr` | Does not exist |
| Network reachability | Public internet | Public internet, but device-attested — a managed-device certificate is required at the edge |
| Step-up before a write | Only for refunds | Before **every** privilege-changing write, `auth_time` within 5 minutes |

The WebAuthn-only decision is the highest-value one. Every credential-phishing campaign that has ever taken an organization apart worked by collecting a password and a one-time code; an origin-bound assertion cannot be replayed against a look-alike domain, which is the property being bought ([Part I, Chapter 3](../../part-1-foundations/03-authentication-models/README.md)). Allowing a password fallback "for when the key is unavailable" reduces the console's assurance to that of the fallback.

### Self-escalation: the four rules

An administrator with `grant:manage` can, in the naive implementation, give themselves `finance_admin` and issue refunds. Nothing in RBAC prevents this, because RBAC answers "may this Principal perform this action" and the action — granting a Role — is one they legitimately hold. The prevention is a set of Policy conditions on the grant operation itself:

```mermaid
flowchart TD
    A["Request: actor P grants Role R<br/>to subject S, scope C, until T"] --> B{"S == P?<br/>(self-grant, direct)"}
    B -->|yes| D1["DENY — separation of duties.<br/>No exception, no override flag"]
    B -->|no| C{"S is a Principal whose Grants<br/>P administers, and P holds a Role<br/>reachable FROM S?<br/>(indirect self-grant via a group P belongs to)"}
    C -->|yes| D2["DENY — transitive self-grant.<br/>The graph must be walked, not just compared"]
    C -->|no| E{"Does P's own effective Privilege<br/>include every Permission in R?"}
    E -->|no| D3["DENY — no privilege amplification.<br/>An admin cannot mint capability<br/>they do not themselves hold"]
    E -->|yes| F{"Is R in the tier requiring<br/>a second approver?"}
    F -->|yes| G["PENDING — request recorded,<br/>notify eligible approvers.<br/>Approver must be ≠ P and ≠ S"]
    F -->|no| H{"Step-up satisfied?<br/>amr contains webauthn AND<br/>auth_time within 5 min"}
    G --> H
    H -->|no| D4["DENY — re-challenge, then retry"]
    H -->|yes| I["PERMIT — write Grant with expires_at,<br/>emit privilege-change Audit event<br/>with actor, approver, reason, before/after"]
```

Rule by rule, with what each one actually stops:

**No self-grant.** The trivial case, and the one every console blocks. Comparing `subject_id != actor_id` is necessary and insufficient.

**No transitive self-grant.** The interesting case. An admin who cannot grant themselves `finance_admin` can grant it to a *group* they belong to, or to a service account whose credentials they can read, or to a Role that their own Role inherits from. The check therefore walks the same graph the RBAC engine walks when it resolves effective Privilege ([Part V, Chapter 1](../../part-5-design-patterns/01-rbac-engine-pattern/README.md)) and asks whether the Permission set would reach the actor by *any* path. Consoles that compare two identifiers and stop have a bypass that takes about four minutes to find.

**No privilege amplification.** An administrator may grant only capabilities they themselves hold. Without this, `grant:manage` is equivalent to every Permission in the catalog, which makes the "user administrator" Role the highest-privilege Role in the system by accident. This rule has a real operational cost — a support lead who should be able to grant `finance_admin` without being able to issue refunds — and the correct resolution is an explicit `grant_only` Permission (`grant:finance_admin`) held by that lead, rather than weakening the rule. Delegating *the ability to grant* is a Permission like any other.

**Second approver for high-tier Roles.** Roles are tiered by blast radius: `viewer` is self-service, `finance_admin` and `tenant_admin` need one approver, `platform_admin` and `security_admin` need two, from a named group, neither of whom may be the requester or the subject. This is the maker-checker control, and its value is not that it stops a determined insider — it stops a mistake, a social-engineering call, and a single compromised admin Session.

### Time-bounded Grants, and why the default matters more than the feature

Every Grant row has `expires_at` ([Part II, Chapter 10](../../part-2-domain-model/10-grant-and-delegation/README.md)). The console's contribution is making the *bounded* case the path of least resistance: the duration field is required, pre-filled with 8 hours for elevated Roles, and "permanent" is a separate control that demands a justification and appears in a weekly review report.

This is the operational form of just-in-time elevation ([Part I, Chapter 5](../../part-1-foundations/05-privilege-and-least-privilege/README.md)). Privilege creep is not caused by administrators believing in standing access; it is caused by permanent being the default and expiry being extra work. Inverting the effort is the entire intervention, and it converts an access review from an archaeology project into a report of the handful of Grants that deliberately have no end date.

Expiry must be enforced at *evaluation* time, not by a nightly job. The RBAC engine filters Grants by `expires_at > now` when it resolves effective Privilege; the sweeper that deletes expired rows is housekeeping. A design that relies on the sweeper has an expiry window equal to the sweeper's period, and a paused sweeper is a silent permanent-access outage in the dangerous direction.

### The effective-permission preview, and the blast-radius preview

Two read-only screens that prevent more incidents than any write-path control.

**Effective permissions for a Principal.** [Part I, Chapter 5](../../part-1-foundations/05-privilege-and-least-privilege/README.md)'s point is that Privilege is a computed union, not a stored value — so an administrator looking at a list of three Roles genuinely cannot tell what the person can do. The preview calls the same resolution path the PDP calls, and renders each Permission with its provenance: `invoice:refund ← finance_admin ← Grant g-882 (expires in 6h, granted by lead-3, ticket OPS-4471)`. Provenance is what makes the answer actionable — "why does this person have this" is the question, and a flat list does not answer it.

**Blast radius for a Role edit.** Adding `invoice:refund` to a Role held by 1,400 people is a 1,400-Principal privilege change, and the console must say so before the save: how many Principals are affected, across how many tenants, and which of them are service accounts. Role edits are the single highest-leverage write in the console and the one most likely to be done casually, because the UI looks like editing a checkbox list.

The propagation of that change is not instantaneous and the console must not imply it is. [Part IV, Chapter 9](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)'s direction asymmetry applies: additions may propagate lazily, revocations must propagate fast, and the console displays the actual bound ("revocation is effective platform-wide within 5 seconds; additions may take up to 60") rather than a spinner and a green tick.

### Impersonation: two identities, both present, everywhere

Support access is where [Part V, Chapter 6](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md) becomes concrete. The Principal during an impersonated session carries **two** identity fields — never one:

```
Principal {
  sub:  cust-88213           // whose data is being acted on
  act:  { sub: eng-14 }      // who is actually doing it
  tenant: retail-uk
  impersonation: { ticket: SUP-9912, reason: "cart total mismatch",
                   approved_by: lead-3, expires_at: +30m, mode: read_only }
  amr: [webauthn]
}
```

Six rules the console enforces on top of that shape, each closing a specific failure:

1. **A reason and a ticket reference are mandatory,** and both go into the Audit event. "Debugging" as a free-text reason is a policy failure, not a UX complaint — the field is what makes the weekly review meaningful.
2. **Read-only by default.** Write-capable impersonation is a separate, approved mode with a shorter window, because "acting as the customer" and "changing the customer's data" are different risks.
3. **Time-bounded, 30 minutes, no renewal without a new approval.** An impersonation session that can be extended silently is a standing Grant with extra steps.
4. **The impersonated Principal cannot reach the console.** No privilege changes, no further impersonation, no reading of another user's Grants. Otherwise impersonation is a privilege-escalation path: act as a `tenant_admin`, then grant yourself their Role.
5. **Effective Privilege is the *intersection*, not the union.** The engineer acting as `cust-88213` gets what the customer can do, minus anything the engineer is not cleared for, minus anything the impersonation mode excludes. A design that unions them produces a Principal more powerful than either party — the classic impersonation escalation.
6. **The customer is notified,** and the tenant administrator can see a log of support access. This is contractual in most SaaS agreements and is also the control that makes the other five credible.

Rule 5 deserves the emphasis. Absence is not equality: a missing `act` field means "the human themselves," and a present `act` field means every downstream Policy may condition on it — including denying an action outright when it is being taken by a support engineer rather than by the account holder.

## Architecture / Flow

### Components, with boundaries drawn

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        BR["Admin browser<br/>separate origin admin.example.com<br/>Cookie: __Host-admin_sid · SameSite=Strict<br/>absolute 60 min · WebAuthn only"]
        PBR["Product browser<br/>app.example.com — different cookie,<br/>different Session, no shared domain"]
    end

    subgraph EDGE["🛡️ EDGE"]
        AGW["Admin gateway<br/>· requires managed-device client cert<br/>· separate hostname, separate rate limits<br/>· strips inbound identity headers"]
        PGW["Product gateway"]
    end

    subgraph INT["🏢 INTERNAL NETWORK"]
        PAP["Admin/PAP service<br/>· Role catalog editor<br/>· Grant lifecycle + approval workflow<br/>· effective-permission + blast-radius preview<br/>· impersonation issuance<br/>· THE only writer of policy state"]
        PDP["PDP / RBAC engine<br/>read path for every other service<br/>(Part V ch.1-2)"]
        POL[("Policy + Role store<br/>roles, role_permissions, grants,<br/>approvals — versioned, append-only history")]
        PERMCAT[("Permission catalog<br/>populated from the build artifact,<br/>not editable at runtime")]
        AUDS[("Audit store<br/>append-only, tamper-evident,<br/>7-year retention, separate credentials")]
        BUS["Change bus<br/>grant_version bump →<br/>cache invalidation fan-out (Part IV ch.6)"]
        SVCS["All product services<br/>consume decisions from the PDP"]
    end

    BR -->|"① Session cookie + CSRF + step-up assertion"| AGW
    PBR -->|"① product Session cookie"| PGW
    AGW -->|"② mTLS + JWT {sub: eng-14, amr [webauthn], auth_time}"| PAP
    PAP --> POL
    PAP --> PERMCAT
    PAP -->|"every write, synchronously,<br/>in the same transaction"| AUDS
    PAP -->|"publish PrivilegeChanged"| BUS
    BUS -.->|"invalidate (identity_id, grant_version)"| PDP
    BUS -.-> SVCS
    PDP --> POL
    PGW -->|"② impersonated Principal<br/>{sub: cust-88213, act: eng-14}"| SVCS
    SVCS -->|"decision request"| PDP
    SVCS -.->|"authz decisions incl. both identities"| AUDS
    PAP -.->|"issues an impersonation Session<br/>usable ONLY against the product app"| PGW
```

Three structural points:

**The PAP writes and the PDP reads, and they are separate deployables.** The read path serves every Authorization Decision on the platform and must be fast and highly available; the write path handles perhaps 40 operations a day and must be correct, audited, and approval-gated. Merging them means the console's availability requirements become the platform's, and the platform's request volume touches code paths that can change privilege.

**The Permission catalog is read-only at runtime**, sourced from the build artifact. The console can compose Permissions into Roles; it cannot invent a Permission that no Enforcement Point checks.

**The impersonation Session issued by the PAP is only usable against the product gateway.** It is minted with an audience that the admin gateway rejects, which is what mechanically enforces rule 4 above rather than relying on a UI that hides the admin nav.

### Granting an elevated Role, with approval and step-up

```mermaid
sequenceDiagram
    autonumber
    participant L as Support lead (browser)
    participant AGW as Admin gateway
    participant PAP as Admin/PAP service
    participant POL as Policy store
    participant A2 as Second approver (browser)
    participant AUDS as Audit store
    participant BUS as Change bus

    Note over L,AGW: ══ boundary ① ══ admin.example.com, managed device cert required
    L->>AGW: POST /grants {subject: agent-14, role: finance_admin,<br/>scope: tenant retail-uk, duration: 8h, reason, ticket: OPS-4471}<br/>Cookie: __Host-admin_sid · SameSite=Strict
    AGW->>PAP: ══ boundary ② ══ mTLS + JWT {sub: lead-3, amr [webauthn], auth_time: 14:02}
    PAP->>PAP: self-grant check: agent-14 ≠ lead-3 ✓
    PAP->>POL: walk the Role graph — would finance_admin reach lead-3<br/>via any group, service account, or inheritance edge?
    POL-->>PAP: no ✓
    PAP->>PAP: amplification check: does lead-3 hold grant:finance_admin? ✓<br/>(note: lead-3 does NOT hold invoice:refund itself — and does not need to)
    PAP->>PAP: tier check: finance_admin requires 1 approver
    Note over PAP: step-up: auth_time 14:02, now 14:31 → older than 5 min → CHALLENGE
    PAP-->>L: 401 step_up_required {acr: webauthn, max_age: 300}
    L->>AGW: re-assert WebAuthn over a server-issued challenge
    AGW->>PAP: fresh JWT {amr [webauthn], auth_time: 14:31}
    PAP->>POL: INSERT grant_request {pending, actor lead-3, subject agent-14, ...}
    PAP->>AUDS: privilege.grant_requested {actor, subject, role, scope,<br/>duration, reason, ticket}
    PAP-->>L: 202 pending approval

    Note over A2,PAP: ══ boundary ① ══ a different human, a different Session
    A2->>PAP: POST /grant-requests/gr-77/approve (own WebAuthn step-up)
    PAP->>PAP: approver ≠ requester ✓ · approver ≠ subject ✓<br/>· approver in eligible group ✓ · request not expired ✓
    PAP->>POL: BEGIN · INSERT grant {expires_at = now + 8h} ·<br/>UPDATE request approved · INSERT audit row · COMMIT
    Note over PAP,AUDS: the Audit write is in the SAME transaction as the Grant.<br/>A privilege change that is not durably recorded did not happen
    PAP->>AUDS: privilege.granted {actor lead-3, approver appr-9, subject agent-14,<br/>role finance_admin, scope retail-uk, expires_at,<br/>before: [support_agent], after: [support_agent, finance_admin]}
    PAP->>BUS: publish PrivilegeChanged {identity: agent-14, grant_version: 18}
    BUS-->>PAP: ack
    PAP-->>A2: 200 granted, expires 22:31
    Note over BUS: caches keyed (agent-14, v17) are now unreachable#59;<br/>the next decision resolves v18 — no deletion required
```

The `before`/`after` pair in the Audit event is what makes the record reconstructible six months later. "Granted `finance_admin`" requires knowing the Role catalog as it existed at that moment to interpret; "before: [support_agent], after: [support_agent, finance_admin]" plus the catalog version is self-contained. The append-only history on the Role store is the other half of that — a Role whose Permission set changed in March cannot be interpreted from today's definition.

### An impersonation session, both identities visible throughout

```mermaid
sequenceDiagram
    autonumber
    participant E as Support engineer (admin browser)
    participant PAP as Admin/PAP service
    participant PGW as Product gateway
    participant SVC as Product service
    participant PDP as PDP
    participant AUDS as Audit store
    participant CUST as Customer (notification)

    Note over E,PAP: ══ boundary ① ══ admin origin, WebAuthn step-up
    E->>PAP: POST /support-sessions {subject: cust-88213, ticket: SUP-9912,<br/>reason: "cart total mismatch", mode: read_only}
    PAP->>PAP: authorize: eng-14 holds support:impersonate for tenant retail-uk<br/>· mode read_only needs no second approver (write mode would)
    PAP->>PAP: compute the INTERSECTION:<br/>customer's effective Privilege ∩ eng-14's clearance ∩ read_only mask
    PAP->>AUDS: impersonation.started {act: eng-14, sub: cust-88213,<br/>ticket SUP-9912, reason, mode read_only, expires_at +30m}
    PAP->>CUST: notification: "a support engineer accessed your account"
    PAP-->>E: impersonation Session — audience: PRODUCT gateway only,<br/>absolute expiry 30 min, no renewal

    Note over E,PGW: ══ boundary ① ══ app.example.com, impersonated Session
    E->>PGW: GET /carts/c-771
    PGW->>SVC: ══ boundary ② ══ mTLS + JWT {sub: cust-88213, act: {sub: eng-14},<br/>impersonation: {ticket SUP-9912, mode read_only}, aud: cart-service}
    SVC->>PDP: decide {principal, action: cart:read, resource: c-771}
    Note over PDP: Policy may condition on act being present:<br/>· cart:read → permit for both self and support<br/>· cart:write → permit for self, DENY when act is present in read_only<br/>· payment_method:read → DENY for support in ANY mode
    PDP-->>SVC: permit {rule: support_read_only}
    SVC->>AUDS: authz.permit {sub: cust-88213, act: eng-14, cart:read, c-771,<br/>ticket SUP-9912} — BOTH identities, every entry
    SVC-->>E: 200 (payment method fields redacted by an obligation)

    Note over E,PGW: the engineer tries a write
    E->>PGW: POST /carts/c-771/items
    PGW->>SVC: same Principal
    SVC->>PDP: decide {cart:write, c-771}
    PDP-->>SVC: deny {reason: impersonation_read_only}
    SVC->>AUDS: authz.deny {sub: cust-88213, act: eng-14, cart:write,<br/>reason: impersonation_read_only} — denies are recorded too
    SVC-->>E: 403

    Note over E,PAP: the engineer tries to reach the console with this Session
    E->>PAP: GET /grants (presenting the impersonation Session)
    PAP-->>E: 401 — audience mismatch. This Session is not valid at the admin origin
```

The two denials are the chapter's point rendered as traffic. An impersonation session is *less* capable than either participant, it cannot reach the surface that grants privilege, and both of its identities appear in every Audit entry including the denials. Recording denies matters here more than almost anywhere: a support engineer repeatedly probing `payment_method:read` across many customers is a pattern that only exists in the deny stream.

## Code

The self-escalation check that is not one.

```java
// ❌ WRONG — the direct case only. Blocks "grant myself finance_admin" and
// allows every indirect route to the same outcome: grant it to a group the
// actor belongs to, to a service account whose token the actor can read, or
// to a Role the actor's own Role inherits from.
if (request.subjectId().equals(actor.id())) {
    throw new AuthorizationDeniedException("cannot grant to self");
}
grantRepository.save(request.toGrant());

// ✅ RIGHT — reachability, amplification, approval tier, and freshness,
// evaluated against the same graph the PDP walks.
Set<String> reachesActor = privilegeGraph.principalsReachedBy(request.subjectId());
if (reachesActor.contains(actor.id()))                      // direct AND transitive
    throw new AuthorizationDeniedException("self_escalation");
if (!actor.effectivePermissions().containsAll(role.permissions())
        && !actor.holds("grant:" + role.name()))            // no amplification
    throw new AuthorizationDeniedException("privilege_amplification");
if (role.tier().requiresApproval())                          // maker-checker
    return GrantOutcome.pending(approvalService.open(request, actor));
if (actor.authAge() > Duration.ofMinutes(5) || !actor.amr().contains("webauthn"))
    throw new StepUpRequiredException("webauthn", Duration.ofMinutes(5));
// ... write Grant + Audit event in ONE transaction, then publish PrivilegeChanged
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| Self-grant blocked only by comparing two ids | It reads as the obvious check | Escalation via a group, a service account, or Role inheritance. The graph must be walked |
| No amplification rule | `grant:manage` seems like one Permission | The user-administrator Role becomes the highest-privilege Role in the system, silently |
| No second approver for any tier | Approvals are friction | One compromised admin Session, or one convincing phone call, is total privilege |
| Direct Permission grants alongside Roles | "Just this one exception for this one user" | Effective Privilege becomes unreviewable, and the Role catalog stops describing reality |
| Runtime-editable Permission catalog | The console can do everything then | Permissions that no Enforcement Point checks, and checks for Permissions that no longer exist |
| Role edits with no blast-radius preview | It looks like editing a checkbox list | A 1,400-Principal privilege change made casually, discovered in an incident |
| `expires_at` optional, permanent by default | Duration fields are annoying | Privilege creep as the steady state, and access reviews as archaeology |
| Expiry applied by a nightly sweeper only | Cleaner queries | Expiry window equals the sweeper period; a paused sweeper silently makes every Grant permanent |
| Audit written after the transaction commits, best-effort | Performance | Privilege changes with no record. The write and its Audit event belong in one transaction |
| Audit stores "granted finance_admin" with no before/after or catalog version | The event name seems sufficient | Uninterpretable later, because the Role's contents changed since |
| Admin console on the same cookie domain as the product | One less hostname | Every subdomain XSS is now an admin-Session problem |
| Password or TOTP fallback for admin login | Key loss happens | The console's assurance drops to the fallback's — which is phishable |
| Impersonation with the union of both parties' Privilege | It "just works" for support | A Principal more powerful than either the engineer or the customer |
| Impersonation session that can reach the console | The Session is "just a session" | Act as a tenant admin, then grant yourself their Role. Full escalation loop |
| Impersonation audited as the customer only | The `sub` is the customer | The organization cannot tell customer actions from support actions — the single worst Audit defect in this chapter |
| Free-text reason with no ticket linkage | Faster for support | The weekly review has nothing to check the reason against |
| No customer notification | It is internal tooling | Contractually exposed, and the other controls become unverifiable claims |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Console origin | Same domain as the product / separate hostname | Separate hostname, host-only cookie. Cookie isolation from every other subdomain is worth one DNS entry |
| Admin factor | Password + TOTP / WebAuthn only | WebAuthn only. A phishable fallback sets the ceiling, and this is the surface where phishing pays best |
| Step-up granularity | Once per Session / per privilege-changing write | Per write, `auth_time` within 5 minutes. A 60-minute Session with one step-up at the start is a 60-minute window on a stolen cookie |
| Approval requirement | All Grants / by Role tier / none | By tier. Universal approval turns into rubber-stamping, which is worse than targeted approval that people take seriously |
| Amplification rule | Admins may grant anything / only what they hold, plus explicit `grant:<role>` | The latter. Delegating the ability to grant is itself a Permission, not an exemption from the rule |
| Grant duration | Optional / required with a default expiry | Required, elevated Roles default to 8 hours, permanent needs justification and appears in a review report |
| Expiry enforcement | Evaluation-time filter / sweeper job / both | Evaluation-time filter is the control; the sweeper is housekeeping |
| PAP and PDP | One service / separate deployables | Separate. 40 writes a day with correctness requirements versus millions of reads a second with latency requirements |
| Permission catalog source | Runtime CRUD / build artifact | Build artifact. The console composes, it does not invent |
| Impersonation Privilege | Union / customer's set / intersection with the engineer's clearance and a mode mask | Intersection. Anything else creates a Principal stronger than both parties |
| Impersonation audience | Any service / product gateway only | Product gateway only, enforced by `aud`, so the escalation loop back into the console is closed mechanically |
| Impersonation default mode | Read-write / read-only with an approved write mode | Read-only default. "Acting as" and "changing" are different risks with different approval needs |
| Change propagation | Claim it is instant / publish the real bound | Publish the bound in the UI. Additions up to 60 s, revocations within 5 s ([Part IV, Chapter 9](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)) |
| Audit durability | Async best-effort / same transaction as the change | Same transaction. An unrecorded privilege change is indistinguishable from an attack |

## Interview Angle

- "Design an admin console for roles and permissions" is a question about separation of duties, and candidates who describe CRUD screens have answered the easy third. Naming self-escalation prevention and mandatory audit unprompted is the signal.
- The transitive self-grant is the highest-value follow-up to volunteer: an admin who cannot grant themselves a Role can grant it to a group they belong to. Comparing two identifiers is not a control.
- "Can an admin grant a Role they do not have?" tests whether privilege amplification has been considered. The strong answer says no by default, and resolves the legitimate case with an explicit `grant:<role>` Permission rather than an exception.
- Expect "how does impersonation get audited?" Two identity fields in every entry — `sub` for whose data, `act` for who acted — and effective Privilege as an intersection. A candidate who audits only the customer has built a system that cannot distinguish support activity from customer activity.
- "What stops an impersonated session from opening the admin console?" Audience restriction on the issued Session, not a hidden nav item. Mechanical enforcement versus UI enforcement is the whole distinction.
- Volunteering that the Audit write shares a transaction with the privilege change, and that Role edits need a blast-radius preview, both read as having operated one of these consoles rather than designed one.

## Key Takeaways

- An admin RBAC console is the PAP with a UI. Every Enforcement Point in every service obeys what it writes, so a defect here is a defect in every future Authorization Decision.
- Two non-negotiables: no Principal may increase its own effective Privilege by any path, and every privilege change is an Audit event carrying actor, approver, reason, ticket, before/after, and expiry — written in the same transaction as the change.
- Self-escalation prevention is four rules: no self-grant, no transitive self-grant via groups or inheritance, no amplification beyond what the actor holds, and a second approver for high-blast-radius Roles.
- The console authenticates more strictly than anything it manages: WebAuthn only, `SameSite=Strict`, a separate host-only cookie, a 60-minute Session, and step-up before every privilege-changing write.
- Time-bounded Grants work because bounded is the *default*, and expiry is enforced when Privilege is evaluated rather than by a sweeper.
- The effective-permission preview shows provenance, not a flat list, because "why does this Principal have this" is the question. The blast-radius preview turns a casual Role edit into an informed one.
- Impersonation carries two identity fields everywhere, grants the intersection of both parties' Privilege minus a mode mask, is time-bounded and reason-linked, notifies the customer, and is issued with an audience that cannot reach the console.
- Permissions come from a build artifact. The console composes them into Roles and never invents them.
- Next: [Multi-Tenant SaaS Authorization](../06-multi-tenant-saas-authorization/README.md) — the same Roles and Grants, multiplied by a tenant dimension that every check must include and one check inevitably forgets.
