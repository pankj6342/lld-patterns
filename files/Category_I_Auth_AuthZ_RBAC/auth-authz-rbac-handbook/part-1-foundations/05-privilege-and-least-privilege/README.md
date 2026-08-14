# Privilege and Least Privilege

> Privilege is not what was granted; it is what is reachable. The design question is not "does this Principal have the right Role" but "how far does a single compromise of it get."

**Depends on:** [Authorization Models](../04-authorization-models/README.md), [Identity vs Authentication vs Authorization](../02-identity-vs-authentication-vs-authorization/README.md)
**Used by:** [Trust Boundaries](../07-trust-boundaries/README.md), [Threat Model](../08-threat-model-for-authn-and-authz/README.md), [Part II — Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Part IV — Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md)
**Trust relationship:** all three — human Principals, internal workload Principals, and external API clients all accumulate Privilege, and workload Principals are usually the most over-privileged of the three

## Core Idea

**Privilege** is the total set of actions a Principal is actually capable of performing at a given moment, considering every Role, Grant, Scope, and Policy in force — the *effective, evaluated union*, not any single assignment. Nobody grants Privilege; it accumulates, and it is almost never written down anywhere.

**Least Privilege** is the design principle that this union should, at any moment, be the minimum needed for the task at hand. It is enforced structurally — narrow Scopes, time-bounded Grants, Just-In-Time elevation — not by asking people to request less. And its purpose is measurable: it bounds **blast radius**, the set of resources and actions an attacker reaches by compromising one Credential.

## Concept

### Privilege is a union, computed, not stored

A single human Principal's effective Privilege at one instant is the union of several independent sources, and no single one of them is a complete answer:

```mermaid
flowchart TD
    subgraph SRC["Sources of Privilege for one Principal"]
        D["Direct Grants<br/>invoice:read granted to this Identity"]
        R["Role memberships<br/>support_agent, refund_approver"]
        RH["Inherited Roles<br/>senior_agent implies support_agent"]
        G["Group / team membership<br/>team:payments → repo maintainer"]
        DEL["Delegated authority<br/>impersonation, on-behalf-of,<br/>break-glass elevation"]
        RES["Resource-attached access<br/>ACL entries, shared documents,<br/>ReBAC relationship tuples"]
        IMP["Implicit capability<br/>DB credentials in the pod,<br/>cloud instance role, queue write access,<br/>admin endpoint on an unauthenticated port"]
    end
    SRC --> U["Effective Privilege<br/>= union, minus explicit denies,<br/>minus Scope narrowing,<br/>minus expired Grants"]
    U --> BR["Blast radius<br/>what one compromise reaches"]
```

Three consequences of Privilege being a computed union:

**It is invisible in any one screen.** An admin console shows Roles. It does not show the ReBAC tuples, the group inheritance, the cloud IAM role attached to the workload the person can deploy to, or the fact that the person can grant themselves a Role because they hold `role:assign`. Answering "what can this Principal do right now" honestly requires evaluating every source, which is why access reviews that examine only Role assignments systematically understate Privilege.

**It composes transitively, and the composition is the vulnerability.** `role:assign` is a single innocuous-looking Permission whose effective Privilege is *every Permission in the system*, because it can grant them. `secret:read` on the deployment pipeline's secret store is effectively every Privilege any of those secrets confers. `pod:exec` in a Kubernetes namespace is effectively the Privilege of every workload identity in it. The most dangerous Permissions are the ones that mint other Privilege: role assignment, key issuance, secret access, code deployment, and impersonation.

**The last source — implicit capability — is the one that causes incidents.** It is not in the authorization model at all. A service that holds broad database credentials has, in effect, every Permission those credentials allow, regardless of what its Policy says, because an attacker who reaches the process does not go through the Policy. Authorization design that stops at the application layer and ignores what Credentials the runtime holds has bounded only the honest path.

### Least privilege, stated so it can be enforced

"Grant the minimum" is not actionable, because "minimum" is unknown at grant time and changes hourly. The enforceable form has three dimensions, and real designs use all three:

| Dimension | Question | Mechanism |
|---|---|---|
| **Breadth** | Which actions and resource types? | Narrow Roles, Scopes on Tokens, resource-type-limited Permissions |
| **Depth** | Which specific instances? | Tenancy and ownership conditions, ABAC predicates on resource attributes, per-resource ReBAC tuples |
| **Time** | For how long? | Short Token lifetimes, expiring Grants, Just-In-Time elevation, session-bound elevation |

Most systems narrow breadth, ignore depth (producing cross-tenant exposure), and ignore time entirely (producing standing Privilege). The time dimension is the cheapest large win available, because it converts a permanent capability into a bounded one without any change to the Policy model.

