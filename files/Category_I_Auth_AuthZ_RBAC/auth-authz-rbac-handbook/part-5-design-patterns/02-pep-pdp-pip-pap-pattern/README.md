# PEP/PDP/PIP/PAP Pattern

> Four components with unfortunate acronyms that answer four genuinely different questions: where is the decision applied, where is it computed, where do the facts come from, and who is allowed to write the rules. RBAC and ABAC are both instances of this one decomposition.

**Depends on:** [Policy](../../part-2-domain-model/06-policy/README.md), [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md), [RBAC Engine Pattern](../01-rbac-engine-pattern/README.md)
**Used by:** [Chain of Responsibility for Middleware](../04-chain-of-responsibility-for-middleware/README.md), [Decorator for Permission Checks](../05-decorator-for-permission-checks/README.md), [Specification Pattern for Policy Rules](../08-specification-pattern-for-policy-rules/README.md), [Proxy Pattern for Gateways](../09-proxy-pattern-for-gateways/README.md), [Part VI — Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md), [Part VI — Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
**Trust relationship:** all three. The decomposition is identical for a browser request, an internal service hop, and an inbound third-party call — what changes is *how many* PEPs a single user action passes through (one at the edge, one per internal hop) and which PIP attributes are available at each. A PEP in a mesh sidecar and a PEP inside a handler are the same role played at different depths.

## Core Idea

[Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) ended on a requirement it deliberately did not implement: four Enforcement Points — gateway, middleware, business logic, serialization — must all call **one** decision engine, or the coarse gate at the edge and the fine check in the handler drift into two different interpretations of the same rule. [Policy](../../part-2-domain-model/06-policy/README.md) added two more unimplemented requirements: every attribute a condition reads is a runtime dependency that must be resolved *somewhere*, and Policy is software that must be authored, versioned, shadow-evaluated, and activated *by someone*.

Those three loose ends are exactly the three components that sit behind the Enforcement Point. The XACML decomposition names all four:

- **PEP** — Policy Enforcement Point: where the decision is *applied*.
- **PDP** — Policy Decision Point: where the decision is *computed*.
- **PIP** — Policy Information Point: where the facts a decision needs *come from*.
- **PAP** — Policy Administration Point: where the rules are *authored, reviewed, and activated*.

The pattern's claim is that these four are independently deployable, independently scalable, and independently failure-prone, and that a system which has not separated them has silently merged at least two — usually the PDP into the PEP (so every service has its own interpretation of the rules) or the PIP into the PDP (so rules fetch their own data and stop being replayable).

## Concept

### The four components, and the question each one owns

| Component | Owns the question | Lives | Fails by |
|---|---|---|---|
| **PEP** | "Is this decision actually applied, and what happens if I cannot get one?" | In the request path — gateway, sidecar, middleware, handler, serializer | Not being there at all (an undeclared route), or failing open when the PDP is unreachable |
| **PDP** | "Given these inputs and this Policy version, permit or deny, and why?" | In-process library, sidecar, or a central service | Being reimplemented per service, so the same rule has several meanings |
| **PIP** | "What is `resource.owner`, `principal.refund_limit`, `now`, `device.posture`?" | Attribute services, the resource's own store, the request context | Being called from inside a rule, which makes decisions non-deterministic, unreplayable, and unboundedly slow |
| **PAP** | "Who may change a rule, how is the change reviewed, and how does it reach every PDP?" | An admin surface plus a versioned artifact pipeline | Not existing — rules edited by deploying code, so a Policy change is indistinguishable from a feature change |

The decomposition is worth the acronyms because the four have **different scaling and different blast radii**. A PEP is per-request and its failure affects one call. A PDP's failure affects every request in its blast radius. A PIP's failure makes decisions `Indeterminate` rather than wrong. A PAP's failure — or its compromise — changes every future decision in the system at once, silently, which makes it the highest-value target in the whole architecture and the component most often left unguarded.

### The PEP: applying, not deciding

A PEP does four things and must not do a fifth.

It **constructs the decision request** — Principal, action, resource reference, environment. It **calls the PDP**. It **applies the result**, which means denying the request when the answer is not `Permit`. And it **discharges any obligations** attached to the decision (below). What it must not do is *contain* the rule. The moment a PEP has an `if` about business meaning — "refunds over ₹50,000 need a controller" — that rule exists in two places and will diverge.

Two PEP properties carry most of the value, and both are restatements of positions [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) already argued:

**A PEP fails closed, including when the PDP is unreachable.** `Indeterminate` and "call timed out" are both refusals. The uncomfortable case — whether a stale cached decision input is better than a refusal during a PDP outage — is a deliberate, documented choice covered in [Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), not a default that emerges from a `catch` block.

**A PEP that was never installed is the dominant real-world failure.** Deny-by-default routing and refusing handlers with no declared requirement are what turn a missing PEP into a deployment failure rather than an open endpoint. This is why [Chain of Responsibility](../04-chain-of-responsibility-for-middleware/README.md) and [Decorator](../05-decorator-for-permission-checks/README.md) exist as patterns: they are the two structural techniques for making a PEP hard to omit.

### The PDP: one meaning per rule

The PDP evaluates. Its interface is narrow — `Decision decide(DecisionRequest)` — and that narrowness is what allows it to be moved between deployment topologies without touching a single PEP.

```mermaid
flowchart TB
    subgraph T1["① In-process library PDP"]
        A1["PEP and PDP in the same process.<br/>Policy bundle distributed as a versioned artifact."]
        A2["✅ Sub-millisecond · no network in the request path ·<br/>survives a central outage<br/>❌ One implementation per language ·<br/>bundle distribution lag means two processes<br/>can evaluate different rule versions"]
        A1 --> A2
    end
    subgraph T2["② Sidecar PDP"]
        B1["One PDP process per pod, loopback call.<br/>Bundle pulled by the sidecar."]
        B2["✅ One implementation, any language ·<br/>no cross-node hop · restartable independently<br/>❌ Per-pod memory and bundle fan-out ·<br/>a sidecar crash denies that pod's traffic"]
        B1 --> B2
    end
    subgraph T3["③ Central PDP service"]
        C1["A network call per decision."]
        C2["✅ One place for rules and for data only it holds ·<br/>instant activation · centralized decision logs<br/>❌ Latency and availability tax on EVERY request ·<br/>fan-out multiplies it by hops per user action ·<br/>it is now the most critical service you operate"]
        C1 --> C2
    end
    POS["Position: sidecar or in-process for hot paths, central only for rules<br/>needing data the central service alone holds. A network call per<br/>decision is a tax paid on every hop of every request."]
    T2 --> POS
    T3 --> POS
```

The position is the one [Policy](../../part-2-domain-model/06-policy/README.md) and [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md) both reach, and the reason is arithmetic rather than taste: one user action fanning out to eleven internal hops, each making two decisions, is twenty-two PDP calls. At 3 ms each that is 66 ms of added latency and a component whose availability must exceed the product of everything else's.

Whatever the topology, the PDP holds two caches, and they are not the same thing:

- **The Policy bundle cache** — the rules themselves, versioned, activated atomically. Staleness here means two processes evaluate *different rule sets*, which is why bundles are never merged incrementally.
- **The decision-input cache** — resolved Grants, Role→Permission expansion, PIP attribute values. Per [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md), the resolved-Grant TTL *is* the revocation latency, and resource-level decisions are never cached.

### The PIP: the component that turns expressiveness into a dependency

[Authorization Models](../../part-1-foundations/04-authorization-models/README.md) priced ABAC's expressiveness and named the invoice: `principal.refund_limit`, `resource.state`, `resource.created_by`, `device.posture`, `now`. Each of those looks free in a rule and is a runtime dependency. The PIP is the named place where that dependency lives, and naming it produces three design obligations that are invisible while attributes are fetched ad hoc.

**Attributes are resolved by the caller and passed in, never fetched from inside a rule.** This is [Policy](../../part-2-domain-model/06-policy/README.md)'s position, and the PIP is what makes it practical: the PEP (or a PDP-side resolver) asks the PIP for the attribute set the matched rules declare they need, then evaluates. Rules stay deterministic and replayable, the dependency count is visible in the rule text, and timeouts and caching live in one component.

**Each attribute carries its own staleness budget, stated explicitly.** `resource.tenant` is immutable and cacheable for as long as the resource exists. `principal.refund_limit` changes with a promotion and tolerates minutes. `device.posture` tolerates seconds and is the reason a Zero Trust deployment ([Zero Trust Architecture](../../part-4-distributed-systems/03-zero-trust-architecture/README.md)) has a hot PIP. `now` is not fetched at all — it is passed in as `evaluatedAt`, because a rule that reads the clock cannot be replayed.

**A PIP that is down produces `Indeterminate`, not `false`.** This is the outcome that only exists because the PIP was named. Without it, a refund-limit service outage produces a flood of denials indistinguishable from a Policy change, diagnosed hours late.

```mermaid
flowchart LR
    subgraph PIPS["PIP — several sources behind one contract"]
        S1["Request context<br/>now · source IP · request id<br/>staleness: none, passed in"]
        S2["The resource's own store<br/>owner · tenant · state · amount<br/>staleness: none — the handler<br/>already loaded it"]
        S3["Principal attribute service<br/>refund_limit · cost_center · manager<br/>staleness budget: minutes"]
        S4["Posture and risk signals<br/>device compliance · impossible travel<br/>staleness budget: seconds"]
        S5["Relationship graph<br/>is this agent on this account<br/>staleness: invalidated by writes,<br/>not by TTL"]
    end
    R["Attribute resolver<br/>· one timeout budget for the whole set<br/>· per-attribute cache with a declared TTL<br/>· negative caching for unknown keys<br/>· missing attribute yields Indeterminate,<br/>  never a default value"]
    PDP["PDP evaluates against<br/>a complete attribute set"]
    S1 --> R
    S2 --> R
    S3 --> R
    S4 --> R
    S5 --> R
    R --> PDP
```

The most dangerous line in that resolver is the one about defaults. Substituting a default for a missing attribute — `refund_limit = 0`, or worse `refund_limit = MAX` — converts an availability problem into a silent authorization change. Absence is `Indeterminate`.

Note the second source: the resource's own store, where the handler already holds the object. The cheapest PIP call is the one that is not a call, and it is available precisely because the resource-level decision happens at the business-logic layer where the resource is in hand.

### The PAP: the most privileged surface in the architecture

The PAP is where Policy is authored, reviewed, versioned, tested, shadow-evaluated, and activated. It is also, structurally, the component that can grant anyone anything, which produces a recursion worth stating plainly: **the right to edit Policy is itself a Permission, evaluated by the PDP against Policy that the PAP administers.** Three controls keep that recursion from being a backdoor:

1. **Policy-editing Permissions are separately reviewed, expiring Grants** ([Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md)), not part of a general `admin` Role. A Role that can both edit Policy and assign itself Roles is a total-privilege Role wearing two names.
2. **Change, review, and activation are separate acts by separate parties.** `granted_by` distinct from `approved_by`, applied to rules instead of Grants.
3. **Every activation is an Audit event with the bundle's content hash** ([Audit Log](../../part-2-domain-model/11-audit-log/README.md)), because a decision that says "bundle v41, hash abc123" can be replayed against the exact rules that produced it.

The PAP's other job is distribution, and the distribution mechanism is where the "one meaning per rule" guarantee is actually won or lost:

```mermaid
flowchart LR
    AU["Author<br/>writes or edits a rule"] --> RV["Review<br/>by a second party ·<br/>test suite including DENIALS<br/>must pass"]
    RV --> SH["Shadow activation<br/>new bundle evaluated alongside<br/>the active one on real traffic ·<br/>disagreements recorded, not applied"]
    SH --> DIFF{"Diff understood?"}
    DIFF -->|"no — unexplained<br/>disagreements"| AU
    DIFF -->|yes| ACT["Atomic activation<br/>pointer swap to bundle v42 ·<br/>content hash recorded ·<br/>Audit event written"]
    ACT --> DIST["Distribution to every PDP<br/>pull with version pinning ·<br/>a PDP that cannot fetch v42<br/>keeps serving v41 rather than<br/>serving nothing"]
    DIST --> OBS["Observability:<br/>which bundle version is each<br/>PDP instance actually serving?<br/>An unanswerable question here<br/>means 'one meaning per rule' is a hope."]
```

The last box is the one teams discover late. A fleet where half the PDPs run v41 and half run v42 is a fleet where the same request gets different answers depending on routing, and the only defense is that the version in force is reported per instance and per decision.

### RBAC and ABAC are the same four boxes

The decomposition's real payoff is that it makes the models from [Authorization Models](../../part-1-foundations/04-authorization-models/README.md) stop being alternative architectures and become different fillings of the same four slots.

| Slot | RBAC instance ([ch.1](../01-rbac-engine-pattern/README.md)) | ABAC instance | ReBAC instance |
|---|---|---|---|
| **PEP** | Middleware calling `hasPermission` | Handler calling `decide` with the loaded resource | Same, per resource |
| **PDP** | The RBAC engine: set membership over resolved Permissions | Predicate evaluator over an attribute set ([ch.8](../08-specification-pattern-for-policy-rules/README.md)) | Graph reachability evaluator |
| **PIP** | Grant store plus Role catalog — that is *all* the facts RBAC needs, which is why it needs no I/O at request time once resolved | Resource store, attribute services, posture signals, request context | The relationship tuple store |
| **PAP** | Role and Permission catalog administration, plus Grant assignment | Rule authoring in a DSL, versioned and shadow-evaluated | Relation-derivation rule authoring |

Reading the table row-wise explains two things that otherwise look like coincidences. RBAC is cheap because its PIP is small and fully cacheable — "the facts" are the Principal's own claims. ABAC is expensive because its PIP is unbounded and partly uncacheable. Same architecture, different information dependency, and the entire cost difference lives in one column.

### Obligations: the part of XACML everyone drops, and shouldn't

A decision can be `Permit` *with conditions the PEP must discharge*. XACML calls these **obligations** (mandatory) and **advice** (optional). They are the mechanism for three requirements that otherwise get hard-coded at call sites:

| Obligation | The PEP's duty | Replaces |
|---|---|---|
| `redact: [payment_instrument, ssn]` | Apply a field projection at serialization | Ad-hoc conditionals in a mapper — the [response-shaping Enforcement Point](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) |
| `audit: high_fidelity` | Emit a full [Audit](../../part-2-domain-model/11-audit-log/README.md) record rather than the tiered default | Per-endpoint judgement about what is sensitive |
| `require_step_up: webauthn` | Return a challenge instead of the result | `if (amount > X && !amr.contains(...))` scattered in handlers |
| `expires_in: 300s` | Do not reuse this permit beyond five minutes | An unbounded decision cache |

Obligations are what keep "permit but only partially" inside the Policy instead of inside nineteen handlers. The rule is that an **unrecognized obligation is a denial**: a PEP that receives an obligation it does not know how to discharge must refuse, because silently ignoring `redact` returns the field.

## Architecture / Flow

### All four components, with boundaries drawn

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET"]
        BR["Browser / mobile / external client"]
    end
    subgraph EDGE["🛡️ EDGE"]
        GW["Gateway — PEP #1<br/>route declared? · Principal produced ·<br/>coarse role and scope gate"]
    end
    subgraph INT["🏢 INTERNAL NETWORK"]
        SC["Mesh sidecar — PEP #2<br/>peer identity · which workload<br/>may call this route"]
        subgraph PROC["Service process"]
            MW["Middleware — PEP #3<br/>declared permission for this handler"]
            H["Handler — PEP #4<br/>resource-level decision with the<br/>resource in hand"]
            SZ["Serializer — PEP #5<br/>discharges redact obligations"]
            LP["PDP (sidecar or in-process)<br/>· bundle v42, hash abc123<br/>· decision-input cache<br/>· reports its version per decision"]
        end
        AR["Attribute resolver<br/>timeouts · per-attribute TTLs ·<br/>negative caching"]
        subgraph PIPB["PIP sources"]
            P1["Grant store + Role catalog"]
            P2["Principal attribute service"]
            P3["Posture / risk signals"]
            P4["Relationship graph"]
        end
        subgraph PAPB["PAP"]
            PA1["Authoring + review + test suite"]
            PA2["Shadow evaluation"]
            PA3["Bundle registry — versioned,<br/>content-hashed, atomically activated"]
        end
        AUD[("Audit store<br/>decision + reason + deciding rule<br/>+ bundle version + hash")]
    end
    BR --> GW --> SC --> MW --> H --> SZ
    GW -.->|decide| LP
    SC -.->|decide| LP
    MW -.->|decide| LP
    H -.->|decide| LP
    SZ -.->|decide| LP
    LP --> AR
    AR --> P1
    AR --> P2
    AR --> P3
    AR --> P4
    PA1 --> PA2 --> PA3
    PA3 -.->|"pull, version-pinned"| LP
    LP -.-> AUD
    PA3 -.->|"activation is itself<br/>an audited privilege change"| AUD
```

Three placements this diagram argues for. **Five PEPs, one PDP** — the count of Enforcement Points is a property of the request path and the count of decision engines is one, always. **The attribute resolver sits between the PDP and the PIP sources**, so timeouts and staleness budgets are configured once rather than per rule. And **the PAP's activation path writes to Audit**, because a Policy change is a privilege change with a larger blast radius than any Grant.

### One decision, end to end, including the unhappy path

```mermaid
sequenceDiagram
    autonumber
    participant H as Handler — PEP
    participant DB as Resource store
    participant PDP as PDP (sidecar)
    participant BUN as Bundle cache
    participant AR as Attribute resolver — PIP
    participant AS as Refund-limit service
    participant AUD as Audit store

    Note over H: Principal exists — Authentication completed at the edge.<br/>Coarse capability already permitted by PEP #3.
    H->>DB: load invoice 9f2
    DB-->>H: { tenant acme, amount 42000, state SETTLED, created_by u_7781 }
    H->>PDP: decide(principal, invoice:refund, resource, evaluatedAt=14:07:22.104Z)
    PDP->>BUN: active bundle
    BUN-->>PDP: v42 (hash abc123)
    Note over PDP: matched rules declare they need:<br/>principal.refund_limit
    PDP->>AR: resolve [principal.refund_limit] budget 50ms
    AR->>AS: GET limit for u_5512
    alt attribute source unreachable
        AS--xAR: timeout
        AR-->>PDP: unresolved — no default substituted
        PDP-->>H: Indeterminate (reason attribute_unavailable, bundle v42)
        H->>AUD: INDETERMINATE — decision could not be computed
        Note over H: fail closed → 403, AND raise an error signal.<br/>A denial flood during an outage must not look like a policy change.
    else attribute resolved
        AS-->>AR: 50000
        AR-->>PDP: { refund_limit: 50000 } (cached 5 min)
        Note over PDP: evaluate matched rules · combine deny-overrides
        PDP-->>H: Permit (reason within_limit_settled_not_creator,<br/>deciding rules A+D, bundle v42,<br/>obligations [audit: high_fidelity])
        H->>H: perform the refund
        H->>AUD: high-fidelity record: principal · action · resource ·<br/>permit · reason · deciding rules · bundle v42 · hash abc123 · grant id
    end
```

The `evaluatedAt` parameter and the `bundle v42 / hash abc123` in the record are what make this decision replayable months later during an incident. Without them, "why was this permitted" is answered against today's rules and today's clock, which is a different question.

## Code

The two interfaces that hold the decomposition apart, and the request type that keeps the PIP outside the rules.

```java
package com.handbook.authzrbac.pdp;

public interface PolicyDecisionPoint {
    Decision decide(DecisionRequest request);     // pure: no I/O of its own, no writes
}

public interface AttributeResolver {              // the PIP contract, seen by the PDP
    Map<String, Object> resolve(Set<String> requiredKeys, DecisionRequest partial);
    // unresolved key → absent from the map. NEVER a default value.
}

// A PEP is not an interface to implement everywhere — it is a shape:
//   1. build the request   2. call decide   3. apply   4. discharge obligations
final class HandlerPep {
    private final PolicyDecisionPoint pdp;
    // ...
    void enforce(Principal principal, String action, ResourceRef resource) {
        Decision d = pdp.decide(new DecisionRequest(principal, action, Optional.of(resource),
                                                    Map.of(), Instant.now()));
        switch (d) {
            case Decision.Permit p -> obligations.dischargeAll(p.obligations());   // unknown obligation → throw
            case Decision.Deny x -> throw new AuthorizationDeniedException(x.reason());
            case Decision.NotApplicable n -> throw new AuthorizationDeniedException("no_policy_targets_action");
            case Decision.Indeterminate i -> { alerts.raise(i.reason()); throw new AuthorizationDeniedException(i.reason()); }
        }
    }
}
// ...
```

The `switch` is exhaustive over the sealed `Decision` from [Policy](../../part-2-domain-model/06-policy/README.md), which is what stops `Indeterminate` from being quietly folded into "deny and move on" — it denies *and* alerts. `NotApplicable` gets its own arm for the same reason: it usually means a Policy was never written for this action, which is a defect signal rather than a refusal. And `resolve` returning an absent key rather than a default is the single line that keeps an attribute-service outage from becoming a silent authorization change.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| PDP placement | In-process library / sidecar / central service | Sidecar or in-process for hot paths. A network call per decision is multiplied by hops per user action and by decisions per hop — twenty-plus calls for one click. Central PDP only for rules needing data only it holds. |
| Number of PEPs | One / one per layer that can see something new | One per layer, all calling the same PDP. The count of Enforcement Points follows the request path; the count of decision engines is one. |
| PEP behaviour on PDP failure | Fail open to preserve availability / fail closed | Fail closed, with any degraded mode being an explicit, documented, time-bounded decision per [Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md) — never a `catch` block's default. |
| Attribute fetching | Rules fetch what they need / a PIP resolves and passes attributes in | Passed in. Fetching inside rules makes decisions non-deterministic, unreplayable, and unboundedly slow, and hides the dependency count. |
| Missing attribute | Substitute a safe default / return `Indeterminate` | `Indeterminate`. A default converts an availability problem into a silent authorization change, in whichever direction the default happens to point. |
| Attribute caching | One global TTL / per-attribute staleness budget | Per-attribute, declared. `resource.tenant` is immutable; `device.posture` tolerates seconds; they cannot share a number. |
| Policy distribution | Push on activation / version-pinned pull with a last-known-good fallback | Pull with fallback. A PDP that cannot fetch v42 serves v41 rather than serving nothing, and the version in force is reported per instance and per decision. |
| Policy changes | Edited live through an admin UI / versioned bundle with shadow evaluation | Versioned with shadow evaluation and a test suite that includes denials. A mistaken predicate is a system-wide authorization change with no member list to inspect. |
| PAP access control | Part of a general `admin` Role / separately reviewed expiring Grants with split author and approver | Separate. A Role that can edit Policy can grant itself anything, which makes the PAP the highest-value target in the architecture. |
| Obligations | Ignore unknown ones for forward compatibility / treat unknown as denial | Deny. Silently ignoring `redact` returns the field, and the caller cannot tell. |
| Decision caching | Cache decisions to cut PDP load / cache decision *inputs* only | Inputs only, plus a per-request memo. A cached resource-level permit reused for another resource is IDOR with a hit-rate metric. |
| Explaining decisions | Boolean result / reason, deciding rule, bundle version, and hash | All four. They are what make a decision replayable during an incident and what make Audit records self-contained. |

## Interview Angle

- The framing that scores immediately: four components because there are four different questions, and the two most common architectural mistakes are merging the PDP into each PEP (one rule, several meanings) and merging the PIP into the rules (decisions that cannot be replayed or tested).
- Expect "would you build a central authorization service?" The strong answer does the arithmetic out loud — hops per user action × decisions per hop × PDP latency — and lands on sidecar or in-process evaluation with a versioned bundle, reserving the central service for rules needing data only it holds.
- Naming `Indeterminate` as a first-class outcome caused by a PIP failure, and insisting no default value is substituted for a missing attribute, is the detail that most reliably separates candidates who have operated an authorization system from those who have read about one.
- The PAP recursion is a senior-level observation: the right to edit Policy is itself a Permission evaluated against Policy, so it needs split authorship and approval, expiring Grants, and audited activation with a content hash. Most candidates never mention who may change the rules.
- Obligations are a strong differentiator. Field redaction, forced step-up, and high-fidelity audit as `Permit`-with-obligations keeps "permit but partially" inside Policy rather than in nineteen handlers — and unknown obligations must deny.
- Volunteering that RBAC, ABAC, and ReBAC are the same four boxes with different PIP dependencies explains their cost difference in one sentence: RBAC's facts are the Principal's own claims, so its PIP is fully cacheable.
- A weak answer treats the acronyms as vocabulary and describes a single "auth service" that enforces, decides, fetches, and stores rules. The follow-up that breaks it is "what version of the rules did that decision use, and can you replay it?"

## Key Takeaways

- Four components, four questions: PEP applies, PDP computes, PIP supplies facts, PAP authors and distributes. They have different scaling profiles and different blast radii, which is why they are separated.
- A PEP builds the request, calls the PDP, applies the result, and discharges obligations. It never contains the rule, and a PEP that was never installed is the dominant real failure — which is what deny-by-default declarations exist to prevent.
- Many PEPs, one PDP. Enforcement Point count follows the request path; decision engine count is one, or the coarse and fine checks become two interpretations of the same rule.
- PDP topology is an arithmetic decision: decisions per request times hops per user action. Sidecar or in-process for hot paths, central only for rules needing data only the center holds.
- The PIP is what makes ABAC's expressiveness legible as a dependency. Attributes are resolved by a resolver and passed in, each with its own declared staleness budget, and an unresolved attribute yields `Indeterminate` — never a default.
- `Indeterminate` fails closed *and* alerts. Without it, a dependency outage produces a denial flood that looks exactly like a Policy change.
- The PAP is the highest-privilege surface in the architecture, because editing a rule changes every future decision at once. It needs split authorship and approval, expiring Grants for Policy-edit Permissions, a test suite including denials, shadow evaluation, atomic activation, and audited content hashes.
- Distribution is version-pinned pull with a last-known-good fallback, and every PDP instance reports the bundle version it is serving. Otherwise "one meaning per rule" is unverifiable.
- Obligations (`redact`, `require_step_up`, `audit: high_fidelity`) keep partial permits inside Policy, and an unrecognized obligation must be treated as a denial.
- RBAC, ABAC, and ReBAC are the same four slots with different PIP dependencies. That single column explains the entire cost difference between the models.
- Next: [Strategy Pattern for AuthN Providers](../03-strategy-pattern-for-authn-providers/README.md) — the same "one interface, many implementations" move applied one link earlier in the chain, where the Principal is produced.
