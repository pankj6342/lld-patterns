# Grant and Delegation

> The row that answers "why does this Principal have this." A Role says what a bundle contains; a Grant says who holds it, since when, until when, on whose approval, and for what stated reason — and it is the only one of those two you can revoke.

**Depends on:** [Role](../04-role/README.md), [Permission](../05-permission/README.md), [Scope and Claim](../09-scope-and-claim/README.md), [Policy](../06-policy/README.md), [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md)
**Used by:** [Audit Log](../11-audit-log/README.md), [Domain Model Consolidated](../12-domain-model-consolidated/README.md), [Part V — Delegation and Impersonation Pattern](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md), [Part IV — Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md)
**Trust relationship:** all three — Grants attach privilege to human, workload, and external client Principals alike; delegation is most prominent in UI-to-service (consent, impersonation) and service-to-service (on-behalf-of propagation)

## Core Idea

A **Grant** is a recorded instance of a Principal being given a [Role](../04-role/README.md), [Permission](../05-permission/README.md), or [Scope](../09-scope-and-claim/README.md). It is an Instance entity, not a Catalog one: authoritative, auditable, time-boundable, and revocable.

**Delegation** is a Grant whose subject and beneficiary differ — one party acting on behalf of another, or a carrier scoped down and handed to a third party. It is the same entity with two extra fields, which is why the two topics share a chapter: modelling delegation as a special case of Grant means consent, impersonation, elevation, and on-behalf-of propagation are all revocable, expirable, and auditable by construction rather than by separate effort.

## Concept

### Three entities that are constantly confused

| | **Role / Permission definition** | **Grant** | **Privilege** |
|---|---|---|---|
| Question answered | What does `refund_approver` contain? | Why does Priya have `refund_approver`? | What can Priya actually do right now? |
| Group | Catalog — authored | Instance — recorded | Computed — never stored |
| Changed by | A deliberate catalog change affecting all holders | One assignment, affecting one subject | Nothing directly; it is the evaluated union |
| Carries expiry, reason, approver | No | **Yes — this is its purpose** | N/A |
| Revocable | Deprecated, not revoked | Yes, in one write | N/A |
| Blast radius of a change | Every holder | One subject | — |

A system that stores `roles: ["support_agent", "refund_approver"]` on the user record has the first and third columns and not the second. It cannot answer why, cannot expire anything, cannot name an approver, and cannot distinguish a Role held since onboarding from one granted during last night's incident. Those four gaps are, in order, the four things asked during an access review and an investigation.

### Anatomy of a Grant

```mermaid
flowchart LR
    subgraph G["One Grant"]
        WHO["Subject<br/>identity_id — who holds it"]
        WHAT["Object<br/>role_id | permission | scope<br/>— exactly one kind per row"]
        WHERE["Scope of applicability<br/>global | tenant:globex |<br/>resource:repo/payments-api"]
        WHEN["Validity window<br/>granted_at → expires_at<br/>— expiry is the DEFAULT"]
        WHY["Justification<br/>reason, ticket ref"]
        BYWHOM["Authority<br/>granted_by, approved_by,<br/>source (HR sync, self-service,<br/>elevation, consent)"]
        PROV["Provenance<br/>which Credential and Session the<br/>granter used — the compromise-cascade anchor"]
        REV["Revocation<br/>revoked_at, revoked_by, revoked_reason<br/>— soft, never a delete"]
    end
```

Four of these fields are usually missing, and each absence disables a specific control:

**`expires_at`.** Without it, every Grant is permanent, and privilege creep is the default behaviour rather than a deviation. [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md) states the position bluntly: expiry-by-default is what actually stops creep, because access review alone does not. The renewal toil is the mechanism, not a side effect — it forces the periodic re-justification that review theatre only simulates.

**`reason`.** A Grant without a stated reason is unreviewable. A reviewer looking at forty Grants with no reasons approves all forty; a reviewer looking at "temporary access for incident #4412, resolved three months ago" removes one. Free-text is acceptable; a required reference to a ticket or an approval record is better.

**`approved_by` distinct from `granted_by`.** The person who executed the change and the person who authorized it are different, and separating them is what makes separation of duties auditable. Self-granted privilege — where both fields hold the same subject — should be a queryable, alertable condition rather than something discovered later.

**Provenance.** Recording which [Credential](../03-credential/README.md) and [Session](../07-session/README.md) the granter used turns the compromise cascade's hardest step into a query: *which Grants were created by the actor holding the leaked credential during the exposure window*. Those Grants are the attacker's persistence mechanism, and they survive the credential's revocation entirely.

### Six kinds of Grant, one table

