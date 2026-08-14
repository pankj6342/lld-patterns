# Authorization Middleware and Enforcement Points

> Three places a check can live — gateway, middleware, business logic — and the reason mature systems keep all three. They are not redundant: each one catches a class of mistake the others structurally cannot see.

**Depends on:** [Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Policy](../../part-2-domain-model/06-policy/README.md), [Layered AuthN/AuthZ Architecture](../01-layered-authn-authz-architecture/README.md), [API Gateway and BFF Patterns](../05-api-gateway-and-bff-patterns/README.md)
**Used by:** [Scaling AuthN/AuthZ Services](../10-scaling-authn-authz-services/README.md), [Part V — PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Part V — Chain of Responsibility for Middleware](../../part-5-design-patterns/04-chain-of-responsibility-for-middleware/README.md), [Part V — Decorator for Permission Checks](../../part-5-design-patterns/05-decorator-for-permission-checks/README.md), [Part V — Proxy Pattern for Gateways](../../part-5-design-patterns/09-proxy-pattern-for-gateways/README.md), [Part IV — Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md)
**Trust relationship:** all three. The three placements below exist for UI-to-service, service-to-service, and service-to-external-service traffic alike — what differs is which layer is available. An inbound webhook has no gateway-level role check to make, and an internal call has a mesh sidecar the browser path does not.

## Core Idea

An **Enforcement Point** is where an Authorization Decision is actually applied. In any real request path there are three candidate depths, and they differ in exactly one respect: **how much of the request they can see.**

The gateway sees the route and the [Principal](../../part-2-domain-model/02-principal/README.md). Middleware sees the route, the Principal, and the operation being invoked. Business logic sees all of that plus the loaded resource. Since a check can only evaluate what its layer can see, the deepest layer is the only one that can answer ownership and tenancy — and the shallowest is the only one that can refuse traffic before it consumes anything.

They coexist because each one fails to notice a different kind of mistake. This chapter is about the placement problem. The code shapes that make each placement hard to forget — chained handlers, decorated methods, proxied objects — are [Part V](../../part-5-design-patterns/04-chain-of-responsibility-for-middleware/README.md), deliberately deferred until the placement pain is concrete.

## Concept

### Three depths, and what each can see

| | **Gateway / sidecar** | **Middleware / interceptor** | **Business logic** |
|---|---|---|---|
| Sees the route | Yes | Yes | Yes |
| Sees the Principal | Yes | Yes | Yes |
| Sees the resolved handler and its declared requirement | No — a route is a string, not a method | **Yes** | Yes |
| Sees request parameters after binding and validation | Partially, as raw strings | Yes | Yes |
| Sees the **loaded resource** and its attributes | **No** | **No** | **Yes** |
| Sees the set of resources a query is about to return | No | No | **Yes** |
| Runs before any internal capacity is consumed | **Yes** | No — the request is already in the service | No |
| Uniform across all services and languages | **Yes** | Per framework | Per call site |
| Can be bypassed by | An alternate route into the service | A handler invoked outside the chain: a queue consumer, a scheduled job, an internal method call | Nothing — it is the last line |
| Typical decision | Route-to-role, scope, `amr`, peer identity | Required permission for this operation | Tenancy, ownership, amount, state, relationship |

The single row that dictates the architecture is "sees the loaded resource." A check that cannot read `resource.tenant` cannot prevent cross-tenant access, and no amount of sophistication at the gateway changes that. This is the two-call evaluation shape from [Policy](../../part-2-domain-model/06-policy/README.md) expressed as a topology: the first call can happen anywhere, the second can only happen where the resource is.

### Why three layers are not redundant

The productive way to justify defense in depth here is not "belt and braces." It is to name, for each layer, the specific defect class it is the *only* layer positioned to catch.

