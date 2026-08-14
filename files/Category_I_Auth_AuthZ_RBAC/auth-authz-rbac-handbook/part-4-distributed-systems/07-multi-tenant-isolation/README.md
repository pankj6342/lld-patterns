# Multi-Tenant Isolation

> Cross-tenant data leakage is an authorization failure, not a data-layer bug. It happens when a request's tenant is inferred instead of asserted, or when a predicate that should have been structural was left to a developer to remember.

**Depends on:** [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Policy](../../part-2-domain-model/06-policy/README.md), [Principal](../../part-2-domain-model/02-principal/README.md), [Token Propagation Across Services](../01-token-propagation-across-services/README.md), [Distributed Authorization Caching](../06-distributed-authorization-caching/README.md), [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md)
**Used by:** [Consistency of Permission Changes](../09-consistency-of-permission-changes/README.md), [Part VI — Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md), [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [Part VI — Public API Platform with API Keys](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
**Trust relationship:** all three, and the service-to-service one is where isolation is most often lost. A browser request arrives with one tenant context; by the eighth internal hop that context has been re-derived, defaulted, or read from a request parameter, and the shared platform is now serving the wrong customer's data with a valid signature on the request.

## Core Idea

In a multi-tenant platform, `tenant` is not an attribute of the data. It is a **mandatory claim on every [Principal](../../part-2-domain-model/02-principal/README.md) and a mandatory term in every [Policy](../../part-2-domain-model/06-policy/README.md) evaluation** — structurally equivalent to the subject itself. A decision computed without it is not a weaker decision; it is a decision about the wrong question.

Two consequences drive the chapter. First, the tenant a request acts in is **asserted by a verified claim, never inferred** from a subdomain, a path segment, a header, or a body field — each of those is caller-supplied input, and treating one as authoritative is the mass-assignment defect from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) applied to the highest-value field in the system. Second, the tenant predicate must be enforced **structurally**, so that omitting it fails closed rather than returning everything — because [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)'s conclusion holds here with unusual force: review does not scale to the nineteenth query, and on a list endpoint the nineteenth is the one that returns every customer's rows at API speed.

## Concept

### Why this is an authorization bug

A missing tenant check is routinely triaged as a data-access defect: "the query forgot a `WHERE` clause." That classification is wrong and it produces the wrong fixes.

The [Policy](../../part-2-domain-model/06-policy/README.md) being evaluated is *"may this Principal read this invoice."* Tenancy is one of the conditions in that Policy, exactly like ownership and amount. A query without the tenant predicate has not made a database mistake — it has **evaluated an incomplete Policy and acted on the result**. The consequences of classifying it correctly:

- It belongs in the [Audit](../../part-2-domain-model/11-audit-log/README.md) record as `Deny(reason: tenant_mismatch)`, with a deciding rule, not as a query log line.
- It is fixed with the same mechanisms as any other authorization defect: deny-by-default, structural enforcement, and a decision function rather than an inline `if`.
- It is tested the way authorization is tested — with denial cases, per [Policy](../../part-2-domain-model/06-policy/README.md)'s test-suite requirement — rather than with a happy-path integration test that passes for a single-tenant fixture.
- Its blast radius is stated the way authorization blast radius is stated: one missed predicate on a list endpoint exposes every tenant, which is categorically worse than one user's IDOR.

The related framing worth keeping: cross-tenant access is **horizontal escalation** at organizational scale. The Role check passes, the resource belongs to a different customer, and no amount of Role modelling catches it because Roles do not encode which customer's data this row is.

### Three candidate sources for "which tenant," and only one is authoritative

| Source | Trustworthy? | Correct use |
|---|---|---|
| **`tenant` claim on the verified Token or resolved Session** | **Yes** — it was minted by the issuer after authentication | The authoritative acting tenant. Every decision reads this |
| Subdomain / host header (`acme.app.example`) | No — caller-controlled | A *routing* and UX signal. Must be **compared against** the claim, and a mismatch is a hard 403, not a redirect |
| Path segment or query parameter (`/tenants/globex/invoices`) | No | Same: compared against the claim, never substituted for it |
| Request body field (`{"tenant_id": "globex"}`) | No | Should not exist. If it does, it is validated against the claim and otherwise ignored |
| A downstream service's own inference (default tenant, first tenant, config) | No — and this is the internal version of the bug | Never. The tenant arrives in the propagated Token or the request is refused |

The rule that makes this operational: **caller-supplied tenant values are permitted as *assertions to be checked*, never as *inputs to be used*.** A request for `/tenants/globex/invoices` from a Principal whose claim says `acme` is denied with `tenant_mismatch` — it is not silently rewritten to `acme`, because silently rewriting hides an attack in progress and hides a client bug.

### Propagating the acting tenant across services

This is where a correct edge becomes an incorrect eighth hop, and it is a direct application of [Chapter 1](../01-token-propagation-across-services/README.md).

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (acme user)
    participant GW as Edge gateway
    participant STS as Token exchange
    participant A as orders-service
    participant B as reporting-service<br/>(broad DB credential — a trusted subsystem)
    participant DB as Shared data store

    Note over BR,GW: ── 🌐 PUBLIC INTERNET → 🛡️ EDGE ──
    BR->>GW: GET https://acme.app.example/reports?tenant=globex<br/>Cookie: __Host-sid
    Note over GW: resolve Session → Principal {sub: u_5512, tenant: acme, roles: [viewer]}<br/>host says acme ✓ matches claim · query says globex ✗ — CHECKED, not used
    GW->>STS: exchange → aud: orders-api, tenant claim carried, NOT re-derived
    Note over GW,A: ── 🏢 INTERNAL NETWORK — boundary ② ──
    GW->>A: mTLS + Bearer {sub: u_5512, tenant: acme, aud: orders-api}
    A->>STS: exchange → aud: reporting-api (tenant claim preserved verbatim)
    A->>B: mTLS + Bearer {sub: u_5512, tenant: acme, aud: reporting-api}

    rect rgb(255, 235, 235)
        Note over B,DB: ❌ the failure — B trusts a request PARAMETER over the claim
        B->>DB: SELECT ... WHERE tenant = 'globex'   (from the query string)
        DB-->>B: every globex invoice
        Note over B: authenticated the caller ✓ · authorized the peer ✓ ·<br/>never compared the requested tenant to principal.tenant ✗<br/>This is the confused deputy from Part III ch.3, tenant-flavoured.
    end
    rect rgb(235, 245, 235)
        Note over B,DB: ✅ the correct path
        Note over B: decide(principal, report:read, {tenant: requested})<br/>requested ≠ principal.tenant → Deny(tenant_mismatch)
        B->>DB: no query is issued at all
        B-->>A: 403 + audited denial with the deciding rule
    end
```

Three propagation rules follow:

**The tenant claim is carried verbatim through every exchange.** It is not re-derived, not defaulted, and not narrowed — narrowing a tenant makes no sense, and *widening* it is the escalation. An exchange that drops the claim must fail, not issue a tenant-less Token.

**A Token with no tenant claim is rejected by any service in a multi-tenant platform.** Absent is not "all tenants" and not "the default tenant." Making absence a hard failure at verification time is what stops a mis-minted Token from becoming a cross-tenant credential. The narrow exception is a genuinely tenant-less workload Principal — a platform-level job — which carries an explicit marker rather than an empty field.

**Peer authorization is not tenant authorization.** `orders-service` being permitted to call `reporting-service` says nothing about which tenant's report may be produced. The mesh check from [Chapter 2](../02-mtls-and-service-identity/README.md) and the tenant check are different decisions at different layers.

### Two enforcement strategies

Once the acting tenant is known and trustworthy, it has to be applied to every read and write. There are two places to do that, and they are not equivalent.

```mermaid
flowchart TB
    subgraph APP["① APPLICATION-LEVEL FILTERING"]
        A1["Every query includes the predicate:<br/>WHERE tenant_id = :actingTenant"]
        A2["✅ Portable across stores, works for search indexes,<br/>object storage prefixes, and caches — everything,<br/>not just the relational database<br/>✅ The tenant is visible in the code being reviewed"]
        A3["❌ Omission is SILENT and returns MORE data.<br/>The failure mode is 'works, returns everything.'<br/>❌ Correctness depends on every call site, forever,<br/>including the one added under deadline pressure"]
        A1 --> A2 --> A3
    end
    subgraph RLS["② ROW-LEVEL SECURITY — the database enforces it"]
        R1["Policy on the table:<br/>USING (tenant_id = current_setting('app.tenant'))<br/>The connection carries the tenant#59; the query cannot escape it."]
        R2["✅ Omission fails CLOSED — a query with no tenant<br/>context returns zero rows or errors<br/>✅ Applies to every query, including ad-hoc ones,<br/>migrations, and the report someone ran by hand"]
        R3["❌ Only covers the relational store — not the search index,<br/>the object store, the cache, or the queue<br/>❌ Requires the session variable to be set correctly on<br/>EVERY borrowed connection — see the pooling bug below<br/>❌ Superuser and table-owner roles may bypass it,<br/>so the application's DB role must not be one"]
        R1 --> R2 --> R3
    end
    POS["Position: BOTH, and the ordering matters.<br/>Row-level security is the structural floor because its failure mode<br/>is 'returns nothing' rather than 'returns everything.'<br/>Application-level scoping is still required because half the<br/>tenant-bearing surfaces are not the relational database.<br/>A scoped data-access layer that will not compile without a tenant<br/>context is the application-side equivalent of failing closed."]
    APP --> POS
    RLS --> POS
```

The asymmetry in failure modes is the whole argument. An application-level predicate that is omitted returns *more* rows — a silent, catastrophic, test-passing failure. A row-level policy with no tenant context returns *no* rows — a loud, immediate, obviously-broken failure that surfaces in the first local test. [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)'s asymmetry principle, applied to a query.

### The pooled-connection bug

Row-level security with a session variable has one specific distributed failure that deserves naming, because it produces intermittent cross-tenant reads that are nearly impossible to reproduce.

```mermaid
sequenceDiagram
    autonumber
    participant R1 as Request A (tenant acme)
    participant P as Connection pool
    participant C as Connection #7
    participant R2 as Request B (tenant globex)

    Note over R1,C: ── 🏢 one service process, one shared pool ──
    R1->>P: borrow
    P-->>R1: connection #7
    R1->>C: SET app.tenant = 'acme'
    R1->>C: SELECT ... (RLS applies acme) ✓
    R1->>P: return connection #7 — WITHOUT resetting app.tenant

    rect rgb(255, 235, 235)
        R2->>P: borrow
        P-->>R2: connection #7 — still carrying app.tenant = 'acme'
        R2->>C: SELECT ... (developer relied on RLS, set nothing)
        C-->>R2: 🚨 ACME's rows, returned to a GLOBEX request.<br/>Intermittent, pool-order dependent, and invisible<br/>in a single-tenant test.
    end

    Note over P,C: The three fixes, and all three are worth having
    Note over C: ① set the tenant INSIDE the transaction (SET LOCAL),<br/>so it is scoped to the transaction rather than the session
    Note over P: ② reset connection state on return to the pool
    Note over C: ③ make the setting mandatory — a request-scoped<br/>data-access wrapper that sets it on acquire and FAILS<br/>if a query is attempted before it was set
```

The generalizable lesson: **any tenant context stored on a reusable resource — a connection, a thread-local, a coroutine context, a gRPC channel, a cached client object — leaks across tenants when that resource is reused without being reset.** Transaction-scoped settings and explicit acquire-time wiring are the two mechanisms that make it structurally impossible rather than merely unlikely.

### Every shared surface is a tenant boundary

Isolation is usually designed for the primary database and forgotten everywhere else. The full surface, in a shared-infrastructure ("pool") deployment:

| Shared surface | The leak | Enforcement |
|---|---|---|
| Relational store | Missing predicate | Row-level security + scoped data-access layer |
| **Authorization cache** | Key without tenant serves one tenant's resolved privilege to another | `{tenant}:{subject}:{pv}` keys, components stamped in the value ([Chapter 6](../06-distributed-authorization-caching/README.md)) |
| Search index | One index for all tenants, a filter that can be omitted | Tenant as a mandatory filter applied by a wrapper, or per-tenant indices |
| Object storage | A path built from a caller-supplied identifier | Tenant prefix derived from the claim, plus per-tenant credentials or a bucket policy where volume allows |
| Message queues | A consumer processing every tenant's messages with one broad credential | Tenant in the envelope, re-resolved and re-decided at consumption ([Chapter 1](../01-token-propagation-across-services/README.md)) |
| **Background jobs** | A nightly job that iterates all tenants holds an implicit cross-tenant capability | Per-tenant execution with a per-tenant workload Principal, so the job's blast radius is one tenant per run |
| Logs, traces, metrics | Tenant A's identifiers in a trace another tenant's support engineer can read | Tenant as a label with access control on the observability tier itself |
| Identifiers | Sequential IDs make cross-tenant enumeration trivial once a check is missing | Non-sequential identifiers as defense in depth — never as the control |
| Rate limits and quotas | A noisy tenant degrades others | Per-tenant limits. Availability isolation, not authorization, but it belongs in the same design review |
| Federated login | Reading tenant from a claim inside a validly-signed assertion | `iss` pins the tenant, per [Part III, Chapter 6](../../part-3-architecture/06-sso-and-federation/README.md) |

The two rows in bold are the ones that surprise teams, because both look like infrastructure rather than authorization. A cache key missing its tenant component is a cross-tenant authorization failure with a hit-rate metric attached; a background job that loops over all tenants is a standing cross-tenant privilege that no access review will list, because it is not a [Grant](../../part-2-domain-model/10-grant-and-delegation/README.md) held by anyone.

### The cross-tenant Principal, which is unavoidable and must be explicit

Some Principals legitimately act across tenants: platform administrators, support engineers, billing reconciliation jobs, the tenant-provisioning service. Pretending otherwise produces the worst outcome — an undeclared bypass, usually a service account with tenant checks disabled.

The correct model treats "acting in tenant X" as a **distinct, narrow, recorded** state rather than an ambient capability:

- **The right to cross tenants is itself a [Grant](../../part-2-domain-model/10-grant-and-delegation/README.md)**, scoped to a tenant set or a customer segment, never global — the `may_act` rule from [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md).
- **The acting tenant is selected explicitly and appears as a claim.** A support Principal's Token carries `tenant: globex` plus an `act` marker identifying the platform Identity, so every downstream decision and every Audit record names both. There is no "tenant-less admin" mode in which checks are skipped.
- **It is time-boxed and step-up gated**, in minutes, like any elevation.
- **It is read-only by default.** Writing into a customer's tenant is a separate, higher-approval Grant.
- **Every decision made under it is audited with the acting tenant**, so "which customers' data did this engineer touch last Tuesday" is a query rather than an investigation.

The structural benefit is that the enforcement code has no special case: the decision still compares `resource.tenant` to `principal.tenant`, and the cross-tenant capability worked by *changing the claim through an audited path* rather than by disabling the check.

### Isolation models change the blast radius, not the requirement

| Model | Data placement | What isolation relies on | Where it still fails |
|---|---|---|---|
| **Silo** — one database (or account, or cluster) per tenant | Physically separate | Connection routing plus infrastructure boundaries | Routing to the wrong tenant's store, shared caches, shared search, and any service that holds credentials for all stores |
| **Pool** — shared schema, `tenant_id` column | Shared | The authorization check and the tenant predicate on every access | Everything in the table above. Highest leak surface, lowest cost per tenant |
| **Bridge** — shared infrastructure, separate schemas or partitions | Shared infrastructure, separated namespaces | Schema/partition selection plus predicates | Selection derived from caller input rather than the claim |

The point of the table is that **no model removes the authorization requirement.** Silo deployments feel safe and fail in a specific way: the service that must reach every tenant's store — a migration runner, a billing aggregator, the provisioning service — becomes a component holding credentials for all of them, which is a larger blast radius than any single pooled query. Per-tenant encryption keys are worth adding in silo and bridge models for defense in depth, and they are not a substitute for the check either, because a service that can decrypt is a service that can leak.

## Architecture / Flow

### Where the tenant must appear

```mermaid
flowchart TB
    subgraph EDGE["🛡️ EDGE — where the acting tenant is ESTABLISHED"]
        E1["Session / Token resolution → Principal.tenant<br/>(from the issuer, after authentication)"]
        E2["Host and path tenant hints COMPARED to the claim.<br/>Mismatch → 403 tenant_mismatch, never a silent rewrite."]
        E3["Inbound X-Tenant headers STRIPPED"]
    end
    subgraph PROP["🏢 INTERNAL — where it must SURVIVE, unchanged"]
        P1["Every exchanged Token carries tenant verbatim.<br/>An exchange that would drop it FAILS."]
        P2["Every verifier REJECTS a Token with no tenant claim.<br/>Absent ≠ all tenants ≠ default tenant."]
        P3["Async envelopes carry tenant#59; consumers<br/>re-resolve and re-decide (ch.1)"]
    end
    subgraph DEC["🏢 Where it must be a TERM IN THE DECISION"]
        D1["Capability check: does the Principal hold this<br/>Permission IN this tenant?<br/>(Grants are tenant-scoped — Part II ch.10)"]
        D2["Resource check after load:<br/>resource.tenant == principal.tenant,<br/>as a Policy condition with a reason code"]
        D3["Batch operations: PER ITEM, because one<br/>capability check plus a loop is a bulk<br/>cross-tenant write"]
    end
    subgraph STORE["🏢 Where it must be STRUCTURAL"]
        S1["Row-level security: no tenant context → zero rows"]
        S2["Data-access layer that will not compile / will not run<br/>without a tenant context"]
        S3["Cache keys: {tenant}:{subject}:{pv}"]
        S4["Search filters, object prefixes, queue envelopes,<br/>observability labels"]
    end
    EDGE --> PROP --> DEC --> STORE
    MISS["Any ONE of these omitted is a cross-tenant path.<br/>The two that are omitted most often are P2 — treating an<br/>absent claim as permissive — and S3 — a cache key that<br/>looks like an infrastructure detail and is an authorization surface."]
    STORE -.-> MISS
```

### A support engineer acting in a customer tenant

```mermaid
sequenceDiagram
    autonumber
    participant SE as Support engineer (browser)
    participant EL as Elevation service
    participant GS as Grant store
    participant AS as Auth service
    participant SVC as Business service
    participant DB as Data store (RLS)
    participant AUD as Audit store

    Note over SE,EL: ── 🌐 internal admin surface ──
    Note over SE: baseline Principal {sub: u_2201, tenant: platform, roles: [support]}
    SE->>EL: act in tenant globex, 15 min, reason "ticket 4412"
    EL->>GS: may_act Grant covering (u_2201 → segment EMEA)?
    GS-->>EL: yes — segment-scoped, read-only, not global
    EL->>SE: step-up challenge (phishing-resistant factor)
    SE-->>EL: WebAuthn assertion
    EL->>GS: INSERT delegation Grant {actor: u_2201, tenant: globex,<br/>write: false, expires_at: now+15m, approved_by, reason}
    Note over GS,AUD: Grant write and Audit record — one transaction
    EL->>AS: mint Principal {sub: u_2201, tenant: globex,<br/>act: platform:support, amr: [webauthn], exp 15m}
    Note over AS: the CLAIM changed through an audited path.<br/>No check is disabled anywhere downstream.

    Note over SE,SVC: ── 🏢 INTERNAL NETWORK ──
    SE->>SVC: GET /invoices/9f2 (Bearer, tenant: globex, act present)
    SVC->>DB: SET LOCAL app.tenant = 'globex' (from the CLAIM), then SELECT
    DB-->>SVC: {tenant: globex, ...}
    Note over SVC: decide: resource.tenant == principal.tenant ✓<br/>· acting-as → read-only rule applies
    SVC->>AUD: permit · actor u_2201 · acting tenant globex · grant id · reason
    SVC-->>SE: 200
    SE->>SVC: POST /invoices/9f2/refund
    SVC->>AUD: DENY · reason impersonation_read_only · actor · acting tenant
    SVC-->>SE: 403
    Note over GS: at +15 min the Grant expires with no human action —<br/>and "which customers did u_2201 access" is one Audit query.
```

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Source of the acting tenant | Subdomain / path / body / verified claim | Verified claim only. Other sources are compared against it, and a mismatch is a 403 rather than a silent rewrite that hides both attacks and client bugs. |
| Absent tenant claim | Treat as all tenants / default tenant / reject | Reject. Permissive interpretation of an absent claim turns a mis-minted Token into a cross-tenant credential. |
| Enforcement placement | Application predicates / row-level security / both | Both, with RLS as the structural floor because its failure mode is "returns nothing" rather than "returns everything." |
| Tenant context on pooled resources | Session-scoped setting / transaction-scoped plus reset on return | Transaction-scoped, with pool reset and an acquire-time wrapper that fails if a query runs before the tenant is set. Session-scoped settings leak on connection reuse. |
| Classification of a cross-tenant leak | Data-access bug / authorization failure | Authorization failure. The classification determines whether it is fixed by review or structurally, and whether it is tested with denial cases. |
| Cache keys | Subject-only / tenant-qualified with stamped components | Tenant-qualified, from one key-building function, with components stamped into the value so a mismatch is a loud error. |
| Cross-tenant Principals | An admin mode that skips tenant checks / an explicit acting-tenant claim obtained through a Grant | Explicit claim. It keeps the enforcement code special-case-free and makes "which customers did this engineer touch" a query. |
| Scope of a cross-tenant Grant | Global support capability / tenant-set or segment scoped | Scoped, time-boxed, step-up gated, read-only by default. A global capability held by hundreds of agents is unreviewable. |
| Background jobs | One job iterating all tenants / per-tenant execution with a per-tenant Principal | Per-tenant. A cross-tenant loop is a standing privilege that appears in no access review because nobody holds it. |
| Identifiers | Sequential / non-sequential | Non-sequential as defense in depth, never as the control. Enumeration resistance does not substitute for a check. |
| Isolation model | Silo / pool / bridge | Chosen on cost, compliance, and blast-radius appetite — and none of them removes the check. Silo's specific failure is the component that must reach every tenant's store. |
| Per-tenant encryption keys | The isolation mechanism / defense in depth | Defense in depth. A service that can decrypt can leak, so the authorization check remains the control. |
| Tenant in observability | Free-form in logs and traces | A controlled label, with access control on the observability tier — otherwise support tooling becomes a cross-tenant read path. |

## Interview Angle

- The reframing that scores immediately: cross-tenant leakage is an authorization failure, not a data bug, because tenancy is a condition in the Policy being evaluated. That classification is what makes the fix structural instead of a code review note.
- Expect "how do you prevent cross-tenant access?" A complete answer covers all four layers — the tenant is established from a verified claim at the edge, propagated verbatim in every exchanged Token, a term in every decision, and enforced structurally at the store.
- The strongest single detail available: an absent tenant claim must be rejected rather than treated as "all tenants." Most designs never state what absence means, and permissive is the default that ships.
- Row-level security versus application filtering is best argued on failure modes: a missing predicate returns *more* data silently, while a missing RLS context returns *nothing* loudly. Then note that RLS covers only the relational store, so both are needed.
- The pooled-connection session-variable bug is a high-signal specific: `SET app.tenant` on a returned connection leaks to the next borrower, producing intermittent, unreproducible cross-tenant reads. Transaction-scoped settings plus pool reset is the fix.
- Volunteering that the authorization cache key is a tenant boundary — and that a subject-only key serves one tenant's resolved privilege to another — connects this chapter to [Chapter 6](../06-distributed-authorization-caching/README.md) and reads as production experience.
- Cross-tenant Principals are a good senior probe: the right answer is an explicit acting-tenant claim obtained through a scoped, time-boxed, audited Grant, not an admin mode that disables the check.
- A weak answer relies on non-sequential identifiers or on "each tenant has its own database." The first is enumeration resistance rather than authorization, and the second concentrates risk into whichever service must reach every store.

## Key Takeaways

- Tenant is a mandatory claim on every Principal and a mandatory term in every Policy evaluation. A decision computed without it answers the wrong question.
- The acting tenant comes from a verified claim. Subdomains, paths, and body fields are assertions to be checked against that claim, and a mismatch is a denial rather than a silent rewrite.
- An absent tenant claim is rejected. Absent is not "all tenants" and not "the default tenant," and permissive interpretation converts a mis-minted Token into a cross-tenant credential.
- Cross-tenant leakage is horizontal escalation at organizational scale: the Role check passes and the row belongs to another customer, so Role modelling cannot catch it.
- Row-level security is the structural floor because omitting the tenant context returns nothing, while omitting an application predicate returns everything. Both layers are needed, since caches, search indices, object stores, and queues are not the relational database.
- Tenant context stored on any reusable resource — a pooled connection, a thread-local, a cached client — leaks on reuse. Transaction-scoped settings, pool resets, and acquire-time wiring make it structurally impossible.
- The tenant claim is propagated verbatim through every token exchange, and an exchange that would drop it fails rather than issuing a tenant-less Token.
- Every shared surface is a tenant boundary, and the two most-missed are the authorization cache key and the background job that iterates all tenants — a standing cross-tenant privilege that appears in no access review.
- Cross-tenant Principals are legitimate and are modelled as an explicit acting-tenant claim obtained through a scoped, time-boxed, step-up-gated, read-only-by-default Grant, so no enforcement code has a special case.
- Batch operations decide per item. One capability check plus a loop is a bulk cross-tenant write.
- No isolation model removes the check. Silo deployments concentrate risk into whichever service must reach every tenant's store, and per-tenant encryption is defense in depth rather than the control.
- Next: [Clock Skew and Token Expiry](../08-clock-skew-and-token-expiry/README.md) — a narrower failure with the same shape: a correctness property that depends on something outside the request being right.
