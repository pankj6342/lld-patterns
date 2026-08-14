# Specification Pattern for Policy Rules

> `isOwner AND (isBusinessHours OR hasOverride)` — six named, individually testable predicates composed into one rule, each of which can say "I am the clause that denied this" and declare which attributes it needs before anything is fetched.

**Depends on:** [Authorization Models](../../part-1-foundations/04-authorization-models/README.md), [Policy](../../part-2-domain-model/06-policy/README.md), [PEP/PDP/PIP/PAP Pattern](../02-pep-pdp-pip-pap-pattern/README.md), [RBAC Engine Pattern](../01-rbac-engine-pattern/README.md), [Permission](../../part-2-domain-model/05-permission/README.md)
**Used by:** [Observer Pattern for Audit Events](../10-observer-pattern-for-audit-events/README.md), [Part VI — Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md), [Part VI — Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md), [Part VII — Optimization and Tradeoffs](../../part-7-interview-guide/04-optimization-and-tradeoffs/README.md)
**Trust relationship:** all three. A predicate over a [Principal](../../part-2-domain-model/02-principal/README.md), a resource, and the environment is evaluated identically for a human, a peer workload, and an external client. What differs is which claims a rule may rely on being present — `amr` and `auth_time` exist for humans and are absent for API-key clients — which is a reason for specifications to report `Unknown` rather than `false` when a claim they need is missing.

## Core Idea

[Authorization Models](../../part-1-foundations/04-authorization-models/README.md) wrote out the refund rule that RBAC cannot express: permit `invoice:refund` when the Principal holds `refund_approver`, **and** the tenants match, **and** the amount is within the Principal's limit, **and** the invoice is `SETTLED`, **and** it was created within 180 days, **and** the Principal used a phishing-resistant factor, **and** the Principal is not the invoice's creator. [Policy](../../part-2-domain-model/06-policy/README.md) then required three things of that rule which a single conditional cannot deliver: it must return **which clause** decided, it must be **testable including its denials**, and its **attribute dependencies must be visible** so the PIP can resolve them.

Written as one boolean expression, all three fail. A seven-clause `&&` returns `false` with no indication of which clause failed, cannot be unit-tested clause by clause, and hides its attribute dependencies inside whatever the expression happens to dereference.

The Specification pattern makes each clause a named object with three responsibilities: **evaluate**, **explain**, and **declare what it needs**. Composition operators build rules from them. The third responsibility is the one that makes this more than tidiness — because the attributes a rule needs, known before evaluation, are exactly the batch the [PIP](../02-pep-pdp-pip-pap-pattern/README.md) must resolve.

## Concept

### The tangle, and the four things it cannot do

```java
// the shape this pattern replaces
if (p.roles().contains("refund_approver")
        && inv.tenantId().equals(p.tenantId())
        && inv.amount().compareTo(limitService.limitFor(p.sub())) <= 0   // ← I/O inside the condition
        && inv.state() == SETTLED
        && inv.createdAt().isAfter(Instant.now().minus(180, DAYS))       // ← reads the clock
        && p.amr().contains("webauthn")
        && !inv.createdBy().equals(p.sub())) {
    // permit
}
```

| Cannot | Consequence |
|---|---|
| Say which clause failed | Every denial is a support ticket. The [Policy](../../part-2-domain-model/06-policy/README.md) requirement that a decision carry a reason is unmet by construction |
| Be tested clause by clause | The test suite covers combinations, so the 180-day boundary is tested once by accident and never again |
| Declare its attribute needs | `limitService` is called mid-expression, so the dependency is invisible until it times out in production |
| Be replayed | `Instant.now()` inside the condition makes the same inputs produce different outcomes, which destroys shadow evaluation and incident replay |

The last two rows are the ones that turn a style problem into an availability and auditability problem, and they are exactly what [Policy](../../part-2-domain-model/06-policy/README.md) forbids: rules do not fetch, and rules do not read the clock.

### One clause, one object, three responsibilities

```java
interface Specification {
    String name();                       // 'same_tenant' — becomes the reason code and the deciding rule
    Set<String> requiredAttributes();    // declared BEFORE evaluation, so the PIP can batch-resolve
    Outcome evaluate(DecisionRequest req);   // TRUE | FALSE | UNKNOWN — never throws for missing data
}
```

