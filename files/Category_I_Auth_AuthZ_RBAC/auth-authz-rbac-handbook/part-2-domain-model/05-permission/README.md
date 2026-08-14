# Permission

> The atomic unit of authorized capability — and a published vocabulary, not an internal detail. It is not one-to-one with an API endpoint, and it is not one-to-one with a button.

**Depends on:** [Role](../04-role/README.md), [Authorization Models](../../part-1-foundations/04-authorization-models/README.md)
**Used by:** [Policy](../06-policy/README.md), [Scope and Claim](../09-scope-and-claim/README.md), [Grant and Delegation](../10-grant-and-delegation/README.md), [Part III — Authorization Middleware](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Part V — Decorator for Permission Checks](../../part-5-design-patterns/05-decorator-for-permission-checks/README.md), [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md)
**Trust relationship:** not applicable — domain model. The same Permission vocabulary is checked whether the caller is a human, an internal workload, or an external client; only how the Principal came to hold it differs.

## Core Idea

A **Permission** is the smallest unit of authorized capability the system reasons about — conventionally an (action, resource-type) pair such as `invoice:refund`. [Roles](../04-role/README.md) are composed of Permissions; Permissions are never composed of Roles.

Two things about it are underappreciated. First, the Permission set is a **published vocabulary**: once a name is referenced by a tenant's custom Role, a Policy document, an API scope, or a customer's integration, renaming it is a breaking change. Second, a Permission is **not one-to-one with anything else** — not with an endpoint, not with a database table, not with a UI element. Designs that assume any of those correspondences produce either a permission per route (an unreviewable list of hundreds) or an enforcement gap on the second route that touches the same capability.

## Concept

### What "atomic" means

Atomic does not mean small. It means the authorization system cannot decompose it further: there is no rule that grants "half of `invoice:refund`." Amount limits, tenancy, and resource state are not finer Permissions — they are conditions evaluated by a [Policy](../06-policy/README.md) around the same Permission. This is the boundary that keeps the vocabulary finite.

The test for whether a Permission should exist is one question: **could someone legitimately hold one side and not the other?**

- `invoice:read` and `invoice:refund` — yes, obviously. 400 agents hold the first, 35 hold the second. Two Permissions.
- `invoice:refund` for amounts under ₹50,000 versus above — no. The same job function does both; the limit is a *value*. One Permission plus a condition on `principal.refund_limit`.
- `invoice:read` and `invoice:list` — usually yes, and the reason is not obvious: a list endpoint is an enumeration surface, and "may read an invoice they were given a link to" is a genuinely different capability from "may enumerate every invoice in the tenant." Systems that merge them lose the ability to grant narrow read access.
- `customer.email:read` versus `customer.phone:read` — rarely. Per-field Permissions multiply the vocabulary by the schema's width, and the resulting list is unreviewable. Field-level restrictions belong in a Policy condition or a response projection, with a Permission only for genuinely special categories (`customer.pii:read`, `customer.card:read`) where a compliance regime actually distinguishes them.

Getting granularity wrong in the coarse direction produces over-granting that nobody notices; wrong in the fine direction produces a vocabulary of six hundred names that reviewers rubber-stamp. The coarse error is more dangerous and the fine error is more common.

### Naming: pick one order and enforce it mechanically

Both conventions are in wide use and neither is better on its merits:

- **`action:resource`** — `read:invoices`, `refund:invoices`. This is OAuth2 scope-string convention, and it reads naturally in a sentence.
- **`resource:action`** — `invoice:read`, `invoice:refund`. This groups by resource when sorted alphabetically, which is what an administrator browsing a permission picker wants, and it matches how cloud IAM systems name things (`s3:GetObject`).

This book uses `resource:action`, and the reason is the sort order: a permission picker with three hundred entries is navigable when grouped by resource and unusable when grouped by verb. The choice matters far less than the consistency, and consistency should be enforced by a lint rule over the vocabulary rather than by a convention document, because a catalog containing both `read:invoices` and `invoice:refund` forces every author to guess.

An optional third segment qualifies the resource subtype or scope: `invoice:refund:partial`, `settlement:read:aggregated`. Use it sparingly — it is a Permission, so the atomicity test applies, and `:partial` earns its place only if someone may hold partial refunds and not full ones.

The verb vocabulary should be small, closed, and documented, because an open verb set produces synonyms that mean the same thing and are enforced in different places:

| Verb | Means | Not to be confused with |
|---|---|---|
| `read` | Retrieve one identified instance | `list` |
| `list` | Enumerate instances — an enumeration surface in its own right | `read` |
| `create`, `update`, `delete` | The obvious mutations | — |
| `approve` | Authorize someone else's pending action — the separation-of-duties verb | `update` |
| `export` | Bulk extraction, usually to somewhere the system no longer controls | `list` |
| `assign` | Confer something on another Principal — privilege-minting, always separately governed | `update` |
| `impersonate` | Act as another Identity ([Grant and Delegation](../10-grant-and-delegation/README.md)) | `read` |

The verb to refuse is **`manage`**. `invoice:manage` means "everything anyone might do to an invoice, including whatever we add next year." It is a wildcard with a friendly name, it defeats the atomicity test, and it is the most common route by which a Role acquires Permissions nobody intended to grant it. `admin` as a verb is the same trap.

### The vocabulary is an API

Once `invoice:refund` appears in a tenant's custom Role, an OAuth2 scope string, a Policy document, or a customer's Terraform, it is part of the product's public surface. Renames are breaking changes with the same blast radius as renaming a JSON field, and the failure mode is worse: a Policy referencing a Permission that no longer exists does not error, it simply never matches, which fails *closed* if the Policy was a permit and fails *open* if it was a deny.

The consequences worth designing in from the start:

- **Additions are safe; renames and deletions are not.** New Permissions default to belonging to no Role, per the template-upgrade rule in [Role](../04-role/README.md).
- **Deprecation, not deletion.** A retired Permission stays in the vocabulary as deprecated, still matching, until every reference is gone.
- **Aliases for renames**, with both names matching during the transition and a report of remaining references to the old name.
- **A registry with an owner per Permission.** Every Permission names the service that enforces it. A Permission with no enforcement behind it is a promise the product does not keep, and one appears the moment a tenant is allowed to invent names — which is why [Role](../04-role/README.md) restricts custom Roles to the published vocabulary.

### Wildcards and hierarchy

Wildcard Permissions — `invoice:*`, `*:read`, `billing:**` — are genuinely useful and genuinely dangerous, and the distinction is *where* they are allowed to appear.

```mermaid
flowchart TB
    subgraph DEF["Definition: the vocabulary — NO wildcards"]
        D1["invoice:read"]
        D2["invoice:list"]
        D3["invoice:refund"]
        D4["invoice:export"]
        DN["Every enforceable capability is<br/>named explicitly, exactly once,<br/>with an owning service"]
    end
    subgraph GRA["Grant / Role composition — wildcards allowed, deliberately"]
        G1["Role finance_controller holds<br/>invoice:* → expands to all four"]
        GN["Convenience with a cost:<br/>a Permission added next quarter<br/>is granted automatically,<br/>to everyone holding the wildcard"]
    end
    subgraph EVA["Evaluation — matching is deny-biased"]
        E1["Required: invoice:refund"]
        E2["Held: invoice:* → matches"]
        E3["Held: invoice:re* → does NOT match.<br/>Only segment-boundary wildcards.<br/>Prefix matching on partial segments<br/>is how invoice:read accidentally<br/>satisfies invoice:refund"]
    end
    DEF --> GRA --> EVA
```

Three rules make wildcards safe enough to use:

**Never in the definition.** The vocabulary is a finite, explicit list. A wildcard in the definition means nobody can enumerate what exists, and a permission picker cannot be rendered.

**Match on segment boundaries only.** `invoice:*` matches `invoice:refund`; `invoice:re*` matches nothing. Naive string-prefix matching is the mechanism by which a Grant of `invoice:read` satisfies a required `invoice:refund` — a real bug class, and the reason matching belongs in one shared, tested function rather than being reimplemented per service.

**Expand at read time, and record the wildcard.** Storing `invoice:*` on a Role and expanding it when the Role is loaded keeps the Role's intent visible ("finance controllers get everything on invoices") and lets the expansion pick up new Permissions. Expanding at *write* time and storing four rows loses the intent and freezes the set. The tradeoff is real in both directions: read-time expansion means a new Permission is auto-granted, which is a silent privilege change. The position: **wildcards are acceptable within a resource (`invoice:*`) and unacceptable across resources (`*:read`, `*:*`)**, because the future-permission problem is bounded when the resource is fixed — a new invoice Permission is plausibly in scope for whoever owns all invoice operations — and unbounded when it is not.

Hierarchical resources (`billing:invoice:refund`, `billing:settlement:read`) are the same mechanism applied to the resource segment, and they earn their complexity only when the resource tree is genuinely deep and Grants are made at intermediate levels. Two segments is usually enough.

### Permission is not an endpoint, and not a UI element

This is the most consequential misconception in the chapter. The relationships are many-to-many in both directions.

