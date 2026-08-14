# Authorization Models

> Four ways to answer "may this Principal do this to this resource" — and why RBAC wins on operations while losing on expressiveness.

**Depends on:** [Identity vs Authentication vs Authorization](../02-identity-vs-authentication-vs-authorization/README.md), [Authentication Models](../03-authentication-models/README.md)
**Used by:** [Privilege and Least Privilege](../05-privilege-and-least-privilege/README.md), [Part II — Role](../../part-2-domain-model/04-role/README.md), [Part II — Policy](../../part-2-domain-model/06-policy/README.md), [Part V — RBAC Engine Pattern](../../part-5-design-patterns/01-rbac-engine-pattern/README.md)
**Trust relationship:** all three — the models below apply unchanged to human Principals and workload Principals; only the claim sources differ

## Core Idea

An Authorization Decision is a function of three inputs — the Principal, the resource, and the requested action — evaluated against a Policy. The four dominant models differ only in **what the Policy is allowed to look at**:

- **ACL** looks at a list attached to the resource.
- **RBAC** looks at the Principal's Role membership.
- **ABAC** looks at arbitrary attributes of Principal, resource, action, and environment.
- **ReBAC** looks at paths through a graph of relationships between Principals and resources.

They are four Policy evaluation strategies, not four unrelated systems, and real systems combine them. This chapter is about choosing the decision model. How the evaluation is implemented — engines, caching, indexing, the PDP/PEP split — is [Part V](../../part-5-design-patterns/01-rbac-engine-pattern/README.md) and [Part IV, Chapter 6](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md).

## Concept

### The shape of the decision

```mermaid
flowchart LR
    subgraph IN["Inputs to every Authorization Decision"]
        P["Principal<br/>sub, roles, scopes,<br/>tenant, attributes"]
        A["Action<br/>invoice:refund"]
        R["Resource<br/>id, type, owner,<br/>tenant, state, amount"]
        E["Environment<br/>time, source IP,<br/>auth strength (amr)"]
    end
    subgraph POL["Policy — the models differ only in what they may read"]
        ACL["ACL:<br/>reads R's own list"]
        RBAC["RBAC:<br/>reads P.roles"]
        ABAC["ABAC:<br/>reads P, R, A, E attributes"]
        REBAC["ReBAC:<br/>reads the P↔R relationship graph"]
    end
    IN --> POL --> D["Permit / Deny + reason"]
```

Two properties of this function are worth fixing before the models are compared, because they decide more designs than the model choice does.

**A model that cannot read the resource cannot express ownership.** RBAC evaluated purely on `P.roles` answers "may support agents read invoices" and can never answer "may this support agent read *this* invoice." Every real system needs the second question, so every real system that claims to be "pure RBAC" is in fact RBAC plus an ownership/tenancy check hand-written in business logic. Naming that check as part of the Policy, rather than leaving it as scattered `if (invoice.tenantId != principal.tenantId)` lines, is most of what distinguishes a considered authorization design from an accreted one.

**Deny must be the default and must win conflicts.** A Policy set where "no rule matched" means permit is not an authorization system. Where multiple rules match and disagree, deny overrides — an explicit deny is never outvoted by an accumulation of permits. Both rules follow from the asymmetry established in [Chapter 1](../01-understanding-authentication-and-authorization-systems/README.md): over-permitting is silent.

### ACL — a list on the resource

The oldest model: each resource carries the set of Principals permitted to act on it, and what each may do. POSIX file permissions, S3 bucket ACLs, and a shared-document "who has access" panel are all ACLs.

Realistic example: a document store where each document row has an access list — `u_5512: owner`, `u_8830: editor`, `g_finance: viewer`. Authorization is a lookup: find the entry for this Principal (or a group it belongs to) and check whether the requested action is in the granted set.

What it does well: it answers per-resource questions exactly, and "who has access to this document" is a single read — the question RBAC answers worst. What it does badly:

