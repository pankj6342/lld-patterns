# Chain of Responsibility for Middleware

> `checkAuth()` did nine things and returned a boolean. The chain does nine things in nine links, each of which can stop the request with a typed rejection that names what failed — and the type system, not a code reviewer, keeps them in the right order.

**Depends on:** [Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Principal](../../part-2-domain-model/02-principal/README.md), [Strategy Pattern for AuthN Providers](../03-strategy-pattern-for-authn-providers/README.md), [PEP/PDP/PIP/PAP Pattern](../02-pep-pdp-pip-pap-pattern/README.md)
**Used by:** [Decorator for Permission Checks](../05-decorator-for-permission-checks/README.md), [Proxy Pattern for Gateways](../09-proxy-pattern-for-gateways/README.md), [Observer Pattern for Audit Events](../10-observer-pattern-for-audit-events/README.md), [Part VI — Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md), [Part VI — Microservices mTLS + JWT Mesh](../../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md)
**Trust relationship:** all three, with different link sets. A UI-to-service chain includes CSRF and Session resolution links that an internal chain does not; an internal chain includes a peer-identity link and an assertion-verification link that the browser path does not; an inbound external chain (webhooks) has a signature-and-replay link and no Principal-producing link at all. The *pattern* is identical and the *composition* is per relationship, which is precisely why the links must be separable.

## Core Idea

[Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md) opened this book with a specific bug: a middleware that verifies a Token's signature, finds it valid, and lets the request through. The defect is not a missing line — it is that **one function was asked to be six checks**, so its single boolean result could not distinguish "the signature is wrong" from "the Token expired" from "this Principal lacks the Permission," and its author had no structural reason to notice that the last two were never written.

[Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) then fixed the *ordering* — strip before reading, authenticate before authorizing, cheap before expensive, load the resource before the resource-level decision — but left the ordering as a convention that a chain of ten `if` blocks may or may not respect.

Chain of Responsibility is the code shape that makes both problems structural rather than behavioural. **One link, one check, one typed rejection.** A link either passes an enriched context to the next link or terminates the chain with a `Rejection` that names itself. The chain is data — a declared list — so it is enumerable, per-route composable, and testable link by link.

## Concept

### One link, one job, one rejection type

The links of a realistic UI-to-service chain, with what each one checks and what it rejects with. This table is the chapter: the discipline is that **no cell contains two things**.

| # | Link | Checks | Rejects with |
|---|---|---|---|
| 1 | `StripInboundIdentityHeaders` | Nothing — it *removes* `X-User-Id`, `X-Roles`, and every header the edge is authoritative for | Never rejects. It must run first, because a later link that reads a spoofed header has already been fooled |
| 2 | `RateLimit` | Request budget per source, per Identity once known | `TooManyRequests(retryAfter)` → 429 |
| 3 | `CredentialPresentation` | Is a Credential of an allowed kind present for this route ([ch.3](../03-strategy-pattern-for-authn-providers/README.md))? | `NoCredential` → 401, or `MechanismNotAllowedHere` → 401 |
| 4 | `VerifyCredential` | Signature, `iss`, `aud`, `exp`/`nbf`, key id, revocation state, Session lookup | `CredentialInvalid`, `TokenExpired`, `TokenRevoked` → 401 |
| 5 | `LoadPrincipal` | Resolves Identity → tenant, `(role, scope)` pairs, Scopes, `amr`, privilege version | `IdentityDisabled` → 401, `PrincipalUnavailable` → **503**, not 401 |
| 6 | `CsrfGuard` (cookie auth only) | Origin/token match for state-changing methods | `CsrfCheckFailed` → 403 |
| 7 | `RequireDeclaredPermission` | The handler declares a Permission and the Principal holds it ([ch.1](../01-rbac-engine-pattern/README.md)) | `PermissionNotHeld` → 403, `NoRequirementDeclared` → **500/deny**, deliberately |
| 8 | `RequireAuthStrength` | `amr` and `auth_time` satisfy the route's step-up requirement | `StepUpRequired(challenge)` → 401 with a challenge, not a bare 403 |
| 9 | `EstablishTenantContext` | Binds the Principal's tenant into the data-access scope so queries fail closed without it | `TenantContextMissing` → 500/deny |

