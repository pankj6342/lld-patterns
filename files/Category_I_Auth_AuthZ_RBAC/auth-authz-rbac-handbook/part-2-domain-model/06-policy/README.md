# Policy

> The general form of an Authorization Decision. A Role check is a Policy whose condition happens to be role membership — which is why RBAC, ABAC, and ReBAC are one entity in this model rather than three subsystems.

**Depends on:** [Permission](../05-permission/README.md), [Role](../04-role/README.md), [Principal](../02-principal/README.md), [Authorization Models](../../part-1-foundations/04-authorization-models/README.md)
**Used by:** [Grant and Delegation](../10-grant-and-delegation/README.md), [Audit Log](../11-audit-log/README.md), [Domain Model Consolidated](../12-domain-model-consolidated/README.md), [Part III — Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Part V — PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Part V — Specification Pattern for Policy Rules](../../part-5-design-patterns/08-specification-pattern-for-policy-rules/README.md), [Part VI — Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md)
**Trust relationship:** all three — a Policy is evaluated identically for a human, a workload, and an external client Principal; what differs is which claims the condition can rely on being present

## Core Idea

A **Policy** is a rule, or set of rules, evaluated against a [Principal](../02-principal/README.md), a requested action, a resource, and the environment, producing permit or deny with a reason.

Its value as a domain concept is generalization. `hasRole("refund_approver")` scattered across nineteen call sites and `invoice.amount <= principal.refund_limit` buried in a service method are the same kind of thing: a condition over available facts producing an effect. Naming that thing lets it be authored, versioned, reviewed, tested, and explained — and it lets RBAC, ABAC, and ReBAC be three *condition kinds* inside one model rather than three systems that have to be integrated.

This chapter models the Policy. The component decomposition that evaluates it — Enforcement Point, Decision Point, Information Point, Administration Point — is [Part V, Chapter 2](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), and deliberately not built here.

## Concept

### Anatomy

Every Policy, in every system that has one, decomposes into four parts. The names differ (XACML says target/condition/effect/obligation; cloud IAM says resource/condition/effect; OPA says a rule body and a result) and the structure does not.

```mermaid
flowchart LR
    subgraph POL["One Policy rule"]
        T["Target<br/>which requests does this rule<br/>even apply to?<br/>action = invoice:refund"]
        C["Condition<br/>a boolean over the available facts<br/>— this is where RBAC / ABAC / ReBAC<br/>differ, and only here"]
        E["Effect<br/>PERMIT or DENY<br/>— the two are not symmetric"]
        R["Reason<br/>a stable identifier explaining<br/>why, returned WITH the decision"]
        T --> C --> E --> R
    end
    subgraph IN["Decision request — the only inputs"]
        I1["Principal: sub, type, tenant,<br/>roles, scopes, amr, auth_time,<br/>delegation chain"]
        I2["Action: invoice:refund"]
        I3["Resource: id, type, owner,<br/>tenant, state, amount"]
        I4["Environment: now, source IP,<br/>request id"]
    end
    IN --> POL
    POL --> OUT["Decision:<br/>Permit | Deny | NotApplicable | Indeterminate<br/>+ reason + which rule decided"]
```

**Target** exists for efficiency and for reviewability: it lets an evaluator skip rules that cannot apply, and it lets a human ask "which rules govern refunds?" and get a short list. A Policy with no target is a Policy that must be read in full to know whether it matters.

**Condition** is the only part that varies between authorization models. Everything else in this diagram is identical for RBAC, ABAC, and ReBAC.

**Effect** is permit or deny, and the asymmetry is the subject of the combining section below.

**Reason** is part of the result, not a log line. `Deny(reason: "tenant_mismatch")` is debuggable, auditable, and safe to surface in a support tool; a bare `false` generates support load forever and makes [Audit](../11-audit-log/README.md) records unusable. This is cheap at the start and intrusive to retrofit, because retrofitting means touching every rule.

### The three models are three condition kinds

One business requirement, written three ways. The requirement: *a senior support agent may refund an invoice in their own tenant, under their limit, that they did not create.*