The vocabulary that results is small, reusable, and reads like the business requirement:

| Specification | Reads | Attribute cost |
|---|---|---|
| `HasPermission("invoice:refund")` | The Principal's resolved Permissions ([ch.1](../01-rbac-engine-pattern/README.md)) | None — already on the Principal |
| `SameTenant` | `principal.tenant`, `resource.tenant` | None — the handler holds the resource |
| `NotTheCreator` | `principal.sub`, `resource.createdBy` | None |
| `ResourceStateIs(SETTLED)` | `resource.state` | None |
| `CreatedWithin(180, DAYS)` | `resource.createdAt`, `request.evaluatedAt` | None — time is an input |
| `AmountWithinLimit` | `resource.amount`, `principal.refund_limit` | **One PIP call** |
| `HasPhishingResistantFactor` | `principal.amr` | None |
| `IsBusinessHours(zone)` | `request.evaluatedAt`, `tenant.timezone` | Cheap, cached |
| `HasApprovedOverride` | An override record for this request | **One PIP call** |

Two properties of this table are the design.

**Most specifications cost nothing.** They read facts the Principal and the loaded resource already carry, which is why an ABAC-style rule is not automatically expensive — only the two rows marked with a PIP call are, and knowing *which* two is only possible because each specification declares its needs.

**Names become reason codes.** `Deny(reason: "same_tenant", decidingRule: "refund_v3")` is the [Audit](../../part-2-domain-model/11-audit-log/README.md)-grade output that a boolean cannot produce. The names are stable identifiers, so support tooling and dashboards can key on them while descriptions stay editable.

### Composition, and the evaluation tree

```mermaid
flowchart TB
    ROOT["AND — rule refund_v3"]
    C1["HasPermission(invoice:refund)<br/>TRUE"]
    C2["SameTenant<br/>TRUE"]
    C3["ResourceStateIs(SETTLED)<br/>TRUE"]
    C4["NotTheCreator<br/>TRUE"]
    OR["OR"]
    C5["AmountWithinLimit<br/>FALSE — 42000 exceeds limit 25000"]
    C6["HasApprovedOverride<br/>FALSE — no override for this request"]
    RES["Result: FALSE<br/>reason: amount_over_limit_no_override<br/>failing leaves: AmountWithinLimit, HasApprovedOverride<br/>deciding rule: refund_v3<br/><br/>The decision names the two clauses that failed —<br/>which is what a support agent, an auditor,<br/>and the denied user each need."]
    ROOT --> C1
    ROOT --> C2
    ROOT --> C3
    ROOT --> C4
    ROOT --> OR
    OR --> C5
    OR --> C6
    ROOT --> RES
```

The result is a **tree of outcomes**, not a boolean, and the composition operators propagate reasons upward: an `AND` that fails reports its failing children; an `OR` that fails reports all of them, because any one of them succeeding would have permitted.

### Three-valued logic, and why it is not optional

A specification whose attribute could not be resolved returns `UNKNOWN`, never `FALSE`. Substituting `FALSE` converts an availability problem into a silent authorization change — the exact failure [PEP/PDP/PIP/PAP](../02-pep-pdp-pip-pap-pattern/README.md) forbids at the PIP.

The combinators then use Kleene three-valued logic, and the truth tables are what make `Indeterminate` compositional rather than special-cased:

| | `AND` | `OR` |
|---|---|---|
| `FALSE` with `UNKNOWN` | **FALSE** — one definite failure decides it, no matter what the unknown was | `UNKNOWN` |
| `TRUE` with `UNKNOWN` | `UNKNOWN` — cannot decide | **TRUE** — one definite success decides it |
| `UNKNOWN` with `UNKNOWN` | `UNKNOWN` | `UNKNOWN` |
| `NOT UNKNOWN` | `UNKNOWN` | — |

The first row is operationally valuable and easy to miss: when the tenant check has already failed, an unreachable refund-limit service does not matter. The rule denies, definitely, with reason `same_tenant` — a real denial rather than a 503. That means a PIP outage degrades only the decisions that actually depended on it, which is a materially better failure mode than "the attribute service is down, so everything is `Indeterminate`."