**The gateway catches route exposure.** A new endpoint is deployed. Nobody added an authorization annotation. With deny-by-default routing at the gateway, the route is not declared, so it is refused — and the mistake surfaces as a failed deployment rather than as an open admin API. No middleware can catch this, because the middleware that would have run is the one that was never configured.

**Middleware catches the forgotten permission check.** A handler exists and the route is declared, but the handler's body does no capability check. A middleware that requires every handler to declare a permission — and refuses to serve a handler with no declaration — turns the [most common authorization breach class](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) into a startup or deployment error. Business logic cannot catch this: the missing check *is* the business logic's omission.

**Business logic catches ownership and tenancy.** The Principal holds `invoice:read`. Invoice `9932` belongs to another customer. Only the layer that loaded the invoice can compare its tenant to the Principal's. Neither of the other two layers has ever seen invoice `9932`.

**And each catches the others' bypasses.** A request that reaches the service without the gateway still hits the middleware. A handler invoked by a queue consumer, outside the HTTP middleware chain, still hits the business-logic check. A direct internal method call from another module skips both outer layers, and the innermost check is what remains. That is why the innermost check is never optional even in a system with an excellent gateway.

```mermaid
flowchart TB
    subgraph EDGE["🛡️ EDGE — gateway / mesh sidecar"]
        G1["Sees: route + Principal + peer identity<br/>Decides: route→role · scope · amr · peer policy<br/>Catches: ROUTE EXPOSURE —<br/>an undeclared route is refused, so a forgotten<br/>annotation becomes a deployment failure<br/>Blind to: which handler runs, and every resource"]
    end
    subgraph SVC["🏢 SERVICE PROCESS"]
        subgraph MW["Middleware / interceptor"]
            M1["Sees: resolved handler + its declared requirement<br/>Decides: does the Principal hold the permission<br/>this operation declares?<br/>Catches: THE FORGOTTEN CHECK —<br/>a handler with no declaration is refused<br/>Blind to: the resource, which is not loaded yet"]
        end
        subgraph BL["Business logic"]
            B1["Sees: the loaded resource and its attributes<br/>Decides: tenancy · ownership · amount · state ·<br/>relationship · step-up freshness<br/>Catches: IDOR / HORIZONTAL ESCALATION —<br/>the only layer that can<br/>Blind to: nothing. This is the last line."]
        end
        subgraph DAL["Data-access layer"]
            D1["Structural tenant scoping:<br/>a query without a tenant context fails to compile<br/>or fails closed.<br/>Catches: THE OMITTED PREDICATE on list and<br/>search endpoints, where a single miss<br/>exposes every tenant's rows"]
        end
    end
    BYPASS1["⚠️ bypass: direct pod address,<br/>legacy load balancer, debug route,<br/>SSRF hop"]
    BYPASS2["⚠️ bypass: queue consumer,<br/>scheduled job, internal method call —<br/>no HTTP middleware runs"]
    G1 --> M1 --> B1 --> D1
    BYPASS1 -.->|"skips the gateway"| M1
    BYPASS2 -.->|"skips gateway AND middleware"| B1
```

The two bypass arrows are the argument. They are not hypothetical: every system of any size accumulates a queue consumer that calls a service method directly, and a legacy route that predates the gateway. Enforcement placed on a *path* can be routed around; enforcement placed at the *resource* cannot.

### What each layer must not attempt

The mirror of the previous section, because over-reach at one layer is as damaging as omission at another.

| Layer | Must not | Why |
|---|---|---|
| Gateway | Encode business rules ("refunds over ₹50,000 need a controller") | It has no resource and no amount. The rule becomes a lie that looks enforced, and it drifts from the real rule in the service |
| Gateway | Be the only Enforcement Point | Every bypass path makes every check optional |
| Middleware | Load the resource to check ownership | It becomes a second data-access layer, doubles the load, and the handler loads the resource again anyway — including a time-of-check-to-time-of-use gap between the two reads |
| Middleware | Silently pass a request whose handler declared nothing | Silence is what makes the missing check invisible. Refuse instead |
| Business logic | Re-implement the capability check inline as scattered `if` statements | The nineteenth call site omits it. The check belongs in a Policy the layer *calls*, not in a condition it *contains* |
| Business logic | Be the only Enforcement Point | Then every unprotected endpoint consumes internal capacity before being denied, and route exposure is invisible |
| Data-access layer | Decide authorization | It enforces a structural invariant (tenant scoping), which is narrower and stronger. Decisions need Principal and Policy, which the query layer should not know about |