- **Grant and revoke do not scale to people.** Removing a departing employee's access requires finding every resource whose list mentions them. Across millions of documents, that is a full scan or a maintained inverted index — which is to say, a second data structure you now own.
- **No abstraction over intent.** The list records *that* access was granted, never *why*. When a contractor's engagement ends, no query distinguishes "granted because contractor" from "granted because co-author."
- **Storage grows with (resources × Principals).** Groups mitigate this, and a group is the first step toward a Role.

ACLs remain the right answer when resources are the natural unit of sharing and access is genuinely per-resource and user-driven — document collaboration, repository sharing, calendar permissions. They are the wrong answer for capability-style questions ("who may issue refunds").

### RBAC — a bundle of Permissions, assigned to Principals

A **Role** is a named, reusable bundle of **Permissions**; Principals are assigned Roles; an Authorization Decision checks whether any Role held by the Principal contains the required Permission.

Realistic example — a payments back-office:

| Role | Permissions | Assigned to |
|---|---|---|
| `support_agent` | `ticket:read`, `ticket:comment`, `customer:read`, `invoice:read` | ~400 agents |
| `refund_approver` | `invoice:refund` (≤ ₹50,000), `refund:read` | 35 senior agents |
| `finance_controller` | `invoice:refund` (unlimited), `settlement:read`, `payout:approve` | 6 controllers |
| `platform_admin` | `role:assign`, `user:disable`, `apikey:rotate` | 4 SREs |

Why RBAC dominates in practice, stated precisely — these are operational properties, not expressiveness properties:

1. **Bulk grant and revoke.** Adding `settlement:read` to `finance_controller` grants it to six people in one write. Revoking a Role from a departing employee removes everything that Role carried, atomically, with no scan over resources. This is the single biggest reason RBAC wins: privilege lifecycle is managed at the Role level, and privilege lifecycle is a continuous operational activity, not a one-time design step.
2. **Auditability by construction.** "Who can refund an invoice?" is answerable as a query — find Roles containing `invoice:refund`, find Principals holding those Roles. Auditors, compliance regimes (SOX, PCI-DSS, SOC 2), and access reviews ask exactly this question, quarterly, and a model that cannot answer it cheaply generates enormous manual work.
3. **It matches how organizations actually describe access.** Job function is the unit humans reason in. A Role named `refund_approver` is reviewable by a manager who knows nothing about the schema; a set of 14 Permissions is not.
4. **Cheap evaluation.** The check is set membership against claims already on the Principal — no resource attributes, no graph traversal, no external call. Roles fit in a Token, so verification can happen at the edge with no lookup.
5. **Separation of duties is expressible.** "No Principal may hold both `payout:approve` and `payout:create`" is a constraint over Role assignment, checkable at grant time rather than at request time.

Where it breaks down — **role explosion**. RBAC has exactly one dimension: Role membership. Every additional dimension the business cares about must be encoded by multiplying Roles.

```mermaid
flowchart TD
    START["support_agent<br/>1 role"] --> R1["+ region<br/>support_agent_apac<br/>support_agent_emea<br/>support_agent_us<br/>3 roles"]
    R1 --> R2["+ tier<br/>× {t1, t2, t3}<br/>9 roles"]
    R2 --> R3["+ business line<br/>× {cards, upi, loans}<br/>27 roles"]
    R3 --> R4["+ read-only variant<br/>× {rw, ro}<br/>54 roles"]
    R4 --> OUT["54 roles for one job function.<br/>Nobody can answer<br/>'what does support_agent_emea_t2_upi_ro mean'<br/>or safely delete one."]
```

The failure is not aesthetic. At 54 Roles, the properties that made RBAC attractive invert: bulk revoke is now bulk revoke *of the wrong bundle*, because the Role a person holds no longer corresponds to their job; auditability degrades because reviewers rubber-stamp names they cannot interpret; and every new dimension multiplies the whole set again. The tell that a system has crossed this line is Role names containing conjunctions, or Roles with exactly one member.