Five observations that follow directly from the table, and each is a position:

**Link 1 rejects nothing and must still be first.** Header stripping is not a check; it is the precondition that makes every later check meaningful. A chain where stripping is link 4 has three links reading attacker-controlled input.

**`PrincipalUnavailable` is 503, not 401.** When the Grant store is unreachable, the request has not failed authentication — the system could not determine authorization inputs. This is `Indeterminate` from [Policy](../../part-2-domain-model/06-policy/README.md), surfaced at the chain: fail closed *and* signal an error, because a flood of 401s during a dependency outage gets diagnosed as a credential problem.

**`NoRequirementDeclared` denies.** A handler that declares no Permission is refused rather than served, which is deny-by-default at the declaration and the single highest-value property of the chain per [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md).

**Step-up rejects with a challenge, not a refusal.** `StepUpRequired` carries what the client must do next. Collapsing it into 403 makes a recoverable state look terminal and produces support tickets instead of a WebAuthn prompt.

**The resource-level check is not in the chain.** It cannot be: the resource does not exist yet. It happens in the handler, with the resource in hand, and this is the one boundary the chain must not try to cross — a link that loads the resource to check ownership produces two reads and a time-of-check-to-time-of-use gap.

### The chain, drawn

```mermaid
flowchart TB
    REQ["Inbound request"]
    L1["① StripInboundIdentityHeaders<br/>removes X-User-Id, X-Roles, X-Tenant<br/>REJECTS: nothing — but must precede<br/>every link that reads a header"]
    L2["② RateLimit<br/>checks: budget per source and Identity<br/>REJECTS: TooManyRequests → 429"]
    L3["③ CredentialPresentation<br/>checks: a Credential of a route-allowed kind<br/>REJECTS: NoCredential · MechanismNotAllowedHere → 401"]
    L4["④ VerifyCredential<br/>checks: signature · iss · aud · exp/nbf · kid ·<br/>revocation · Session lookup<br/>REJECTS: CredentialInvalid · TokenExpired ·<br/>TokenRevoked → 401"]
    L5["⑤ LoadPrincipal<br/>resolves: tenant · role-scope pairs · scopes ·<br/>amr · privilege version<br/>REJECTS: IdentityDisabled → 401 ·<br/>PrincipalUnavailable → 503 AND alert"]
    L6["⑥ CsrfGuard — cookie auth only<br/>checks: origin and token for unsafe methods<br/>REJECTS: CsrfCheckFailed → 403"]
    L7["⑦ RequireDeclaredPermission<br/>checks: handler's declared Permission is held<br/>REJECTS: PermissionNotHeld → 403 ·<br/>NoRequirementDeclared → DENY, on purpose"]
    L8["⑧ RequireAuthStrength<br/>checks: amr and auth_time vs route requirement<br/>REJECTS: StepUpRequired + challenge → 401"]
    L9["⑨ EstablishTenantContext<br/>binds tenant into the data-access scope<br/>REJECTS: TenantContextMissing → DENY"]
    H["Handler<br/>loads the resource, then makes the<br/>resource-level decision — NOT a link,<br/>because the resource does not exist upstream"]
    OUT["Response"]
    STOP["Typed Rejection<br/>· names the link that rejected<br/>· carries a stable reason code<br/>· maps to exactly one status<br/>· emitted to Audit as AUTHN_FAILURE<br/>  or AUTHZ_DENY"]
    REQ --> L1 --> L2 --> L3 --> L4 --> L5 --> L6 --> L7 --> L8 --> L9 --> H --> OUT
    L2 -.-> STOP
    L3 -.-> STOP
    L4 -.-> STOP
    L5 -.-> STOP
    L6 -.-> STOP
    L7 -.-> STOP
    L8 -.-> STOP
    L9 -.-> STOP
    NOTE["Boundary between links ④ and ⑤:<br/>Authentication ends at ④ · a Principal EXISTS after ⑤ ·<br/>Authorization begins at ⑦.<br/>Nothing is permitted merely by reaching ⑥."]
    L5 --- NOTE
```