**One Permission gates many entry points.** `invoice:refund` is the capability. The ways to exercise it multiply over a system's life:

| Entry point | Notes |
|---|---|
| `POST /invoices/{id}/refund` | The obvious one |
| `POST /invoices/batch-refund` | Added later; the same capability at higher volume |
| GraphQL mutation `refundInvoice` | A second API surface over the same capability |
| Admin CLI `ops invoice refund` | Frequently the path that forgets the check |
| A queue consumer processing `RefundRequested` events | No HTTP request, no middleware, and therefore no automatic enforcement |
| A scheduled reconciliation job issuing corrective refunds | Runs as a service account; needs the Permission explicitly, not an exemption |

Every row is an [Enforcement Point](../../part-1-foundations/09-glossary-and-decision-framework/README.md), and the last three are where the gap appears — the "gateway bypass" and "missing permission check" defects from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md). Modelling the Permission at the *capability* level, and requiring every entry point to declare which Permission it needs, is what makes the queue consumer's omission visible. A permission-per-route model cannot even express the question, because the consumer has no route.

**One entry point may require several Permissions.** `POST /invoices/{id}/refund-and-close` legitimately requires `invoice:refund` and `invoice:close`. `GET /admin/customers?export=csv` requires `customer:list` and `customer:export`. Composite endpoints requiring the conjunction of their parts is correct; inventing `invoice:refundAndClose` is how the vocabulary doubles.

**One Permission drives many UI decisions, and the UI is not an Enforcement Point.** Holding `invoice:refund` might show a button on the invoice page, enable a bulk action in a list, reveal a "Refunds" tab, and change an empty-state message. Conversely one button might require two Permissions. The correct contract:

```mermaid
sequenceDiagram
    autonumber
    participant UI as Browser (untrusted)
    participant API as API service
    participant PDP as Policy Decision Point

    Note over UI,API: ── public internet ──
    UI->>API: GET /me/capabilities?context=invoice:9f2
    API->>PDP: evaluate the candidate actions for this Principal + resource
    PDP-->>API: { invoice:read: permit, invoice:refund: deny (limit_exceeded), invoice:export: permit }
    API-->>UI: capability map — for RENDERING only
    Note over UI: hides the refund button — the button's absence<br/>is a usability feature, not a control
    UI->>API: POST /invoices/9f2/refund (attacker calls it anyway)
    API->>PDP: evaluate invoice:refund for this Principal + THIS resource
    PDP-->>API: Deny — limit_exceeded
    API-->>UI: 403 Forbidden (audited)
```

Two properties this contract fixes. The capability endpoint returns *decisions*, evaluated by the same [PDP](../06-policy/README.md) the enforcement path uses, so the UI and the API cannot disagree — a UI that computes capability from its own copy of the role-to-permission mapping will drift, and the drift shows up as buttons that produce 403s. And the server re-evaluates on the actual call, unconditionally, because a hidden button stops nobody: the endpoint is the Enforcement Point, and the [UI-to-service](../../part-1-foundations/07-trust-boundaries/README.md) rule that every client-side value is untrusted applies to the client's own rendering decisions too.

## Data Shape

Two structures: the vocabulary, and the composition join that gives [Role](../04-role/README.md) its content.

```
permissions                    -- the published vocabulary; additions safe, renames breaking
  name           text PK       -- 'invoice:refund' — canonical resource:action, lint-enforced
  resource       text          -- 'invoice' — denormalized for grouping in pickers
  action         text          -- 'refund'
  description    text          -- shown in the admin UI; a reviewer reads THIS, not the name
  owning_service text          -- who enforces it; a Permission with no owner is unenforced
  is_privilege_minting bool    -- role:assign, secret:read, impersonate — separately governed
  deprecated_at  timestamptz
  alias_of       text NULL     -- transition support for renames

role_permissions               -- part of the Role aggregate; read as a whole
  role_id     uuid FK
  permission  text FK          -- may be a segment-wildcard, e.g. 'invoice:*'
  PRIMARY KEY (role_id, permission)
```

The join table's primary key is the pair, which makes the relationship idempotent — granting the same Permission twice is a no-op rather than a duplicate — and makes the Role's Permission set a single indexed range scan, which matters because it is read on essentially every authorization decision and is therefore the hottest cached object in the system.