Two things distinguish genuine role explosion from ordinary growth, because the remedies differ:

- **Dimensions that are properties of the resource** (region, business line, tier) do not belong in Role names. They are attributes, and the answer is ABAC-style conditions on a small Role set: hold `support_agent`, and a Policy condition restricts which records the Role may touch.
- **Dimensions that are properties of the relationship** (this agent is assigned to this account; this reviewer is on this pull request) do not belong in Roles either. The answer is ReBAC.

### ABAC — predicates over attributes

The Policy is a boolean expression over attributes of Principal, resource, action, and environment. Roles usually survive as *one attribute among several* rather than being replaced.

Realistic example — the refund Policy the RBAC table above could not express:

> Permit `invoice:refund` when the Principal holds `refund_approver`, **and** `invoice.tenant == principal.tenant`, **and** `invoice.amount <= principal.refund_limit`, **and** `invoice.state == SETTLED`, **and** `invoice.created_at` is within 180 days, **and** `principal.amr` includes a phishing-resistant factor, **and** the Principal is not the invoice's own creator.

Expressing this in pure RBAC requires Roles per amount band, per invoice state, per age bucket, per authentication strength — a combinatorial explosion for one rule. As an attribute predicate it is six clauses.

What ABAC buys: expressiveness that tracks the business, including environmental conditions (time of day, source network, authentication strength) that no Role can carry, and separation-of-duty rules that reference the resource ("not the creator").

What it costs:

- **"Who can refund?" becomes hard to answer.** The question is now "for which (Principal, resource) pairs does this predicate evaluate true," which in general requires enumerating resources. Reverse queries — the audit question — are ABAC's structural weakness, exactly where RBAC is strongest.
- **Every attribute is a dependency.** `principal.refund_limit`, `invoice.state`, `invoice.created_at` must be available at decision time, fresh, from somewhere. That somewhere is a Policy Information Point, and it is a latency and availability dependency in the request path ([Part V, Chapter 2](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)).
- **Policies become software.** They need versioning, testing, staged rollout, and review, because a mistaken predicate is a silent authorization change across the whole system. Unlike a Role assignment, its blast radius is not visible in a list of members.
- **Debuggability.** "Why was I denied?" requires the decision to return which clause failed, and the PDP must be built to explain itself. Systems that return a bare boolean generate support load forever.

### ReBAC — reachability in a relationship graph

The Policy asks whether a path of a particular shape exists between the Principal and the resource. Google's Zanzibar (the authorization system behind Drive, YouTube, Cloud, and Calendar) is the canonical implementation; OpenFGA and SpiceDB are open reimplementations of its model.

The unit is a tuple: `⟨object, relation, subject⟩`, e.g. `document:budget#editor@user:5512`, plus rules that derive relations from other relations — "an `editor` of a folder is an `editor` of every document in it," "a `viewer` is anyone who is an `editor`."

Realistic example — a source-hosting platform:

```mermaid
flowchart LR
    U["user:priya"] -->|member| T["team:payments-backend"]
    T -->|maintainer| RP["repo:payments-api"]
    RP -->|parent| ORG["org:acme"]
    U2["user:contractor-raj"] -->|reviewer| PR["pull_request:8812"]
    PR -->|belongs_to| RP
    ORG -->|owner| U3["user:cto"]
```

"May Priya merge pull request 8812?" is answered by traversal: `8812 belongs_to payments-api`, `payments-api` has `team:payments-backend` as `maintainer`, Priya is a `member` of that team, and `maintainer` implies `merge`. Permit. "May Raj merge it?" — Raj has `reviewer` on the PR only, which implies `comment` and `approve`, not `merge`. Deny.

No RBAC formulation expresses this without minting a Role per repository (`payments-api-maintainer` × thousands of repos), and no ABAC predicate expresses it without a recursive query, which is the traversal in disguise.