The middleware row about loading resources is worth expanding, because it looks like an obvious optimization. If middleware fetches the invoice to check ownership before the handler runs, the handler then fetches it again — two reads, two versions, and a window in which the resource changed between the check and the use. The correct division is that middleware checks what is knowable without the resource, and the handler makes the resource-level call *with the resource it already has in hand*.

### The declaration problem, and deny-by-default

Every layer above works only if the requirement is **declared somewhere the enforcement layer can read**. That declaration is the actual mechanism, and its most important property is what happens when it is absent.

```mermaid
flowchart TD
    NEW["A new endpoint is added"]
    NEW --> Q{"Is a permission requirement<br/>declared for it?"}
    Q -->|"No — and the system<br/>defaults to ALLOW"| BAD["Endpoint is live and unprotected.<br/>The happy path works.<br/>Tests pass. Nothing errors.<br/>Discovered by a researcher, a regulator,<br/>or an attacker's use of the access."]
    Q -->|"No — and the system<br/>defaults to DENY"| GOOD1["Every request to it returns 403.<br/>The developer notices in the first<br/>five minutes of local testing.<br/>The mistake costs nothing."]
    Q -->|Yes| GOOD2["Enforced uniformly, and the<br/>declaration is greppable:<br/>'which endpoints require<br/>invoice:refund?' is a query"]
    BAD --> NOTE["This is the asymmetry from Part I ch.1:<br/>over-permitting is silent and unbounded,<br/>over-denying is loud and bounded."]
```

Two properties make declarations worth more than the enforcement they drive. They are **enumerable** — "which endpoints require `invoice:refund`," "which endpoints declare nothing" are both queries, which is what makes an authorization review possible at all. And they turn the [NotApplicable outcome](../../part-2-domain-model/06-policy/README.md) into a signal: an endpoint no Policy targets is almost always an endpoint whose Policy was never written, and that should be alertable rather than silently denied.

The cost is real and worth accepting: genuinely public endpoints must be declared public. Teams find this bureaucratic for about a week and then find an endpoint that was accidentally exposed.

### The resource-level check, and where it goes wrong

The innermost check has three recurring failure shapes, and they are distinct problems with distinct fixes.

**Single-resource reads and writes.** `GET /invoices/9932` loads the invoice, then compares tenant and ownership. The failure is simply omitting the comparison, and the fix is making the check part of a Policy the handler must call rather than an `if` a developer must remember.

**List and search endpoints.** This is the more dangerous shape, because there is no single resource to check — the check *is* the query predicate. `SELECT * FROM invoices WHERE customer_id = ?` without `AND tenant_id = ?` returns another tenant's rows, and no post-hoc filter catches it if the filter was also forgotten. The fix is structural rather than behavioural: a data-access layer that requires a tenant context, so a query written without one fails to compile or fails closed. This is the position from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) — review does not scale to the nineteenth call site, and the nineteenth is the one that leaks — and it is developed in [Part IV, Chapter 7](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md).

**Batch and bulk operations.** `POST /invoices/bulk-refund` with 200 identifiers must evaluate the decision **per item**, not once for the batch. A single capability check plus a loop that trusts it is a bulk cross-tenant write. The related design question — whether a partial failure returns 207 with per-item results or refuses the whole batch — should be answered deliberately, and per-item results are usually right because a single denied item should not block 199 legitimate ones.

### Ordering within the chain