A root-level `UNKNOWN` maps to `Indeterminate`: fail closed **and** alert.

### Evaluation order is derived, not written

Because each specification declares `requiredAttributes()`, the evaluator can order children rather than trusting the author's sequence:

```mermaid
flowchart LR
    R["Rule: AND of seven specifications"]
    P1["① Partition by attribute cost<br/>zero-cost specs first —<br/>they read only the Principal<br/>and the loaded resource"]
    P2["② Evaluate the free ones.<br/>Any definite FALSE in an AND<br/>ends it here: no PIP call is made<br/>and no latency is paid."]
    P3["③ Union the requiredAttributes<br/>of what remains → ONE batch<br/>request to the attribute resolver<br/>with one timeout budget"]
    P4["④ Evaluate the rest<br/>against the resolved set"]
    R --> P1 --> P2 --> P3 --> P4
    N["Cheap-before-expensive, and one round trip instead of N.<br/>Both fall out of specs declaring their needs —<br/>neither requires the rule's author to think about it."]
    P4 --- N
```

This is the "cheap precedes expensive" ordering constraint from [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), applied inside a single rule and enforced by the evaluator rather than by convention. A hand-written `&&` chain has whatever order its author typed, and the expensive clause is frequently first because it is the interesting one.

### Two evaluation modes, deliberately different

Short-circuiting is right for enforcement and wrong for explanation, so both exist:

| Mode | Behaviour | Used for |
|---|---|---|
| **Enforce** | Short-circuit on the first definite result; skip unevaluated branches and their PIP calls | The request path. Minimum latency, minimum attribute fetching |
| **Explain** | Evaluate every leaf, report every outcome | Support tooling ("why was this denied?"), Policy test suites, shadow evaluation diffs, and admin previews |

`Explain` mode is what makes a Policy change reviewable: running the new rule in explain mode over recorded decision requests produces a per-clause diff rather than a permit/deny count. It costs more attribute fetches, which is acceptable because it is not on the request path.

One rule about explain output: **it is internal.** The denied caller receives a stable reason code chosen for what it may reveal; the full clause tree goes to Audit and to support tooling. A response body that reports "failed: `NotTheCreator`" discloses that the resource exists and who created it.

### What specifications must not become

| Temptation | Why it breaks the pattern |
|---|---|
| A spec that queries a repository | Reintroduces I/O in conditions: non-deterministic, unreplayable, invisible dependency, unbounded latency. Declare the attribute instead |
| A spec that reads `Instant.now()` | Same rule, and it also breaks shadow evaluation and incident replay. Time is an input (`evaluatedAt`) |
| A spec that emits an [Audit](../../part-2-domain-model/11-audit-log/README.md) event or increments a counter | Rules are evaluated speculatively — capability queries, explain mode, shadow evaluation. A spec with side effects cannot be evaluated twice safely |
| A spec that returns `Permit`/`Deny` | Specifications are **conditions**. Effect and the deny-overrides combining of whole rules belong to [Policy](../../part-2-domain-model/06-policy/README.md), one level up |
| A `Not(HasRole(...))` chain used as an exception mechanism | Exceptions are deny rules, and deny-overrides is what makes them safe. Encoding "except contractors" as negations inside a permit rule makes it order-sensitive and unreviewable |
| A spec parameterized by a lambda from the call site | Kills the name, the declared attributes, and the reusability. If the condition varies per call site, it is business logic, not Policy |

The fourth row is the level confusion worth stating twice: **specifications are the condition slot of a Policy rule.** Target, effect, reason, and combining sit above them, exactly as [Policy](../../part-2-domain-model/06-policy/README.md) modelled it. A specification framework that also decides permit versus deny has absorbed the combining algorithm and lost deny-overrides.

### When not to use this

The pattern has a floor and a ceiling.

**Below the floor:** two conditions do not need a combinator framework. `SameTenant AND HasPermission` written as two lines in a Policy rule is clearer than a composition tree, and the pattern's overhead buys nothing.