### Standing privilege vs just-in-time elevation

**Standing privilege** is Privilege a Principal holds continuously, whether or not it is being used. A support engineer who holds `refund_approver` permanently has it at 3 a.m. on a Sunday when their laptop is stolen, and during every phishing attempt they will ever receive.

**Just-in-time (JIT) elevation** grants the Privilege only for the window in which it is exercised, on an explicit request, with an approval and a reason, and expires it automatically.

```mermaid
sequenceDiagram
    autonumber
    participant E as Engineer (browser)
    participant EL as Elevation service
    participant AP as Approver
    participant PS as Permission store
    participant AUD as Audit store
    participant SVC as Target service

    Note over E,EL: baseline Principal: roles [support_agent] — no refund capability
    E->>EL: request elevation: refund_approver, 30 min,<br/>reason "ticket #4412 duplicate charge"
    EL->>AP: approval request (out-of-band channel)
    AP-->>EL: approved
    EL->>E: step-up challenge (WebAuthn — phishing-resistant factor required)
    E-->>EL: assertion
    EL->>PS: create Grant {principal, role: refund_approver,<br/>expires_at: now+30m, reason, approver}
    EL->>AUD: privilege change recorded (who, what, why, approved by whom)
    Note over E,SVC: new Principal issued: roles [support_agent, refund_approver],<br/>exp = 30 min, amr includes webauthn
    E->>SVC: POST /invoices/7/refund
    SVC-->>E: 200 (decision audited with the elevation Grant id)
    Note over PS: at now+30m the Grant expires with no human action —<br/>expiry is the default, not a cleanup task
```

What JIT actually buys, in order of importance:

1. **The compromise window shrinks from months to minutes.** An attacker who steals a Credential must strike during an active elevation, or trigger one — which requires passing the approval and step-up.
2. **A reason and an approver exist per use.** Audit moves from "this person had the Role" to "this person used this Privilege at this time for this stated reason, approved by this other person." That is the difference between a defensible access review and a shrug.
3. **Expiry requires no action.** Standing Grants decay only through a revocation process that nobody runs. Expiring Grants decay by default. Every privilege-accumulation problem in a long-lived organization is a consequence of grants that never expire.
4. **It makes step-up natural.** Elevation is the obvious place to demand a phishing-resistant factor, which is how `amr` gets onto the Principal that Policies in [Chapter 4](../04-authorization-models/README.md) condition on.

What JIT costs: an elevation service to build and operate, latency in incident response, and a hard requirement for a **break-glass** path — because the elevation service will be down during exactly the incident that needs it. Break-glass is a pre-provisioned, heavily-audited, alarm-raising credential path, and its correctness comes from the alarm rather than from the approval: the design assumption is that every break-glass use is investigated, not that it is prevented.

The defensible split for a real organization: read-only access is standing; anything that mutates customer data, moves money, or changes privilege is JIT; and infrastructure administration is JIT with break-glass behind an alarm.

### Privilege escalation: the attack this book defends against

Almost every authorization failure is one of two escalations.

**Vertical escalation** — the Principal gains capabilities of a *higher* Privilege level. Mechanisms seen in practice:

- A missing Authorization check on an admin endpoint, so any authenticated Principal reaches it — the [Chapter 2](../02-identity-vs-authentication-vs-authorization/README.md) bug.
- Mass assignment: a profile-update endpoint accepts `{"role": "admin"}` because the handler binds the whole request body onto the entity.
- Holding a Privilege-minting Permission (`role:assign`, `secret:read`, `pod:exec`) and using it to grant more.
- Trusting a client-supplied claim: an `X-User-Roles` header accepted from a peer, or a JWT verified with `alg: none`.
- Reaching a service whose own workload identity is more privileged than the caller — the **confused deputy**, developed in [Threat Model](../08-threat-model-for-authn-and-authz/README.md).

**Horizontal escalation** — the Principal keeps its Privilege *level* but applies it to resources belonging to someone else. Same capability, wrong instance:

- Insecure direct object reference: `GET /invoices/9932` where the invoice belongs to another customer, because the Role check passed and no ownership check ran.
- Cross-tenant leakage from a query missing its `tenant_id` predicate — the depth dimension omitted.
- A Token whose `aud` is not validated, replayed against a different tenant's service instance.

Horizontal escalation is more common and usually more damaging in aggregate: vertical escalation typically yields one powerful account, while a horizontal flaw in a listing or lookup endpoint yields *every* customer's records, enumerable at API speed. It is also the escalation that RBAC-only designs cannot prevent by construction, since Role membership says nothing about instances.

### Privilege creep, and why review is not enough