The order of checks in the request path is not arbitrary; four constraints fix it.

```mermaid
sequenceDiagram
    autonumber
    participant C as Caller
    participant GW as Gateway
    participant MW as Middleware chain
    participant H as Handler
    participant PDP as PDP
    participant DB as Data store

    C->>GW: request
    Note over GW: ① strip inbound identity headers — FIRST, before anything reads them
    Note over GW: ② rate limit — cheap, and it protects everything after it
    Note over GW: ③ AuthN: resolve Session / validate Token → Principal
    Note over GW: ④ coarse AuthZ: route declared? role · scope · amr gate
    GW->>MW: forward + signed Principal assertion
    Note over MW: ⑤ verify the assertion itself (do not trust the hop)
    Note over MW: ⑥ CSRF check, co-located with session resolution for cookie auth
    Note over MW: ⑦ capability AuthZ: does the Principal hold the permission<br/>this handler declares? Undeclared → refuse.
    MW->>H: invoke
    H->>DB: ⑧ load the resource — the FIRST point at which it exists
    DB-->>H: resource {tenant, owner, state, amount}
    H->>PDP: ⑨ resource-level decision with the loaded attributes
    PDP-->>H: Permit / Deny + reason
    Note over H: ⑩ perform the effect, then audit decision + reason + deciding rule
    H-->>C: response
```

The four constraints: **stripping precedes reading** (a middleware that reads `X-User-Id` before stripping has already been fooled); **authentication precedes authorization** (there is no Principal to evaluate before step ③); **cheap precedes expensive** (rate limiting and route gates before signature verification before a resource load); and **the resource load precedes the resource-level decision**, which is not an optimization but a data dependency.

One consequence of the last constraint is worth stating plainly: **the resource-level check happens after work has been done.** The invoice was read. For a read endpoint that is harmless. For an expensive computation or an external call, the ordering means an unauthorized request can consume real resources before being denied — which is an argument for making the capability check at step ⑦ as precise as it can be without the resource, not an argument for moving step ⑨ earlier, which is impossible.

### Response-shaping is a fourth enforcement site

One placement that is easy to miss: the same Principal may be permitted to read a resource but not all of its fields. A support agent sees a customer record without the full payment instrument; an auditor sees the amount but not the note. Field-level filtering is an Enforcement Point, it lives at serialization time, and it is the one most often implemented as ad-hoc conditionals in a template or a mapper.

Two rules keep it honest. It is **filtering, not authorization**: the decision about whether the field may be seen is a Policy evaluation, and the serializer applies the result. And it must be **default-deny in shape** — a new field added to an entity should not automatically appear in every response, which means an explicit projection per audience rather than a blocklist of hidden fields. A blocklist fails the moment someone adds a column.

## Architecture / Flow

### Where the Enforcement Points sit across all three relationships

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        BR["Browser / mobile"]
        WH["Third-party webhook sender"]
    end
    subgraph EDGE["🛡️ EDGE — Enforcement Point 1"]
        GW["Gateway<br/>· header stripping · rate limits<br/>· AuthN → Principal<br/>· deny-by-default routing<br/>· route→role · scope · amr gates"]
        WHV["Webhook verifier<br/>· signature over raw bytes<br/>· timestamp freshness · replay guard<br/>(the only 'authentication' available<br/>on this path — ch.4)"]
    end
    subgraph MESH["🏢 INTERNAL — Enforcement Point 1b"]
        SC["Mesh sidecar<br/>· peer certificate verified<br/>· peer authorization:<br/>which SPIFFE ID may call this route"]
    end
    subgraph PROC["Service process"]
        subgraph MWL["Enforcement Point 2 — middleware"]
            MW["· verify the identity assertion itself<br/>· CSRF for cookie auth<br/>· capability check from the handler's<br/>  declared requirement<br/>· undeclared handler → refuse"]
        end
        subgraph BLL["Enforcement Point 3 — business logic"]
            BL["· tenancy · ownership · relationship<br/>· amount · resource state<br/>· step-up freshness<br/>· PER ITEM for batch operations"]
        end
        subgraph SER["Enforcement Point 4 — serialization"]
            SZ["field-level projection per audience,<br/>default-deny shape"]
        end
        subgraph DALL["Structural invariant"]
            DAL["data-access layer requires a tenant context —<br/>a query without one fails closed"]
        end
    end
    PDP["PDP<br/>evaluates Policy, returns<br/>Permit / Deny / NotApplicable /<br/>Indeterminate + reason"]
    AUD[("Audit store")]
    QC["Queue consumer / scheduled job<br/>⚠️ enters HERE — no gateway,<br/>no HTTP middleware"]

    BR --> GW
    WH --> WHV
    GW --> SC
    WHV --> MW
    SC --> MW
    MW --> BL
    BL --> DAL
    BL --> SZ
    QC -.->|"bypasses points 1 and 2 entirely"| BL
    GW --> PDP
    MW --> PDP
    BL --> PDP
    SZ --> PDP
    PDP -.->|"decision + reason + deciding rule"| AUD