The note is the pattern's answer to the opening bug. In a monolithic `checkAuth()` there is no place to put that note, because there is no boundary — which is why the function's author could believe a valid signature was the end of the work.

### Ordering is a type problem, not a review problem

A declared list of links is only as good as its order, and "someone reordered the chain" is a defect a reviewer will miss. The structural fix is to make the context type change as the chain progresses, so a link that needs a Principal **cannot compile** in a position before the link that produces one:

```mermaid
flowchart LR
    C1["RawContext<br/>headers · path · peer cert<br/>NO identity fields at all"]
    C2["VerifiedCredentialContext<br/>+ verified claims<br/>still NO Principal"]
    C3["AuthenticatedContext<br/>+ Principal (non-null by type)"]
    C1 -->|"links 1-3 operate here"| C2
    C2 -->|"link 4 verifies, link 5 resolves"| C3
    C3 -->|"links 6-9 REQUIRE this type"| H["Handler"]
    N1["RequireDeclaredPermission takes an<br/>AuthenticatedContext parameter.<br/>Placing it before LoadPrincipal is a<br/>compile error, not a security incident."]
    C3 --- N1
```

This is the same technique as data-carrying states in the sibling State-Machine handbook, applied to a pipeline: the fields that are meaningless at a stage do not exist at that stage. A single `Context` object with a nullable `principal` field re-admits the whole class of bug — a link reads `ctx.principal` before it is set, gets `null`, and the `null` is interpreted as "anonymous, which is fine for this route."

### Short-circuit semantics: three rules

**First rejection wins and terminates.** No link after a rejection runs. This is not just efficiency: a link that runs after a failed authentication is operating on an unauthenticated request and will eventually be given a `null` Principal to work with.

**A link never downgrades a rejection into a pass.** The tempting shape — "if the permission check fails, continue and let the handler decide" — reintroduces the missing-check defect with extra steps.

**A link never "continues on error."** A `catch (Exception e) { /* log and proceed */ }` inside a chain link is the fail-open bug in its most common disguise. An unexpected exception in an authorization link is `Indeterminate`: deny and alert.

One deliberate exception worth naming: **rejections are recorded before the response is written**, which means the [Audit](../../part-2-domain-model/11-audit-log/README.md) emission is not a link that can be skipped by an earlier short-circuit. Implementations put it outside the chain, wrapping it — the chain returns a `Rejection`, the wrapper records it and maps it to a status. That inversion is what stops "we log denials" from being true for only the last three links.

### Composition per route, deny-by-default

Chains are declared, not hard-coded, and different route classes get different compositions:

| Route class | Links | Notes |
|---|---|---|
| `/console/**` (UI-to-service) | 1-9 | The full chain, including CSRF and step-up |
| `/api/v1/**` (external clients) | 1,2,3,4,5,7,9 | No CSRF (no cookies accepted), Scope check inside link 7 |
| `/internal/**` (service-to-service) | 1,2,4′,5,7,9 | 4′ verifies the peer certificate *and* the propagated assertion — the hop is its own [Trust Boundary](../../part-1-foundations/07-trust-boundaries/README.md) |
| `/webhooks/{partner}` | 1,2,4″ | 4″ is signature-over-raw-bytes plus timestamp freshness plus replay guard. There is no Principal-producing link, so links 5-9 are absent by design |
| `/health`, `/metrics` | 1,2 + explicit `public` declaration | Public is declared, never defaulted |

Two properties of this table are the point. **A route with no declared chain gets the strictest chain**, not an empty one — an unlisted route must not be a route with no checks. And the compositions are **enumerable**: "which routes run without `RequireDeclaredPermission`" is a query, and that query is an authorization review.

### The bypass problem the chain cannot solve