Privilege accumulates monotonically without deliberate opposition. A person changes teams and keeps the old Roles alongside the new ones. An incident is resolved with a temporary Grant that is never removed. A service is given broad database access during a migration that finished two years ago. Nobody is careless; every individual step was justified, and no step included an end date.

Periodic access review is the standard remedy and it is weak on its own: reviewers approve in bulk, they cannot see effective Privilege (only Role assignments), and they have no information about what was actually *used*. The mechanisms that work are structural:

- **Expiry as the default.** Every Grant carries an `expires_at`. Renewal is an explicit act. This converts creep from the default behavior into something that requires repeated effort.
- **Usage-driven pruning.** Compare Grants against Audit: a Permission never exercised in 90 days is a candidate for removal, and this is a query, not a judgement call. This is only possible because Audit records decisions, which is the payoff for the last link in the causal chain.
- **Separation of privilege-minting Permissions.** `role:assign`, `secret:read`, and deployment rights are held by a small, separately-reviewed set of Principals, never bundled into operational Roles.
- **Deprovisioning driven by the identity source.** Departure from the HR system or removal from the workload registry cascades to Grant revocation automatically. Manual offboarding checklists are the single most reliable source of orphaned Privilege.

## Architecture / Flow

Blast radius is the answer to: *if this exact Credential is compromised, what can be reached, for how long, and can anyone tell?* It is a property of the design, and its value is fixed long before the compromise. The two paths below start from the same intrusion and diverge entirely on how the Privilege was bounded.

```mermaid
flowchart TB
    START["Attacker phishes one support engineer's Credential"]

    subgraph LOW["Bounded design — narrow, scoped, time-limited"]
        L1["Baseline Principal:<br/>support_agent only"]
        L2["Reads: tickets + customers,<br/>own region, tenant-scoped"]
        L3["Refund attempt →<br/>403: refund_approver not held"]
        L4["Elevation attempt →<br/>requires approver + WebAuthn;<br/>attacker holds neither"]
        L5["Session: 8h, IdP-revocable;<br/>anomalous access flagged"]
        L6["Blast radius:<br/>read-only exposure of one region's<br/>tickets for ≤ 8h, fully attributed in Audit.<br/>No money moved. No privilege gained."]
        L1 --> L2 --> L3 --> L4 --> L5 --> L6
    end

    subgraph HIGH["Unbounded design — standing, broad, long-lived"]
        H1["Baseline Principal:<br/>support_agent + refund_approver<br/>+ platform_admin<br/>(accreted over 3 years, never reviewed)"]
        H2["Reads: every tenant<br/>(no tenancy predicate on list endpoints)"]
        H3["Refunds: unlimited amount,<br/>no step-up required"]
        H4["Holds role:assign →<br/>grants itself every remaining Role;<br/>creates a second backdoor Identity"]
        H5["Reads CI/CD secrets →<br/>obtains the payment processor API key<br/>(over-scoped, 3 years old, unrotated)"]
        H6["Token lifetime 30 days,<br/>no revocation list;<br/>Audit records 'admin' with no reason field"]
        H7["Blast radius:<br/>all tenants' data, arbitrary money movement,<br/>persistent self-granted access surviving<br/>the original account's disablement,<br/>third-party account compromise.<br/>Unbounded in scope and in time."]
        H1 --> H2 --> H3 --> H4 --> H5 --> H6 --> H7
    end

    START --> L1
    START --> H1
```

The intrusion is identical. Every difference is a design decision taken earlier: whether Roles were standing or elevated, whether list endpoints carried a tenancy predicate, whether refunds required step-up, whether privilege-minting Permissions were separated from operational ones, whether secrets were reachable from a human session, whether Tokens were short-lived and revocable, and whether Audit recorded a reason. None of these are detectable during an incident; all of them determine its size.

Blast radius is worth stating as a sentence per Credential type during design, because the exercise is short and the answers are frequently alarming:

| Credential | If compromised, the attacker can… | Bounded by |
|---|---|---|
| One user's password (no MFA) | Act as that user until the password changes | Nothing but detection |
| One user's Session cookie | Act as that user until Session expiry or revocation | Session TTL, IP/device binding, revocation |
| A 30-day access Token, no revocation check | Act as that Principal for up to 30 days, undetectably | Only `exp` — this is why lifetime is a security parameter |
| An OAuth2 access Token with `reports.read` | Read reports only | **Scope** — the reason Scope exists |
| An internal service's mTLS private key | Impersonate that one workload until cert expiry (hours) | Short cert lifetime + per-caller policy |
| The internal JWT signing key | Mint a Principal for *any* Identity, including admins, across every service that trusts the issuer | Key custody (HSM/KMS), rotation, `aud` narrowing |
| An over-scoped third-party API key | Everything the external provider allows that key, for the organization's whole account | Provider-side scoping, key rotation, source restriction |
| CI/CD pipeline credentials | Deploy arbitrary code, thereby obtain every workload identity | Per-pipeline identity, OIDC federation instead of stored keys, environment approvals |