```

Three placements this argues for explicitly:

**Every layer calls the same PDP.** Four Enforcement Points, one decision engine. That is what keeps the coarse gate at the edge and the fine check in the handler from drifting into two different interpretations of the same rule — and it is the PEP/PDP separation that [Part V, Chapter 2](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md) formalizes.

**The queue consumer's arrow enters at the business-logic layer.** It is drawn because it is the single most common way an authorization check is skipped in a system that has otherwise done everything right. The consumer must construct a Principal deliberately — either the propagated one from the message, verified, or an explicit system Principal with its own narrow Grants — and then take the same business-logic path.

**Webhook verification is an Enforcement Point on a path with no Principal to speak of.** There is no role check available, so the enforcement is signature, freshness, and replay, and the business validation afterwards treats the payload as data.

### The same request denied at three different depths

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant GW as Gateway
    participant MW as Middleware
    participant H as Handler
    participant PDP as PDP
    participant DB as Data store
    participant AUD as Audit store

    Note over C,GW: ── case 1: denied at the edge — cheapest, before any internal work ──
    C->>GW: POST /admin/roles/assign + Bearer <token, roles: [viewer]>
    GW->>PDP: route /admin/** requires platform_admin?
    PDP-->>GW: Deny (reason: role_not_held)
    GW->>AUD: denial at edge (principal, route, reason)
    GW-->>C: 403
    Note over GW: nothing internal was touched. No service saw the request.

    Note over C,MW: ── case 2: denied in middleware — route allowed, operation not ──
    C->>GW: POST /invoices/9f2/refund + Bearer <token, roles: [support_agent]>
    GW->>PDP: route allowed for support_agent?
    PDP-->>GW: Permit — the route is reachable by support agents
    GW->>MW: forward + signed Principal
    Note over MW: handler declares requiredPermission = invoice:refund
    MW->>PDP: does the Principal hold invoice:refund?
    PDP-->>MW: Deny (reason: permission_not_held)
    MW->>AUD: denial in middleware (principal, operation, reason)
    MW-->>C: 403
    Note over MW: the resource was never loaded — no DB work, no domain code ran

    Note over C,DB: ── case 3: denied in business logic — the only layer that could ──
    C->>GW: GET /invoices/9932 + Bearer <token, roles: [support_agent], tenant: acme>
    GW->>PDP: route allowed?
    PDP-->>GW: Permit
    GW->>MW: forward
    MW->>PDP: holds invoice:read?
    PDP-->>MW: Permit
    MW->>H: invoke
    H->>DB: load invoice 9932
    DB-->>H: {tenant: globex, owner: u_7781}
    H->>PDP: decide(principal, invoice:read, resource={tenant: globex, ...})
    PDP-->>H: Deny (reason: tenant_mismatch, deciding rule: T1)
    H->>AUD: denial in business logic (principal, resource, reason, rule)
    H-->>C: 403
    Note over H: Neither the gateway nor the middleware could have caught this.<br/>Both were correct and both said permit. The resource was the missing input.
```