A chain is enforcement on a *path*, and paths can be routed around. [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) drew the arrows: a queue consumer, a scheduled job, or an internal method call enters below the HTTP middleware and no link runs.

The honest structural response is not to make the chain more clever. It is:

- **The asynchronous path gets its own chain.** A message consumer runs a composition — verify the envelope's signed Principal assertion, load the Principal, establish tenant context — because those checks are needed regardless of transport. The chain abstraction is reusable here precisely because it is not HTTP-specific.
- **The resource-level check in the handler is never skipped**, because it is the one Enforcement Point every entry path shares.

A chain that is written against a servlet filter API rather than against a transport-neutral context is a chain that cannot be reused for the queue path, and that is the most common reason the queue path ends up with no checks at all.

### Chain versus Decorator

Both put a check outside the handler body, and they answer different questions:

| | Chain of Responsibility (this chapter) | [Decorator](../05-decorator-for-permission-checks/README.md) |
|---|---|---|
| Applies to | Every request on a route class, regardless of endpoint | One method or endpoint, declaratively |
| Knows about | Transport-level facts: headers, Credentials, the route | The operation's own requirement: `invoice:refund` |
| Composition unit | An ordered list per route class | An annotation at the declaration site |
| Answers | "Is this request admissible at all?" | "What does *this* operation require?" |

They are complementary, and the seam is link 7: the chain *enforces* a requirement the decorator *declares*. Systems that build only the chain end up with a routing table full of permission strings maintained separately from the handlers they protect; systems that build only decorators have no place for stripping, rate limiting, or Credential verification.

## Architecture / Flow

### One request, one rejection, and what gets recorded

```mermaid
sequenceDiagram
    autonumber
    participant C as Client (public internet)
    participant W as Chain wrapper (records and maps)
    participant L1 as Strip + RateLimit
    participant L4 as VerifyCredential
    participant L5 as LoadPrincipal
    participant L7 as RequireDeclaredPermission
    participant EN as RBAC engine / PDP
    participant AUD as Audit store

    C->>W: POST /console/invoices/9f2/refund + Cookie sid + X-Roles: admin
    W->>L1: RawContext
    Note over L1: X-Roles is DELETED here. Nothing downstream can read it.
    L1-->>W: pass
    W->>L4: RawContext
    Note over L4: Session lookup · not expired · not revoked
    L4-->>W: pass → VerifiedCredentialContext
    W->>L5: VerifiedCredentialContext
    L5->>EN: resolve Grants for u_5512 in tenant acme
    EN-->>L5: roles [(support_agent, tenant:acme)] · amr [pwd] · pv 8
    L5-->>W: pass → AuthenticatedContext (Principal exists — nothing permitted yet)
    W->>L7: AuthenticatedContext
    Note over L7: handler declares requiredPermission = invoice:refund
    L7->>EN: hasPermission(principal, invoice:refund)
    EN-->>L7: Deny (reason permission_not_held)
    L7-->>W: Rejection { link: RequireDeclaredPermission,<br/>code: permission_not_held, status: 403 }
    Note over W: the chain STOPS. Links 8 and 9 do not run.<br/>The handler is never invoked. No resource was loaded.
    W->>AUD: AUTHZ_DENY · principal · action · reason ·<br/>rejecting link · request id
    W-->>C: 403 (opaque body — the reason code stays internal)
```

Two things this makes concrete. The rejection **names the link**, which is the pipeline equivalent of Policy's "deciding rule" and turns "why did I get a 403?" from an investigation into a lookup. And the recording happens in the wrapper, outside the chain, so no short-circuit can skip it.

### The same chain shape on three relationships