What ReBAC buys: hierarchical inheritance (org → folder → document) for free, per-resource sharing at ACL granularity with group-like abstraction, and *both* query directions — "what may this Principal access" and "who may access this resource" — because both are graph traversals.

What it costs:

- **A new stateful system in the request path.** Consistency between the application's writes and the authorization graph's writes becomes a first-class problem. Zanzibar's answer is zookies — consistency tokens that let a caller demand "evaluate against a snapshot at least as fresh as this write" — which exists because "I just shared the doc and it says access denied" is otherwise the normal experience.
- **Unbounded traversal cost.** Deep hierarchies and wide groups make single checks expensive; production implementations lean heavily on caching and denormalization, and cache invalidation on a graph is harder than on a role set.
- **Modelling difficulty.** Relation-derivation rules are powerful and easy to get subtly wrong; an over-broad inheritance rule silently grants access across an entire hierarchy.

### Choosing

```mermaid
flowchart TD
    S{"Is access decided by<br/>job function or by<br/>per-resource relationship?"}
    S -->|"Job function"| A{"Do decisions depend on<br/>resource or environment<br/>attributes (amount, state,<br/>region, auth strength)?"}
    S -->|"Per-resource relationship"| B{"Are there hierarchies<br/>or nested groups<br/>(org → folder → doc)?"}
    A -->|No| RBAC["RBAC<br/>+ mandatory tenancy/ownership check.<br/>Start here for back-office,<br/>admin consoles, internal tools."]
    A -->|Yes| HYB["RBAC + ABAC conditions<br/>Small stable Role set;<br/>attribute predicates carry<br/>the varying dimensions.<br/>The most common correct answer<br/>in mature systems."]
    B -->|No, flat sharing| ACL["ACL<br/>Fine per-resource sharing;<br/>accept the revoke-by-scan cost<br/>or maintain an inverted index."]
    B -->|Yes| REBAC["ReBAC<br/>Zanzibar-style tuples + derivation rules.<br/>Correct for collaboration products;<br/>a whole new stateful dependency."]
```

The empirically common trajectory: start RBAC (with tenancy checks), add ABAC conditions as business dimensions appear, and adopt ReBAC only if the product's core is per-resource sharing with hierarchy. Migrating RBAC → RBAC+ABAC is additive and cheap. Migrating to ReBAC is a rewrite of the authorization layer, so the decision to need it is best made early — a document-collaboration product that begins with Roles will make it twice.

## Tradeoffs

| | ACL | RBAC | ABAC | ReBAC |
|---|---|---|---|---|
| Policy reads | Resource's own list | `Principal.roles` | Any attribute of Principal/resource/action/environment | Relationship graph |
| Grant to 400 people | 400 × N resource edits | 1 Role assignment each; 1 edit to change the bundle | 1 attribute change if the predicate keys on an attribute | 1 group tuple |
| Revoke on departure | Scan every resource, or maintain an inverted index | Remove Role assignments — bounded, atomic | Remove attribute or disable Principal | Remove subject tuples |
| "Who can do X?" (audit) | Cheap per resource, expensive globally | **Cheapest of the four** — a join over roles/permissions | **Hardest** — requires enumerating resources | Cheap — reverse traversal |
| Expresses resource attributes (amount, state) | No | No | **Yes** | Only as relations |
| Expresses hierarchy and per-resource sharing | Flat only | No | Awkwardly, via recursion | **Yes, natively** |
| Expresses environment (time, IP, auth strength) | No | No | **Yes** | No |
| Evaluation cost | One lookup | Set membership on claims already present — no I/O | Predicate + attribute fetches (PIP calls) | Graph traversal, cache-dependent |
| Can be verified at the edge with no lookup | No | **Yes** (roles fit in a Token) | Rarely | No |
| Failure mode at scale | Storage and revoke cost | **Role explosion** | Unreviewable policy sprawl; opaque denials | Traversal latency; graph/data consistency lag |
| Right when | Sharing is per-resource, user-driven, flat | Access follows job function | Decisions depend on values, not just membership | Product is collaboration with hierarchy |