Two columns earn their place beyond the obvious. `description` is what a reviewer actually reads: `settlement:read` means nothing to the manager approving it, and "view daily settlement totals for your tenant" means everything, so the description is a control rather than documentation. `is_privilege_minting` marks the Permissions whose effective Privilege is transitively everything ([Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md)), which lets the system refuse to bundle them into ordinary Roles and alert whenever one is granted — enforcing structurally what would otherwise be a convention nobody remembers.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Granularity | One Permission per endpoint / per capability | Per capability. Endpoints multiply (batch, GraphQL, CLI, queue consumer) over one capability, and per-endpoint Permissions produce an unreviewable list while still missing the non-HTTP paths. |
| Naming order | `action:resource` / `resource:action` | `resource:action`, because sorted grouping by resource is what makes a three-hundred-entry picker navigable. The consistency matters more than the choice, and it should be lint-enforced. |
| `manage` / `admin` verbs | Convenient coarse grants / forbidden | Forbidden. They are wildcards with friendly names and they silently absorb every Permission added later. |
| Wildcards | Not allowed / allowed anywhere / allowed within a resource | Allowed within a resource (`invoice:*`), never across resources (`*:read`). Never in the vocabulary definition. Segment-boundary matching only, in one shared tested function. |
| Wildcard expansion | At write time (materialize rows) / at read time | Read time. It preserves the Role's intent and picks up new Permissions — accepting, explicitly, that a new Permission is auto-granted to wildcard holders, which is why the wildcard's resource must be fixed. |
| Field-level Permissions | Per sensitive field / conditions and projections instead | Conditions and projections, with named Permissions only for categories a compliance regime distinguishes (`customer.pii:read`). Per-field multiplies the vocabulary by the schema's width. |
| UI capability source | UI computes from roles it received / server returns evaluated decisions | Server-evaluated, from the same PDP the enforcement path uses. A UI with its own copy of the mapping drifts, and the drift is user-visible as buttons that return 403. |
| `read` vs `list` | One Permission / two | Two. Enumeration is a distinct capability, and merging them removes the ability to grant narrow single-resource access. |
| Permission renames | Rename in place / deprecate with an alias | Alias, with a reference report. A Policy pointing at a vanished Permission never matches, which fails open when the Policy was a deny. |

## Interview Angle

- "How do you model permissions?" invites a schema answer. The distinguishing content is that a Permission gates a *capability* rather than a route, that endpoints and UI elements are many-to-many with it in both directions, and that the non-HTTP entry points — queue consumers, cron jobs, admin CLIs — are where enforcement is actually missing.
- Volunteering that the Permission vocabulary is a published API, so renames are breaking changes and a Policy referencing a deleted Permission fails open when it was a deny, is a detail almost nobody raises and it demonstrates having maintained one of these catalogs.
- Expect a granularity probe: "should refund limits be separate permissions?" No — that is a value, so it belongs in a Policy condition. The general test to state is whether someone could legitimately hold one side and not the other.
- Wildcards are a good trap. The right answer permits them within a resource, forbids them across resources, insists on segment-boundary matching, and names the consequence honestly: read-time expansion means the Permission added next quarter is granted automatically to every wildcard holder.
- "The UI hides the button — is that enough?" is the [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) question in miniature. No: the endpoint is the Enforcement Point. The strong follow-up is that capabilities for rendering should come from the same PDP as enforcement, so the two cannot drift.
- Naming `manage` as an anti-pattern — a wildcard with a friendly name — is a small, memorable point that lands well, because every interviewer has seen a `*:manage` Role in production.

## Key Takeaways

- A Permission is the atomic (action, resource-type) capability. Atomic means the authorization system cannot decompose it: amounts, tenancy, and resource state are Policy conditions, not finer Permissions.
- The existence test is whether someone could legitimately hold one side and not the other. `read` and `list` pass it; per-amount-band and per-field usually do not.
- The vocabulary is a published API. Additions are safe; renames and deletions are breaking, and a Policy referencing a missing Permission silently never matches — which fails open if it was a deny.
- Use one canonical naming order, lint-enforced. Keep the verb set small and closed, and refuse `manage` and `admin` as verbs: they are wildcards with friendly names that absorb every Permission added later.
- Wildcards belong in Grants and Role composition, never in the vocabulary definition; within a resource, never across resources; matched on segment boundaries by one shared function, because prefix matching lets `invoice:read` satisfy `invoice:refund`.
- A Permission is not one-to-one with an endpoint. One capability is reachable through REST, batch, GraphQL, a CLI, a queue consumer, and a cron job — and the last three are where the check is missing. One endpoint may legitimately require several Permissions.
- A Permission is not one-to-one with a UI element either. Serve the UI a capability map evaluated by the same PDP that enforces, and re-evaluate on the actual call: a hidden button is usability, not a control.
- Next: [Policy](../06-policy/README.md) — the general evaluation unit that subsumes Role membership checks, attribute predicates, and relationship traversals.