Every one of these is a row in the same `grants` table, differing only in the object kind and the delegation fields. That uniformity is the payoff of the modelling.

| Kind | Object | Typical lifetime | Notes |
|---|---|---|---|
| **Role grant** | A Role | Permanent (employment) or bounded (project) | The common case; `source = hr_sync` for lifecycle-driven ones |
| **Direct Permission grant** | One Permission | Bounded | A legitimate escape hatch for the one-off case a Role would over-fit. If they accumulate, a Role is missing |
| **Consent / Scope grant** | A Scope set, with a grantee client | Until revoked by the user | OAuth2 consent, per [Scope and Claim](../09-scope-and-claim/README.md). Revocable by the resource owner without touching their own Roles |
| **Elevation grant** | A Role, briefly | Minutes | JIT elevation; attached to a [Session](../07-session/README.md) via `elevation_grant_id`, with an approver and a step-up requirement |
| **Delegation grant** | A Role, Permission, or Scope, with an actor | Hours | "Arun may act as customer c_88213"; produces the `act` claim on a Token |
| **Implicit / derived grant** | Whatever a group or team membership confers | Follows the membership | Not a row in `grants` at all — derived from a membership edge. Worth naming because it is invisible to a query over `grants`, and is therefore the most common reason an access review understates [Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md) |

The last row is the honest caveat about the whole model. If teams, groups, or [ReBAC](../../part-1-foundations/04-authorization-models/README.md) tuples confer privilege, then `grants` is not the complete answer to "what does this Principal hold," and any tool that claims to answer it must traverse those edges too. Pretending otherwise produces access reviews that are confidently wrong.

### Revocation: soft, cascading, and immediate only locally

A Grant is revoked by setting `revoked_at`, never by deleting the row. Deletion destroys the record that access existed, which is worse than leaving the access in place, because an incident timeline built from a table with holes in it is not a timeline.

Revocation cascades, and the cascade is bounded rather than instantaneous — the eventual-consistency table from [Chapter 1](../01-entities-aggregates-relationships/README.md), instantiated:

```mermaid
flowchart TB
    R["Grant revoked at 14:22:03<br/>(one committed row — the truth is now unambiguous)"]
    R --> A["Sessions: next Principal materialization<br/>omits the Role → effective within one request"]
    R --> B["Tokens already minted: still assert the Role<br/>→ stale for ≤ remaining lifetime (60s internal,<br/>minutes external), unless a privilege version is bumped"]
    R --> C["Permission caches in each service:<br/>stale for ≤ TTL, or until an invalidation<br/>broadcast arrives"]
    R --> D["Elevation grants: if this was one, the Session's<br/>elevation reference is detached and the sid rotated"]
    R --> E["Consent grants: the third-party client's next<br/>refresh fails; its live access Token stays valid<br/>until exp"]
    B --> N["Bumping the Principal's privilege version<br/>compresses B and C to one request —<br/>the cheapest available revocation lever"]
```

The design conclusion is the one [Part I](../../part-1-foundations/06-sessions-vs-tokens/README.md) reached and this chapter makes concrete: revocation latency is a number, it differs per path, and the number is set by whichever copy of the truth converges slowest. A design that answers "immediately" has not enumerated the copies.

### Delegation: two shapes that must not be merged

Both mean "A acts with privilege derived from B," and they are structurally different.

**Impersonation** — A becomes B. The [Principal](../02-principal/README.md) presented downstream is B's, and A is recorded only in the delegation chain. A support agent viewing a customer's account exactly as the customer sees it is impersonation, and it is used because reproducing a bug requires seeing what the user sees.

**On-behalf-of (true delegation)** — A acts *as itself, carrying B's authority*. Both identities are present in the Principal simultaneously: `sub` is B, `act` is A. OAuth2 token exchange (RFC 8693) standardizes this, and it is the correct shape for internal propagation, where a service must be identifiable as the caller while the end user remains the subject of the decision.

```mermaid
flowchart TB
    subgraph IMP["Impersonation — A becomes B"]
        I1["Principal downstream:<br/>sub = c_88213 (the customer)<br/>act = u_2201 (the agent)"]
        I2["Decisions evaluate against the CUSTOMER's privilege"]
        I3["Risk: if act is dropped, every action is attributed<br/>to the customer, who did nothing.<br/>This is the unattributable-action defect."]
        I1 --> I2 --> I3
    end
    subgraph OBO["On-behalf-of — A carries B's authority"]
        O1["Principal downstream:<br/>sub = u_5512 (the end user)<br/>act = svc:order-service<br/>azp = the calling workload"]
        O2["Decisions evaluate against the USER's privilege,<br/>and the workload's own right to call is checked separately"]
        O3["This is the confused-deputy defense:<br/>authorize against the propagated subject,<br/>never against the intermediary's own identity"]
        O1 --> O2 --> O3
    end
```

