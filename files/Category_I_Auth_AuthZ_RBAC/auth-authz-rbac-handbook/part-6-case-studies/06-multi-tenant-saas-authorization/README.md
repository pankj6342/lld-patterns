# Multi-Tenant SaaS Authorization

> One codebase, 8,000 customers, and a tenant dimension that every Authorization Decision must include — because the one check that forgets it is a cross-tenant data breach with a 200-line diff and no error in the logs.

**Depends on:** [Authorization Models](../../part-1-foundations/04-authorization-models/README.md), [Role](../../part-2-domain-model/04-role/README.md), [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md), [Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [RBAC Engine Pattern](../../part-5-design-patterns/01-rbac-engine-pattern/README.md)
**Used by:** [Generic Authorization Engine](../12-generic-authorization-engine/README.md), [Public API Platform with API Keys](../09-public-api-platform-with-api-keys/README.md)
**Trust relationship:** all three. A SaaS platform authenticates humans from thousands of organizations (UI-to-service), propagates tenant context across its own services (service-to-service), and holds per-tenant Credentials for each customer's outbound integrations (service-to-external-service). The tenant dimension has to survive all three or it survives none.

## Core Idea

Multi-tenancy adds exactly one field to the Principal and one predicate to every Authorization Decision, and that is why it goes wrong. A single field feels like plumbing rather than security, so it gets read from wherever is convenient — a path parameter, a subdomain, a request body — and the one place it must come from is the authenticated Principal.

[Part IV, Chapter 7](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md) established the framing this chapter applies: **cross-tenant access is an authorization bug, not an infrastructure one.** No amount of separate databases fixes a missing predicate, and a correctly-predicated shared database leaks nothing. This chapter walks a real platform through it, including the two places the tenant dimension is most often lost — a resource-level check that authorizes the action but not the object, and a cache key that omits the tenant.

## Concept

### The system

A project-management SaaS: 8,000 tenant organizations on a pooled architecture (shared services, shared database, row-level isolation), with an enterprise tier of about 30 tenants on dedicated database instances. One codebase serves both, which is a hard requirement — a fork for enterprise customers is how the pooled path and the siloed path drift apart until only one of them is correct.

The authorization surface:

- Global **Role templates** — `owner`, `admin`, `member`, `guest` — defined by the platform.
- **Tenant-custom Roles** — a customer can define `contractor` with a hand-picked Permission set, or clone `member` and remove one Permission.
- **Resource-scoped Grants** — membership of a specific project, which is a relationship, not a Role ([Part I, Chapter 4](../../part-1-foundations/04-authorization-models/README.md)'s ReBAC condition kind evaluated inside the same Policy engine).
- **Cross-tenant Principals** — platform support engineers, and partner agencies that manage several client tenants.

### Where the tenant comes from, and the two sources that are not it

Three candidate sources, and only one is authoritative ([Part IV, Chapter 7](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md)):

| Source | Trustworthy? | Correct use |
|---|---|---|
| `tenant` claim on the Session/Token, established at Authentication | **Yes** | The authoritative acting tenant. Every predicate uses this |
| Subdomain (`acme.app.example.com`) or path segment (`/t/acme/...`) | No | Routing and UX. It selects *which* tenant the user is asking to act in, and must be **validated against** the authoritative claim |
| Request body, header, or query parameter | Never | Nothing. It is client-supplied input |

The subdomain row is the subtle one. It is not useless — a user who belongs to three tenants needs a way to say which one they are acting in — but it is a *request*, not an assertion. The correct handling is: the subdomain names a desired tenant, the Session's memberships are consulted, and either the acting tenant is set from the intersection or the request is rejected. A system that derives the acting tenant *from* the subdomain has made DNS an authorization input.

For a user with multiple memberships, the acting tenant is pinned into the Session at tenant-switch time, and switching rotates the session identifier — the same privilege-change rotation rule as login ([Part II, Chapter 7](../../part-2-domain-model/07-session/README.md)). The Principal therefore carries exactly one acting tenant, never a list, because a Principal carrying a list forces every downstream check to pick one and they will not all pick the same way.

### Role templates versus tenant-custom Roles

[Part II, Chapter 4](../../part-2-domain-model/04-role/README.md) covers the modelling; the operational question a real platform faces is what happens when the platform adds a Permission to a template.

The design that works:

```
roles
  id            uuid
  name          'admin'
  tenant_id     NULL  → a platform template, visible to all tenants
                'acme' → a tenant-custom Role, invisible to every other tenant
  template_id   NULL for templates#59; set when a tenant CLONED a template
  is_managed    true → the platform maintains its Permission set
                false → the tenant owns it, platform changes do not apply
```

Two policies follow from `is_managed`, and both need to be stated to customers rather than discovered by them:

- A tenant that **uses** the `admin` template gets new Permissions when the platform adds them to `admin`. That is the point of a managed template, and it means a platform release can widen 8,000 tenants' privilege simultaneously — so template edits require the blast-radius preview and approval path from [Admin RBAC Console](../05-admin-rbac-console/README.md).
- A tenant that **cloned** `admin` into a custom Role gets nothing. Their Role is frozen at the fork. The platform surfaces a drift indicator ("this Role was cloned from `admin`, which has changed 3 times since") because the alternative — silently updating a Role the customer owns — violates the ownership boundary the clone established.

Role name uniqueness is per tenant, and Role identifiers are UUIDs rather than names. A Grant referencing the Role `admin` by name is ambiguous the moment a tenant creates their own `admin`, and the failure mode is a Grant that resolves to a different Permission set than intended.

### Row-level isolation, and the connection-pool bug

Two enforcement strategies, and this platform uses both at different depths ([Part IV, Chapter 7](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md)):

**Application-level predicate.** Every query includes `AND tenant_id = :acting_tenant`, injected by the data-access layer rather than written by hand at each call site. Repository methods take the tenant from an ambient request context that is populated once, by the authentication middleware, from the verified claim — never from a parameter a caller can pass. A repository method that accepts `tenantId` as an argument will eventually be called with one that came from a request body.

**Database row-level security as a backstop.** A policy on each table restricts visibility to `tenant_id = current_setting('app.tenant_id')`, and the session variable is set at the start of every transaction. This is defence in depth against exactly one thing — a query that the application layer forgot to predicate — and it is worth having because that query will exist.

The failure mode that makes RLS dangerous if implemented casually is the pooled-connection bug:

```mermaid
sequenceDiagram
    autonumber
    participant R1 as Request A — tenant acme
    participant R2 as Request B — tenant globex
    participant POOL as Connection pool
    participant DB as Postgres

    R1->>POOL: borrow connection c7
    POOL-->>R1: c7
    R1->>DB: SET app.tenant_id = 'acme'
    R1->>DB: SELECT ... (RLS restricts to acme) ✓
    R1->>POOL: return c7 — ⚠️ session variable NOT reset
    R2->>POOL: borrow connection c7
    POOL-->>R2: c7 — still carrying app.tenant_id = 'acme'
    R2->>DB: SELECT ... (application forgot its predicate)
    Note over DB: RLS restricts to ACME. Request B, acting for globex,<br/>receives acme's rows. No error, no log line, no exception —<br/>just the wrong tenant's data in a 200 response
    DB-->>R2: acme's rows
```

The fix is mechanical and must be enforced by the framework, not by discipline: set the variable with `SET LOCAL` inside an explicit transaction so it is scoped to that transaction, or reset it on connection return, and have the pool's borrow path assert that no tenant is currently set. The general rule from [Part IV, Chapter 7](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md) — every shared surface is a tenant boundary — has connection pools as its least obvious instance and its most damaging one.

### Every shared surface is a tenant boundary

The list is longer than teams expect, and each entry has produced a real cross-tenant leak somewhere:

| Shared surface | How the tenant enters | What omitting it does |
|---|---|---|
| Cache keys | `tenant:acme:project:p-4:acl` | Tenant B reads tenant A's cached decision. The most common instance of this bug and the hardest to spot in review, because caching code looks orthogonal to authorization ([Part IV, Chapter 6](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md)) |
| Search index | Tenant as a mandatory filter *and* a partition | A query with no filter returns everything. Index-level partitioning makes the missing filter fail loudly instead of silently |
| Object storage paths | `s3://bucket/acme/attachments/...` plus a per-tenant KMS key for enterprise tenants | A path-traversal or an id-guess crosses tenants |
| Rate limiters | Key includes tenant | One tenant's traffic burst throttles everyone — availability, not confidentiality, but a tenant boundary nonetheless |
| Message topics / queues | Tenant in the message envelope, validated by the consumer against the resource it loads | An async worker processes tenant A's event against tenant B's data |
| Background jobs | Job payload carries the tenant, and the job re-derives it from the loaded resource | A nightly job iterating "all projects" with no tenant scoping generates cross-tenant emails |
| Full-text/embedding features and ML models | Per-tenant training scope, or explicit contractual pooling | A model trained across tenants can surface one tenant's content in another's suggestions |
| Exports and reports | Tenant predicate in the generating query, tenant in the file name, tenant checked again at download | The export path is frequently a separate code path that skipped the data-access layer entirely |
| Error trackers and logs | Tenant as a structured field, payloads scrubbed | Cross-tenant data exposure to whoever can read the error tracker, which is usually everyone in engineering |

### The cross-tenant Principal is unavoidable and must be explicit

Two legitimate cases exist, and both must be modelled rather than special-cased:

**Platform support.** Handled exactly as in [Admin RBAC Console](../05-admin-rbac-console/README.md): a time-bounded, reason-linked impersonation producing a Principal whose acting tenant is the *customer's*, with `act` naming the engineer. The engineer's own tenant is the platform, and that Principal never has standing access to customer tenants.

**Partner agencies.** An agency user belongs to a partner tenant and holds Grants in several client tenants. The Principal still carries exactly one acting tenant at a time, selected explicitly, with a session-identifier rotation on the switch. What must never exist is a `tenant_ids: [...]` claim consulted by an `IN` predicate — that is a Principal with ambient multi-tenant reach, and every check that forgets to narrow it becomes a cross-tenant read.

## Architecture / Flow

### All three relationships, with the tenant dimension drawn

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        U1["acme user (browser)<br/>acme.app.example.com<br/>Session: acting tenant = acme"]
        U2["globex user (mobile)<br/>Bearer Token, tenant claim = globex"]
        PART["partner agency user<br/>member of partner-x,<br/>Grants in acme + 4 others"]
        EXTDEV["tenant's own integration<br/>calling our public API with a<br/>tenant-scoped API key (case study 9)"]
    end

    subgraph EDGE["🛡️ EDGE"]
        GW["API Gateway<br/>· resolves Session/Token → Principal<br/>· validates requested tenant (subdomain/path)<br/>  AGAINST the Principal's memberships<br/>· strips X-Tenant-* and every identity header<br/>· rate limits keyed by tenant"]
    end

    subgraph INT["🏢 INTERNAL NETWORK — tenant claim required on every hop"]
        PROJ["project-service"]
        NOTIF["notification-service"]
        SEARCH["search-service"]
        INTEG["integration-service<br/>holds PER-TENANT external Credentials"]
        PDP["PDP / RBAC engine<br/>Role templates + tenant-custom Roles<br/>+ project membership relationships"]
        CACHE[("Decision cache<br/>key: tenant ‖ principal ‖ action ‖ resource<br/>— tenant FIRST, always")]
        DBP[("Pooled Postgres<br/>tenant_id column + RLS policy<br/>SET LOCAL app.tenant_id per transaction")]
        DBE[("Enterprise silos<br/>one DB per tenant — same code path,<br/>same predicates, different connection")]
        OBJ[("Object storage<br/>tenant-prefixed paths,<br/>per-tenant KMS key for enterprise")]
        BUS[("Event bus<br/>envelope carries tenant + decision_id")]
        AUD[("Audit store<br/>tenant is a mandatory field")]
    end

    subgraph EXT["🌍 THIRD-PARTY — one integration per tenant"]
        SLACK["acme's Slack workspace"]
        SLACK2["globex's Slack workspace"]
        JIRA["acme's Jira"]
    end

    U1 -->|"① Session cookie"| GW
    U2 -->|"① Bearer Token {tenant: globex}"| GW
    PART -->|"① Session, acting tenant pinned to ONE of its Grants"| GW
    EXTDEV -->|"① API key → Principal with a fixed tenant"| GW
    GW -->|"② mTLS + JWT {sub, tenant, roles, aud: project-service}"| PROJ
    PROJ -->|"② mTLS + JWT — tenant claim RE-MINTED, never dropped"| NOTIF
    PROJ -->|"② decision request incl. tenant"| PDP
    PROJ --> DBP
    PROJ --> DBE
    PROJ --> OBJ
    PROJ -->|"② publish {tenant, decision_id}"| BUS
    BUS --> SEARCH
    BUS --> INTEG
    PDP --> CACHE
    PDP --> DBP
    INTEG -->|"③ acme's OAuth Token — fetched by tenant id<br/>from the secret manager"| SLACK
    INTEG -->|"③ globex's OAuth Token"| SLACK2
    INTEG -->|"③ acme's Jira Credential"| JIRA
    PROJ -.-> AUD
    PDP -.-> AUD
    INTEG -.->|"outbound call tagged with tenant"| AUD
```

Three decisions worth stating:

**The enterprise silos use the same code path.** Tenant resolution picks a connection; it does not pick a different query builder. Isolation models change the blast radius of a bug, not the requirement to write the predicate ([Part IV, Chapter 7](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md)). A siloed tenant with an unpredicated query is safe by accident, and the moment that code runs against the pooled database it is a breach.

**`integration-service` selects the external Credential by tenant id and holds no default.** There is no "the Slack token" — there are 8,000 of them. A lookup that falls back to a platform-level Credential when a tenant's is missing is a cross-tenant posting primitive, so the lookup fails closed instead.

**The tenant claim is re-minted, not dropped, at every internal hop.** Token exchange narrows `aud` and `scope` ([Part IV, Chapter 1](../../part-4-distributed-systems/01-token-propagation-across-services/README.md)) and preserves `tenant` verbatim. A downstream service that receives no tenant claim must reject the call rather than infer one from the resource, because inferring it is exactly the check that is missing.

### One request, tenant enforced at four depths

```mermaid
sequenceDiagram
    autonumber
    participant BR as acme user (browser)
    participant GW as Gateway
    participant PROJ as project-service
    participant PDP as PDP
    participant CACHE as Decision cache
    participant DB as Postgres (pooled, RLS)
    participant AUD as Audit store

    Note over BR,GW: ══ boundary ① ══ acme.app.example.com
    BR->>GW: POST /t/acme/projects/p-4471/members {email, role: member}<br/>Cookie: __Host-sid
    GW->>GW: resolve Session → Principal {sub: u-31, acting_tenant: acme,<br/>roles [admin@acme], memberships [acme, partner-x]}
    Note over GW: depth 1 — the path segment "acme" is a REQUEST.<br/>It is validated against memberships#59; mismatch → 403,<br/>never "switch the acting tenant to match the path"
    GW->>GW: strip X-Tenant-Id and every inbound identity header
    Note over GW,PROJ: ══ boundary ② internal ══ mTLS + JWT
    GW->>PROJ: POST /projects/p-4471/members<br/>Bearer {sub: u-31, tenant: acme, roles, aud: project-service}
    PROJ->>PROJ: verify JWT · tenant claim present? if absent → 400, never inferred
    PROJ->>PDP: decide {principal, action: project:add_member,<br/>resource: p-4471, tenant: acme}
    PDP->>CACHE: GET acme|u-31|project:add_member|p-4471
    CACHE-->>PDP: miss
    PDP->>DB: resolve Grants for u-31 in tenant acme →<br/>Role admin@acme (tenant-custom clone of the admin template)<br/>+ project membership for p-4471
    Note over PDP: depth 2 — capability: does the resolved Permission set<br/>contain project:add_member? ✓
    PDP-->>PROJ: permit {rule: admin_clone_v3, ttl: 30s}
    PDP->>CACHE: SET acme|u-31|... (tenant is the FIRST key component)
    PROJ->>DB: BEGIN · SET LOCAL app.tenant_id = 'acme'
    PROJ->>DB: SELECT * FROM projects WHERE id = 'p-4471' AND tenant_id = 'acme'
    Note over DB: depth 3 — application predicate.<br/>depth 4 — RLS policy would also restrict this row.<br/>Both present#59; either alone is one bug away from a leak
    DB-->>PROJ: project row (or empty)
    Note over PROJ: empty → 404, not 403. A 403 confirms the resource EXISTS<br/>in another tenant, which is itself a cross-tenant disclosure
    PROJ->>DB: INSERT project_members ... · COMMIT (SET LOCAL scope ends)
    PROJ->>AUD: authz.permit {tenant: acme, sub: u-31,<br/>project:add_member, p-4471, rule: admin_clone_v3}
    PROJ-->>GW: 201
    GW-->>BR: 201
```

Four depths, and the reason none of them is redundant: depth 1 stops a user asking for a tenant they do not belong to, depth 2 stops a member of the right tenant doing something their Role does not permit, depth 3 stops a resource identifier from another tenant, and depth 4 catches the query that forgot depth 3. Removing any one of them leaves a class of request unprotected; removing depth 3 leaves the class this chapter is named after.

### The cross-tenant IDOR, drawn

```mermaid
sequenceDiagram
    autonumber
    participant ATK as attacker — legitimate globex admin
    participant GW as Gateway
    participant PROJ as project-service
    participant PDP as PDP
    participant DB as Postgres

    Note over ATK,GW: ══ boundary ① ══ authenticated, authorized, and stealing data
    ATK->>GW: GET /projects/p-4471<br/>(p-4471 belongs to ACME — id learned from a shared link)
    GW->>PROJ: Bearer {sub: g-9, tenant: globex, roles [admin@globex]}

    rect rgb(255, 235, 235)
    Note over PROJ,DB: ❌ THE NAIVE PATH
    PROJ->>PDP: decide {principal, action: project:read} — resource-TYPE only
    PDP-->>PROJ: permit — g-9 is an admin and admins may read projects
    PROJ->>DB: SELECT * FROM projects WHERE id = 'p-4471'
    DB-->>PROJ: acme's project row
    PROJ-->>ATK: 200 — acme's data, to a globex Principal,<br/>logged as a permitted request. No error anywhere
    end

    rect rgb(235, 255, 235)
    Note over PROJ,DB: ✅ THE CORRECT PATH
    PROJ->>DB: BEGIN · SET LOCAL app.tenant_id = 'globex'
    PROJ->>DB: SELECT * FROM projects WHERE id = 'p-4471' AND tenant_id = 'globex'
    DB-->>PROJ: 0 rows
    PROJ-->>ATK: 404 — indistinguishable from a nonexistent id
    PROJ->>PDP: (the resource-level decision is never reached —<br/>there is no resource in this tenant to decide about)
    Note over PROJ: and if the load were unpredicated, the post-load assert<br/>project.tenant_id == principal.tenant would fail closed
    end
```

The naive path is dangerous precisely because **every component behaves correctly in isolation**. The Principal is genuinely authenticated. The Role genuinely includes `project:read`. The PDP genuinely returned permit for the question it was asked. The bug is that the question omitted the object, and a Permission is an (action, resource-type) pair that says nothing about *which* instance ([Part II, Chapter 5](../../part-2-domain-model/05-permission/README.md)).

This is also why 404 rather than 403 is the correct response. A 403 tells the attacker the identifier is real, which turns an enumeration attempt into a confirmed inventory of another tenant's resources.

## Code

```java
// ❌ WRONG — three separate defects, and the code reads as careful.
@GetMapping("/projects/{id}")
Project get(@PathVariable String id,
            @RequestHeader("X-Tenant-Id") String tenantId) {     // 1. client-supplied tenant
    authz.require(principal, "project:read");                    // 2. action only, no object
    return projectRepo.findById(id).orElseThrow();               // 3. no tenant predicate
}

// ✅ RIGHT — tenant from the verified claim, predicate in the query,
// post-load assertion as a backstop, 404 on absence.
@GetMapping("/projects/{id}")
Project get(@PathVariable String id) {
    TenantId tenant = principal.actingTenant();                  // from the JWT claim only
    Project p = projectRepo.findByIdInTenant(id, tenant)         // predicate, not filter-after
            .orElseThrow(() -> new NotFoundException(id));       // 404, never 403
    assert p.tenantId().equals(tenant);                          // backstop if the repo changes
    authz.require(principal, "project:read", p);                 // decision includes the OBJECT
    return p;
}
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| Tenant read from a header, body, or path without validation | It is right there in the request | Cross-tenant access by editing one field. The most direct version of the bug |
| Acting tenant *derived* from the subdomain | Subdomains feel infrastructural | DNS becomes an authorization input, and a wildcard certificate becomes a security control |
| Permission checked without the resource instance | The Permission name mentions the resource type | Cross-tenant IDOR. Every component looks correct in isolation |
| `403` returned for a resource in another tenant | It is technically the accurate status | Confirms the identifier exists, converting enumeration into an inventory |
| Repository methods taking `tenantId` as a parameter | It looks explicit and testable | One call site eventually passes a request-supplied value. The tenant belongs in an ambient context set by the authentication middleware |
| Cache key without the tenant | Caching code feels orthogonal to authorization | Tenant B served tenant A's cached decision or data. Silent, intermittent, and extremely hard to reproduce |
| `SET app.tenant_id` without `LOCAL`, on a pooled connection | RLS examples show it that way | The next request on that connection inherits the previous tenant's visibility |
| RLS as the only control | It is enforced by the database, so it must be enough | One `SECURITY DEFINER` function, one superuser-owned migration path, or one connection-pool slip and it is bypassed. RLS is the backstop, not the control |
| Application predicate as the only control | The DAL always adds it | Until the export job, the admin script, or the analytics query does not use the DAL |
| `tenant_ids: [...]` claim with an `IN` predicate for partner users | It avoids a tenant switcher | A Principal with ambient multi-tenant reach, and every unnarrowed check becomes a cross-tenant read |
| Tenant-custom Roles keyed by name | Names are readable | A Grant to `admin` becomes ambiguous the moment a tenant defines their own `admin` |
| Managed template updates applied to cloned Roles | It feels like keeping customers current | Silently widening privilege in a Role the customer owns |
| Template edits with no blast-radius gate | It is one checkbox | A privilege change across 8,000 tenants in one deploy |
| Enterprise silos on a forked code path | "They are isolated anyway" | Two implementations, one of which is safe only by accident, and they will be merged eventually |
| One external Credential per integration type with a tenant fallback | Simplifies the missing-credential case | A cross-tenant posting primitive: tenant A's events delivered with tenant B's Credential |
| Async workers trusting the tenant in the message | It was put there by our own service | A worker must re-derive tenant from the resource it loads and reject a mismatch. Envelope tenant is a routing hint |
| Tenant absent from Audit events | The `sub` implies it | Incident scope becomes unanswerable: "which tenants were affected" has no query |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Isolation model | Pooled with row-level predicates / silo per tenant / bridge (schema per tenant) | Pooled by default, silos for the enterprise tier — with **one** code path. Silos reduce blast radius, not the obligation to predicate |
| Tenant source | Subdomain / path / header / authenticated claim | Authenticated claim, with subdomain and path validated against it. Everything else is client input |
| Multi-tenant users | `tenant_ids` list on the Principal / one pinned acting tenant with explicit switching | One acting tenant, pinned, session identifier rotated on switch. A list forces every check to narrow, and one will not |
| Enforcement depth | App predicate / DB RLS / both | Both, and the app predicate is the control. RLS catches the query that skipped the DAL, which is a category that always exists |
| Session variable scoping | Session-level `SET` / `SET LOCAL` in a transaction | `SET LOCAL`, plus a pool assertion on borrow. Session-level `SET` on a pooled connection is the classic leak |
| Custom Roles | Templates only / per-tenant custom Roles / both | Both. Templates cover 95% of tenants and keep the catalog reviewable; custom Roles prevent the enterprise-tier fork |
| Template propagation | Push template changes into clones / freeze clones with a drift indicator | Freeze with drift indicator. A clone transferred ownership, and silently widening it violates that |
| Role identity | Name-keyed / UUID-keyed with per-tenant name uniqueness | UUID. Names collide across tenants by design |
| Response on cross-tenant id | 403 / 404 | 404. 403 is an existence oracle |
| Decision cache | Global key / tenant-first key / no cache | Tenant-first key, short TTL, invalidated by `grant_version` ([Part IV, Chapter 6](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md)) |
| Per-tenant external Credentials | One platform Credential / per-tenant with fallback / per-tenant, fail closed | Per-tenant, fail closed. A fallback is a cross-tenant action primitive |
| Async tenant handling | Trust the envelope / re-derive from the loaded resource | Re-derive and assert. The envelope is a routing hint |
| Noisy-neighbour limits | Global rate limits / per-tenant quotas | Per-tenant. Availability is a tenant boundary too, even though it is not a confidentiality one |

## Interview Angle

- "How do you prevent cross-tenant data access?" is answered weakly with "separate databases per tenant." The strong answer states that cross-tenant access is an authorization bug, that the tenant comes from the authenticated claim, and that the predicate belongs in the data-access layer with RLS as a backstop.
- The IDOR walkthrough is the highest-value thing to be able to narrate: a legitimately authenticated admin of tenant B requests tenant A's resource id, the capability check passes because it never saw the object, and the load has no tenant predicate. Every component is individually correct.
- Expect "403 or 404?" 404, because 403 confirms existence. Candidates who have not thought about existence oracles usually pick 403 for accuracy.
- "Where does the tenant come from for a user in three organizations?" tests whether a `tenant_ids` list gets proposed. One pinned acting tenant with an explicit switch, and rotation on switch, is the answer.
- Cache keys are the follow-up interviewers use to separate depth from recall. If the tenant is not the first component of the key, the caching layer is a cross-tenant channel.
- Volunteering the connection-pool RLS bug — `SET` versus `SET LOCAL` — reads as having debugged a real leak, because that is generally the only way people learn it.

## Key Takeaways

- Cross-tenant access is an authorization defect. Isolation models change the blast radius of a mistake; they never remove the obligation to write the predicate.
- The acting tenant comes from the authenticated Principal. A subdomain or path segment is a *request* for a tenant, validated against memberships; a header or body field is untrusted input.
- A Principal carries exactly one acting tenant, pinned at switch time with a session identifier rotation. A list of tenant ids pushes narrowing onto every downstream check.
- Enforcement runs at four depths: requested-tenant validation at the edge, capability at the PDP, tenant predicate in the query, and RLS as the backstop for the query that skipped the data-access layer.
- The cross-tenant IDOR happens because the capability check never sees the object. A Permission is an (action, resource-type) pair, so the resource-level decision must receive the loaded instance — and absence must answer 404, not 403.
- Every shared surface is a tenant boundary: caches, search indexes, storage paths, rate limiters, queues, background jobs, exports, error trackers, and connection pools. The cache key and the pooled `SET app.tenant_id` are the two that leak silently.
- Role templates are managed by the platform and propagate on edit — which makes a template edit an 8,000-tenant privilege change requiring the console's approval path. Cloned Roles are owned by the tenant and freeze at the fork.
- Per-tenant external Credentials are selected by tenant id and fail closed. A platform-level fallback is a cross-tenant action primitive.
- Tenant is a mandatory field on every Audit event, because "which tenants were affected" is the first question of every incident.
- Next: [CI/CD Pipeline Service Accounts](../07-cicd-pipeline-service-accounts/README.md) — no human at all, and the industry's most common long-lived-credential anti-pattern.