| Condition kind | How it reads | What it needs available | Where it fails |
|---|---|---|---|
| **RBAC** — role membership | `principal.roles ∋ "refund_approver"` | Nothing but the Principal — no I/O | Cannot express the tenant match, the limit, or the not-the-creator clause. Answers "may agents refund" and never "may this agent refund this" |
| **ABAC** — attribute predicate | `principal.roles ∋ "refund_approver" ∧ resource.tenant = principal.tenant ∧ resource.amount ≤ principal.refund_limit ∧ resource.state = SETTLED ∧ resource.created_by ≠ principal.sub` | Resource attributes, plus `refund_limit` from somewhere | Reverse queries: "who can refund invoice 9f2" requires enumerating Principals |
| **ReBAC** — relationship reachability | `∃ path: principal —member→ team —owns→ account —contains→ invoice`, and the relation implies `refund` | A relationship graph, consistent with application writes | Value conditions (amount ≤ limit) are not relationships and must be expressed some other way |

The rows are not alternatives to choose between once. The realistic Policy for this requirement uses all three condition kinds in one rule: a role check because that is how job function is modelled, attribute predicates for the amount and state, and — if the product has account teams — a relationship check for "is this agent assigned to this account." The reason this book insists on Policy as the unifying entity is that a system which treats them as separate mechanisms ends up with the role check in middleware, the attribute check in a service method, and the relationship check in a repository query, so that **no single artifact states the rule** and no reviewer can confirm it.

The corollary about the RBAC row is worth restating in domain terms because [Authorization Models](../../part-1-foundations/04-authorization-models/README.md) made it the chapter's central claim: RBAC is not a weaker system than ABAC, it is a Policy whose condition reads only the Principal. That is exactly why it is cheap (no I/O, evaluable at the edge, fits in a Token) and exactly why it cannot express ownership. A "pure RBAC" system is a system whose ownership conditions were written somewhere other than in a Policy.

### Combining: deny by default, explicit deny wins

Multiple rules apply to one request, and they disagree. The combining algorithm is a design decision with real consequences, and only one choice is defensible.

```mermaid
flowchart TB
    REQ["Decision request:<br/>Priya · invoice:refund · invoice 9f2"]
    REQ --> R1["Rule A (PERMIT)<br/>role refund_approver → matched"]
    REQ --> R2["Rule B (PERMIT)<br/>role finance_controller → not applicable"]
    REQ --> R3["Rule C (DENY)<br/>contractors may not move money<br/>→ matched"]
    REQ --> R4["Rule D (PERMIT)<br/>amount ≤ limit ∧ state = SETTLED → matched"]
    R1 --> COMB["Combine: deny-overrides"]
    R2 --> COMB
    R3 --> COMB
    R4 --> COMB
    COMB --> OUT["DENY<br/>reason: contractor_money_movement<br/>deciding rule: C<br/><br/>Two permits did not outvote one deny.<br/>Nothing accumulates against a deny."]
```

Two rules, both non-negotiable:

**Deny by default.** "No rule matched" resolves to deny, not permit. A Policy set where absence means permission is not an authorization system — it is a system where forgetting to write a rule is a grant, and forgetting is the normal failure mode. This is [Chapter 1](../../part-1-foundations/01-understanding-authentication-and-authorization-systems/README.md)'s asymmetry applied to rule authoring: over-permitting is silent.

**Explicit deny overrides permit.** An accumulation of permits never outvotes one deny. Additive-only models — where privilege is a union and there is no way to say "except" — cannot express "contractors may not move money regardless of role," and every real Policy set eventually needs an exception of exactly that shape. The alternative combining algorithms (first-applicable, permit-overrides) are used in some systems and both have the same defect: the decision depends on rule order or on rule count, which means adding an unrelated permit rule can change an existing decision.

The cost of deny-overrides is honest and should be stated: a broad deny rule is hard to debug ("why can nobody refund?") and hard to remove safely once other rules have grown around it. The mitigation is the reason field — a denial that names the deciding rule turns a mystery into a lookup — plus a hard limit on how many deny rules exist, since deny rules are the ones with unbounded reach.

### Four outcomes, not two

A decision has four possible results, and collapsing them to a boolean loses the one that matters operationally.

| Outcome | Meaning | Maps to |
|---|---|---|
| **Permit** | A permit rule matched and no deny rule did | Proceed |
| **Deny** | A deny rule matched | 403, with the reason |
| **NotApplicable** | No rule targeted this request at all | 403 — deny by default. But it is a *different* signal from Deny: it usually means a Policy is missing rather than that access was refused, and it should be alertable |
| **Indeterminate** | A rule targeted the request but could not be evaluated — an attribute source was unreachable, a graph query timed out, a Policy bundle failed to parse | 403, **and** an error signal. This is the fail-closed case from [Chapter 1](../../part-1-foundations/01-understanding-authentication-and-authorization-systems/README.md) |