The reason to keep them distinct is that they have different rules. Impersonation is a *human* control problem — consent, notification, read-only defaults, tight time-boxing — because a person is acting as another person. On-behalf-of is a *topology* problem: it is how a service five hops from the edge authorizes against the original end user rather than against its own workload identity, which is the confused-deputy defense from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md). Systems that implement one and call it the other end up either with support agents silently acting as customers, or with internal services losing the end user at the first hop.

### Rules for impersonation

Impersonation is legitimate and dangerous, and the rules below are the difference between a supportable feature and a standing backdoor. Each is a constraint on the delegation Grant.

1. **Never silent.** The delegation Grant exists, the `act` claim is on every Token, and every [Audit](../11-audit-log/README.md) record names both parties. A support tool that logs in as the user with no marker has created untraceable actions.
2. **Read-only by default.** A [Policy](../06-policy/README.md) condition on `principal.actingAs.isPresent()` denying mutations covers the overwhelming majority of legitimate use, which is "see what the user sees." Write access is a separate, higher-approval Grant.
3. **Time-boxed, in minutes.** The Grant carries `expires_at`, and it is short. An impersonation session that lasts a shift is a shared account.
4. **Authorized, not assumed.** `may_act` — who may impersonate whom — is itself a Grant, scoped to a tenant or a customer segment, and never global. "Support may impersonate any user in any tenant" is a cross-tenant capability held by hundreds of people.
5. **Bounded by the target's privilege, and by the actor's.** The effective privilege is `target_privilege ∩ actor_permitted_actions`. An agent impersonating an administrator does not thereby gain administration; delegation transfers authority downward, never upward.
6. **Visible to the impersonated party**, for consumer products: a notification, or an entry in the user's own security log. Enterprise deployments often make this configurable per tenant, and the tenant should be able to require it.
7. **Never used to bypass a missing feature.** Impersonation used routinely as an operational tool is a signal that admin tooling is missing, and the volume of it is a metric worth tracking downward.

### Transitive delegation

A delegates to B, B delegates to C. Three constraints keep this from becoming an amplifier:

- **No amplification.** Each hop's privilege is a subset of the previous hop's. This is the [Scope](../09-scope-and-claim/README.md) intersection rule applied along a chain, and it must be enforced at issuance rather than assumed.
- **Depth limit.** The `act` claim nests (RFC 8693 allows a chain), and a bound of two or three is right for real systems. An unbounded chain is unreviewable and inflates every Token.
- **Shortest expiry wins.** The chain expires when its earliest link does. A long-lived delegation downstream of a short-lived one is a way to outlive the original authority.

## Architecture / Flow

Elevation and impersonation, in one flow, because they compose in exactly the case that matters: a support agent who needs to act as a customer *and* needs a privilege they do not normally hold.

```mermaid
sequenceDiagram
    autonumber
    participant AG as Support agent (browser)
    participant EL as Elevation / delegation service
    participant AP as Approver
    participant GS as Grant store
    participant AS as Auth service
    participant SVC as Business service
    participant AUD as Audit store

    Note over AG,EL: ── public internet ──
    Note over AG: baseline Principal: roles [support_agent], no impersonation
    AG->>EL: request: act as c_88213, 15 min,<br/>reason "ticket 4412 — cannot see own invoice"
    EL->>GS: is there a may_act Grant covering<br/>(u_2201 → tenant acme customers)?
    GS-->>EL: yes, tenant-scoped, read-only
    EL->>AP: approval request (out-of-band)
    AP-->>EL: approved
    EL->>AG: step-up challenge (phishing-resistant factor required)
    AG-->>EL: WebAuthn assertion
    EL->>GS: INSERT delegation Grant { subject: c_88213,<br/>actor: u_2201, mode: IMPERSONATE, write: false,<br/>expires_at: now+15m, approved_by, reason, provenance }
    Note over GS,AUD: Grant write and its Audit record are ONE transaction
    EL->>AUD: privilege change: who, what, why, approved by whom
    EL->>AS: issue Principal { sub: c_88213, act: u_2201,<br/>amr: [pwd, webauthn], grant: g_9f2, exp 15m }
    Note over AG,SVC: ── internal network ──
    AG->>SVC: GET /invoices/9f2 (Bearer, act present)
    Note over SVC: evaluate against the CUSTOMER's privilege,<br/>then apply the delegation rule: acting-as → read only
    SVC->>AUD: decision: permit, reason customer_owns_invoice,<br/>actor u_2201, subject c_88213, grant g_9f2
    SVC-->>AG: 200
    AG->>SVC: POST /invoices/9f2/refund
    SVC->>AUD: decision: DENY, reason impersonation_read_only,<br/>actor u_2201, subject c_88213
    SVC-->>AG: 403
    Note over GS: at now+15m the Grant expires with no human action.<br/>Expiry is the default — renewal is an explicit act.
```