```mermaid
flowchart TB
    subgraph UI["UI-to-service chain"]
        U1["strip → rate limit → cookie presented?<br/>→ Session valid? → Principal →<br/>CSRF → permission → strength → tenant"]
    end
    subgraph SS["Service-to-service chain"]
        S1["strip → rate limit →<br/>peer certificate verified (mTLS) AND<br/>propagated assertion verified →<br/>Principal (sub = end user, act = caller) →<br/>permission → tenant"]
        S2["⚠️ the hop is its own trust boundary:<br/>the assertion is re-verified here,<br/>never trusted because it arrived internally"]
    end
    subgraph EX["Inbound external chain (webhook)"]
        E1["strip → rate limit →<br/>HMAC over RAW bytes + timestamp freshness<br/>+ replay guard → treat payload as DATA"]
        E2["⚠️ no Principal-producing link exists.<br/>Links that would authorize a Principal are<br/>ABSENT, not stubbed to permit."]
    end
    COMMON["Shared by all three:<br/>· one link one job<br/>· typed rejections that name the link<br/>· first rejection terminates<br/>· unknown route gets the strictest chain<br/>· resource-level decision stays in the handler"]
    UI --> COMMON
    SS --> COMMON
    EX --> COMMON
```

The webhook column's warning is the one that gets violated: a team reuses the console chain for the webhook path, finds that link 5 cannot produce a Principal, and replaces it with a stub that returns a synthetic `system` Principal holding broad Grants. The correct shape is that those links are *absent* and the payload is authorized as data by business validation, per [Service-to-External-Service Auth Architecture](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md).

## Code

The link interface and the closed rejection set. Nothing else in the pattern needs code.

```java
package com.handbook.authzrbac.pipeline;

public sealed interface Rejection {
    String link();          // which link rejected — the pipeline's 'deciding rule'
    String reasonCode();    // stable, for Audit and support tooling
    record Unauthenticated(String link, String reasonCode) implements Rejection {}          // → 401
    record Forbidden(String link, String reasonCode) implements Rejection {}                // → 403
    record StepUpRequired(String link, String reasonCode, Challenge challenge) implements Rejection {} // → 401 + challenge
    record Throttled(String link, String reasonCode, Duration retryAfter) implements Rejection {}      // → 429
    record Undecidable(String link, String reasonCode) implements Rejection {}              // → 503, fail closed AND alert
}

// Links are generic over the context type, so ordering is enforced by the compiler:
// a link needing AuthenticatedContext cannot be placed before the link that produces one.
public interface Link<I extends RequestContext, O extends RequestContext> {
    String name();
    Either<Rejection, O> apply(I context);   // no exceptions for control flow, no boolean
}

// The composed chain is DATA — declared per route class, and therefore enumerable.
// Chain<RawContext> consoleChain = Chain.of(strip, rateLimit, presentation, verify, loadPrincipal,
//                                           csrf, requirePermission, requireStrength, tenantContext);
// ...
```

Four decisions in those lines. `Rejection` is sealed, so the status mapping is exhaustive and `Undecidable` cannot be quietly folded into `Forbidden` — the one merge that makes a dependency outage look like a policy change. Every rejection carries `link()`, so a denial is traceable to its checker. The two type parameters make the ordering constraint a compile-time property rather than a comment above a list. And `Either` rather than an exception keeps rejection a *returned value*, so the wrapper can record it before mapping it — exceptions thrown from links get caught by framework handlers that do not know to audit.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Granularity | One `checkAuth()` / one link per check | One per check. A single function cannot express which of six checks failed, and its author has no structural prompt that two of them were never written. |
| Rejection representation | Boolean or thrown exception / typed sealed rejection | Typed. Boolean loses the reason, and a thrown exception is caught by a framework handler that maps it to a status without auditing it. |
| Context typing | One mutable context with a nullable `principal` / a type per stage | A type per stage. A nullable Principal is read before it is set, and `null` gets interpreted as "anonymous, which is fine here." |
| Unexpected exception in a link | Log and continue / deny and alert | Deny and alert (`Undecidable` → 503). "Continue on error" is fail-open wearing a `catch` block. |
| Unknown or undeclared route | Empty chain / strictest chain | Strictest. An unlisted route must not be a route with no checks, and public endpoints are declared explicitly. |
| Audit of rejections | Emitted by each link / emitted by a wrapper around the chain | Wrapper. Per-link emission means the links added last are the ones that forget, and a short-circuit can skip the emitter. |
| Resource-level ownership | Add a link that loads the resource / keep it in the handler | Handler. A loading link means two reads and a time-of-check-to-time-of-use window, and the handler has the resource anyway. |
| Step-up | Reject with 403 / reject with a challenge | Challenge. A recoverable state presented as terminal generates support tickets rather than a WebAuthn prompt. |
| Chain definition | Hard-coded in framework configuration / declared data per route class | Declared data. "Which routes skip the permission link" must be a query, because that query is an authorization review. |
| Transport coupling | Written against the HTTP filter API / against a transport-neutral context | Transport-neutral, so the queue and scheduled-job paths can reuse it. HTTP-coupled chains are why async paths end up unchecked. |
| Chain versus decorator | Pick one / chain enforces, decorator declares | Both, meeting at the permission link. Chain-only puts permission strings in a routing table far from the handlers; decorator-only has nowhere to put stripping and Credential verification. |

