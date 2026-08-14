# Role

> A named bundle of Permissions, and the three decisions that decide whether it stays useful at scale: does it inherit, is it assigned globally or within a scope, and who is allowed to author it.

**Depends on:** [Principal](../02-principal/README.md), [Entities, Aggregates, Relationships](../01-entities-aggregates-relationships/README.md), [Authorization Models](../../part-1-foundations/04-authorization-models/README.md)
**Used by:** [Permission](../05-permission/README.md), [Policy](../06-policy/README.md), [Grant and Delegation](../10-grant-and-delegation/README.md), [Domain Model Consolidated](../12-domain-model-consolidated/README.md), [Part V — RBAC Engine Pattern](../../part-5-design-patterns/01-rbac-engine-pattern/README.md), [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [Part VI — Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
**Trust relationship:** not applicable — domain model. Roles are authored identically regardless of relationship; workload and machine-to-machine Principals simply hold far fewer of them, and M2M clients usually hold none (their privilege surface is [Scope](../09-scope-and-claim/README.md)).

## Core Idea

A **Role** is a named, reusable bundle of [Permissions](../05-permission/README.md). It exists so that privilege is granted and revoked in bulk, and so that access can be reviewed by someone who understands job functions rather than schemas — the operational argument made in [Authorization Models](../../part-1-foundations/04-authorization-models/README.md).

The Role is a *definition* in the Catalog group: authored deliberately, changed rarely, read on nearly every decision. The fact that a particular Principal holds it is a separate entity, a [Grant](../10-grant-and-delegation/README.md). Keeping those two apart is the single most consequential modelling decision in this chapter, because every field that makes access governable — expiry, reason, approver, scope of applicability — belongs on the Grant, and a design that merges them has nowhere to put any of them.

## Concept

### Composition: a Role is its Permission set, and nothing else

```mermaid
flowchart LR
    subgraph CAT["Catalog — authored"]
        R1["Role: support_agent"]
        R2["Role: refund_approver"]
        P1["ticket:read"]
        P2["ticket:comment"]
        P3["customer:read"]
        P4["invoice:read"]
        P5["invoice:refund"]
        P6["refund:read"]
        R1 --> P1
        R1 --> P2
        R1 --> P3
        R1 --> P4
        R2 --> P5
        R2 --> P6
        R2 --> P4
    end
    subgraph INST["Instance — recorded per subject"]
        G1["Grant: u_5512 → support_agent<br/>tenant acme · permanent · onboarding"]
        G2["Grant: u_5512 → refund_approver<br/>tenant acme · expires 15:40 ·<br/>approved by u_2201 · ticket 4412"]
    end
    G1 -.->|references| R1
    G2 -.->|references| R2
```

Three properties of the composition relationship are worth stating precisely, because each is violated somewhere in most real systems.

**It is many-to-many.** `invoice:read` appears in both Roles above, and that overlap is normal and correct. A Permission is not owned by a Role.

**Permissions are never composed of Roles.** The direction is fixed. A Permission that expands into a Role — "`admin:everything` means you hold `platform_admin`" — has inverted the model and produced a cycle the evaluator must now detect at request time.

**The Role's Permission set is read as a whole.** This is the aggregate invariant from [Chapter 1](../01-entities-aggregates-relationships/README.md): a reader must never observe a Role mid-edit, because the resulting decision corresponds to a Role definition that never existed and the failure is a silent wrong answer rather than an error. Either the edit is one transaction over the `role_permissions` rows, or Roles are versioned immutably and activation is a pointer swap.

### Hierarchy: real, useful, and the thing that most often hides effective privilege

Role hierarchy means one Role includes another's Permissions transitively: `platform_admin` includes `refund_approver` includes `support_agent`. It is part of the ANSI RBAC standard (hierarchical RBAC) and it is genuinely valuable — the alternative is duplicating twelve Permissions into every senior Role and keeping the copies in sync by hand.

```mermaid
flowchart BT
    V["viewer<br/>own permissions:<br/>invoice:read, ticket:read"]
    E["editor<br/>own permissions:<br/>ticket:comment, invoice:annotate"]
    A["admin<br/>own permissions:<br/>role:assign, user:disable"]
    E -->|inherits| V
    A -->|inherits| E
    S["support_lead<br/>own permissions:<br/>ticket:reassign"]
    S -->|inherits| E
    S -->|inherits| RA["refund_approver<br/>own permissions:<br/>invoice:refund, refund:read"]
    note["Effective Permissions of support_lead =<br/>own ∪ editor ∪ viewer ∪ refund_approver<br/>= 7 Permissions from 4 definitions.<br/>Nobody reads that off the screen showing 'support_lead'."]
```

What hierarchy buys: one edit propagates. Adding `invoice:export` to `viewer` grants it to editor, admin, and support_lead automatically, which is exactly right when the intent is "everyone who can see invoices can export them."

What it costs, and this is the reason this book takes a position rather than presenting it neutrally:

- **Effective privilege becomes non-obvious.** A reviewer looking at `support_lead` sees one row and one Permission. The real answer is seven Permissions across four definitions, and computing it requires a traversal. Access review quality degrades exactly as the hierarchy deepens, and access review is the control that hierarchy is supposed to make easier.
- **Changes have invisible reach.** Adding a Permission to `viewer` — the shallowest, most innocuous-looking Role — grants it to everyone above. The blast radius of an edit is inversely related to how privileged the edited Role looks, which is the opposite of what an approver's intuition expects.
- **Diamonds and cycles.** `support_lead` inheriting from both `editor` and `refund_approver` is a diamond, which is fine for a pure union but ambiguous the moment explicit denies enter the model ([Policy](../06-policy/README.md)) — two parents disagreeing needs a resolution rule, and the only safe one is deny-wins. Cycles must be structurally prevented at write time, not detected at evaluation time.
- **It reduces row count without reducing semantic complexity.** This is the argument from [Authorization Models](../../part-1-foundations/04-authorization-models/README.md) restated: a hierarchy applied to a role-exploded catalog produces fewer, deeper Roles and the same unreviewable mess. Hierarchy is not a remedy for role explosion; ABAC conditions on a small Role set are.

The defensible position: **allow hierarchy, bound its depth to two or three levels, forbid cycles at write time, and always display effective Permissions rather than own Permissions in any interface a human approves from.** The last clause is the one that actually preserves reviewability, and it costs one traversal in the admin console.

The flat alternative deserves a fair statement, because it is what many mature systems converge on: no inheritance edges, and senior Roles get their full Permission set materialized at authoring time from a template. Effective privilege is then literally what the row says. The cost is that a broad change ("all invoice viewers may export") becomes an edit to N Roles, which is acceptable when N is small and a change process exists, and unacceptable when the catalog is large. Flat scales better for review, hierarchical scales better for editing, and the choice follows from which activity dominates.

### Assignment scope: the field that prevents role explosion

The most common cause of role explosion is encoding *where* a Role applies into *what the Role is called*: `support_agent_apac`, `billing_admin_tenant_globex`, `repo_maintainer_payments_api`. The fix is not a naming convention. It is recognizing that the scope of applicability is a property of the **assignment**, not of the definition.

```mermaid
flowchart TB
    subgraph BAD["Scope in the Role name — explodes"]
        B1["support_agent_apac"]
        B2["support_agent_emea"]
        B3["support_agent_us"]
        B4["… × tier × business line ×<br/>read-only variant = 54 Roles"]
    end
    subgraph GOOD["Scope on the Grant — does not explode"]
        G0["Role: support_agent<br/>(one definition, forever)"]
        G1["Grant: u_5512 → support_agent<br/>scope: region=apac"]
        G2["Grant: u_7781 → support_agent<br/>scope: region=emea"]
        G3["Grant: u_9902 → support_agent<br/>scope: tenant=globex"]
        G4["Grant: u_3310 → support_agent<br/>scope: repo=payments-api"]
        G0 -.-> G1
        G0 -.-> G2
        G0 -.-> G3
        G0 -.-> G4
    end
```

Three scope granularities appear in practice, and a real system needs all three:

| Assignment scope | Meaning | Example |
|---|---|---|
| **Global** | The Role applies everywhere in the system | `platform_admin` for four SREs; deliberately rare and separately reviewed |
| **Tenant** | The Role applies only within one tenant or organization | `billing_admin` in tenant `globex` — the overwhelmingly common case in multi-tenant SaaS |
| **Resource** | The Role applies to one resource or subtree | `maintainer` on `repo:payments-api`; `viewer` on `folder:2026-budget` |

Resource-scoped assignment is where RBAC starts to resemble [ReBAC](../../part-1-foundations/04-authorization-models/README.md), and the boundary is worth naming honestly: a `(subject, role, resource)` triple *is* a relationship tuple. If resource-scoped assignments dominate — thousands of them, with inheritance down a hierarchy — the system has ReBAC-shaped requirements and Zanzibar-style modelling will fit better than an ever-growing grants table. If they are a minority alongside tenant-scoped assignments, a `scope_type`/`scope_ref` pair on the Grant is the right amount of machinery.

The evaluation consequence is that a Role check is never "does the Principal hold this Role" but "does the Principal hold this Role *in a scope that covers this resource*." Systems that resolve roles into a flat list of names on the [Principal](../02-principal/README.md) and then check membership have silently discarded the scope, which turns every tenant-scoped Role into a global one — a cross-tenant escalation with no exploit required. The fix is that the Principal carries `(role, scope)` pairs, or is constructed per tenant with only that tenant's Roles resolved, which is the same thing and is why the Principal's tenant is singular.

### Multi-tenant SaaS: templates versus custom Roles

The concrete design question every B2B SaaS reaches: tenants want their own Roles, and the vendor needs a catalog it can evolve.

**System role templates** are vendor-authored, versioned, and identical across tenants: `Owner`, `Admin`, `Member`, `Billing`, `ReadOnly`. They are cheap to support (one definition to reason about), safe to evolve when a new feature adds a Permission, and sufficient for the large majority of tenants.

**Custom Roles** are tenant-authored, live in the tenant's own catalog, and reference the same Permission vocabulary. They are demanded by enterprise buyers, and refusing them costs deals — but they are a genuine support burden, because every tenant's authorization behaviour becomes different.

```mermaid
flowchart TB
    subgraph V["Vendor catalog — one copy, versioned"]
        T1["Template: Admin (v4)<br/>permissions: 22"]
        T2["Template: Member (v4)<br/>permissions: 9"]
        PV["Permission vocabulary<br/>— the ONLY thing tenants may reference"]
    end
    subgraph TA["Tenant acme"]
        A1["Role: Admin<br/>derived from template v4,<br/>tracks upgrades automatically"]
        A2["Role: Refund Desk (custom)<br/>picks 3 permissions from the vocabulary"]
    end
    subgraph TG["Tenant globex"]
        G1["Role: Admin<br/>derived from template v3 —<br/>DRIFTED: tenant edited it,<br/>upgrades no longer apply"]
        G2["Role: Auditor (custom)<br/>read-only across 11 permissions"]
    end
    T1 --> A1
    T1 -.->|"copied, then edited →<br/>relationship broken"| G1
    PV --> A2
    PV --> G2
```

The hard problem is not authoring; it is the **upgrade path**. When version 5 of the product adds `invoice:export`, which Roles get it?

- Tenants on the unmodified template get it automatically, because they reference the template rather than a copy of it.
- Tenants who edited their copy of `Admin` have *drifted*, and cannot receive the new Permission without overwriting their edit. They will discover the feature is missing and file a ticket.
- Custom Roles never receive it, correctly — the tenant chose those Permissions explicitly, and silently adding one is a privilege change the vendor made on the tenant's behalf.

The design that survives this, and it is worth adopting from the start because retrofitting is painful:

1. **Templates are referenced, not copied.** A tenant Role row records `template_id` and `template_version`, and its Permission set is derived unless overridden.
2. **Editing a template-derived Role forks it explicitly**, setting a `drifted` flag and recording which version it forked from. The drift is then visible in support tooling instead of being discovered during an escalation.
3. **New Permissions default to no Role.** Adding a Permission to a template is a deliberate, released change with a migration note — never an implicit grant to every tenant's admins.
4. **Custom Roles may only reference the published Permission vocabulary.** Tenants never invent Permissions, because a Permission with no enforcement behind it is a promise the product does not keep. This is the single most important constraint in the whole design: it keeps the vendor's enforcement surface finite while giving tenants real flexibility.
5. **Reserved Roles cannot be deleted or emptied.** Every tenant must retain at least one Principal holding an owner-equivalent Role, or the tenant locks itself out — a support incident that is entirely preventable with a constraint.

### Anti-patterns, and what each one actually indicates

| Symptom | What it means | Remedy |
|---|---|---|
| Role names containing conjunctions or dimensions (`agent_emea_t2_ro`) | Resource or environment attributes have been encoded into names | Scope on the Grant; ABAC conditions for value-dependent dimensions ([Policy](../06-policy/README.md)) |
| Roles with exactly one member | The Role is a Grant wearing a Role's clothing | A direct Permission Grant, or an ABAC condition; a per-person Role is not reusable and reviewing it teaches nothing |
| A Role nobody can define in one sentence | Accretion — Permissions added for individual requests | Split by job function; treat the inability to name it as the signal it is |
| Roles used as feature flags (`beta_new_ui`) | Two different concerns sharing a mechanism | Feature flags are configuration, not privilege. Mixing them means a flag flip is a privilege change and vice versa |
| A `super_admin` Role held by many | The privilege-minting Permissions were never separated | Split `role:assign`, `secret:read`, and deploy rights out, and put them behind JIT elevation ([Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md)) |
| Deleting a Role fails or silently orphans access | Grants reference Roles and the referential rule was never decided | Soft-delete with a guard: a Role with live Grants cannot be deleted, only deprecated |

## Data Shape

Three tables, and the only interesting column is the one that is *absent* from `roles`.

```
roles
  id            uuid PK
  name          text          -- 'support_agent'; unique per (tenant_id, name)
  tenant_id     uuid NULL     -- NULL = system/vendor-owned template or global role
  template_id   uuid NULL     -- set when derived from a vendor template
  template_ver  int  NULL
  drifted       bool          -- tenant edited a derived role; upgrades no longer apply
  deprecated_at timestamptz   -- soft-delete; existing Grants keep working, new ones refused

role_permissions              -- the Role's composition; part of the Role aggregate
  role_id       uuid FK
  permission    text FK       -- references the published Permission vocabulary
  PRIMARY KEY (role_id, permission)

role_hierarchy                -- optional; omit entirely if the catalog is flat
  parent_role_id uuid FK      -- inherits the child's permissions
  child_role_id  uuid FK
  PRIMARY KEY (parent_role_id, child_role_id)
```

What is not here: any reference to a subject. `roles` has no `user_id`, no `identity_id`, and no `assigned_to`. Assignment lives entirely in `grants` ([Chapter 10](../10-grant-and-delegation/README.md)), because assignment is where expiry, reason, approver, and scope of applicability belong — and a Role definition that knows who holds it cannot be a reusable Catalog entity. Also absent: any scope column. The Role `support_agent` is not "the APAC support agent role"; the APAC-ness is on the Grant.

The `deprecated_at` column exists because Role deletion is the operation that goes wrong. A hard delete either fails on foreign keys or orphans Grants that then resolve to nothing — silently removing access, which is safe, or silently removing the *record* of access, which is not. Deprecation refuses new Grants while leaving existing ones intact and visible.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Role vs Grant | Roles hold their members / Grants are separate rows | Separate. Expiry, reason, approver, and scope have nowhere to live on a Role, and all four are required for access review and incident response. |
| Hierarchy | Flat with materialized Permission sets / inheritance edges | Inheritance is allowed, depth-bounded to two or three levels, cycle-prevented at write time, and *always displayed as effective Permissions* in any human-facing view. Unbounded depth destroys reviewability, which is RBAC's main advantage. |
| Where scope of applicability lives | In the Role name / as a column on the Grant | On the Grant. Scope in the name is role explosion by construction, and it makes the Role catalog grow with the tenant and resource count. |
| Role check semantics | Membership in a flat list of names / membership plus scope coverage | Scope-aware. A flat name check turns tenant-scoped Roles into global ones — a cross-tenant escalation requiring no exploit. |
| Tenant Roles | Global catalog only / vendor templates plus tenant custom Roles | Templates plus custom Roles, with tenants restricted to the published Permission vocabulary. Global-only pushes tenant identifiers into Role names; unrestricted custom Roles let tenants invent Permissions nothing enforces. |
| Template upgrades | Copy on provision / reference with explicit fork | Reference, with an explicit `drifted` flag on edit. Copy-on-provision means every tenant is permanently on the version they signed up under, and the vendor cannot ship a Permission. |
| Role deletion | Hard delete / deprecate | Deprecate. Hard deletion either fails on references or silently orphans Grants, and the orphaned-Grant case destroys the audit trail rather than merely the access. |
| Privilege-minting Permissions in Roles | Bundled into operational admin Roles / isolated in separately-governed Roles | Isolated. `role:assign` in a broad Role means every holder can grant themselves everything, and that transitive closure is invisible in the Role's own definition. |

## Interview Angle

- The distinction interviewers probe first is Role versus Grant. A candidate who models `user_roles(user_id, role_id)` and stops has no place to put `expires_at`, `granted_by`, or `reason` — and therefore cannot support JIT elevation, access review, or "why does this person have this."
- "Should roles inherit?" is a tradeoff question, not a yes/no. The strong answer allows bounded inheritance and immediately names the cost: effective privilege stops being readable off the screen, and the reach of an edit is largest for the least privileged-looking Role.
- Expect the multi-tenant escalation: "each customer wants their own roles." The expected answer is vendor templates plus tenant-authored custom Roles restricted to a published Permission vocabulary, and the follow-up worth volunteering is the template upgrade path and what happens to tenants who edited their copy.
- Naming role explosion's actual cause — resource and environment dimensions encoded into Role names — and fixing it with Grant scope plus ABAC conditions rather than with a hierarchy, is the answer that separates people who have refactored an RBAC catalog from people who have designed one on a whiteboard.
- A subtle high-signal point: a Role check must be scope-aware. Resolving tenant-scoped Roles into a flat list of names on the Principal quietly promotes them to global, and the resulting cross-tenant access requires no exploit at all.
- "How do you delete a role?" seems trivial and is a good test. Deprecate, refuse new Grants, keep existing ones visible — because a hard delete that orphans Grants destroys the record of who had access, not just the access.

## Key Takeaways

- A Role is a Catalog definition: a named bundle of Permissions, authored deliberately, read on nearly every decision. Who holds it is a separate entity, the [Grant](../10-grant-and-delegation/README.md), and that separation is where expiry, reason, approver, and scope live.
- Composition is many-to-many, and Permissions are never composed of Roles. The Role's Permission set is an aggregate read as a whole — a Role observed mid-edit produces a decision no definition would have produced.
- Hierarchy is useful and self-obscuring: one edit propagates, and effective privilege stops being readable. Bound the depth, prevent cycles at write time, and display effective Permissions wherever a human approves. Hierarchy is not a remedy for role explosion.
- Scope of applicability belongs on the Grant, never in the Role name. Global, tenant-scoped, and resource-scoped assignments all reuse one Role definition; encoding scope into names is role explosion by construction.
- A Role check is "holds this Role in a scope covering this resource," not "holds this Role." Flattening scoped Roles into a list of names promotes them to global.
- Multi-tenant SaaS needs vendor templates *referenced* (not copied) plus tenant custom Roles restricted to the published Permission vocabulary — and an explicit fork flag when a tenant edits a derived Role, because template upgrades are the part that breaks.
- Roles with one member, names containing conjunctions, and Roles used as feature flags are all symptoms with specific remedies, not stylistic complaints.
- Next: [Permission](../05-permission/README.md) — the atomic unit Roles are built from, and why it is not one-to-one with an API endpoint.