Four things this flow fixes, each of which is a design decision rather than an implementation detail. The right to impersonate is itself a Grant, checked before anything else — impersonation is not a capability of the support tool, it is a capability of a Principal. The Grant write and its Audit record commit together, per [Chapter 1](../01-entities-aggregates-relationships/README.md), because a privilege change with no record is indistinguishable from an attacker's self-grant. Every downstream decision records both `actor` and `subject`, which is what makes the refund attempt a usable investigative signal rather than a 403 in a log. And expiry requires no cleanup job, which is the only property that survives contact with an organization that has other priorities.

### Computing effective privilege from Grants

```mermaid
flowchart LR
    G["Active Grants for this Identity<br/>[expires_at > now, revoked_at IS NULL,<br/>scope covers this tenant]"] --> R["Role grants → expand via<br/>role_permissions + hierarchy"]
    G --> D["Direct Permission grants"]
    G --> M["Membership-derived grants<br/>(traverse group/team edges —<br/>NOT in the grants table)"]
    R --> U["Union"]
    D --> U
    M --> U
    U --> S["∩ Scope on this carrier<br/>(Chapter 9)"]
    S --> P["− explicit denies from Policy<br/>(Chapter 6)"]
    P --> EFF["Effective Privilege<br/>for THIS Principal, on THIS carrier, right now"]
```

The order is not arbitrary: union the additive sources, intersect the carrier's cap, then subtract explicit denies. Denies last, because deny-overrides means nothing may re-add what a deny removed. And the whole computation is per-Principal-per-carrier-per-moment, which is why [Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md) is computed and never stored — a materialized version is a cache, and one that is not labelled as such will be believed during exactly the incident where it is stale.

## Data Shape

One table, and its shape is the whole argument of the chapter.

```
grants
  id             uuid PK
  subject_id     uuid FK        -- who holds it (the beneficiary of the privilege)
  object_kind    text           -- ROLE | PERMISSION | SCOPE
  object_ref     text           -- role_id, permission name, or scope set
  scope_type     text           -- GLOBAL | TENANT | RESOURCE
  scope_ref      text NULL      -- 'tenant:globex', 'repo:payments-api'
  actor_id       uuid NULL      -- set for delegation: who acts on the subject's behalf
  grantee_client text NULL      -- set for OAuth2 consent: which third-party client
  mode           text NULL      -- IMPERSONATE | ON_BEHALF_OF (delegation only)
  allows_write   bool           -- delegation default is false
  granted_at     timestamptz
  expires_at     timestamptz    -- NOT NULL for everything except lifecycle-driven role grants
  granted_by     uuid           -- who executed it
  approved_by    uuid NULL      -- who authorized it; equal to granted_by = self-grant, alertable
  source         text           -- HR_SYNC | ADMIN | SELF_SERVICE | ELEVATION | CONSENT | DELEGATION
  reason         text           -- required; unreviewable without it
  via_credential uuid NULL      -- provenance: which Credential the granter used
  revoked_at     timestamptz NULL
  revoked_by     uuid NULL
  revoked_reason text NULL
```

One paragraph on why this and not more tables. Role grants, direct Permission grants, OAuth2 consent, JIT elevation, and impersonation are the same fact — *a party holds something, for a reason, until a time, on someone's authority* — and splitting them into five tables means five revocation paths, five audit shapes, and five places to forget `expires_at`. Keeping them in one table makes "everything this Identity currently holds, from every source" a single query, which is the question an access review, an offboarding job, and an incident all ask. The cost is nullable columns for the delegation-specific fields, which is a small price for one revocation path and one expiry semantics.

