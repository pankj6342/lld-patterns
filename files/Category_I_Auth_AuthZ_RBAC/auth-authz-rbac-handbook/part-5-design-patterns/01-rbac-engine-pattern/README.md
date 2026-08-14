# RBAC Engine Pattern

> The structural answer to `if (user.role == "admin")` appearing in nineteen places: one resolution pipeline, one check function, and a hard boundary around what that function is allowed to claim it has verified.

**Depends on:** [Authorization Models](../../part-1-foundations/04-authorization-models/README.md), [Principal](../../part-2-domain-model/02-principal/README.md), [Role](../../part-2-domain-model/04-role/README.md), [Permission](../../part-2-domain-model/05-permission/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
**Used by:** [PEP/PDP/PIP/PAP Pattern](../02-pep-pdp-pip-pap-pattern/README.md), [Decorator for Permission Checks](../05-decorator-for-permission-checks/README.md), [Specification Pattern for Policy Rules](../08-specification-pattern-for-policy-rules/README.md), [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [Part VI — Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md)
**Trust relationship:** all three. The engine is relationship-agnostic — it reads a [Principal](../../part-2-domain-model/02-principal/README.md) and answers a question about it, and the Principal's construction (browser Session, peer workload certificate, external client's API key) happened before the engine was called. What differs by relationship is only how many Roles the Principal holds: humans hold several, workloads hold one or none, and external clients usually hold none at all because their privilege surface is [Scope](../../part-2-domain-model/09-scope-and-claim/README.md).

## Core Idea

[Authorization Models](../../part-1-foundations/04-authorization-models/README.md) named two failures that live at opposite ends of the same system: **role explosion** in the catalog, and **scattered `role == "admin"` checks** at the call sites. [Role](../../part-2-domain-model/04-role/README.md) added a third that hides between them — a hierarchy or a scoped Grant whose effective Permission set nobody can read off the screen.

The RBAC engine pattern is the structural fix for all three at once. It says: **the resolution from Principal to effective Permissions happens in exactly one place, and every call site in the system asks exactly one question, `hasPermission(principal, permission)`, of exactly one component.** Roles stop being strings compared at call sites and become inputs to a pipeline. The pattern's value is not that the check is centralized for tidiness — it is that a single resolution path is the only place where hierarchy traversal, Grant expiry, and scope coverage can be applied without being forgotten.

## Concept

### The pain, stated precisely

The pre-pattern shape is not a strawman — it is what every system looks like before someone names the problem:

```java
// scattered across nineteen call sites, in four services
if (user.getRole().equals("admin") || user.getRole().equals("finance_controller")) {
    // ...
}
```

Four distinct defects are packed into those two lines, and each is fixed by a different part of the engine:

| Defect | Consequence | Fixed by |
|---|---|---|
| The **Role name** is the unit of comparison | Renaming `finance_controller` breaks authorization in four services, silently for whichever call site is not covered by a test | Comparing **Permissions**, not Roles — the Role is an implementation detail of the Permission set |
| The Role list is **flattened onto the user** | A Grant's `expires_at`, `revoked_at`, and scope are all discarded before the comparison, so an expired elevation still passes | Resolving from **active Grants**, not from a denormalized role list |
| Only the **direct** Role is read | Hierarchy is ignored, so `platform_admin` fails a check for a Permission it inherits, and someone "fixes" it by adding the name to the disjunction | **Transitive expansion** inside the resolver |
| The disjunction **grows per call site** | Adding a Role that may refund means editing nineteen places, and the nineteenth is missed | One check function, and a Permission the catalog owns |

The last row is the one that compounds. A disjunction of Role names at a call site is a Policy authored by whoever last touched that line, and there are nineteen such authors.

### The one function everything calls

```java
Decision hasPermission(Principal principal, String permission)
```

Everything else in the engine exists to make this function's answer correct. Three properties of the signature are deliberate.

**It takes a Permission, not a Role.** Call sites express intent (`invoice:refund`), and the catalog decides which Roles carry it. This is the indirection that makes Role renames, splits, and merges catalog changes rather than code changes.

**It takes no resource.** This is the boundary, and it is the most important sentence in the chapter: an RBAC engine answers *"may this Principal ever do this kind of thing,"* never *"may this Principal do it to this object."* The second question needs the loaded resource and is a different call, made after the resource exists, against a Policy that can read resource attributes ([Policy](../../part-2-domain-model/06-policy/README.md), [Specification Pattern](../08-specification-pattern-for-policy-rules/README.md)). An engine whose `hasPermission` is treated as sufficient is [an IDOR generator](../../part-1-foundations/04-authorization-models/README.md) with a clean API.

**It returns a Decision, not a boolean.** The four outcomes and the reason code from [Policy](../../part-2-domain-model/06-policy/README.md) apply here unchanged. `Deny(reason: "permission_not_held")` and `Indeterminate(reason: "grant_store_unreachable")` are different facts, and an engine that returns `false` for both makes a dependency outage look like a permission change.

### Resolution is three stages, and each one is where something gets forgotten

```mermaid
flowchart TB
    subgraph IN["Input"]
        P["Principal<br/>identity id · tenant ·<br/>role-scope pairs · scope claims ·<br/>privilege version"]
    end
    subgraph S1["Stage 1 — Grant resolution"]
        G1["Active Grants only:<br/>expires_at greater than now<br/>AND revoked_at IS NULL<br/>AND assignment scope covers this tenant"]
        G2["Plus membership-derived grants:<br/>traverse group and team edges<br/>— NOT rows in the grants table"]
    end
    subgraph S2["Stage 2 — Role expansion"]
        R1["Direct Roles from Grants"]
        R2["Transitive closure over the<br/>inherits edges, depth-bounded,<br/>cycle-free by write-time constraint"]
        R3["Union of own plus inherited<br/>Permissions per Role"]
    end
    subgraph S3["Stage 3 — Narrowing"]
        N1["Intersect with the carrier's Scope<br/>— a Token may assert less than<br/>the Principal could do"]
        N2["Subtract explicit denies<br/>from Policy — deny last, because<br/>nothing may re-add what a deny removed"]
    end
    OUT["Effective Permission set<br/>for THIS Principal, on THIS carrier,<br/>in THIS tenant, right now"]
    P --> S1 --> S2 --> S3 --> OUT
    OUT --> CHK["hasPermission: set membership<br/>plus wildcard match"]
```

The order is the same union-then-intersect-then-subtract order that [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md) fixes for effective [Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md), and for the same reason: additive sources first, the carrier's cap second, denies last.

Three things about this pipeline are worth being explicit about, because they are what the pattern buys over a join query.

**Stage 1 is where scope survives or dies.** [Role](../../part-2-domain-model/04-role/README.md)'s position is that assignment scope is a property of the Grant, not of the Role name — so a Principal does not hold `support_agent`, it holds `support_agent` *in tenant `globex`*. An engine that resolves Grants into a flat list of Role names has silently promoted every tenant-scoped Role to a global one. The structural defense is that the Principal carries `(role, scope)` pairs, or is constructed per tenant with only that tenant's Grants resolved. Both work; a bare `List<String> roles` does not.

**Stage 2 is a graph traversal wearing a lookup's clothes.** With hierarchy, "the Permissions of `support_lead`" is a closure, not a row. Two consequences follow: the traversal must be depth-bounded and cycle-free (enforced at write time, per [Role](../../part-2-domain-model/04-role/README.md)), and the *expanded* set is what an admin console must display, because a reviewer approving "own Permissions" is approving a fraction of the real Privilege.

**Stage 3 is what makes the engine honest about carriers.** The same human Identity, in an OAuth2 client's Token limited to `scope=invoices.read`, must not pass `hasPermission(invoice:refund)` merely because their Session could. Scope intersection belongs inside the engine, because outside it means at nineteen call sites.

### Permission matching: wildcards are a Policy decision, not a string utility

`invoice:refund` versus `invoice:*` versus `*` looks like a matching concern and is really a privilege-modelling one. Two rules keep it safe:

- **Match is structural, segment by segment, never a substring or a regex.** `invoice:refund` must not be satisfied by a held Permission of `invoice:refund_request`, and a naive `startsWith` says it is.
- **Wildcards expand only on the *held* side, never on the *required* side.** A held `invoice:*` satisfies a required `invoice:refund`. A required `invoice:*` — a call site asking "may they do anything to invoices" — is a call site that has not decided what it is checking, and the engine should refuse it rather than resolve it.

The `*` Permission (all actions on all types) deserves to exist in exactly one Role, be assigned by Grants that expire, and be alertable when held. It is convenient and it is the single most common way an engine's careful three-stage resolution is bypassed by one row.

### Where the engine must stop

The engine is small on purpose. Four things belong outside it:

| Not the engine's job | Whose job | Why not |
|---|---|---|
| Ownership and tenancy of a loaded resource | Business-logic [Enforcement Point](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), calling a Policy that reads resource attributes | The engine never sees the resource, by signature |
| Attribute conditions (`amount <= refund_limit`, business hours) | [Specification Pattern](../08-specification-pattern-for-policy-rules/README.md) predicates evaluated by a PDP | These are ABAC conditions; putting them here recreates role explosion as engine special-casing |
| Deciding *where* the check happens | [Chain of Responsibility](../04-chain-of-responsibility-for-middleware/README.md) and [Decorator](../05-decorator-for-permission-checks/README.md) | Placement is a pipeline concern; the engine is a pure function |
| Emitting the [Audit](../../part-2-domain-model/11-audit-log/README.md) record | [Observer](../10-observer-pattern-for-audit-events/README.md) on the decision | A resolver that writes is a resolver that cannot be called speculatively for capability queries |

That last row has teeth. Capability queries — "which of these forty buttons should the UI render" — are the same engine called forty times with no side effects, and an engine that audits or mutates internally cannot serve them.

## Architecture / Flow

### Two phases, two lifetimes

The engine's cost profile is the reason it is split in two. Resolution is expensive and changes rarely; checking is cheap and happens constantly.

```mermaid
flowchart LR
    subgraph AUTHN["Phase 1 — at Authentication time, or on cache miss"]
        A1["Grant store<br/>authoritative"]
        A2["Role catalog<br/>plus inherits edges"]
        A3["Resolver:<br/>stages 1 to 3"]
        A4["Resolved Permission set<br/>cached under a versioned key<br/>grants:tenant:sub:pv8"]
        A1 --> A3
        A2 --> A3
        A3 --> A4
    end
    subgraph REQ["Phase 2 — per request, hot path"]
        B1["Principal from the<br/>verified carrier"]
        B2["hasPermission:<br/>set membership plus<br/>segment-wise wildcard match"]
        B3["Decision plus reason"]
        B1 --> B2 --> B3
    end
    A4 -.->|"read, never recomputed<br/>on the hot path"| B2
    INV["Grant written or revoked:<br/>bump privilege_version 8 to 9.<br/>The pv8 entry becomes unaddressable<br/>rather than needing deletion."]
    INV -.-> A4
```

Two positions, both borrowed rather than re-derived. The resolved set is cached and **its TTL is a security parameter, not a performance one** — it is the revocation latency for a removed Role, per [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md). And invalidation is done by **versioned keys** rather than by delete-broadcasts, because a versioned key needs no message to arrive anywhere to be correct.

The thing that must *not* be cached is the output of a resource-level decision. Caching "Priya may refund invoice 7" and reusing it for invoice 9 is the IDOR defect with a hit-rate metric.

### One request through the engine and past it

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant MW as Middleware — Enforcement Point
    participant EN as RBAC engine
    participant CA as Resolved-permission cache
    participant H as Handler
    participant DB as Data store
    participant PDP as PDP — resource-level Policy

    Note over C,MW: ── trust boundary: the Principal was produced by Authentication before this point ──
    C->>MW: POST /invoices/9f2/refund
    Note over MW: Principal { sub u_5512, tenant acme,<br/>roles [(support_agent, tenant:acme),<br/>(refund_approver, tenant:acme)], pv 8 }
    MW->>EN: hasPermission(principal, "invoice:refund")
    EN->>CA: read grants:acme:u_5512:pv8
    alt cache miss
        CA-->>EN: miss
        Note over EN: resolve stages 1 to 3 — active Grants,<br/>transitive Role closure, scope intersection, denies
        EN->>CA: store resolved set under pv8
    else cache hit
        CA-->>EN: {invoice:read, invoice:refund, ticket:*}
    end
    EN-->>MW: Permit (reason role_refund_approver_grant_g9f2)
    Note over MW: capability established. NOTHING about invoice 9f2<br/>has been checked — the engine never saw it.
    MW->>H: invoke
    H->>DB: load invoice 9f2
    DB-->>H: { tenant globex, amount 42000, state SETTLED }
    H->>PDP: decide(principal, invoice:refund, resource)
    PDP-->>H: Deny (reason tenant_mismatch, deciding rule T1)
    H-->>C: 403
```

The note in the middle is the whole architectural point. The engine said permit and was correct; the request was still denied, by the only layer that could see `tenant: globex`. An engine presented as "our authorization system" without that second call is a system with a permission model and no ownership model.

## Code

The check, in the shape that keeps the three stages out of the hot path.

```java
package com.handbook.authzrbac.rbac;

public interface RbacEngine {
    Decision hasPermission(Principal principal, String permission);
    Set<String> effectivePermissions(Principal principal);   // for capability queries — same resolver, no side effects
}

final class CachedRbacEngine implements RbacEngine {
    private final GrantResolver resolver;      // stages 1-3: active Grants, role closure, scope ∩, denies
    private final PermissionCache cache;       // keyed by (tenant, sub, privilegeVersion)
    // ...

    @Override
    public Decision hasPermission(Principal principal, String permission) {
        Set<String> held;
        try {
            held = cache.get(principal.cacheKey(), () -> resolver.resolve(principal));
        } catch (GrantStoreUnavailableException e) {
            return new Decision.Indeterminate("grant_store_unreachable");   // fail closed AND alert
        }
        return held.stream().anyMatch(h -> Permissions.covers(h, permission))
            ? new Decision.Permit("permission_held", List.of(permission))
            : new Decision.Deny("permission_not_held", List.of(permission));
    }
}

// Segment-wise, never substring. Wildcards expand on the HELD side only.
// covers("invoice:*", "invoice:refund") = true; covers("invoice:refund", "invoice:refund_request") = false
// ...
```

Four choices carried by those lines. `Indeterminate` is returned rather than `false`, so an unreachable Grant store is distinguishable from a missing Permission. The cache is consulted by a key that includes the privilege version, so a bump makes the old entry unaddressable. `effectivePermissions` exists as a first-class operation because UI capability rendering will otherwise be built by someone calling `hasPermission` forty times through a loop that reimplements half the resolver. And there is no `Resource` parameter anywhere in the interface — the omission is the contract.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Unit of comparison at call sites | Role name / Permission | Permission. Role names in code make a catalog rename a multi-service code change, and the disjunction grows per call site. |
| Resolution source | Denormalized role list on the user / active Grants | Grants. A flattened list has discarded expiry, revocation, and assignment scope before the check runs. |
| Hierarchy | Flat Roles / bounded inheritance | Bounded inheritance with cycle prevention at write time, **and** effective Permissions displayed wherever a human approves. Hierarchy is an editing convenience that degrades review unless the expansion is shown. |
| Where scope intersection happens | At each call site / inside the engine | Inside. Outside means nineteen implementations, and the one that forgets un-narrows a deliberately narrowed Token. |
| Return type | boolean / Decision with reason | Decision. Reasons make denials debuggable and Audit records usable, and `Indeterminate` keeps a dependency outage from looking like a policy change. |
| Wildcards | Regex or prefix matching / segment-wise structural match | Segment-wise. Prefix matching silently satisfies `invoice:refund` with `invoice:refund_request`. |
| Resolution timing | Per check / resolve once, cache under a versioned key | Cache, with the TTL chosen as a revocation-latency budget rather than a performance knob. |
| Caching resource decisions | Cache `(principal, action, resource)` permits / never | Never, beyond a per-request memo. Key imprecision here is an authorization bug with good hit-rate metrics. |
| Engine scope | One engine that also evaluates attribute conditions / RBAC engine plus a PDP | Separate. Attribute conditions in the engine recreate role explosion as special-case code — they belong in Policy predicates ([ch.8](../08-specification-pattern-for-policy-rules/README.md)). |
| Ownership checks | Add a resource parameter to `hasPermission` / keep it out | Keep it out, and make the second call mandatory at the business-logic layer. A single function that sometimes checks ownership and sometimes cannot is worse than two functions that each always do one thing. |

## Interview Angle

- The highest-signal move is volunteering the boundary before being pushed to it: `hasPermission(principal, permission)` answers capability only, and a second resource-level call is mandatory after the resource is loaded. Candidates who present one engine as complete authorization have described an IDOR generator with a clean API.
- Expect "how do you avoid checking role names everywhere?" The answer is not "a helper method" — it is that call sites name Permissions, the catalog owns which Roles carry them, and the resolution from Grants to Permissions exists in exactly one component.
- Naming that a Principal holds `(role, scope)` pairs rather than role names, and that flattening them promotes tenant-scoped Roles to global ones, is a strong and rarely-volunteered detail.
- "What happens when an admin removes a role?" tests whether resolution caching was understood as a security parameter. The complete answer: one committed Grant row, then convergence bounded by the resolved-permission cache TTL, compressed to a single request by bumping a privilege version so the old cache key becomes unaddressable.
- Wildcard matching is a good precision probe. Segment-wise matching, wildcards expanding only on the held side, and `*` being an alertable Grant rather than a convenience are all concrete.
- A weak answer computes effective Permissions with a SQL join at every request and calls it an engine. The follow-up — "hierarchy" — turns the join into a recursive traversal on the hot path, which is where the two-phase split earns itself.

## Key Takeaways

- The pattern is one resolution pipeline plus one check function. Its value is that hierarchy traversal, Grant expiry, and scope coverage can be applied in a single place instead of being forgotten at the nineteenth call site.
- Call sites name Permissions, never Roles. The Role is an implementation detail of a Permission set, and Role names in code make a catalog rename a cross-service code change.
- Resolution is three stages in a fixed order: active Grants (plus membership-derived edges), transitive Role expansion, then narrowing by carrier Scope and explicit denies. Additive first, cap second, denies last.
- A Principal carries `(role, scope)` pairs. A flat list of role names has already discarded the tenant scoping that prevents cross-tenant escalation.
- `hasPermission` takes no resource, by design. Ownership and tenancy require the loaded resource and are a separate, mandatory call against a Policy that can read it.
- The function returns a Decision with a reason, including `Indeterminate` when the Grant store is unreachable — fail closed and alert, rather than returning a `false` that looks like a policy outcome.
- Resolve once and cache under a key containing the privilege version. That cache's TTL is the revocation latency for a removed Role, and a version bump makes stale entries unaddressable without any message being delivered.
- `effectivePermissions` is a first-class operation because UI capability rendering needs it, and it is only possible if the engine has no side effects — which is also why Audit is an [Observer](../10-observer-pattern-for-audit-events/README.md) rather than an internal write.
- Next: [PEP/PDP/PIP/PAP Pattern](../02-pep-pdp-pip-pap-pattern/README.md) — the general decomposition this engine is one instance of, and the one that makes room for the attribute conditions RBAC cannot express.