The final note is the chapter compressed. In case 3 the two outer layers were not wrong and not lax — they were *blind*, in the specific sense that the fact needed to deny was not available to them. Removing the innermost check because "the gateway handles auth" removes the only layer that can see it.

The reverse also holds. In case 1 nothing internal was touched, and in case 2 no database work happened. Removing the outer layers because "the service checks anyway" means every unauthorized request consumes internal capacity, and — more importantly — it removes the two layers whose *declarations* are enumerable and whose defaults can be deny.

### Enforcement for the paths that skip HTTP

```mermaid
flowchart LR
    subgraph ASYNC["Non-HTTP entry points — the routine bypass"]
        Q["Queue message"]
        CRON["Scheduled job"]
        BATCH["Bulk import file"]
    end
    subgraph PRIN["Principal construction — deliberate, not incidental"]
        P1["Propagated Principal from the message envelope,<br/>signature VERIFIED — the originating human,<br/>so the action stays attributable"]
        P2["Explicit system Principal with its OWN narrow Grants,<br/>type WORKLOAD, no amr, no human claimed —<br/>for work that genuinely originates with the system"]
    end
    subgraph ENF["Same business-logic Enforcement Point"]
        E["decide(principal, action, resource) per item,<br/>and audit each decision"]
    end
    Q --> P1
    CRON --> P2
    BATCH --> P1
    P1 --> E
    P2 --> E
    BAD["❌ The two failure modes:<br/>① no Principal at all — 'it's an internal job,<br/>   so it can do anything'<br/>② a human's identity asserted without verification,<br/>   so a poisoned message impersonates anyone"]
```

An asynchronous path is a first-class request path and needs a Principal, a decision, and an Audit record like any other. The distinction that must be made explicitly is whether the work is *the human's, deferred* — in which case the propagated Principal is verified and used, and the action remains attributable — or *the system's own*, in which case an explicit workload Principal with its own narrow Grants is correct and pretending a human is behind it produces Audit records naming someone who was asleep.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Number of Enforcement Points | One (edge) / one (business logic) / all three | All three, plus serialization. Each catches a defect class the others structurally cannot see, and each catches the others' bypass paths. |
| Undeclared route or handler | Allow / refuse | Refuse at both layers. Deny-by-default is what converts a silent missing check into a deployment or local-test failure. The cost is declaring public endpoints explicitly. |
| Where the capability check lives | Inline in each handler / declared and enforced by middleware | Declared and enforced by middleware. Declarations are enumerable, which is what makes an authorization review or an "endpoints requiring `invoice:refund`" query possible. |
| Where the resource-level check lives | Middleware (loading the resource early) / business logic | Business logic, using the resource it already loaded. Middleware loading the resource means two reads and a time-of-check-to-time-of-use gap. |
| List and search endpoints | Trust developers to add the tenant predicate / structural tenant scoping in the data-access layer | Structural. Review does not scale to the nineteenth query, and one missed predicate on a list endpoint exposes every tenant's rows at API speed. |
| Batch operations | One decision for the batch / one per item | Per item, with per-item results. A single check plus a loop is a bulk cross-tenant write. |
| Business rules at the gateway | Encode them for uniformity / keep them in the service | Keep them in the service. The gateway has no resource, so a business rule there is a lie that looks enforced and drifts from the real rule. |
| Decision engine | Each layer implements its own checks / all layers call one PDP | One PDP, four Enforcement Points. Otherwise the coarse gate and the fine check become two interpretations of one rule. |
| Field-level filtering | Blocklist of hidden fields / explicit projection per audience | Explicit projection. A blocklist fails silently the moment a column is added. |
| Non-HTTP entry points | Treat as internal and trusted / construct a Principal deliberately | Construct one deliberately: the verified propagated Principal for deferred human work, an explicit workload Principal with narrow Grants for system work. |
| Denial responses | 403 everywhere / 404 when existence is confidential | 403 by default. 404 only where the resource's existence is itself confidential, and then consistently rather than case by case — inconsistency leaks the very fact it was meant to hide. |
| Audit on denial | Log permits only / record both, with reasons | Both, with the reason and the deciding rule. Denials are the signal that finds probing, misconfiguration, and missing Policies. |