## Interview Angle

- The strongest opening is to name the conflation before describing the fix: one function returning a boolean cannot distinguish an invalid signature from a missing Permission, which is exactly why the authorization checks were never written in the classic bug.
- Volunteering that header stripping is link 1 and rejects nothing demonstrates having reasoned about ordering rather than listing checks. The follow-up — "what if it runs later?" — has a one-sentence answer: everything before it read attacker-controlled input.
- Distinguishing 401, 403, 429, 401-with-challenge, and **503** is a precision test. The 503 case (`PrincipalUnavailable` / `Undecidable`) is the one candidates miss, and it is the difference between diagnosing a dependency outage in minutes and in hours.
- `NoRequirementDeclared` being a denial rather than a pass is the deny-by-default property interviewers are hoping to hear, because the alternative failure is silent and passes tests.
- Making chain order a compile-time property via a per-stage context type is a senior-level answer to "how do you stop someone reordering the middleware?" The weaker answer is "code review and tests."
- Expect the bypass follow-up: queue consumers and scheduled jobs. The right answer gives the async path its own chain over a transport-neutral context and keeps the resource-level check in the handler as the one Enforcement Point every path shares.
- A weak answer puts the ownership check in the chain by loading the resource in middleware. Naming the double read and the time-of-check-to-time-of-use gap shows the data dependency was understood.

## Key Takeaways

- One link, one check, one typed rejection. The monolithic `checkAuth()` fails not because it is long but because a single boolean cannot say which of six checks failed — which is why two of them were never written.
- The chain has an explicit internal boundary: Authentication ends when the Credential is verified, a Principal exists after it is loaded, and Authorization begins at the permission link. Nothing is permitted merely by reaching a later link.
- Rejections are typed and name the rejecting link, mapping to exactly one status each: 401, 403, 429, 401-with-challenge, and 503 for undecidable. Folding undecidable into forbidden makes an outage look like a policy change.
- Header stripping runs first and rejects nothing. Every link before it would be reading attacker-controlled input.
- A per-stage context type makes ordering a compile error rather than a review finding. A single context with a nullable Principal reintroduces the bug the pattern exists to prevent.
- First rejection terminates, no link downgrades a rejection to a pass, and no link continues on error. `catch` and proceed is fail-open in disguise.
- Audit emission wraps the chain rather than living inside links, so a short-circuit cannot skip it and new links cannot forget it.
- Chains are declared data, composed per route class, with the strictest chain as the default for anything undeclared — and the compositions are enumerable, which is what makes an authorization review possible.
- The resource-level ownership decision is not a link. It requires the loaded resource and belongs in the handler, which is also the only Enforcement Point that queue consumers and scheduled jobs share.
- Write links against a transport-neutral context so the asynchronous paths can reuse the chain. HTTP-coupled chains are the reason those paths end up with no checks.
- Next: [Decorator for Permission Checks](../05-decorator-for-permission-checks/README.md) — where the requirement that link 7 enforces is actually declared.