Indeterminate is the outcome that distinguishes a modelled Policy from a boolean function. When `principal.refund_limit` comes from a service that is down, the honest answer is not "false" — it is "cannot decide," which fails closed *and* pages someone, because a silent flood of denials during a dependency outage is indistinguishable from a policy change and gets diagnosed hours late. [Part IV, Chapter 10](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md) works through when a stale cached attribute is a better answer than Indeterminate, which is a real and uncomfortable tradeoff.

NotApplicable deserves its own signal for the mirror-image reason: an endpoint whose action no rule targets is almost certainly an endpoint whose Policy was never written — the "missing permission check" defect, surfaced as data rather than discovered by a researcher. Deny-by-default routing, where an endpoint with no declared Policy is refused, is this outcome turned into a structural control ([Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)).

### A Policy is software, and must be treated as such

The moment authorization logic moves from scattered `if` statements into named Policy artifacts, it acquires software's needs and software's failure modes. This is the cost side of the generalization, and it is frequently undersold:

- **Versioning and atomic activation.** A decision evaluates exactly one Policy version. Half-applied changes produce decisions no version would have produced — the aggregate invariant from [Chapter 1](../01-entities-aggregates-relationships/README.md).
- **Testing.** A Policy set needs a test suite of (Principal, action, resource) → expected decision cases, and the suite must include denials. A change that only makes permits pass has not been tested.
- **Staged rollout with shadow evaluation.** Evaluate the new version alongside the current one, record disagreements, ship when the diff is understood. This is the only safe way to change a broad rule, because a mistaken predicate is a silent authorization change across the whole system, and its blast radius — unlike a Role assignment's — is not visible in a list of members.
- **Review by someone who can read it.** A Policy expressed in a DSL that only three engineers understand is not reviewable, which removes the main advantage of having named it. This is the argument for keeping the common cases declarative and boring even when the language permits cleverness.
- **Determinism.** Same inputs, same decision. Time and source IP are *inputs* to evaluation, supplied in the decision request; a Policy that calls `now()` internally cannot be replayed, which makes it untestable and makes an Audit record unverifiable.
- **No side effects.** A Policy evaluates; it does not write. A rule that increments a counter or sends a notification cannot be evaluated twice safely, and evaluators legitimately evaluate speculatively (capability maps for UI rendering, shadow evaluation, dry runs).

The last two are boundaries rather than best practices. A Policy that is non-deterministic or effectful cannot participate in shadow evaluation, capability queries, or replay-based incident reconstruction, and losing those three is losing most of the reason to have modelled Policy at all.

## Architecture / Flow

Evaluation, drawn once. Component names are deliberately generic here — the vocabulary for these boxes is established in [Part V, Chapter 2](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md).

```mermaid
sequenceDiagram
    autonumber
    participant H as Business service (enforcement site)
    participant DB as Data store
    participant EV as Policy evaluator
    participant CAT as Role/Permission catalog (cached)
    participant ATT as Attribute source

    Note over H: Principal already exists — Authentication is done.<br/>Nothing is permitted yet.
    H->>EV: decide(principal, action=invoice:refund, resource=null)
    EV->>CAT: permissions of principal.roles, scope-aware
    CAT-->>EV: expanded permission set (cached, TTL-bounded)
    EV-->>H: Permit — capability exists (reason: role_refund_approver)
    Note over H: coarse check passed — the resource is still unknown,<br/>so ownership and tenancy cannot have been checked yet
    H->>DB: load invoice 9f2
    DB-->>H: { tenant: acme, amount: 42000, state: SETTLED, created_by: u_7781 }
    H->>EV: decide(principal, action, resource=invoice 9f2)
    EV->>ATT: principal.refund_limit
    alt attribute source unreachable
        ATT--xEV: timeout
        EV-->>H: Indeterminate (reason: attribute_unavailable)
        Note over H: fail closed → 403, and raise an error signal:<br/>a denial flood during an outage must not look like policy
    else attribute available
        ATT-->>EV: 50000
        Note over EV: evaluate matched rules, combine deny-overrides
        EV-->>H: Permit (reason: within_limit_settled_not_creator,<br/>deciding rules: A, D)
    end
    H->>H: perform the refund
    Note over H: Audit: principal + action + resource +<br/>decision + reason + deciding rule + grant id
```

