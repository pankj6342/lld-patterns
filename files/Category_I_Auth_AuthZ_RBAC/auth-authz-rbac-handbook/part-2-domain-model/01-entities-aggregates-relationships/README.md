# Entities, Aggregates, Relationships

> Ten entities, and the only three questions that matter about them: which are authored, which are issued, which are computed — and which of them must be consistent with each other *right now* rather than *soon*.

**Depends on:** [Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md), [Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [Authorization Models](../../part-1-foundations/04-authorization-models/README.md)
**Used by:** every chapter in Part II; [Domain Model Consolidated](../12-domain-model-consolidated/README.md); [Part III — Layered Architecture](../../part-3-architecture/01-layered-authn-authz-architecture/README.md); [Part IV — Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
**Trust relationship:** not applicable — domain model. The entities below are identical across all three relationships; only which of them are populated differs (a workload Principal has no Session, an external API client has no Role hierarchy).

## Core Idea

Part I established a vocabulary of about twenty terms. Ten of them are *entities* — things with identity, relationships, and a lifecycle — and the rest are properties or principles about those ten. This chapter draws the graph and then does the only genuinely hard piece of domain modelling in an authorization system: deciding which entities must change together atomically and which are allowed to disagree for a bounded interval.

That second question is the whole content of the chapter, because an authorization system's correctness is almost never limited by its schema. It is limited by the interval between "the Grant was revoked" and "the seventh service's permission cache stopped saying yes." Naming which pairs of entities may drift, and by how much, is what turns a set of tables into a design.

## Concept

### The ten entities, grouped by who creates them

The grouping is more useful than the list, because each group has a different author, a different change frequency, a different persistence story, and a different consistency requirement.

| Group | Entities | Created by | Changes | Lives |
|---|---|---|---|---|
| **Catalog** — the vocabulary of privilege | [Permission](../05-permission/README.md), [Role](../04-role/README.md), [Policy](../06-policy/README.md) | Engineers and administrators, deliberately, through a change process | Rarely — weekly to quarterly | Durable, replicated, aggressively cacheable |
| **Instance** — the attachment of catalog to Identity | [Credential](../03-credential/README.md), [Grant](../10-grant-and-delegation/README.md) | Administrators, self-service enrolment, elevation workflows | Continuously — hourly in a large organization | Durable, authoritative, revocable |
| **Carrier** — the stand-in for repeated proof | [Session](../07-session/README.md), [Token](../08-token/README.md) | Authentication, as its output | Per login, per refresh | Session: durable, mutable, short. Token: immutable, distributed, uncontrollable once minted |
| **Runtime** — what a decision actually reads | [Principal](../02-principal/README.md), [Scope, Claim](../09-scope-and-claim/README.md) | Materialized per request from a Carrier | Per request | Never persisted — reconstructed every time |
| **Record** | [Audit Log](../11-audit-log/README.md) | Every one of the above, as a side effect | Append-only, monotonically | Durable, immutable, retained for years |

Two entities in that table are frequently mismodelled, and both errors are visible in the grouping.

**Principal is in the Runtime group, not the Instance group.** There is no `principals` table. A Principal is materialized per request — from a Session lookup, or from a Token's claims — and discarded when the request ends. Systems that persist a "principal" row have almost always built an Identity record and named it wrongly, which then makes the [one-Identity-many-Principals](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md) cases (support session vs admin session vs OAuth-delegated third party) inexpressible.

**Grant is in the Instance group, and Role is in the Catalog group.** `refund_approver` — the bundle of Permissions — is authored once and read by everyone. "Priya holds `refund_approver` until 15:40, approved by Arun, because of ticket #4412" is a Grant: one row per assignment, with a reason, an expiry, and an approver. Collapsing the two — storing roles as a string array on the user record — deletes the *why*, the *until*, and the *who approved*, which are exactly the three fields every access review and every incident investigation asks for.

### Identity sits outside the ten

[Identity](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md) is deliberately not in the list, and its absence is a modelling position rather than an oversight. An Identity is owned by a registry that this domain does not control: an HR system for employees, a customer database for users, a workload registry or Kubernetes ServiceAccount set for services, a device inventory for hardware. The authorization domain holds a *reference* to it — a stable identifier — and nothing else.

This matters operationally. The single most reliable source of orphaned Privilege named in [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md) is manual offboarding, and the structural fix is that Identity lifecycle events from the owning registry cascade into Grant revocation and Session termination in this domain. That cascade is only expressible if Identity is an external reference with an owner, not a table the authorization service quietly duplicates.

### The whole graph

```mermaid
flowchart TB
    subgraph EXT["External registry — not owned by this domain"]
        ID["Identity<br/>stable ref: employee id,<br/>customer id, SPIFFE ID"]
    end

    subgraph CAT["Catalog — authored, slow-changing, cacheable"]
        PERM["Permission<br/>invoice:refund<br/>atomic capability"]
        ROLE["Role<br/>refund_approver<br/>bundle of Permissions"]
        POL["Policy<br/>condition + effect<br/>subsumes role checks,<br/>attribute predicates,<br/>relationship checks"]
        ROLE -->|"composed of (many-to-many)"| PERM
        ROLE -->|"may inherit (acyclic)"| ROLE
        POL -->|"references by name"| PERM
        POL -->|"references by name"| ROLE
    end

    subgraph INST["Instance — the authoritative, revocable, auditable attachment"]
        CRED["Credential<br/>password digest, public key,<br/>shared secret, certificate"]
        GRANT["Grant<br/>who · what · why · until ·<br/>granted-by · revoked-at"]
    end

    subgraph CARR["Carrier — output of Authentication"]
        SESS["Session<br/>server-held state,<br/>opaque reference,<br/>revocable by one write"]
        TOK["Token<br/>signed claims,<br/>immutable once minted,<br/>verifiable without lookup"]
    end

    subgraph RT["Runtime — materialized per request, never stored"]
        PRIN["Principal<br/>identity ref + Claims +<br/>roles + Scopes + tenant + amr"]
        SCOPE["Scope<br/>narrows what THIS carrier's<br/>bearer may do"]
        CLAIM["Claim<br/>any asserted fact<br/>about the Principal"]
    end

    subgraph REC["Record — append-only"]
        AUD["Audit Log<br/>authn attempts, authz decisions,<br/>privilege changes, admin actions"]
    end

    ID -->|"1 : N — proves control via"| CRED
    ID -->|"1 : N — is the subject of"| GRANT
    GRANT -->|"N : 1 — confers"| ROLE
    GRANT -.->|"occasionally confers directly"| PERM
    CRED -->|"verified once → Authentication"| SESS
    CRED -->|"verified once → Authentication"| TOK
    SESS -->|"exchanged at a trust boundary for"| TOK
    SESS -->|"materializes (from current state)"| PRIN
    TOK -->|"materializes (from frozen claims)"| PRIN
    TOK -->|carries| SCOPE
    TOK -->|carries| CLAIM
    SESS -->|carries| CLAIM
    GRANT ==>|"resolved into roles/Scopes on"| PRIN
    PRIN -->|"evaluated against"| POL
    SCOPE -->|"caps the decision, independently of Roles"| POL
    POL ==>|"produces Permit / Deny + reason"| AUD
    GRANT -.->|"every change recorded"| AUD
    CRED -.->|"every verification recorded"| AUD
    SESS -.->|"creation and termination recorded"| AUD
```

The graph reads as one sentence per heavy arrow, and those sentences are the causal chain from [ARCHITECTURE.md](../../ARCHITECTURE.md) with entity names substituted in: *an Identity's Credential is verified once, producing a Session or Token; Grants held by that Identity are resolved into the Roles and Scopes carried on a Principal; a Policy is evaluated against that Principal; the decision, and its reason, is recorded.*

Four relationships in the graph are worth stating explicitly because they are where most modelling errors live.

**Grant → Role is `N : 1`, and Role → Permission is `N : M`.** Revoking Priya's `refund_approver` deletes one Grant row and touches no Role and no Permission. Removing `invoice:refund` from `refund_approver` changes one Role's composition and instantly affects all 35 holders. These are different operations with different blast radii, and a model that stores permissions per user cannot distinguish them — every change becomes a bulk update over users, and the question "what does this Role mean" has no answer.

**Session → Token is an exchange at a boundary, not a containment.** [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md) established the standard topology: Session at the edge, Token internally. The domain relationship that encodes it is that a Session may mint many Tokens (one per callee audience, one per refresh) and each minted Token carries a reference back to the Session that authorized it. That back-reference is what makes "terminate the Session and all Tokens derived from it" expressible at all.

**Scope constrains the Policy evaluation from a different direction than Role does.** A Role widens what a Principal could do; a Scope caps what *this particular carrier* may do. They intersect rather than union, and [Scope and Claim](../09-scope-and-claim/README.md) is devoted to the distinction because it is where the vocabulary breaks down most often in practice.

**Audit is fed by five sources, not one.** Credential verification, Session lifecycle, Grant changes, Policy decisions, and administrative catalog edits all write to it. A design that only records "user logged in" and "request served" has an application log, not an [Audit Log](../11-audit-log/README.md).

### Persistence relationships, minimally

The durable subset of the graph, as tables, so the rest of Part II can refer to concrete column names without redrawing this. Each entity chapter expands only its own row and keeps it short — per this book's framing, schema is not where the difficulty is.

```mermaid
erDiagram
    identities ||--o{ credentials : "holds"
    identities ||--o{ grants : "is subject of"
    identities ||--o{ sessions : "authenticates into"
    roles ||--o{ role_permissions : "bundles"
    permissions ||--o{ role_permissions : "is bundled by"
    roles ||--o{ role_hierarchy : "parent of"
    grants }o--|| roles : "confers"
    sessions ||--o{ issued_tokens : "authorized"
    policies }o--o{ permissions : "references by name"
    grants ||--o{ audit_events : "recorded by"
    sessions ||--o{ audit_events : "recorded by"

    identities {
        uuid id PK
        string external_ref
        string type
        string status
    }
    grants {
        uuid id PK
        uuid identity_id FK
        uuid role_id FK
        string scope_ref
        timestamptz expires_at
        uuid granted_by
        string reason
    }
    roles {
        uuid id PK
        string name
        uuid tenant_id
        boolean is_template
    }
    sessions {
        uuid id PK
        uuid identity_id FK
        timestamptz last_active_at
        timestamptz absolute_expiry_at
        boolean revoked
    }
```

Three absences in that diagram are intentional. There is no `principals` table, for the reason given above. There is no `tokens` table holding minted Tokens — `issued_tokens` records *that* a Token was minted (its `jti`, its audience, its expiry, the Session that authorized it) so revocation and audit are possible, and does not store the Token itself, which would be storing a live Credential. And there is no `privileges` table, because [Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md) is the evaluated union of everything above and is computed, never stored — a materialized "effective privilege" table is a cache, and must be labelled and invalidated as one.

## Architecture / Flow

### Aggregate boundaries

An aggregate is the unit inside which invariants hold immediately. Between aggregates, consistency is eventual by default, and every boundary is a place where the system can be observed disagreeing with itself. Six aggregates:

```mermaid
flowchart TB
    subgraph A1["Aggregate: Identity + Credentials"]
        AA["Identity status ·<br/>every Credential it holds ·<br/>failed-attempt counters"]
        AI["Invariant: disabling the Identity must, in the same<br/>transaction, mark every Credential unusable.<br/>An enabled Credential on a disabled Identity is<br/>an authentication bypass."]
    end
    subgraph A2["Aggregate: Role + its Permission set + parent links"]
        BA["Role definition ·<br/>role_permissions rows ·<br/>hierarchy edges"]
        BI["Invariant: the Permission set is read as a whole.<br/>A reader must never see a Role mid-edit<br/>(old Permission removed, new one not yet added).<br/>Hierarchy must remain acyclic."]
    end
    subgraph A3["Aggregate: Grant"]
        CA["One assignment:<br/>subject · role · scope of applicability ·<br/>validity window · granter · reason"]
        CI["Invariant: the separation-of-duties check and the<br/>Grant insert are one transaction, or the constraint<br/>'no Principal holds both payout:create and<br/>payout:approve' is checkable and not enforced."]
    end
    subgraph A4["Aggregate: Session"]
        DA["Session state · last_active ·<br/>expiry pair · revoked flag ·<br/>elevation attached · CSRF secret"]
        DI["Invariant: rotating the session identifier on a<br/>privilege change invalidates the old identifier in the<br/>same transaction. Two simultaneously-valid identifiers<br/>for one Session is session fixation."]
    end
    subgraph A5["Aggregate: Policy version"]
        EA["A Policy set, versioned<br/>and activated as a unit"]
        EI["Invariant: a decision evaluates exactly one version.<br/>Half-applied Policy changes produce decisions<br/>no version would have produced."]
    end
    subgraph A6["Aggregate: AuditEvent (aggregate of one)"]
        FA["One immutable recorded fact"]
        FI["Invariant: append-only. No update path exists,<br/>so there is nothing to keep consistent —<br/>which is the entire design goal."]
    end
```

The Token is deliberately absent from the list. A minted Token is an immutable value that has left the building: no invariant can be maintained over it, because the system holds no copy it controls. The only mutable state associated with it lives elsewhere — a denylist entry keyed by `jti`, or a privilege-version counter it is compared against — and those belong to other aggregates. This is the domain-model restatement of the tradeoff from [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md): *the Token has no revocation transition because it is not inside any aggregate*.

### What must be transactional

Five pairs, and the reason each one cannot be deferred:

| Must be atomic | Why deferral is a defect |
|---|---|
| Identity disable + Credential invalidation + Session termination | Any window here is a window in which a disabled Identity still authenticates. Terminating Sessions can be a fast follow-up in the same commit path, but the Credential state and the Identity state cannot diverge. |
| Separation-of-duties evaluation + Grant insert | Two concurrent grants of `payout:create` and `payout:approve` both pass a check-then-insert done outside a transaction. The constraint is over the *set* of Grants and must be enforced where that set is serialized. |
| Grant write + Audit write for the privilege change | This is the one place Audit is not fire-and-forget. A privilege change with no record is indistinguishable from an attacker's self-grant, and [Audit Log](../11-audit-log/README.md) argues the point at length. |
| Session identifier rotation on login and step-up | Two valid identifiers for one Session is session fixation ([Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)). |
| Role composition edit | A reader mid-edit sees a Role that never existed. One transaction over the `role_permissions` rows for that Role, or a new immutable Role version activated by a pointer swap. |

### What is allowed to be eventually consistent — and by how much

Everything else, and the interesting part is that the permitted lag has a number attached in each case. This table is the domain-model view of the revocation-latency table from [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), and it is the handoff into [Part IV, Chapter 9](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md).

| Divergence | Observable symptom | Acceptable lag | Bounded by |
|---|---|---|---|
| Grant revoked, but a Token minted before it still asserts the Role | A just-revoked Principal completes one more privileged action | ≤ access-Token lifetime (minutes) | Token lifetime; a privilege-version claim compresses it to one lookup |
| Grant revoked, but a service's permission cache still holds the old set | Same, at a different node | ≤ cache TTL (seconds) | TTL, plus invalidation broadcast — [Part IV, Chapter 6](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md) |
| Role composition edited, replicas not yet caught up | Two nodes decide the same request differently for a few seconds | ≤ replication lag | Read-your-writes for the administrator who made the edit; anything else is confusing but not unsafe if the change was restrictive |
| Policy version activated, sidecars still on the previous bundle | Same as above, with a wider surface | ≤ bundle distribution interval | Versioned bundles and a monotonic activation order, so no node evaluates a mixture |
| Audit write lags the action | An action is visible before its record | Seconds, and never *lost* | Durable buffering. Lag is acceptable; loss is not |
| Session revoked, but a derived Token is still valid downstream | Logout does not stop an in-flight internal call | ≤ derived-Token lifetime (seconds) | Short internal Token lifetimes; the reason internal audiences get 60-second expiries |

The pattern across the table: **the authoritative write is transactional and local; the propagation is eventual and bounded.** Revoking a Grant is one committed row — there is no ambiguity about the current state of the truth. What is eventual is every *copy* of that truth: claims frozen in a Token, entries in a permission cache, a Policy bundle on a sidecar. Distinguishing those two clearly is what allows a design to state a revocation latency as a number rather than describing revocation as "immediate" and being wrong.

The corollary, which recurs throughout Part IV: **restrictive changes tolerate lag badly and permissive changes tolerate it well.** A newly granted Permission arriving three seconds late produces a user who retries and succeeds. A revoked Permission arriving three seconds late produces three seconds of unauthorized access. When a single lag number must cover both, it is chosen for the revocation case.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Where Roles are recorded | Array on the Identity/user record / a `grants` table | `grants`. The array cannot carry an expiry, a reason, an approver, or a scope of applicability, so it cannot support access review, JIT elevation, or incident investigation. The array is what a Grant looks like after four fields have been deleted. |
| Effective Privilege | Computed per decision / materialized into a table | Computed, with an explicitly labelled cache in front where latency demands it. A materialized privilege table that is not called a cache will be treated as truth and will be stale during exactly the incident that matters. |
| Aggregate for Role and its Permissions | Separate aggregates joined at read time / one aggregate | One. A Role read mid-edit is a Role that never existed, and the failure is a silent wrong decision rather than an error. |
| Token as an entity | Persist minted Tokens / persist only issuance metadata (`jti`, `aud`, `exp`, session ref) | Metadata only. Storing the Token means storing a live bearer Credential, which converts the store into a target with no compensating benefit. |
| Identity ownership | Own an internal user table as the source of truth / hold a reference to an external registry | Reference. Identity lifecycle belongs to HR, the customer system, or the workload registry, and the cascade from "left the company" to "Grants revoked" only exists if the ownership is explicit. |
| Audit coupling | Fire-and-forget for all events / transactional for privilege changes, buffered for the rest | Split. Decisions and authentication attempts are high-volume and tolerate buffering; privilege changes are low-volume and must not be losable. |
| Multi-tenant Role catalog | Global Roles only / templates plus per-tenant Roles | Templates plus per-tenant Roles, argued in [Role](../04-role/README.md). Global-only forces tenant identifiers into Role names, which is [role explosion](../../part-1-foundations/04-authorization-models/README.md) by a different route. |

## Interview Angle

- Asked to model RBAC, most candidates produce `users`, `roles`, `permissions`, and two join tables and stop. The distinguishing additions are: a Grant with `expires_at`, `granted_by`, and `reason`; a Principal that is explicitly *not* a table; and a statement that effective Privilege is computed.
- "Where do you store the Principal?" is a trap worth recognizing. Nowhere — it is materialized per request from a Session lookup or a Token's claims. A candidate who designs a `principals` table has merged Identity and Principal, and every [delegation](../10-grant-and-delegation/README.md) and step-up case becomes inexpressible.
- The strongest available answer to "what has to be transactional here" is short and specific: separation-of-duties check with the Grant insert, Role composition edits, session identifier rotation, and the Grant write with its Audit record. Everything else is eventual with a stated bound.
- Expect the follow-up "an admin revokes a role — when does it take effect?" The correct shape is two-part: the authoritative write is immediate and atomic; every cached copy converges within a stated bound (Token lifetime, cache TTL, bundle distribution interval). "Immediately" is wrong, and "eventually" without a number is worse.
- Volunteering the asymmetry — permissive changes tolerate propagation lag, restrictive changes do not, so the lag budget is set by revocation — signals having operated one of these systems rather than diagrammed one.

## Key Takeaways

- Ten entities in four groups: Catalog (Permission, Role, Policy) is authored and cacheable; Instance (Credential, Grant) is authoritative and revocable; Carrier (Session, Token) is issued by Authentication; Runtime (Principal, Scope, Claim) is materialized per request and never stored. Audit records all of them.
- Identity is deliberately outside the model, held as a reference to a registry this domain does not own — which is what makes the cascade from an identity lifecycle event to Grant revocation expressible.
- Principal has no table. It is computed per request, which is precisely why one Identity can yield different Principals for an admin session, a support session, and an OAuth-delegated third party.
- Role is a Catalog definition; Grant is the Instance row recording who holds it, why, until when, and on whose approval. Storing roles as an array on the user record deletes exactly those four facts.
- Six aggregates hold invariants immediately: Identity+Credentials, Role+Permissions+hierarchy, Grant, Session, Policy version, and the single-event AuditEvent. Token is in none of them, which is the domain-model statement of why Tokens are not natively revocable.
- Five things must be transactional: identity disable with credential invalidation, separation-of-duties check with Grant insert, Grant write with its Audit record, session identifier rotation, and Role composition edits.
- Everything else is eventually consistent with a *stated numeric bound*: the authoritative write is local and atomic, every copy of it converges within Token lifetime, cache TTL, or bundle distribution interval.
- Next: [Principal](../02-principal/README.md) — the runtime entity every other chapter in Part II either produces or consumes.