The two rows with unbounded radius — the signing key and the CI/CD credential — are the ones that deserve disproportionate design attention, and both are usually managed as infrastructure rather than as authorization. That is precisely why they are missed in authorization reviews. Key custody and rotation are [Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md); pipeline identity is [Case Study 7](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md).

## Tradeoffs

| Decision | Options | Consequence | Position |
|---|---|---|---|
| Sensitive Privilege model | Standing Roles / JIT elevation | Standing is operationally frictionless and permanently exposed; JIT adds latency and an approval dependency | JIT for anything that mutates customer data, moves money, or changes privilege. Standing for read-only. Non-negotiable: a break-glass path behind an alarm. |
| Grant lifetime | Permanent / expiring | Permanent Grants accumulate until the next breach; expiring Grants create renewal toil | Expiring by default. The toil is the point — it is what forces the periodic justification that review theatre only pretends to provide. |
| Role granularity | Few broad Roles / many narrow Roles | Broad Roles over-grant; narrow Roles explode combinatorially ([Chapter 4](../04-authorization-models/README.md)) | Few Roles, narrowed by ABAC conditions and Scopes. Narrowing at decision time scales; narrowing by Role naming does not. |
| Token lifetime | Long (fewer refreshes) / short (frequent refreshes) | Long lifetime *is* the blast radius for any stateless Token | Minutes for access Tokens; push renewal cost onto the refresh path. Lifetime is a security parameter, not a performance knob. |
| Service account Privilege | One shared account per environment / one identity per workload | A shared account's blast radius is the union of every workload's needs, and no compromise is attributable | One identity per workload. Shared service accounts are the most common source of over-privileged internal Principals. |
| Enforcing depth (instance-level) | Rely on developers to filter by tenant / enforce in a shared data-access layer | Per-call-site filtering fails at the call site that forgets, silently | Enforce structurally — a data-access layer that requires a tenant context, so omitting it fails to compile or fails closed. |

## Interview Angle

- "How would you limit the damage if this credential leaks?" is the blast-radius question, and it is the fastest available seniority filter. A strong answer is quantified: which resources, for how long, detectable how, and which design decision bounds each.
- Distinguishing vertical from horizontal escalation, and stating that horizontal (IDOR, cross-tenant) is both more common and unpreventable by Role checks alone, shows the authorization model is understood as a model rather than as a schema.
- Volunteering that `role:assign`, `secret:read`, and deploy rights are *Privilege-minting* — that holding any of them effectively confers everything — demonstrates thinking about Privilege as a transitive closure instead of a list.
- Expect "your permission service is down and an engineer needs emergency access." The answer is a pre-provisioned break-glass path that is loud rather than gated: alarm, ticket, mandatory post-hoc review. "We'd fail open" is wrong; "there is no path" is also wrong, because it guarantees someone builds an unaudited one.
- Bringing up standing vs JIT unprompted, with the reason (compromise window, per-use reason and approver, expiry-by-default), signals having operated a privileged-access system rather than read about one.

## Key Takeaways

- Privilege is the effective evaluated union of every Role, Grant, Scope, Policy, and implicitly-held Credential in force — computed, not stored, and never fully visible on any single screen.
- Privilege composes transitively. The most dangerous Permissions are the ones that mint other Privilege: role assignment, secret access, key issuance, code deployment, impersonation.
- Least Privilege is enforceable in three dimensions — breadth (which actions), depth (which instances), and time (for how long). Most systems narrow breadth, forget depth (cross-tenant exposure), and ignore time (standing privilege).
- Standing Privilege is exposed continuously; JIT elevation shrinks the compromise window to minutes and attaches a reason and an approver to each use. Expiry-by-default is what actually stops privilege creep — access review alone does not.
- Vertical escalation gains a higher Privilege level; horizontal escalation applies the same level to someone else's resources. Horizontal is more common, more damaging in aggregate, and structurally invisible to Role-only checks.
- Blast radius is fixed by design decisions taken long before the incident: Token lifetime, Scope narrowness, tenancy enforcement, separation of privilege-minting Permissions, and whether secrets are reachable from a human session.
- Signing keys and CI/CD credentials have effectively unbounded blast radius and are usually reviewed as infrastructure rather than as authorization, which is why they are missed.
- Next: [Sessions vs Tokens](../06-sessions-vs-tokens/README.md) examines the artifact that carries Privilege forward between requests, and why its lifetime is the same parameter as blast radius.
