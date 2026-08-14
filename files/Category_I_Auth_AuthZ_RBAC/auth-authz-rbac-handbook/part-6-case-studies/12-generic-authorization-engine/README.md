# Generic Authorization Engine

> The capstone: one reusable Policy Decision Point that all eleven preceding systems call identically — and the four decisions that determine whether it becomes infrastructure or a distributed monolith with a latency budget nobody can meet.

**Depends on:** [Authorization Models](../../part-1-foundations/04-authorization-models/README.md), [Policy](../../part-2-domain-model/06-policy/README.md), [Audit Log](../../part-2-domain-model/11-audit-log/README.md), [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md), [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [RBAC Engine Pattern](../../part-5-design-patterns/01-rbac-engine-pattern/README.md), [PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Specification Pattern for Policy Rules](../../part-5-design-patterns/08-specification-pattern-for-policy-rules/README.md)
**Trust relationship:** all three. The engine is called identically from a UI-to-service enforcement point, from a service-to-service hop, and from an inbound external-integration boundary — which is only possible because each of those relationships' Authentication produces the same `Principal` shape.

## Core Idea

Every one of the preceding eleven case studies computes an Authorization Decision. Each one does it with a different Enforcement Point, a different Credential shape, and a different set of relevant attributes — and each one, if built independently, ends up with its own copy of the resolution logic, its own caching, its own audit format, and its own subtly different answer to "does an expired Grant still count."

A generic authorization engine is that logic extracted exactly once. The four-component split from [Part V, Chapter 2](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md) is the architecture: **PEP** enforces, **PDP** decides, **PIP** supplies attributes, **PAP** authors. This chapter is about what each of those becomes when it must serve a real platform — the decision API's contract, the policy bundle as a versioned artifact, where the PDP is physically deployed, and how list endpoints avoid making one authorization call per row.

The single property that makes the whole thing possible is stated in one sentence and is easy to underestimate: **every trust relationship's Authentication normalizes to the same Principal.** A session cookie, a mobile access Token, a workload certificate plus an exchanged JWT, an API key, and a device certificate all resolve to a record with a subject, a tenant, a set of roles or scopes, and an assurance level. Because they do, the engine has one input type and one contract, and the eleven systems become eleven callers rather than eleven engines.

## Concept

### What belongs in the engine, and what must not

The most common way a central authorization service fails is by absorbing business logic until it needs every service's database. The boundary that prevents it:

| Belongs in the engine | Stays with the service | Why |
|---|---|---|
| Roles, Role hierarchy, Permission composition | — | It is the same everywhere and belongs in one catalog |
| Grants, their scopes and expiry | — | "Why does this Principal have this" is one question with one answer |
| Relationship graphs (project membership, account ownership, delegation) | — | Reused across services, and reachability logic is easy to get subtly wrong twice |
| Policy conditions over Principal claims (`acr`, `amr`, `auth_time`, tenant, scope) | — | These are properties of the Principal, which the engine owns |
| The combining algorithm and deny-override semantics | — | Consistency here is the entire point |
| — | Resource attributes: an invoice's amount and state, a cart's owner, an order's store | The service owns this state. The engine must never read another service's database |
| — | Business validity: sufficient balance, sanctions screening, inventory availability | Not authorization. A permitted action can still be invalid |
| — | Rate limits and quotas | Adjacent, not authorization ([Part III, Chapter 5](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md)) |

The rule that operationalizes this: **the PEP supplies resource attributes as part of the request; the engine never fetches them.** A PDP that reaches into `orders_db` to learn an order's store id has coupled itself to that service's schema, joined its deploy cadence, and taken on its availability. The service already loaded the resource — it passes what the Policy needs.

The PIP, then, fetches only *identity-side* attributes the engine owns and the caller cannot know: Grants, group memberships, relationship edges, tenant configuration. That is a bounded, engine-owned data set, which is what keeps the PIP from becoming a fan-out to the whole platform ([Part V, Chapter 2](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)'s warning about the PIP turning expressiveness into a dependency).

### The decision API, and the three shapes it needs

```
POST /v1/decide
{
  "principal": { "sub": "...", "tenant": "acme", "roles": [...], "scopes": [...],
                 "acr": "L2", "auth_time": 1755000120, "act": { "sub": "eng-14" } },
  "action":    "invoice:refund",
  "resource":  { "type": "invoice", "id": "inv-9f2", "tenant": "acme",
                 "amount_minor": 420000, "state": "settled", "owner": "cust-88213" },
  "context":   { "request_id": "...", "ip": "...", "channel": "web" }
}
→ 200
{
  "decision": "permit",
  "rule_id": "finance_admin_refund_limit@v181",
  "policy_version": 181,
  "obligations": [ { "type": "redact", "fields": ["payment_method.pan"] },
                   { "type": "audit", "level": "high" } ],
  "ttl_seconds": 30
}
```

Four fields in the response that a naive API omits, each of which is load-bearing:

- **`rule_id`** — which rule decided. Without it, an Audit entry says "denied" and no one can explain why, which makes both incident review and support impossible.
- **`policy_version`** — the exact bundle version, so a decision can be *replayed* six months later against the archived bundle. "The Policy said so at the time" becomes checkable rather than assertable.
- **`obligations`** — the part of XACML most implementations drop. A permit with a redaction obligation is how field-level filtering stays in the Policy rather than being reimplemented in nineteen serializers ([Part V, Chapter 2](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)).
- **`ttl_seconds`** — how long the caller may cache this decision. The engine, not the caller, knows whether this answer is stable ([Part IV, Chapter 6](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md)).

Three endpoint shapes, because one is not enough:

| Endpoint | Use | Why it exists separately |
|---|---|---|
| `POST /decide` | One action, one resource | The hot path |
| `POST /decide-batch` | One action, many resources | A page of 50 invoices must not be 50 network calls |
| `POST /compile-filter` | One action, an unbounded result set | Returns a *predicate*, not a decision — see below |

And one endpoint that must **not** exist: `GET /permissions?principal=...`, returning everything a Principal may do. It is requested constantly, and it is a trap. It pushes the decision to the caller, which means the combining algorithm and the resource conditions get reimplemented at each call site, incorrectly; it cannot express resource-scoped or conditional privilege at all; and it leaks the full capability surface. The legitimate need behind the request is UI rendering — "should I show the refund button" — and that is served by `decide-batch` over the specific actions a screen shows, which returns real decisions for real resources.

### List endpoints: partial evaluation, not N decisions

"Show me the invoices this Principal may read" is where naive engines collapse. Fetching 10,000 invoices and calling the PDP per row is a latency and cost disaster, and fetching a page then filtering produces wrong pagination — a page of 50 that becomes 31 after filtering.

The correct mechanism is **partial evaluation**: the engine evaluates the Policy against the Principal with the resource left unbound, and returns the residual condition as a data-layer predicate.

```mermaid
flowchart LR
    subgraph BAD["❌ N+1 authorization"]
        B1["SELECT invoices LIMIT 50"] --> B2["50 × POST /decide"] --> B3["31 permitted<br/>→ a page of 31,<br/>pagination now broken"]
    end
    subgraph GOOD["✅ Partial evaluation"]
        G1["POST /compile-filter<br/>{principal, action: invoice:read,<br/>resource_type: invoice}"] --> G2["Engine evaluates the Policy with the<br/>resource UNBOUND → residual condition:<br/>tenant = 'acme' AND (owner = 'cust-88213'<br/>OR project_id IN (p-4, p-9))"]
        G2 --> G3["PEP translates the residual to a<br/>data-layer predicate and pushes it<br/>into the query"]
        G3 --> G4["SELECT ... WHERE tenant='acme'<br/>AND (owner=... OR project_id IN (...))<br/>LIMIT 50 → a correct page of 50"]
    end
```

Two constraints keep this honest. The residual condition's vocabulary is a **published contract** — a small set of comparable attributes per resource type — because an engine that can emit arbitrary expressions requires every PEP to implement an expression compiler. And the compiled filter is cached with the same `ttl` and version semantics as a decision, keyed by principal and action, since it changes only when Grants or Policy change.

Where a Policy's condition genuinely cannot be pushed down — it depends on a computed field, or on a third-party call — the engine says so, and the PEP falls back to fetching a bounded page and filtering with `decide-batch`, accepting the pagination cost knowingly rather than discovering it.

### The policy bundle is a build artifact

Policy is software ([Part II, Chapter 6](../../part-2-domain-model/06-policy/README.md)), so it gets software's lifecycle rather than a database table's.

```mermaid
flowchart TD
    A["PAP: author<br/>· policy source in a repository<br/>· reviewed like code<br/>· admin console writes here too<br/>  (case study 5)"] --> B["Build: compile + validate<br/>· syntax, unknown attributes,<br/>  unreachable rules, referenced<br/>  Permissions exist in the catalog"]
    B --> C["Test: fixtures IN the bundle<br/>· 'agent-14 may refund 4200' → permit<br/>· 'agent-14 may refund 90000' → deny<br/>· regression suite from past incidents"]
    C --> D["Publish: immutable, content-addressed,<br/>SIGNED bundle v181<br/>— PDPs verify the signature before loading"]
    D --> E["Shadow: PDPs evaluate v181 alongside<br/>the enforced v180 on REAL traffic,<br/>emitting only the diff.<br/>Zero user impact"]
    E --> F{"Diff review:<br/>are all changes intended?"}
    F -->|"unexpected denies or permits"| A
    F -->|"clean"| G["Staged enforce: 1% of PDPs → 10% → 50% → 100%,<br/>watching deny rates per endpoint"]
    G --> H{"Deny-rate anomaly?"}
    H -->|yes| I["Rollback: point at v180.<br/>Immutable versions make this instant<br/>and complete — no partial state"]
    H -->|no| J["Enforced: v181 is current.<br/>Every decision carries policy_version 181<br/>so it can be replayed later"]
```

Shadow mode is the single highest-value stage and the one usually skipped. A policy change's blast radius is unknowable from reading it — it depends on the actual distribution of Principals, Grants, and resources in production. Evaluating the new bundle against live traffic without enforcing it converts "we think this is right" into a diff of exactly which requests would change outcome. For a platform serving the eleven systems in this part, that is the difference between a policy release and an incident.

Signing matters because a policy bundle is remote code that decides every access in the platform. A PDP that loads an unsigned bundle from a URL has made the bundle store an authorization bypass.

### Deployment topology: the latency argument settles it

[Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md) quantifies the budget. This platform's authorization decisions are on the critical path of nearly every request, several per request, so the per-decision budget is single-digit milliseconds at P99.

| Topology | P99 decision latency | Freshness | Failure blast radius |
|---|---|---|---|
| Central PDP service, network call per decision | 5–25 ms plus a network hop and a queue, and the tail is the platform's tail | Immediate | A PDP outage is a platform outage |
| PDP as a sidecar with pulled bundles | 0.3–2 ms, in-process from the caller's perspective | Bundle-pull interval (seconds) | Per-pod, isolated |
| PDP as an embedded library with pulled bundles | 0.05–0.5 ms | Bundle-pull interval | Per-process, isolated |

The position: **the decision evaluation is local — embedded library or sidecar — with bundles and identity-side data pushed to it; the authoring, versioning, and audit plane is central.** The reasoning is that Policy *rules* change a few times a week and are perfectly suited to distribution as a versioned artifact, while a network call per decision imports the network's tail latency and the central service's availability into every request on the platform.

What that costs is a staleness window, and it is paid for explicitly with the direction asymmetry from [Part IV, Chapter 9](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md): **grants may propagate lazily, revocations propagate fast.** A revocation is pushed to every PDP over the change bus and is additionally enforced at Token refresh, so the practical revocation latency is seconds, not the bundle interval. A central `/decide` endpoint remains available for the small set of decisions that genuinely need read-your-writes — the admin console's own privilege checks, which run 40 times a day and can afford a network hop.

Grant and relationship data is the harder half, because it is larger and changes more often than Policy. This platform pushes a per-tenant slice to each PDP with a version stamp and keeps a central lookup path for cache misses on cold or rarely-active Principals — the hybrid from [Part IV, Chapter 6](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md).

### How the eleven systems plug in

The payoff table. Same engine, same contract, eleven different Enforcement Points and attribute sets.

| Case study | Relationship | Where the PEP sits | Principal source | Policy conditions used |
|---|---|---|---|---|
| [1 — Web app login](../01-web-app-login-and-session/README.md) | UI-to-service | Middleware chain, plus in-handler after load | Session → Grants | Role, tenant, resource ownership, `amr` for the resurrected-session case |
| [2 — Mobile OAuth2](../02-mobile-app-oauth2-oidc/README.md) | UI-to-service | Gateway coarse, resource service fine | Access Token claims | Scope ∩ Role, ownership, coaching relationship |
| [3 — Service mesh](../03-microservices-mtls-jwt-mesh/README.md) | Service-to-service | Sidecar (workload allow-list) + in-service | Exchanged JWT (`sub` + `act`) | Caller workload, propagated user Role, tenant, `act` presence |
| [4 — Third-party API](../04-third-party-api-integration/README.md) | Service-to-external | `payment-service` outbound, webhook handler inbound | Internal JWT outbound; external service Principal inbound | Refund limit, `amr`, and for webhooks a narrow `payment_event:record` |
| [5 — Admin console](../05-admin-rbac-console/README.md) | UI-to-service | PAP service itself | Session, WebAuthn-only | Self-escalation reachability, amplification, approval tier, `auth_time` |
| [6 — Multi-tenant SaaS](../06-multi-tenant-saas-authorization/README.md) | All three | Gateway, service, and the query predicate | Any of the above | Tenant equality everywhere, template vs custom Role, project membership |
| [7 — CI/CD](../07-cicd-pipeline-service-accounts/README.md) | Service-to-service + external | The cloud provider's own trust policy — an external PDP | Federated OIDC assertion | Repository, ref, environment, approval state |
| [8 — Enterprise SSO](../08-sso-portal-for-enterprise/README.md) | UI-to-service, federated | Each Service Provider | Assertion → mapped Roles | Mapped Role, group mapping, authentication context |
| [9 — Public API keys](../09-public-api-platform-with-api-keys/README.md) | Service-to-external, inbound | Gateway coarse, service fine | API key → integration Principal | Scope ∩ account privilege ∩ resource restrictions |
| [10 — Bank step-up](../10-bank-grade-mfa-and-step-up-auth/README.md) | UI-to-service | `payment-service` at execution | Session + consumed elevation | `acr`, `auth_time`, elevation binding hash, action tier |
| [11 — IoT fleet](../11-iot-device-identity-and-provisioning/README.md) | Service-to-service | MQTT broker | Device certificate SAN | Templated topic scope, registry status, firmware version |

Two observations the table makes concrete. First, case study 7's PDP is somebody else's — the cloud provider's trust policy engine — which is the honest reminder that a generic engine serves the systems the organization controls and interoperates with the ones it does not. Second, every row's Principal arrives from a *different* Authentication mechanism and lands in the same shape, which is the normalization work done by [Part V, Chapter 3](../../part-5-design-patterns/03-strategy-pattern-for-authn-providers/README.md) and [Part V, Chapter 7](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md). Without those two patterns the engine would need eleven input types and would not be generic at all.

## Architecture / Flow

### The engine, with every boundary drawn

```mermaid
flowchart TB
    subgraph AUTHORING["🏢 CONTROL PLANE — low volume, high privilege"]
        REPO["Policy repository<br/>policy source + test fixtures,<br/>reviewed like code"]
        CONSOLE["Admin console / PAP<br/>(case study 5) — Roles, Grants,<br/>approvals, effective-privilege preview"]
        BUILD["Bundle builder<br/>compile · validate · run fixtures ·<br/>sign · content-address"]
        REGISTRY[("Bundle registry<br/>immutable versions v1..v181,<br/>signed, retained for replay")]
        DIST["Distribution service<br/>bundle + data-slice push,<br/>version watermarks"]
    end

    subgraph DATA["🏢 IDENTITY-SIDE DATA — owned by the engine"]
        GRANTS[("Grants + Role catalog<br/>+ relationship edges")]
        BUS["Change bus<br/>PrivilegeChanged, PolicyPublished,<br/>SessionRevoked (Part IV ch.5)"]
    end

    subgraph PUB["🌐 EXTERNAL CALLERS — three relationships, one contract"]
        BROWSER["Browser (case study 1, 5, 10)"]
        MOBILE["Mobile app (case study 2)"]
        EXTDEV["External integration (case study 9)"]
        DEVICE["IoT device (case study 11)"]
    end

    subgraph RUNTIME["🏢 DATA PLANE — high volume, latency-critical"]
        GWPEP["Gateway PEP + embedded PDP<br/>coarse route decisions"]
        subgraph POD["pod: any business service"]
            SVC["Service (the PEP)<br/>· supplies RESOURCE attributes<br/>· applies obligations<br/>· never computes the decision"]
            PDPL["Embedded PDP<br/>bundle v181 + tenant data slice<br/>+ local decision cache (TTL from response)"]
            SVC <-->|"in-process, sub-millisecond"| PDPL
        end
        BROKERPEP["MQTT broker PEP + embedded PDP<br/>(case study 11)"]
        CENTRAL["Central /decide + /explain<br/>· read-your-writes decisions<br/>· the PAP's own checks<br/>· debugging and support tooling"]
        PIP["PIP<br/>identity-side attributes only:<br/>Grants, memberships, edges, tenant config.<br/>NEVER another service's business data"]
    end

    subgraph AUDIT["🗄️ AUDIT PLANE"]
        AUDS[("Audit store<br/>every decision: principal, action, resource,<br/>outcome, rule_id, policy_version, obligations")]
        REPLAY["Replay tool<br/>re-evaluates an archived decision against<br/>the archived bundle version"]
    end

    REPO --> BUILD
    CONSOLE --> GRANTS
    CONSOLE --> BUILD
    BUILD --> REGISTRY --> DIST
    GRANTS --> BUS
    BUS -.->|"revocations: fast path, pushed"| PDPL
    DIST -.->|"signed bundle + data slice + version"| PDPL
    DIST -.-> GWPEP
    DIST -.-> BROKERPEP
    BROWSER -->|"① session cookie"| GWPEP
    MOBILE -->|"① Bearer Token"| GWPEP
    EXTDEV -->|"③ API key"| GWPEP
    DEVICE -->|"② device mTLS"| BROKERPEP
    GWPEP -->|"② mTLS + normalized Principal in a signed JWT"| SVC
    PDPL -.->|"cold-Principal miss only"| PIP
    PIP --> GRANTS
    CENTRAL --> PIP
    CENTRAL --> REGISTRY
    CONSOLE -->|"its own checks go to CENTRAL —<br/>read-your-writes required"| CENTRAL
    PDPL -.->|"decision events, sampled permits,<br/>all denies"| AUDS
    CENTRAL -.-> AUDS
    AUDS --> REPLAY
    REGISTRY --> REPLAY
```

Four decisions:

**Three planes with different requirements.** The control plane handles tens of writes a day and needs correctness and approval. The data plane handles the platform's entire request volume and needs microseconds. The audit plane needs durability and retention. Merging any two imports the wrong requirements into the other — which is the same PAP/PDP separation argument from [Admin RBAC Console](../05-admin-rbac-console/README.md), generalized.

**The service supplies resource attributes; the PIP never fetches them.** This is the line that keeps the engine from becoming a distributed monolith.

**A central `/decide` exists for the small set of callers that need read-your-writes** — principally the PAP checking its own operations, where a two-second staleness window on a privilege change would be visible and unacceptable.

**All denies are audited and permits are sampled.** Auditing every permit at platform volume is a data problem with little marginal value; auditing every deny is how attack patterns become visible ([Part II, Chapter 11](../../part-2-domain-model/11-audit-log/README.md)). High-value permits — anything with an `audit: high` obligation — are always recorded.

### One decision, including a cold miss and the invalidation that follows

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser
    participant GW as Gateway PEP
    participant SVC as invoice-service (PEP)
    participant PDPL as Embedded PDP
    participant PIP as PIP
    participant BUS as Change bus
    participant AUDS as Audit store
    participant PAP as Admin console (PAP)

    Note over BR,GW: ══ boundary ① ══ session cookie → normalized Principal
    BR->>GW: POST /invoices/inv-9f2/refund {amount: 420000}
    GW->>GW: resolve Session → Principal {sub: agent-14, tenant: acme,<br/>roles [finance_admin], acr L2, auth_time 14:31}
    GW->>GW: embedded PDP: coarse route decision — permit
    Note over GW,SVC: ══ boundary ② ══ mTLS + signed JWT carrying the Principal
    GW->>SVC: POST /invoices/inv-9f2/refund + Bearer <internal JWT>
    SVC->>SVC: verify JWT → reconstruct Principal · LOAD invoice inv-9f2
    Note over SVC: the service supplies the resource attributes.<br/>The engine is never given database access
    SVC->>PDPL: decide {principal, invoice:refund,<br/>resource {id, tenant: acme, amount_minor: 420000,<br/>state: settled, owner: cust-88213}}
    PDPL->>PDPL: local decision cache: acme|agent-14|invoice:refund|inv-9f2 → miss
    PDPL->>PDPL: bundle v181, tenant slice for acme at watermark w-4471
    PDPL->>PDPL: Grants for agent-14 present in the slice? no — cold Principal
    PDPL->>PIP: fetch identity-side attributes for agent-14 in acme
    PIP-->>PDPL: Grants [finance_admin until 22:31, limit 500000], groups, edges
    PDPL->>PDPL: evaluate: Role holds invoice:refund ✓ · tenant matches ✓ ·<br/>420000 ≤ 500000 ✓ · state settled ✓ · acr L2 ✓ · Grant unexpired ✓
    PDPL-->>SVC: permit {rule_id: finance_admin_refund_limit@v181,<br/>policy_version: 181, obligations [redact pan, audit high], ttl: 30}
    PDPL->>PDPL: cache with the returned TTL, keyed tenant-first
    SVC->>SVC: execute the refund, then APPLY the obligations —<br/>the redaction is Policy output, not serializer code
    SVC->>AUDS: authz.permit {principal, action, resource, rule_id,<br/>policy_version 181, obligations applied}
    SVC-->>BR: 200 (payment method redacted)

    Note over PAP,BUS: ── 40 seconds later: the Grant is revoked ──
    PAP->>BUS: publish PrivilegeChanged {identity: agent-14, grant_version: 19}
    BUS-->>PDPL: pushed — invalidate every cache entry for agent-14,<br/>bump the tenant slice watermark
    Note over PDPL: revocations take the FAST path. A grant addition could<br/>have waited for the next slice push#59; a revocation cannot<br/>(Part IV ch.9 direction asymmetry)
    BR->>GW: POST /invoices/inv-771/refund
    GW->>SVC: forwarded
    SVC->>PDPL: decide {...}
    PDPL->>PIP: cache invalidated → re-fetch
    PIP-->>PDPL: Grants [] — finance_admin revoked
    PDPL-->>SVC: deny {rule_id: default_deny@v181, reason: no_matching_grant}
    SVC->>AUDS: authz.deny {principal, invoice:refund, inv-771,<br/>rule_id default_deny@v181} — every deny is recorded
    SVC-->>BR: 403
```

The `rule_id` on the *deny* is what makes support possible. "You do not have permission" generates a ticket; "denied by `default_deny@v181` because no matching Grant" lets a support engineer resolve it without escalating to whoever wrote the Policy.

### Failure modes, decided in advance

| Failure | Behaviour | Reasoning |
|---|---|---|
| Central PDP unavailable | Embedded PDPs keep deciding from their loaded bundle and data slice. Only read-your-writes callers (the PAP) degrade | This is the primary reason for local evaluation: the platform does not have a single authorization point of failure |
| Distribution service unavailable | PDPs run on the last bundle they loaded, and emit a staleness metric. A bundle older than a hard bound (30 min) escalates to alerting, not to fail-open | Staleness is bounded and observed. Fail-open is not on the menu ([Part IV, Chapter 10](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)) |
| PIP unavailable on a cold Principal | Deny, with a distinct reason code. Warm Principals are unaffected | A decision that cannot see Grants is not a decision. The distinct code prevents it from being read as a policy denial |
| Change bus lagging | Revocation latency rises toward the slice-push interval. Monitored, with a published bound | The number is a stated promise ([Part IV, Chapter 9](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)) |
| Bundle signature invalid | Refuse to load, keep the previous version, alert | An unsigned or tampered bundle is an authorization bypass |
| A bad Policy reaches production | Rollback to the previous immutable version | Which is why shadow mode and staged rollout precede enforcement |

## Code

The API contract, in the form the mistake takes.

```java
// ❌ WRONG — the engine returns capability, and the caller decides.
Set<String> perms = authzClient.permissionsFor(principal);        // "get all permissions"
if (perms.contains("invoice:refund")) { refund(invoice); }
// Every combining rule, every resource condition, every tenant check and
// amount limit is now reimplemented at this call site — and at the eighteen
// others. The engine has become a lookup table and the Policy lives nowhere.

// ✅ RIGHT — the engine decides, the caller enforces and applies obligations.
Decision d = authz.decide(principal, "invoice:refund",
        Resource.of("invoice", invoice.id())                     // caller supplies the
                .with("tenant", invoice.tenantId())              // resource attributes —
                .with("amount_minor", invoice.amountMinor())     // the engine never reads
                .with("state", invoice.state()));                // this service's database
switch (d) {
    case Permit p -> { refund(invoice); obligations.apply(p.obligations(), response); }
    case Deny x   -> throw new AuthorizationDeniedException(x.ruleId(), x.reason());
}
audit.record(principal, "invoice:refund", invoice.id(), d);       // rule_id + policy_version
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| A "get all permissions" endpoint | Every UI team asks for it | The decision moves to nineteen call sites, resource conditions become inexpressible, and the capability surface leaks |
| The engine reads other services' databases | It makes policies expressive quickly | Schema coupling, deploy coupling, and the engine inherits every service's availability. A distributed monolith |
| Business validity in the Policy | The rules look similar | A permitted action can still be invalid. Balance and sanctions belong to the service |
| One `/decide` per row on list endpoints | It is the obvious composition | N+1 authorization, and post-filtering silently breaks pagination |
| Filter compilation with an unbounded expression language | More expressive is better | Every PEP must implement an expression compiler. The residual vocabulary is a contract |
| No `rule_id` in the response | The decision is what matters | Denials become unexplainable, and support escalates every one |
| No `policy_version` in Audit | The timestamp seems sufficient | Decisions cannot be replayed, because the Policy that made them is gone |
| Mutable policy stored in a table | The console can edit it live | No versioning, no rollback, no shadow mode, and no way to answer "what did the Policy say in March" |
| Unsigned bundles pulled over HTTP | It is internal infrastructure | The bundle store becomes an authorization bypass |
| No shadow mode | The change was reviewed | A policy change's real blast radius depends on production data and cannot be read off the diff |
| Central PDP with a network call per decision | It is the cleanest architecture on the whiteboard | The network's tail latency and the PDP's availability enter every request on the platform |
| Local PDP with no revocation push | Bundle pulls seem sufficient | Revocation latency equals the pull interval, which violates the direction asymmetry |
| Caller-supplied Principal claims | The caller "already knows who they are" | An enforcement point that can assert its own roles is not an enforcement point. The Principal comes from a verified Credential |
| Cache keys without the tenant | The caching layer feels orthogonal | Cross-tenant decision reuse ([case study 6](../06-multi-tenant-saas-authorization/README.md)) |
| Obligations dropped from the response | Nobody implements them | Field redaction gets reimplemented per serializer and diverges |
| Fail-open on PDP unavailability | Availability pressure during an incident | Fail-open is not a tradeoff, it is the absence of authorization |
| Auditing permits at full volume, denies sampled | Symmetry seems principled | The deny stream is the security signal, and it is the cheaper of the two to keep whole |

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Decision locality | Central service per decision / embedded or sidecar PDP with pushed bundles / hybrid | Hybrid, local by default. A network call per decision imports the network's tail into every request; keep a central endpoint for read-your-writes callers |
| Policy representation | Rows in a table / a policy language compiled into signed bundles | Bundles. Versioning, rollback, shadow mode, and replay all follow from immutability |
| Policy authoring surface | Console only / repository only / both writing to one bundle pipeline | Both. Engineers want review and diffs, administrators want a UI, and there must be exactly one pipeline |
| PIP scope | Any attribute the Policy names / identity-side attributes only | Identity-side only. Resource attributes come from the PEP, which already loaded them |
| Decision API shape | Single `/decide` / plus batch / plus filter compilation | All three. Without batch and filter compilation, list endpoints force the N+1 antipattern |
| "All permissions" endpoint | Provide it / refuse and provide batch decisions | Refuse. The legitimate UI need is served by batch decisions over the actions a screen actually shows |
| Obligations | Skip them / return and require the PEP to apply them | Return them. Field-level redaction belongs in Policy, once |
| Caching authority | Caller decides the TTL / engine returns the TTL | Engine. Only it knows whether an answer is stable |
| Invalidation | TTL expiry only / version-keyed plus pushed invalidation | Both, with revocations on the fast path and additions allowed to be lazy |
| Rollout | Deploy and enforce / shadow, then staged, then enforce | Shadow then staged. It is the only way to learn a policy change's real blast radius |
| Bundle trust | Fetch over TLS / signed bundles verified by the PDP | Signed. TLS authenticates the host, not the artifact |
| Failure posture | Fail open under load / fail closed with legible reasons | Fail closed, with distinct reason codes so an infrastructure failure is not read as a policy denial |
| Audit volume | All decisions / all denies plus sampled and high-value permits | Denies whole, permits sampled, `audit: high` always. The deny stream is the signal |
| Engine ownership | A platform team owns policies / services own their policies in one pipeline | Services own their own policy files, the platform owns the pipeline, the engine, and the combining semantics |
| Multi-region | One global PDP / local PDPs per region with regional data slices | Regional. A cross-region call on the authorization path is a latency and availability tax on every request |

## Interview Angle

- "Would you build a central authorization service?" is a trap if answered as a yes or no. The strong answer separates the planes: central authoring, versioning, and audit; local evaluation with distributed bundles; and a stated revocation-propagation bound.
- The list-endpoint question — "how do you return only the rows this user may see?" — is the fastest way to distinguish someone who has built an engine. Partial evaluation into a query predicate is the answer; per-row decisions and post-filtering are the two wrong ones, and post-filtering additionally breaks pagination.
- Expect "why not just return the user's permissions and let the service check?" Because resource-scoped and conditional privilege cannot be expressed as a flat set, and the combining logic then lives at every call site.
- "How do you know a policy change is safe?" Shadow evaluation against production traffic, emitting a diff, before enforcement. Volunteering this is a senior signal because it implies having shipped a bad policy once.
- `rule_id` and `policy_version` in the decision response and the Audit event are two small details that carry a lot: they make denials supportable and decisions replayable.
- "What does the engine not do?" is the question that separates architects from enthusiasts. It does not read other services' data, does not evaluate business validity, and does not rate-limit.
- Naming fail-closed with *distinct reason codes* — so a PIP outage is not indistinguishable from a policy denial — reads as operational experience.

## Key Takeaways

- The four-component split is the architecture: PEP enforces, PDP decides, PIP supplies identity-side attributes, PAP authors. What makes one engine serve all three trust relationships is that every Authentication mechanism normalizes to the same Principal.
- The engine owns Roles, Grants, relationships, and Policy conditions over Principal claims. The service supplies resource attributes and business validity. A PDP that reads another service's database has become a distributed monolith.
- The decision response carries `rule_id`, `policy_version`, `obligations`, and a `ttl`. Without the first two, denials are unexplainable and decisions are unreplayable.
- There is no "all permissions" endpoint. Resource-scoped and conditional privilege cannot be expressed as a flat set, and providing one moves the decision to every call site.
- List endpoints use partial evaluation: the engine returns a residual condition over a published attribute vocabulary, which the PEP pushes into its query. Per-row decisions are an N+1, and post-filtering breaks pagination.
- Policy is a signed, immutable, content-addressed bundle with tests inside it, promoted through shadow evaluation and staged enforcement, and rolled back by pointing at the previous version.
- Evaluate locally, author centrally. A network call per decision puts the network's tail latency and the PDP's availability into every request; local evaluation with pushed bundles costs a bounded staleness window instead.
- Grants may propagate lazily, revocations are pushed on a fast path, and the resulting latency is a published number rather than an assumption.
- Fail closed with distinct reason codes, so an infrastructure failure is never read as a policy denial and never becomes a reason to fail open.
- Audit every deny, sample permits, and always record anything a Policy marked high-value — then keep the archived bundles, so any decision can be re-evaluated exactly as it was made.
- Next: [Part VII — Decision Tree](../../part-7-interview-guide/01-decision-tree/README.md) compresses this entire book into a procedure for reconstructing it under time pressure, and [Common Mistakes](../../part-7-interview-guide/02-common-mistakes/README.md) collects the failures catalogued across these twelve case studies into one list.