## Interview Angle

- "Where do you put the authorization check?" is answered badly by picking one place. The strong answer is all three plus the reason: they differ in what they can see, so each catches a defect class the others cannot — route exposure, the forgotten permission check, and IDOR respectively.
- The sentence that carries the most weight: the resource-level check cannot happen before the resource is loaded, because it reads the resource's attributes. That single data dependency explains why edge-only enforcement is structurally insufficient rather than merely incomplete.
- Deny-by-default at two layers — undeclared route refused at the gateway, undeclared handler refused in middleware — is the structural control interviewers are hoping to hear, because the alternative failure is silent and passes tests.
- List endpoints are a strong follow-up to volunteer. There is no single resource to check, so the check *is* the query predicate, and the only durable fix is a data-access layer that fails closed without a tenant context.
- Naming the bypass paths — direct pod addressing, legacy load balancers, debug routes, queue consumers, scheduled jobs, internal method calls — and observing that enforcement on a path can be routed around while enforcement at the resource cannot, is the reasoning that justifies the layering rather than asserting it.
- Batch operations are a good precision test: per-item decisions, not one decision for the batch, and per-item results in the response.
- A weak answer treats the gateway as a security boundary that makes downstream checks unnecessary. The follow-up is always "what reaches the service without going through it," and something always does.
- Another weak answer puts ownership checks in middleware by loading the resource there. Naming the double read and the time-of-check-to-time-of-use gap shows the ordering constraint was understood rather than guessed.

## Key Takeaways

- An Enforcement Point applies a decision; the three candidate depths differ only in how much of the request they can see. The gateway sees route and Principal, middleware additionally sees the handler and its declared requirement, business logic additionally sees the loaded resource.
- The three are not redundant. The gateway is the only layer that catches route exposure, middleware is the only layer that catches a handler with no declared requirement, and business logic is the only layer that can catch IDOR and cross-tenant access.
- Each layer also covers the others' bypasses: an alternate route skips the gateway, and a queue consumer or scheduled job skips both outer layers. Enforcement on a path can be routed around; enforcement at the resource cannot.
- Deny-by-default at the declaration is the mechanism that matters most, because over-permitting is silent and passes tests while over-denying is loud and costs five minutes.
- Declarations are enumerable, which is what makes "which endpoints require this permission" and "which endpoints declare nothing" answerable — and the second query is an authorization review.
- Ordering is fixed by four constraints: strip before reading, authenticate before authorizing, cheap before expensive, and load the resource before the resource-level decision. The last is a data dependency, not a preference.
- Middleware must not load resources to check ownership: it produces two reads and a time-of-check-to-time-of-use gap, and the handler has the resource in hand anyway.
- List and search endpoints have no single resource, so the check is the query predicate. Structural tenant scoping in the data-access layer is the only fix that scales past the nineteenth query.
- Batch operations require a decision per item. One check plus a loop is a bulk cross-tenant write.
- All Enforcement Points call one PDP, so the coarse and fine checks cannot drift into two interpretations of the same rule. The code shapes that make each placement hard to forget — chained handlers, decorators, proxies — are [Part V](../../part-5-design-patterns/04-chain-of-responsibility-for-middleware/README.md).
- Next: [Scaling AuthN/AuthZ Services](../10-scaling-authn-authz-services/README.md) — what it costs to run these checks on every request in the system.