Three structural points the diagram fixes, each of which recurs for the rest of the book.

**Evaluation happens twice, and the second time is unavoidable.** The first call answers "does this Principal have the capability at all," which is cheap and can happen at the edge or in middleware. The second answers "for *this* resource," and it cannot happen before the resource is loaded. This is the same two-call shape as [Part I, Chapter 2](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), now with the second call reading resource attributes that only the service holding the resource can supply — the structural reason edge-only enforcement is never sufficient.

**Every attribute the condition reads is a dependency in the request path.** `principal.refund_limit` looks free when written in a rule and is a network call at runtime. The count of such attributes is the count of things that can make the decision Indeterminate, which is why ABAC's expressiveness has an availability price and why attribute sources need caching with an explicit staleness budget.

**The reason travels with the decision into Audit.** "Denied because `tenant_mismatch`, deciding rule C" is what makes the record answer the question [Audit Log](../11-audit-log/README.md) exists to answer. A record saying "403" answers nothing.

## Code

The decision type, because a closed result set is the difference between a Policy that can be reasoned about and a boolean that cannot.

```java
package com.handbook.authzrbac.policy;

public sealed interface Decision {
    record Permit(String reason, List<String> decidingRules) implements Decision {}
    record Deny(String reason, List<String> decidingRules) implements Decision {}
    record NotApplicable() implements Decision {}          // no rule targeted this request
    record Indeterminate(String reason) implements Decision {}  // could not evaluate — fail closed AND alert
}

public interface Policy {
    boolean appliesTo(DecisionRequest request);   // target
    Decision evaluate(DecisionRequest request);   // condition + effect + reason
}

// A rule reads only what the request carries. No now(), no I/O of its own, no writes.
public record DecisionRequest(
    Principal principal,
    String action,                        // 'invoice:refund'
    Optional<ResourceRef> resource,       // empty on the pre-load capability check
    Map<String, Object> attributes,       // resolved by the caller, not fetched by the rule
    Instant evaluatedAt                   // time is an input, so decisions replay identically
) {}
// ...
```

Four choices in twenty lines. `sealed` makes the four-outcome set closed, so a `switch` over decisions cannot silently ignore `Indeterminate` — the outcome most likely to be dropped. `reason` and `decidingRules` are mandatory on both terminal outcomes, so explainability cannot be omitted at authoring time. `resource` is `Optional`, encoding that the pre-load check is a legitimate, distinct call rather than a degenerate one. And `evaluatedAt` is passed in, which is what makes shadow evaluation and replay possible.

## Data Shape

Policies are Catalog entities, versioned and activated as a set. Whether the rule body is a row, a file in a repository, or a compiled bundle is a deployment choice; the metadata is the same either way.

```
policy_bundles                 -- the unit of atomic activation; a decision reads exactly one
  id            uuid PK
  version       int            -- monotonic; activation is a pointer swap, never in-place edit
  status        text           -- DRAFT | SHADOW | ACTIVE | SUPERSEDED
  activated_at  timestamptz
  activated_by  uuid           -- a privilege change; audited like any other
  content_hash  text           -- what was actually evaluated, for replay and audit verification

policies                       -- one rule, belonging to one bundle version
  id            uuid PK
  bundle_id     uuid FK
  name          text           -- stable; this is what a decision's deciding_rule references
  target_action text            -- 'invoice:refund' or a segment wildcard
  effect        text           -- PERMIT | DENY
  condition     jsonb/text     -- expression or DSL source
  reason_code   text           -- returned with the decision; stable across rewordings
  description   text           -- what a reviewer reads
```

The two columns that carry the design are `content_hash` and `reason_code`. The hash makes an Audit record verifiable: a decision that says "bundle v41, hash abc123" can be replayed against the exact rules that produced it, which is what makes an incident reconstruction defensible rather than approximate. The `reason_code` is stable and machine-readable, so support tooling and dashboards can key on it while the human-readable description is free to change.

