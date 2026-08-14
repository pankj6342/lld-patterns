# Decorator for Permission Checks

> The requirement lives on the operation it protects, as a declaration a build step can read — `@RequiresPermission("invoice:refund")` — instead of as an `if` statement a developer has to remember to write for the nineteenth time.

**Depends on:** [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Permission](../../part-2-domain-model/05-permission/README.md), [RBAC Engine Pattern](../01-rbac-engine-pattern/README.md), [PEP/PDP/PIP/PAP Pattern](../02-pep-pdp-pip-pap-pattern/README.md), [Chain of Responsibility for Middleware](../04-chain-of-responsibility-for-middleware/README.md)
**Used by:** [Specification Pattern for Policy Rules](../08-specification-pattern-for-policy-rules/README.md), [Observer Pattern for Audit Events](../10-observer-pattern-for-audit-events/README.md), [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [Part VII — Common Mistakes](../../part-7-interview-guide/02-common-mistakes/README.md)
**Trust relationship:** all three. A declared Permission requirement on an operation is relationship-agnostic — the same handler may be reached by a browser Session, an internal caller propagating an end user, or an external client with a Scope-limited Token, and the requirement is identical in all three. What differs is only which claim satisfies it: a Role-derived Permission for humans and workloads, a Scope for external clients, which is why the declaration names a Permission and the engine decides what may satisfy it.

## Core Idea

[Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) named the middleware layer's unique value: it is the only layer that can catch **a handler with no permission check at all**. But it can only catch that if the requirement is *declared somewhere the enforcement layer can read* — and it left the declaration mechanism unspecified.

The Decorator pattern is that mechanism. The requirement is attached to the operation's declaration site, and an interceptor around the operation reads it and calls the engine. Two properties follow, and only the second is about enforcement:

- **Co-location.** The requirement is on the method it protects, so a reviewer reading the refund handler sees what refunding requires without navigating to a routing table.
- **Enumerability.** Declarations are machine-readable at build time. "Which operations require `invoice:refund`," "which operations declare nothing," and "did this pull request change which Permission protects refunds" are all queries — and the second one is an authorization review.

The pattern's failure modes are as instructive as its benefits, and the sharpest one is that a proxy-based decorator can be bypassed by a call that never leaves the object.

## Concept

### The pain: inline checks that the nineteenth call site omits

```java
public RefundResult refund(String invoiceId, Money amount) {
    if (!currentUser().getRoles().contains("refund_approver")) {   // ← imperative, per call site
        throw new ForbiddenException();
    }
    // ... 40 lines of business logic
}
```

Four defects, and the pattern addresses each differently:

| Defect | Consequence | Addressed by |
|---|---|---|
| The check is **invisible to tooling** | Nobody can list what the system's endpoints require without reading every method | The declaration is metadata, extractable at build time |
| The check is **omissible** | A new endpoint has no check and the happy path works, so tests pass | Deny-by-default: an undeclared operation is refused, and the omission is caught at startup |
| The check is **entangled with business logic** | It gets refactored, wrapped in a condition, or moved below a side effect | Interception happens strictly *before* the method body |
| The check names a **Role** | A catalog rename breaks it silently, and the disjunction grows per site | The declaration names a Permission, per [ch.1](../01-rbac-engine-pattern/README.md) |

The third row is the one that produces incidents rather than annoyance. An inline check that begins the method is correct until someone adds a cache write, an idempotency-key insert, or an outbound event above it — at which point unauthorized requests have side effects before being denied.

### The declaration is the artifact; the interceptor is plumbing

```java
@RequiresPermission("invoice:refund")
public RefundResult refund(InvoiceId id, Money amount) { /* business logic only */ }
```

The annotation is worth more than the interception it drives, for the same reason [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) argued declarations are worth more than the enforcement: it turns the authorization surface into data.

Three build-time uses follow, and they are the reason to prefer a declaration over an equivalent one-line call to the engine:

1. **A startup scan that refuses to boot.** Every operation reachable from a transport must carry `@RequiresPermission` or an explicit `@PublicEndpoint`. A handler with neither fails the application's startup, which converts the most common authorization breach class into an error the author sees in the first minute of local testing.
2. **An extracted authorization matrix.** Operation → required Permission → Roles that carry it → count of Principals holding those Roles. That table is what an access review actually needs, and it is generated rather than maintained.
3. **A CI diff.** A pull request that changes `@RequiresPermission("invoice:refund")` to `@RequiresPermission("invoice:read")` is a privilege change disguised as a refactor, and a matrix diff makes it reviewable by someone who was not reading that file.

The `@PublicEndpoint` marker deserves defending because it looks like bureaucracy. It is the mechanism that keeps "no declaration" from being ambiguous between "public" and "forgotten," and those two must never share a representation.

### What a declaration can and cannot express

This is the boundary that keeps the pattern from rotting into an embedded programming language.

**Can:** a static Permission (`invoice:refund`), a set with an all-or-any rule, a required authentication strength (`@RequiresAuthStrength(PHISHING_RESISTANT)`), an audit fidelity marker, a tenancy-required marker. All of these are constants — resolvable without loading anything, checkable at build time, and diff-able.

**Cannot:** anything that reads the resource. `@RequiresPermission("invoice:refund", condition = "#invoice.tenantId == principal.tenant")` looks like a small extension and is a bad trade for four reasons:

- The expression is **code without a compiler** — no type checking, no refactoring support, and a typo becomes a runtime failure at best and a permit at worst.
- It is **untestable in isolation**, so it will not be covered by the Policy test suite that [Policy](../../part-2-domain-model/06-policy/README.md) requires to include denials.
- It **forces the resource to be loaded before the method runs**, either by the framework (a second read, plus a time-of-check-to-time-of-use gap) or by binding to a request parameter, which is the identifier and not the resource — checking `#invoiceId` proves nothing about who owns invoice `9f2`.
- It **hides Policy from the PAP.** A condition in an annotation is deployed with code and is invisible to the Policy bundle, its versioning, and its shadow evaluation ([ch.2](../02-pep-pdp-pip-pap-pattern/README.md)).

The line to hold: **decorators declare capability requirements; resource-level conditions are Policy evaluated in the method body with the loaded resource** ([Specification Pattern](../08-specification-pattern-for-policy-rules/README.md)). A framework that supports rich expressions in annotations makes the wrong thing easy, and the correct response is a convention, enforced by review of the annotation vocabulary rather than by trusting individual judgement.

### The self-invocation bypass, and what it implies about placement

Proxy-based decoration — Spring AOP, most annotation frameworks — works by wrapping the object. A call that never crosses the proxy boundary is not intercepted:

```mermaid
flowchart TB
    subgraph OUT["Call from outside the object"]
        C1["HTTP handler / another bean"] --> PX["Proxy<br/>reads @RequiresPermission<br/>calls the engine"] --> M1["refund() body"]
    end
    subgraph IN["Call from INSIDE the same object"]
        M2["bulkRefund() body"] -.->|"this.refund(...) —<br/>no proxy in the path"| M3["refund() body<br/>⚠️ annotation never evaluated"]
    end
    NOTE["Consequence: a decorator is an ENTRY-POINT control.<br/>It is not a domain invariant, and it cannot be relied on<br/>to protect an operation from internal callers."]
    IN --> NOTE
```

Three consequences, all structural:

**Decorate entry points, not internal helpers.** The annotation belongs where a transport, a queue consumer, or a scheduler enters the application. Putting it on a deep domain method creates a false sense that the operation is protected however it is reached.

**Batch operations are the classic trap.** `bulkRefund()` iterating and calling `this.refund()` two hundred times performs zero permission checks and — worse — is exactly the shape [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) identifies as a bulk cross-tenant write. `bulkRefund` needs its own declaration *and* a per-item resource-level decision inside the loop.

**The resource-level check must not be a decorator at all.** It lives in the method body, where the resource is loaded, and therefore cannot be bypassed by any call path — which is the property that makes it the last line of defense.

### Return-value filtering: the decorator that should not exist

Frameworks offer a post-invocation variant — filter the returned collection according to a per-element condition. For list endpoints it is the wrong tool, and the reasons are not stylistic:

- It **loads the unfiltered result first**, so the database returned another tenant's rows into application memory. If the filter has a bug, or is applied after a `count`, the leak is complete.
- It **breaks pagination arithmetic.** Page 3 of 20 items becomes 14 items, totals are wrong, and clients paginate through inconsistent windows.
- It **cannot scale.** Filtering after loading means fetching rows in order to discard them, and the discard ratio is unbounded.

The correct control for lists is the one [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) and [Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md) both insist on: **structural tenant scoping in the data-access layer, so a query written without a tenant context fails closed.** The check *is* the query predicate. A post-filter decorator on a list endpoint is a plausible-looking substitute for the one control that actually works.

Field-level redaction is the legitimate post-invocation case, and it is better modelled as an **obligation** discharged by the serializer ([ch.2](../02-pep-pdp-pip-pap-pattern/README.md)) than as a decorator, because the decision about which fields an audience may see is Policy, not a static annotation.

### Composition, and its one ordering rule

Several decorators stack on one operation: permission, authentication strength, audit fidelity, idempotency, rate limit. Their order matters in exactly one respect — **every authorization decorator runs before any decorator with an effect.** An idempotency-key decorator that records the key before the permission check has written state on behalf of an unauthorized caller, and the retry of that request will be served from a cache entry created by a request that should have been refused.

Beyond that rule, the useful discipline is to keep the vocabulary small. Four or five annotation types, each corresponding to something the PDP can express, is a system a reviewer can read. Fifteen annotation types with overlapping semantics is a Policy language nobody documented.

### Decorator versus chain: the seam

| | [Chain](../04-chain-of-responsibility-for-middleware/README.md) | Decorator (this chapter) |
|---|---|---|
| Scope | Every request on a route class | One operation |
| Content | Transport-level checks: stripping, rate limits, Credential verification, Principal loading | The operation's own capability requirement |
| Declared where | A per-route-class composition, as data | At the operation's declaration site |
| Enforced by | The pipeline | An interceptor around the invocation |
| Bypassable by | An alternate route into the service, a non-HTTP entry point | An internal call that does not cross the proxy |
| Answers | "Is this request admissible at all?" | "What does *this* operation require?" |

They meet at one point: the chain's `RequireDeclaredPermission` link reads the same declaration the decorator carries. Implementations may enforce it in either place — the link is preferable when there is a single transport, the interceptor when operations are reachable from several transports (HTTP, gRPC, a queue consumer) and the requirement should travel with the method rather than with the route. What must not happen is the requirement being declared twice, in a routing table and an annotation, because the two will disagree and the weaker one will be the one that runs.

## Architecture / Flow

### Interception, and where the second check still has to live

```mermaid
sequenceDiagram
    autonumber
    participant CH as Chain (transport links)
    participant PX as Permission interceptor
    participant EN as RBAC engine
    participant H as refund() body
    participant DB as Data store
    participant PDP as PDP
    participant AUD as Audit store

    Note over CH: Principal exists — Authentication completed upstream
    CH->>PX: invoke refund(9f2, 42000) with Principal
    Note over PX: reads @RequiresPermission("invoice:refund")<br/>from the method's metadata
    PX->>EN: hasPermission(principal, "invoice:refund")
    alt not held
        EN-->>PX: Deny (reason permission_not_held)
        PX->>AUD: AUTHZ_DENY · operation · declared permission · reason
        PX-->>CH: 403 — the method body NEVER RAN, no side effects
    else held
        EN-->>PX: Permit (reason role_refund_approver)
        PX->>H: proceed
        H->>DB: load invoice 9f2
        DB-->>H: { tenant globex, amount 42000, state SETTLED }
        H->>PDP: decide(principal, invoice:refund, resource)
        PDP-->>H: Deny (reason tenant_mismatch, deciding rule T1)
        H->>AUD: AUTHZ_DENY with resource and deciding rule
        H-->>CH: 403
    end
```

The lower branch is the chapter's honest caveat drawn as a flow: the decorator permitted the call and the call was still refused, by a check the decorator structurally could not make. A codebase where every handler carries `@RequiresPermission` and no handler makes the second call has a complete-looking authorization surface and an IDOR on every resource endpoint.

### The declaration as a build artifact

```mermaid
flowchart TB
    SRC["Source: annotated operations"]
    SCAN["Build-time / startup scan of every<br/>transport-reachable operation"]
    G1{"Declaration present?"}
    FAIL["❌ Startup fails / build fails<br/>naming the operation.<br/>The omission costs five minutes<br/>instead of becoming an open endpoint."]
    MTX["Authorization matrix artifact:<br/>operation → required Permission →<br/>Roles carrying it → holder count"]
    CI["CI diff on the matrix:<br/>'this PR changes the Permission<br/>protecting invoice refunds'"]
    REV["Access review input:<br/>'which operations does<br/>support_agent reach?'"]
    ORPH["Orphan report:<br/>Permissions no operation requires ·<br/>Roles no operation needs"]
    SRC --> SCAN --> G1
    G1 -->|"no, and not marked public"| FAIL
    G1 -->|yes| MTX
    MTX --> CI
    MTX --> REV
    MTX --> ORPH
```

The orphan report is an underrated by-product. Permissions that no operation requires are dead vocabulary that still appears in Roles under review, and Roles that grant only dead Permissions are pure review noise — both are prunable only because the declarations are enumerable.

## Code

The annotation, and the interceptor reduced to what it must do.

```java
package com.handbook.authzrbac.declarative;

@Retention(RUNTIME) @Target(METHOD)
public @interface RequiresPermission {
    String[] value();                       // 'invoice:refund' — Permissions, never Role names
    Mode mode() default Mode.ALL;           // ALL or ANY when several are listed
    enum Mode { ALL, ANY }
}

@Retention(RUNTIME) @Target(METHOD)
public @interface PublicEndpoint { String justification(); }   // absence must never mean 'public'

@Aspect
final class PermissionInterceptor {
    private final RbacEngine engine;
    private final AuditPublisher audit;      // Observer — ch.10
    // ...

    @Around("@annotation(required)")
    Object enforce(ProceedingJoinPoint call, RequiresPermission required) throws Throwable {
        Principal principal = PrincipalContext.require();        // absent → 401, never an anonymous default
        for (String permission : required.value()) {
            Decision d = engine.hasPermission(principal, permission);
            if (!(d instanceof Decision.Permit) && required.mode() == Mode.ALL) {
                audit.authorizationDenied(principal, call.getSignature().toString(), permission, d);
                throw new AuthorizationDeniedException(reasonOf(d));   // Indeterminate → 503 at the boundary
            }
        }
        return call.proceed();               // the body has NOT run until this line
    }
}
// A separate startup validator asserts: every transport-reachable operation carries
// @RequiresPermission or @PublicEndpoint — otherwise the application refuses to start.
// ...
```

Four things those lines commit to. `value()` holds Permissions, so a Role rename is a catalog change rather than a code change. `PrincipalContext.require()` throws rather than returning an anonymous Principal, because a default-anonymous Principal is how a decorated method quietly serves unauthenticated callers. The Audit emission goes through a publisher rather than being written inline, per [Observer](../10-observer-pattern-for-audit-events/README.md). And `call.proceed()` is the last statement, which is the whole guarantee: no side effect in the method body can precede the check.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Where the requirement lives | Inline `if` in the method / a declaration at the operation | Declaration. Inline checks are invisible to tooling, omissible, and drift below side effects added later. |
| Missing declaration | Treated as public / refuses to start | Refuses to start. "Public" and "forgotten" must not share a representation, hence an explicit public marker with a justification. |
| Declaration content | Permission names / Role names | Permissions. Role names in annotations make a catalog rename a multi-service code change. |
| Resource conditions in annotations | Expression language (`#invoice.tenantId == ...`) / capability only | Capability only. Expressions are code without a compiler, untestable in the Policy suite, invisible to the PAP, and they bind to the identifier rather than the loaded resource. |
| Return-value filtering for lists | `@PostFilter` on the collection / structural tenant scoping in queries | Query-level scoping. Post-filtering means the database already returned other tenants' rows, and it breaks pagination arithmetic. |
| Field redaction | An annotation per field set / a Policy obligation discharged by the serializer | Obligation. Which fields an audience may see is a decision, not a constant. |
| Decoration target | Entry points / any service method | Entry points. Proxy-based interception is bypassed by self-invocation, so a decorator is not a domain invariant. |
| Batch methods | Rely on the per-item method's annotation / declare on the batch and decide per item inside | Declare on the batch **and** decide per item. `this.refund()` in a loop performs zero checks and is a bulk cross-tenant write. |
| Decorator ordering | Any order / all authorization decorators before any effectful one | Authorization first. An idempotency or rate-limit decorator that records state before the check has written on behalf of an unauthorized caller. |
| Annotation vocabulary | Grow it as needs appear / four or five types mapping to PDP concepts | Small and mapped. Fifteen overlapping annotations are an undocumented Policy language. |
| Enforcement location | Chain link only / interceptor only / both reading one declaration | One declaration, enforced in one place — the link for a single transport, the interceptor when operations are reachable from several. Declaring it twice guarantees divergence, and the weaker declaration is the one that runs. |
| Relationship to resource checks | Decorator is sufficient / decorator plus a mandatory in-body decision | Both, always. A fully-annotated codebase with no in-body decisions has an IDOR on every resource endpoint. |

## Interview Angle

- The high-signal framing is that the annotation's value is *enumerability*, not brevity: a build-time scan that refuses to start on an undeclared operation turns the most common authorization breach class into a five-minute local failure.
- Volunteering the self-invocation bypass — `this.refund()` inside `bulkRefund()` skipping the proxy entirely — is the detail that most cleanly separates people who have shipped annotation-driven authorization from people who have read the documentation.
- Expect a push toward expression languages in annotations ("can't you just check ownership there?"). The strong answer names four specific costs and then relocates the check: capability declaratively, resource conditions in the body with the loaded resource.
- `@PostFilter` on a list endpoint is a good trap to refuse. The reasons are concrete — rows already left the database, pagination totals break, discard ratio is unbounded — and the alternative is structural tenant scoping in the data-access layer.
- Decorator ordering relative to effectful interceptors (idempotency keys, rate-limit counters) is a subtle point that shows the interception model was understood as a stack rather than a decoration.
- The comparison question — "decorator or middleware chain?" — is answered badly by choosing. The chain owns transport-level checks for every request on a route class; the decorator owns one operation's capability requirement; they meet at one link, and the requirement is declared exactly once.
- A weak answer presents annotations as complete authorization. The follow-up is always the resource: "the Principal holds `invoice:refund` and the invoice belongs to another tenant — which annotation caught that?"

## Key Takeaways

- The declaration, not the interception, is the deliverable. It co-locates the requirement with the operation and makes the authorization surface machine-readable.
- An undeclared operation must fail startup, and "public" must be an explicit marker with a justification. "No declaration" cannot be allowed to mean two different things.
- Declarations name Permissions, never Roles, so catalog renames stay catalog changes.
- Declarations express capability only. Resource conditions in an annotation expression language are untyped, untested, invisible to the Policy bundle, and bind to an identifier rather than to the loaded resource.
- The interceptor runs strictly before the method body, which is what stops side effects added later from preceding the check — the failure mode of the inline `if`.
- Proxy-based decoration is bypassed by self-invocation, so decorators are entry-point controls, not domain invariants. Batch methods must declare their own requirement and decide per item inside the loop.
- Return-value filtering on lists is the wrong control: the rows already left the database and pagination breaks. Structural tenant scoping in the query layer is the fix. Field redaction belongs to a Policy obligation at serialization.
- Authorization decorators run before any decorator with an effect, or unauthorized requests leave idempotency and rate-limit state behind.
- Build-time extraction gives an authorization matrix, a CI diff on privilege changes, an access-review input, and an orphan report for dead Permissions — all by-products of the declaration being data.
- A fully-annotated codebase is still IDOR-vulnerable without the in-body resource decision. The decorator answers "may they ever," never "may they this one."
- Next: [Delegation and Impersonation Pattern](../06-delegation-and-impersonation-pattern/README.md) — what these checks must evaluate when the Principal is one party acting on behalf of another.