**Above the ceiling:** once rules must be authored or reviewed by people who do not deploy the service, a declarative DSL — Rego, CEL, or an XACML engine — beats hand-rolled specifications, because the DSL brings its own parser, evaluator, test tooling, and bundle versioning. [Policy](../../part-2-domain-model/06-policy/README.md)'s position holds: native predicates while the rule count is small and stable, a DSL once authorship leaves the engineering team.

Specifications are the well-engineered form of the native option. They are also, usefully, the **structure a DSL migration targets** — named clauses with declared attribute dependencies map onto Rego rules or CEL expressions almost mechanically, while a seven-clause `&&` does not.

### The limitation to state honestly

Specifications do not fix ABAC's structural weakness from [Authorization Models](../../part-1-foundations/04-authorization-models/README.md): **reverse queries remain hard.** "Who can refund invoice `9f2`" is still an enumeration over Principals, because a predicate is a function you call rather than a set you can index.

What the declared attributes *do* buy is a partial answer: the system can enumerate which attributes a rule depends on, which resources a rule targets, and — in explain mode over a sample — which clause most often denies. That is a diagnostic, not an index. A product whose core requirement is "show me everyone who can access this" wants ReBAC, not better predicates.

## Architecture / Flow

### Composition to decision, with the PIP batch drawn

```mermaid
sequenceDiagram
    autonumber
    participant H as Handler — PEP
    participant PDP as PDP
    participant SP as Specification tree (rule refund_v3)
    participant AR as Attribute resolver — PIP
    participant LS as Refund-limit service
    participant AUD as Audit store

    H->>PDP: decide(principal, invoice:refund, resource, evaluatedAt)
    PDP->>SP: evaluate in ENFORCE mode
    Note over SP: zero-cost leaves first:<br/>HasPermission TRUE · SameTenant TRUE ·<br/>ResourceStateIs TRUE · NotTheCreator TRUE ·<br/>CreatedWithin TRUE · HasPhishingResistantFactor TRUE
    SP->>PDP: remaining leaves need [principal.refund_limit, override.record]
    PDP->>AR: resolve BOTH in one batch, budget 50ms
    AR->>LS: limit for u_5512
    alt limit service unreachable
        LS--xAR: timeout
        AR-->>PDP: refund_limit unresolved · override absent
        Note over SP: AmountWithinLimit = UNKNOWN<br/>HasApprovedOverride = FALSE<br/>OR(UNKNOWN, FALSE) = UNKNOWN<br/>AND(TRUE…, UNKNOWN) = UNKNOWN
        PDP-->>H: Indeterminate (reason attribute_unavailable: principal.refund_limit)
        H->>AUD: INDETERMINATE — fail closed AND alert
    else limit resolved as 25000
        LS-->>AR: 25000
        AR-->>PDP: { refund_limit: 25000 }
        Note over SP: AmountWithinLimit = FALSE (42000 > 25000)<br/>HasApprovedOverride = FALSE<br/>OR = FALSE → AND = FALSE
        PDP-->>H: Deny (reason amount_over_limit_no_override,<br/>deciding rule refund_v3, failing leaves listed)
        H->>AUD: AUTHZ_DENY with reason, deciding rule, bundle version
        H-->>H: 403 with a stable reason code — clause detail stays internal
    end
```

The `UNKNOWN` propagation in the first branch is the pattern's payoff at its least obvious: nothing in the tree special-cases failure. `Indeterminate` emerges from the truth tables, which means a new clause added next year inherits the correct behaviour without its author having thought about outages.

### Where a specification tree sits in the four-component architecture