Everything else is deliberately thin. Storing rules as rows in a relational table is one option and usually the wrong default — Policy is software, so a versioned repository with a review process and a test suite fits it better than a table with an admin CRUD screen. The table above is the *metadata* that must exist regardless of where the rule bodies live.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Combining algorithm | First-applicable / permit-overrides / deny-overrides | Deny-overrides, deny by default. The alternatives make the decision depend on rule order or rule count, so adding an unrelated permit can change an existing outcome. |
| Result type | Boolean / permit-deny / four outcomes with reasons | Four outcomes with reasons. Indeterminate is the difference between "denied" and "could not decide," and conflating them means a dependency outage is diagnosed as a policy change. |
| Where ownership and tenancy checks live | Business logic `if` statements / Policy conditions | Policy conditions. Scattered checks cannot be reviewed, tested, or explained, and the nineteenth call site is the one that omits them. |
| Policy language | Native code predicates / a declarative DSL (Rego, CEL, XACML) | Native predicates while the rule count is small and stable; a DSL once rules must be authored or reviewed by people who do not deploy the service. Adopting a DSL early buys an engine nobody needs; adopting it late means a migration. |
| Attribute resolution | Rules fetch what they need / the caller resolves and passes attributes in | Passed in. It keeps rules deterministic and replayable, makes the dependency count visible, and puts caching and timeouts in one place. |
| Evaluation location | One central authorization service / in-process with distributed Policy bundles | In-process with versioned distributed bundles for hot paths; central service for rules needing data only it holds. A network call per decision is a latency and availability tax on every request — see [Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md). |
| Policy change process | Admin UI edits applied live / versioned artifact with shadow evaluation | Versioned with shadow evaluation. A mistaken predicate is a silent system-wide authorization change whose blast radius, unlike a Role assignment's, is not visible in any member list. |
| Explaining denials to callers | Bare 403 / a stable reason code | Reason code, chosen for what it reveals. Internal support tooling gets the deciding rule; the external response gets a code that does not disclose resource existence or policy structure. |

## Interview Angle

- The reframing that scores: RBAC, ABAC, and ReBAC are three *condition kinds* inside one Policy structure — target, condition, effect, reason — rather than three systems. It immediately explains why a real design uses all three in one rule and why "we're an RBAC shop" is a statement about the common case, not the architecture.
- Deny-by-default plus explicit-deny-overrides should be volunteered with the reason: additive-only permission models cannot express "except contractors," and every Policy set eventually needs an exception of that shape.
- Four outcomes, not two, is the highest-signal detail in the chapter. Naming Indeterminate — an attribute source is down, so the decision fails closed *and* alerts — demonstrates having operated an authorization system during a dependency outage.
- Expect "how do you change a policy safely?" The answer is a versioned bundle, shadow evaluation against production traffic, a diff of disagreements, then atomic activation. "We'd test it in staging" misses that the risk is silent and system-wide.
- Insisting that every decision returns a reason, and that the reason lands in Audit alongside the deciding rule and Policy version hash, connects Policy to the last link of the causal chain. Most candidates stop at permit/deny.
- A weak answer describes a Policy that calls out to fetch attributes and reads the clock internally. Naming determinism and side-effect-freedom as requirements — because capability queries, shadow evaluation, and replay all depend on them — is a strong one.

## Key Takeaways

- A Policy is target + condition + effect + reason, evaluated against Principal, action, resource, and environment. Only the condition differs between RBAC, ABAC, and ReBAC, which is why they belong in one model.
- RBAC is a Policy whose condition reads only the Principal. That is why it is free to evaluate and why it can never express ownership — a "pure RBAC" system has its ownership rules written somewhere that is not a Policy.
- Deny by default; explicit deny overrides any number of permits. Order-dependent and permit-overriding combining algorithms let an unrelated new rule change an existing decision.
- There are four outcomes: Permit, Deny, NotApplicable, Indeterminate. NotApplicable usually means a missing Policy and should be alertable; Indeterminate means the decision could not be computed and must fail closed *and* raise an error, or a dependency outage will be misdiagnosed as a policy change.
- Every attribute a condition reads is a runtime dependency. Attributes are resolved by the caller and passed in, so rules stay deterministic, replayable, and testable, and the dependency count stays visible.
- Evaluation happens twice per request — once before the resource is loaded for the capability, once after for ownership and tenancy — and the second call cannot be moved to the edge.
- Policy is software: versioned bundles, atomic activation, a test suite that includes denials, and shadow evaluation before activation. A mistaken predicate is a silent authorization change with no visible member list.
- Every decision carries a reason and the deciding rule into [Audit](../11-audit-log/README.md). A boolean makes denials undebuggable and audit records unusable.
- Next: [Session](../07-session/README.md) — the first Carrier entity, with a lifecycle of its own.