Positions this book takes:

- **RBAC is the correct default for capability-style authorization**, and it is never sufficient alone: it must be paired with an explicit tenancy and ownership check on the loaded resource. A system that only checks Roles has an IDOR vulnerability by construction.
- **Role explosion is a signal that resource attributes have been encoded into Role names.** The remedy is ABAC conditions on a small Role set, not more Roles and not a Role hierarchy — nested Roles reduce the row count while leaving the semantic mess intact.
- **Deny by default, and explicit deny overrides permit.** Additive-only permit models cannot express "except contractors," and every real Policy set eventually needs an exception.
- **The decision must return a reason, not a boolean.** Reasons are what make denials debuggable, Audit meaningful, and Policy changes reviewable. This is cheap to build in at the start and intrusive to retrofit.

## Interview Angle

- "Design an RBAC system" is rarely a test of the join table. The probe is whether the candidate says out loud that Role membership cannot express ownership, and adds a resource-level tenancy check. Candidates who stop at `roles ⋈ role_permissions` have built an IDOR generator.
- Expect the role-explosion escalation: "now permissions differ per region and per amount." The expected move is attribute conditions on the existing Role, and naming the tradeoff — ABAC makes "who can refund?" hard to answer, which matters because auditors ask it quarterly.
- Naming Zanzibar for hierarchical per-resource sharing, and knowing *why* it exists (per-object sharing at Google scale, with consistency tokens because stale graph reads produce user-visible "access denied" after sharing), is a strong signal. Naming it as a buzzword without the consistency problem is a weak one.
- "How do you answer an auditor asking who can issue refunds?" separates models fast. RBAC: a query. ABAC: an enumeration problem you must have designed for. Volunteering this asymmetry unprompted is senior-level.
- A good candidate distinguishes a Permission (`invoice:refund` — an action/resource-type pair) from a Role (a bundle) from a Grant (the recorded assignment) from Privilege (the effective evaluated union). Interviewers use these words interchangeably to see whether the candidate does too.

## Key Takeaways

- All four models compute the same function — Principal × action × resource × environment → permit/deny — and differ only in what the Policy is permitted to read.
- RBAC dominates because of operational properties, not expressive ones: bulk grant/revoke, cheap audit queries, alignment with job function, and evaluation from claims already on the Principal with no I/O.
- RBAC alone cannot express ownership or tenancy. Every production RBAC system pairs Role checks with a resource-level check; making that check part of the Policy rather than scattered business logic is the design decision.
- Role explosion is the symptom of encoding resource and environment attributes into Role names. The fix is ABAC conditions over a small Role set, not more Roles.
- ABAC buys expressiveness and loses reverse queryability: "who can do X" becomes an enumeration over resources, which is precisely the audit question.
- ReBAC (Zanzibar-style) is correct when authorization follows relationships and hierarchies, and it introduces a new stateful dependency whose consistency with application writes must be designed explicitly.
- Deny by default; explicit deny overrides permit; every decision returns a reason.
- Next: [Privilege and Least Privilege](../05-privilege-and-least-privilege/README.md) shifts from "what does the model permit" to "what can a Principal actually do right now, and how much damage does that allow."

## Further Reading

- ANSI INCITS 359-2004 — the RBAC standard (core, hierarchical, constrained RBAC and separation of duties).
- NIST SP 800-162 — Guide to Attribute Based Access Control Definition and Considerations.
- *Zanzibar: Google's Consistent, Global Authorization System* (USENIX ATC 2019) — the ReBAC reference, including the zookie consistency mechanism.
- XACML 3.0 — the OASIS standard that named the PEP/PDP/PIP/PAP decomposition used in [Part V, Chapter 2](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md).