```mermaid
flowchart TB
    subgraph PAP["PAP"]
        A1["Rules composed from a NAMED,<br/>reviewed specification vocabulary"]
        A2["Test suite: one unit test per spec,<br/>plus rule-level cases INCLUDING denials"]
        A3["Shadow evaluation in EXPLAIN mode →<br/>per-clause diff, not a permit/deny count"]
        A1 --> A2 --> A3
    end
    subgraph PDPB["PDP"]
        B1["Rule = target + condition (the spec tree)<br/>+ effect + reason"]
        B2["Evaluator: cost-ordered, batched attributes,<br/>Kleene combinators, short-circuit in enforce mode"]
        B3["Combining across rules: deny-overrides<br/>— NOT the specs' job"]
        B1 --> B2 --> B3
    end
    subgraph PIPB["PIP"]
        C1["Resolves exactly the union of<br/>requiredAttributes of the leaves<br/>that still need to run"]
    end
    subgraph PEPB["PEP"]
        D1["Applies the decision · discharges obligations ·<br/>never contains a clause"]
    end
    A3 --> B1
    B2 <--> C1
    B3 --> D1
    N["The specification vocabulary is the shared language<br/>between the PAP (authoring) and the PDP (evaluating).<br/>Its size is a governance decision:<br/>a vocabulary nobody can enumerate is a DSL nobody documented."]
    PAP --- N
```

## Code

The interface, the combinators, and one composed rule.

```java
package com.handbook.authzrbac.policy.spec;

public enum Outcome { TRUE, FALSE, UNKNOWN }        // UNKNOWN = an attribute could not be resolved

public interface Specification {
    String name();                                  // stable reason code and deciding-rule fragment
    Set<String> requiredAttributes();               // declared up front → the PIP batches these
    Outcome evaluate(DecisionRequest req);          // pure: no I/O, no clock, no writes

    default Specification and(Specification other) { return new And(this, other); }
    default Specification or(Specification other)  { return new Or(this, other); }
    default Specification not()                    { return new Not(this); }
}

record And(Specification left, Specification right) implements Specification {
    public Outcome evaluate(DecisionRequest r) {
        Outcome l = left.evaluate(r);
        if (l == FALSE) return FALSE;                        // one definite failure decides it —
        Outcome x = right.evaluate(r);                        // an unreachable PIP no longer matters
        if (x == FALSE) return FALSE;
        return (l == TRUE && x == TRUE) ? TRUE : UNKNOWN;     // Kleene: TRUE ∧ UNKNOWN = UNKNOWN
    }
    public Set<String> requiredAttributes() { /* union of both sides */ }
    public String name() { return left.name() + "_and_" + right.name(); }
}

// The rule from Part I ch.4, as a composition instead of a seven-clause conditional:
Specification refundV3 =
    hasPermission("invoice:refund").and(sameTenant).and(resourceStateIs(SETTLED))
        .and(notTheCreator).and(createdWithin(180, DAYS)).and(hasPhishingResistantFactor)
        .and(amountWithinLimit.or(hasApprovedOverride));
// ...
```

Three details carry the weight. `And` returns `FALSE` as soon as one side is definitely false, so an unresolved attribute on the other side is irrelevant — that single line is what keeps a PIP outage from making every decision `Indeterminate`. `requiredAttributes()` composes as a union, so the evaluator can ask the resolver once for the whole tree. And the composed rule reads as the business requirement did, in the same order, with each clause independently unit-testable — including its boundary at 180 days.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Rule structure | One boolean expression / composed named specifications | Composed, once a rule has more than about three clauses. Below that the framework costs more than it returns. |
| Result of a clause | Boolean / three-valued with `UNKNOWN` | Three-valued. `FALSE` for an unresolved attribute turns an outage into a silent authorization change. |
| Combinator semantics | Short-circuit boolean / Kleene three-valued | Kleene, so `Indeterminate` emerges from the truth tables and a clause added later inherits correct outage behaviour for free. |
| Attribute resolution | Each clause fetches what it needs / clauses declare, evaluator batches | Declare and batch. One round trip, one timeout budget, and the dependency count is visible in the rule. |
| Evaluation order | As authored / derived from declared attribute cost | Derived. Zero-cost clauses first means a definite denial often costs no PIP call at all. |
| Evaluation mode | One mode / enforce (short-circuit) plus explain (evaluate all) | Both. Explain mode is what makes support tooling, test suites, and shadow-evaluation diffs possible without paying for them per request. |
| Explain output exposure | Return the clause tree to the caller / internal only, stable reason code outward | Internal. Clause detail discloses resource existence, ownership, and Policy structure. |
| Effect and combining | Specifications return permit/deny / specifications are conditions only | Conditions only. Absorbing the effect loses deny-overrides, which is what makes exceptions expressible. |
| Exceptions ("except contractors") | Negations inside permit rules / separate deny rules | Deny rules. Negations inside a permit rule are order-sensitive and unreviewable. |
| Side effects in clauses | Convenient logging and counters inside specs / strictly pure | Pure. Specs are evaluated speculatively for capability queries, explain mode, and shadow evaluation. |
| Vocabulary size | Grow specs freely / a governed, enumerable vocabulary | Governed. An unenumerable vocabulary is an undocumented DSL, and it becomes the shared language between authoring and evaluation. |
| Hand-rolled versus a DSL | Always specifications / specifications until authorship leaves engineering, then Rego or CEL | Specifications first, and their named-clause structure is what makes the later DSL migration mechanical. |
| Reverse queries | Expect specs to answer "who can do X" / accept that they cannot | Accept it. Predicates are called, not indexed. If reverse queries are the product's core, that is a ReBAC requirement. |