The two columns worth defending individually: `approved_by` separate from `granted_by`, so self-granted privilege is a query rather than a discovery; and `via_credential`, which converts the compromise cascade's hardest step — finding the Grants the attacker created — into a `WHERE`.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Grant storage | Role list on the user record / a `grants` table | A table. The list has nowhere to put expiry, reason, approver, scope, or provenance, and those five are exactly what review and investigation need. |
| Default lifetime | Permanent unless bounded / bounded unless justified | Bounded. Expiry-by-default is the only mechanism that reduces privilege without anyone acting; the renewal toil is the control, not the cost. |
| Revocation | Delete the row / set `revoked_at` | Soft. Deleting destroys the record that access existed, which makes an incident timeline unreconstructable — worse than the access itself. |
| One table or several | Separate tables per grant kind / one table with nullable delegation fields | One. Five tables means five revocation paths and five chances to omit expiry; one means "everything this subject holds" is a single query. |
| Impersonation default | Full access as the target / read-only unless separately granted | Read-only. "See what the user sees" covers nearly all legitimate use, and write access deserves its own approval. |
| Impersonation scope | A global support capability / a tenant- or segment-scoped `may_act` Grant | Scoped. A global impersonation capability held by hundreds of agents is a cross-tenant privilege nobody reviews. |
| Impersonation vs on-behalf-of | One mechanism for both / distinct modes | Distinct. Impersonation is a human-consent problem with notification and read-only defaults; on-behalf-of is the confused-deputy defense for internal propagation. Merging them loses one set of rules. |
| Delegation depth | Unbounded chains / two or three hops | Bounded, with no privilege amplification at any hop and the shortest expiry in the chain winning. |
| Self-granting | Prevented by policy / allowed but alerted | Both: refuse it for privilege-minting Permissions, alert on every other occurrence. A hard prohibition alone drives people to a second account. |
| Effective privilege | Materialized for query speed / computed with a labelled cache | Computed. A materialized table that is not called a cache will be trusted during the incident when it is stale — and it silently omits membership-derived grants. |

## Interview Angle

- The Role/Grant distinction is the single most reliable discriminator in an RBAC design interview. Volunteering that assignment is its own entity with expiry, reason, granter, approver, and scope — and naming what each field enables — separates a considered model from a join table.
- Expect "how do you handle temporary access during an incident?" The expected answer is a JIT elevation Grant with an approver, a step-up requirement, a stated reason, and an `expires_at` that needs no cleanup job — plus a break-glass path behind an alarm for when the elevation service itself is down.
- "How does support see what a customer sees?" is an impersonation question, and the strong answer names both parties on every audit record, read-only by default, minutes not hours, a `may_act` Grant that is tenant-scoped rather than global, and notification to the user.
- Distinguishing impersonation from on-behalf-of, and explaining that the latter is the confused-deputy defense — authorize against the propagated subject, never against the intermediary's own identity — is a senior-level answer that connects Part II to [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md).
- "An admin revokes a role — when does it take effect?" has a two-part answer: one committed row immediately, then every copy converging within a stated bound (Token lifetime, cache TTL, refresh interval), compressible to one request with a privilege-version claim.
- The provenance detail is nearly never volunteered and lands well: recording which Credential the granter authenticated with turns "find the Grants the attacker created with the stolen password" into a query, and those Grants are the persistence mechanism that survives rotating the password.
- A weak answer treats delegation as privilege transfer. It is privilege *intersection* — a delegated authority is always a subset of the delegator's, enforced at issuance, never assumed.

## Key Takeaways

- A Grant is the recorded instance: who holds what, in which scope, until when, granted by whom, approved by whom, for what stated reason, created through which Credential. A Role definition has none of those fields and cannot acquire them.
- Six kinds of Grant — role, direct permission, consent, elevation, delegation, and membership-derived — share one table and therefore one revocation path, one expiry semantics, and one query for "what does this subject hold."
- Membership-derived privilege is the honest gap: it is not a row in `grants`, so any tool answering "what can this Principal do" must traverse group and relationship edges too, or it will be confidently wrong.
- Expiry is the default and renewal is an explicit act. This is the only mechanism that reduces privilege without anyone taking action, and it is why access review alone does not stop creep.
- Revocation is soft and cascading: one committed row makes the truth unambiguous, and every copy — cached permissions, minted Tokens, third-party refresh flows — converges within a stated bound. A privilege-version claim compresses that bound to a single request.
- Impersonation (A becomes B) and on-behalf-of (A carries B's authority, both visible) are different mechanisms with different rules. The first needs consent, read-only defaults, minutes-long expiry, and a scoped `may_act` Grant; the second is how a service five hops in authorizes against the end user instead of against itself.
- Delegation never amplifies. Each hop is a subset of the previous one, the chain is depth-bounded, and the shortest expiry in the chain wins.
- Record `approved_by` separately from `granted_by` so self-granted privilege is a query, and record the granter's Credential so post-compromise persistence is a query too.
- Next: [Audit Log](../11-audit-log/README.md) — the durable record that makes every field above worth having.