## Interview Angle

- The framing that lands: each clause is a named object that evaluates, explains, and declares its attribute needs. The third responsibility is what turns a style improvement into a latency and availability improvement, because the PIP can batch and the evaluator can order.
- Three-valued logic is the highest-signal detail. `UNKNOWN` for an unresolved attribute, plus `FALSE AND UNKNOWN = FALSE`, means a PIP outage degrades only the decisions that actually depended on it rather than making everything `Indeterminate`.
- Volunteering the two evaluation modes — short-circuit for enforcement, full evaluation for explanation — answers "how does support tell a user why they were denied" without inventing a parallel code path.
- Expect the level-confusion probe: should a specification return permit or deny? No — it returns a condition outcome, and effect plus deny-overrides combining live one level up in [Policy](../../part-2-domain-model/06-policy/README.md). Candidates who merge them lose the ability to express exceptions.
- Naming purity as a requirement rather than a preference, with the three consumers that depend on it — capability queries, shadow evaluation, incident replay — shows why "just call the service inside the predicate" is not a shortcut.
- Knowing when to stop is senior-level: two clauses need no framework, and once non-deployers author rules a DSL wins. Saying that specifications are the migration target for a DSL rather than a competitor to one is stronger still.
- A weak answer presents the pattern as a way to make conditionals prettier and stops there. The follow-ups that break it are "which clause denied?" and "what happens when the attribute service is down?"

## Key Takeaways

- One clause, one named object, three responsibilities: evaluate, explain, declare required attributes. The declaration is what lets the PIP batch and the evaluator order.
- A decision returns a tree of outcomes, not a boolean, so the reason code and the failing clauses are available for Audit, support tooling, and a stable outward reason.
- Clauses return `TRUE`, `FALSE`, or `UNKNOWN`. Substituting `FALSE` for an unresolved attribute converts an availability problem into a silent authorization change.
- Kleene combinators make `Indeterminate` compositional. `FALSE AND UNKNOWN = FALSE` means an already-failed tenant check produces a real denial even while the attribute service is down.
- Most clauses cost nothing, reading only the Principal and the loaded resource. Cost-ordered evaluation means a definite denial frequently costs no PIP call at all, and the remaining attributes are fetched in one batch with one timeout budget.
- Two modes: short-circuit for enforcement, evaluate-everything for explanation. Explain mode powers support answers, Policy test suites, and per-clause shadow-evaluation diffs — and its output stays internal.
- Clauses are pure. No repository calls, no clock reads, no counters, no audit writes, because rules are evaluated speculatively for capability queries and shadow evaluation.
- Specifications occupy the condition slot only. Effect, reason, and deny-overrides combining stay in [Policy](../../part-2-domain-model/06-policy/README.md), and exceptions are deny rules rather than negations inside permit rules.
- The vocabulary's size is a governance decision. Small and enumerable keeps it a shared language between the PAP and the PDP; unbounded makes it an undocumented DSL.
- Specifications do not fix reverse queries. "Who can refund this" remains an enumeration, and a product whose core need is that question has a ReBAC requirement.
- Next: [Proxy Pattern for Gateways](../09-proxy-pattern-for-gateways/README.md) — moving from how a decision is composed to what a component that enforces one on someone else's behalf actually is.
