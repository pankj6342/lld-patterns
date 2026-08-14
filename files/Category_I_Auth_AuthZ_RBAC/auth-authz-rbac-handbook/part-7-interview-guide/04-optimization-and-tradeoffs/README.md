# Optimization and Tradeoffs

> The nine axes this book argued positions on, each with the position stated plainly and the exact conditions under which it flips.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Common Mistakes](../02-common-mistakes/README.md), [Follow-up Questions](../03-follow-up-questions/README.md), [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md)
**Used by:** [Interview Checklist](../05-interview-checklist/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)
**Trust relationship:** all three — this chapter synthesizes across the whole book

## Core Idea

A tradeoff stated without a position is not analysis, it is a list. This chapter states the position for each recurring axis, and — more usefully — the **flip condition**, because a position with no stated flip condition is a slogan. An interviewer probing a tradeoff is checking for exactly that: whether the candidate holds the position because of a property of the system, or because it is the answer they read.

Almost every axis below reduces to the same two forces pulling in opposite directions: **blast radius** wants state, verification, narrow scope, and short lifetimes, while **availability and latency** want statelessness, local decisions, cached inputs, and long lifetimes. The position is always a chosen point, and the flip condition is always a change in which force dominates.

## Concept

```mermaid
flowchart TD
    BR["Force A — bounding blast radius<br/>wants: server-held state, verification per hop,<br/>narrow Scope, short lifetimes,<br/>fast revocation, deny on doubt"]
    AV["Force B — availability and latency<br/>wants: no lookup per request, local decisions,<br/>cached inputs, long lifetimes,<br/>fewer dependencies in the hot path"]

    BR --> AX["Nine axes, each a chosen point between them"]
    AV --> AX

    AX --> A1["1. Session vs Token"]
    AX --> A2["2. Fail-closed vs fail-open"]
    AX --> A3["3. Gateway vs business-logic enforcement"]
    AX --> A4["4. Standing privilege vs JIT elevation"]
    AX --> A5["5. Central PDP vs embedded evaluation"]
    AX --> A6["6. Strong vs eventual consistency<br/>for permission changes"]
    AX --> A7["7. RBAC spine vs pure ABAC"]
    AX --> A8["8. Static long-lived key vs<br/>short-lived federated credential"]
    AX --> A9["9. Cache decisions vs cache inputs"]

    A1 --> RULE["The tie-breaker in every case:<br/>an over-permit is silent and unbounded,<br/>an over-deny is loud and bounded.<br/>Ambiguity resolves toward the loud failure"]
    A2 --> RULE
    A3 --> RULE
    A4 --> RULE
    A5 --> RULE
    A6 --> RULE
    A7 --> RULE
    A8 --> RULE
    A9 --> RULE
```

## Architecture / Flow

### Axis 1 — stateful Session vs stateless Token

| | Session | Token |
|---|---|---|
| Verification | Lookup against server-held state | Signature check, no lookup |
| Revocation | One delete, effective next request | Not natively possible — bounded by `exp` |
| Claims freshness | Re-resolved per request | Frozen at issue time |
| Requirement | Every verifier can reach the store | Every verifier holds the issuer's public key |

**The position.** Session for browser-facing surfaces the organization owns end to end. Token when — and only when — some verifier genuinely cannot reach the Session store: a different service, a different region, a mobile client, a partner's infrastructure. Statelessness is the *mechanism* a Token provides, not the reason to choose one, and every revocation remedy for a Token (denylist, privilege-version claim, revocation broadcast) reintroduces state somewhere else, so "stateless" was never the property being bought.

**It flips when:**
- A verifier exists outside the Session store's reach — then Token, with a stated lifetime and a stated revocation latency.
- The client cannot hold a cookie safely or at all (native mobile, machine clients) — then Token, and in a browser it lives in an `HttpOnly` cookie or behind a BFF, never in `localStorage`.
- Revocation latency requirements are tighter than the shortest tolerable Token lifetime — then Session, or a Token plus a per-request privilege-version comparison, which is a Session lookup wearing a smaller hat.

**Full treatment:** [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Session](../../part-2-domain-model/07-session/README.md), [Token](../../part-2-domain-model/08-token/README.md), [Session vs Token Architecture](../../part-3-architecture/08-session-vs-token-architecture/README.md)

### Axis 2 — fail-closed vs fail-open on an auth dependency failure

**The position.** Authorization fails closed, without exception. Fail-open makes the security guarantee conditional on the availability of every dependency, so an attacker who can degrade one dependency has disabled every check in the system at once — silently, with no denial metric moving. That is the worst property a control can have.

The refinement that makes it survivable: **degrading an input is not failing open.** Failing open means no decision was computed and the action proceeded. Degrading an input means the decision *was* computed against an explicit unknown or a bounded-stale value and was still enforced. Everything defensible is the second thing, and it is a per-endpoint answer rather than a global switch — low-value reads served from bounded-stale inputs with an *absolute* age cap, high-value and privilege-minting operations refused.

**It flips when:** it does not. What changes is only how much degraded operation is designed in advance. Two things are non-negotiable regardless of pressure:
- An absolute maximum staleness cap, because "serve from cache during the outage" without one means a three-hour outage serves privilege revoked at its start.
- `dependency_unavailable` as a distinct reason code and metric from `permission_not_held`, because a denial flood indistinguishable from a Policy change is diagnosed hours late. Mark the Audit record `degraded: true` with the input age.

**Full treatment:** [Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [Threat Model for AuthN and AuthZ](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)

### Axis 3 — coarse gateway-level vs fine business-logic-level authorization

**The position.** Both, always, and the reason is capability rather than caution. The three placements differ in *what they can see*, so each catches a defect class the others structurally cannot:

| Placement | Can see | Catches |
|---|---|---|
| Edge gateway | Route and Principal | Route exposure — an endpoint reachable that should not be |
| Middleware | Handler and Principal | The forgotten Permission check, if handlers deny by default |
| Business logic | The loaded resource | IDOR, tenancy violations, amount limits, assurance requirements |

The load-bearing sentence: the resource-level check reads the resource's attributes, so it cannot happen before the resource is loaded. That single data dependency is why edge-only enforcement is structurally insufficient rather than merely incomplete. And enforcement placed on a *path* can be routed around — direct pod addressing, a legacy load balancer, a debug route, a queue consumer, a scheduled job, an internal method call — while enforcement at the resource cannot.

**It flips when:**
- A single deployable with exactly one ingress route may collapse the gateway and middleware layers — and the reason should be stated, not assumed.
- The resource-level check may be omitted only for endpoints that read no resource, and even then the tenancy term belongs in the query predicate.
- Ownership checks do **not** move up into middleware by loading the resource there. That produces a double read and a time-of-check-to-time-of-use gap.

**Full treatment:** [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [API Gateway and BFF Patterns](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md), [Decorator for Permission Checks](../../part-5-design-patterns/05-decorator-for-permission-checks/README.md)

### Axis 4 — standing privilege vs just-in-time elevation

**The position.** Standing privilege for the Permissions a role exercises continuously — reading the queue, viewing a dashboard, handling ordinary tickets. Just-In-Time elevation for everything that mints privilege or moves money: `role:assign`, `secret:read`, `apikey:create`, deploy rights, impersonation, Policy authorship, production data access. The dividing line is not sensitivity in the abstract but **frequency of use versus cost of compromise**: privilege held continuously is exposed during every compromise of its holder, so a Permission used twice a quarter and catastrophic once is the canonical JIT candidate.

JIT is only real with all five parts: a request, a *different* approver, a stated reason, a step-up authentication, and an `expires_at` that needs no cleanup job. Four out of five is standing privilege with paperwork.

**It flips when:**
- The elevation service itself is a dependency of incident response — then a break-glass path exists, and it is a control rather than a backdoor only with an independent credential path, split custody, an alarm on use, time-boxed automatic revocation, and a rehearsal schedule.
- No second approver exists at 02:00 — then the honest design is self-approval with a mandatory alarm, a short expiry, and a reviewed record, which is weaker and should be named as weaker rather than presented as JIT.
- Elevation latency would cause customer harm (a trading halt, a safety system) — then standing privilege with compensating detection, and the compensation is stated.

**Full treatment:** [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md)

### Axis 5 — centralized PDP-as-a-service vs embedded per-service evaluation

**The position.** Embedded — in-process or sidecar evaluation — fed by **versioned Policy bundles** distributed to every evaluator, with a central service reserved for rules requiring data only it holds, and always behind a local cache. The arithmetic decides it: hops per user action multiplied by decisions per hop multiplied by PDP round-trip latency, and with eight decisions per action a central PDP is eight network calls on the critical path of every click.

The stronger argument is not latency but failure domain. A central PDP on every request path is a correlated failure domain covering every endpoint in the system, and because authorization fails closed, its unavailability is total unavailability. It also still does not bind Tokens already issued, so it buys less consistency than it appears to.

What *is* centralized is authorship and distribution: one PAP, one review path, one versioned bundle, one content hash — so that "which version of the rules did that decision use, and can you replay it?" has an answer. Centralizing the *rules* while distributing the *evaluation* is the position.
**It flips when:**
- A decision genuinely requires data that only a central component holds and cannot be shipped — a ReBAC relationship graph too large to replicate, a real-time risk score. Then a central call, cached locally, with an explicit `Indeterminate` outcome when it fails rather than a substituted default.
- The number of services is small and the Policy language is complex enough that per-service embedding means per-service divergence — then a sidecar, which is embedded evaluation with centralized distribution, and is usually the right middle.
- Regulatory requirements demand a single evaluated-decision log of record — which is satisfied by centralizing the Audit stream rather than the evaluation.

**Full treatment:** [PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md), [Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md)

### Axis 6 — strong vs eventual consistency for permission changes

**The position.** Authorization is a bounded-staleness system, and the engineering deliverable is a *measured bound per change class* plus a fail-closed fallback — not a claim of immediacy that no distributed system can honour. Claiming strong consistency across every Token, cache, and replica is claiming something the architecture does not provide.

The distinction that does most of the work is **direction**:

| Change | Staleness effect | Consistency requirement |
|---|---|---|
| Additive (granting a Role, widening a Scope) | Under-permits — the user sees "access denied" until it converges | Eventual is fine. It fails closed by construction |
| Subtractive (revoking a Role, disabling an account) | Over-permits silently | Needs a fast path — per-request version comparison for privileged Principals |
| Policy or Role-composition change | Broad blast radius in both directions | Deliberately *slower* and staged, because faster propagation spreads a mistake faster |

Two achievable guarantees are worth naming when global consistency is not: **read-your-writes for the administrator** who made the change, and **monotonic reads for the affected user**, which together prevent the flapping where a user's access appears and disappears depending on which replica served them.

**It flips when:**
- The subject is a compromised administrator or an active incident — then the fast path is used and the cost is a keyed read per request.
- The change is a Policy edit affecting every tenant — then staged rollout with a canary is correct and speed is actively undesirable.
- A regulator requires provable immediate effect — then the enforcement must move to a strongly-consistent chokepoint for that specific operation, accepting the availability coupling for one endpoint rather than for all of them.

**Full treatment:** [Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)

### Axis 7 — RBAC spine with ABAC conditions vs pure ABAC or ReBAC

**The position.** RBAC as the spine, with ABAC conditions attached to Roles and Grants for the dimensions that vary — amount, region, record state, hour, assurance level — and ReBAC only when access genuinely follows a relationship hierarchy with inherited sharing. The deciding property is **answerability**: "who can issue refunds" is a query under RBAC and an enumeration problem under pure ABAC, and that question is asked quarterly by auditors, which makes it a product requirement rather than an aesthetic preference.

Role explosion is not an argument for abandoning RBAC. Its actual cause is resource and environment dimensions encoded into Role *names* (`refund_approver_emea_under_500`), and the fix is Grant scope plus ABAC conditions, not a deeper hierarchy.

**It flips when:**
- Access is per-object, user-driven, and inherited through nesting — documents in folders, repositories in organizations — then ReBAC, and the consistency-token cost on the read path is accepted rather than discovered.
- Sharing is per-resource, flat, and small — then a plain ACL, which is simpler than either.
- The conditions on a single Permission exceed what a reviewer can hold — then the Policy is expressed as data in a rule language with tests, not as more Roles.

**Full treatment:** [Authorization Models](../../part-1-foundations/04-authorization-models/README.md), [Policy](../../part-2-domain-model/06-policy/README.md), [Role](../../part-2-domain-model/04-role/README.md), [RBAC Engine Pattern](../../part-5-design-patterns/01-rbac-engine-pattern/README.md), [Specification Pattern for Policy Rules](../../part-5-design-patterns/08-specification-pattern-for-policy-rules/README.md)

### Axis 8 — long-lived static Credential vs short-lived federated Credential

**The position.** Short-lived and federated wherever the counterparty supports it, because it *removes* the rotation problem rather than relocating it — the provider rotates its own signing keys behind a JWKS endpoint with `kid`, and nothing on the consuming side changes. A long-lived static key is chosen only when nothing better exists, and it then arrives with five compensations: secret-manager custody with runtime issuance, narrowest available Scope, one key per integration and environment, source restriction, and two simultaneously-active keys so rotation is not an outage.

The federation detail that decides whether the design is correct or catastrophic is the trust policy: pin **both** the audience and the subject, with an anchored exact match on repository and environment or ref. Checking the subject without pinning the audience is the misconfiguration that grants the Role to strangers.

**It flips when:**
- The provider offers only a static key — then the compensations above, plus a registered key prefix so public scanners can report leaks, plus per-key usage baselines.
- The consumer is a device with no network at provisioning time — then a per-device keypair generated on-device in a secure element with a birth certificate, which is the long-lived-identity-plus-short-lived-operational-certificate shape rather than a shared static key.
- Rotation would require coordinated downtime — that is the signal the design is missing dual-key support, not a reason to skip rotation.

**Full treatment:** [CI/CD Pipeline Service Accounts](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md), [Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md), [Service-to-External-Service Auth Architecture](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [IoT Device Identity and Provisioning](../../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md)

### Axis 9 — caching decisions vs caching decision inputs

**The position.** Cache the **inputs** — the resolved Grants for a Principal, the Role-to-Permission catalog, the Policy bundle — not the decisions. Caching `(principal, action, resource)` results is a correctness bug in the general case, because the resource's attributes can change independently of anything the cache observes, and its hit rate is poor because the key space is enormous. It loses on both sides of the trade.

Two rules follow. The resolved-Grant cache's TTL **is** the revocation latency, which makes it a security parameter rather than a performance tuning knob. And the tenant is the first component of every cache key, or the caching layer is a cross-tenant channel — an authorization bug rather than a caching bug.

**It flips when:**
- The decision is a pure function of near-immutable inputs with no resource dependency — a route-to-Role mapping at the gateway — where the "decision" is really a catalog lookup, and caching it is caching an input.
- An expensive ReBAC graph traversal dominates latency — then cache the *traversal result* with a consistency token, which is a versioned input rather than a decision.
- Two cache tiers exist — then the staleness bound is the **sum** of the L1 and L2 TTLs, not the shorter of them, which is the arithmetic most people quote backwards.

**Full treatment:** [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md), [Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md)

## Tradeoffs

The nine axes compressed to one line each — the form worth being able to produce from memory.

| Axis | Position | Flips when |
|---|---|---|
| Session vs Token | Session for owned browser surfaces, Token when a verifier cannot reach the store | A verifier is outside the store's reach, or the client cannot hold a cookie |
| Fail-closed vs fail-open | Fail closed, with degraded *inputs* rather than skipped decisions | Never. Only the amount of pre-designed degraded mode changes |
| Gateway vs business logic | All three layers, because each sees something the others cannot | A single deployable with one ingress may merge the first two — and say why |
| Standing vs JIT privilege | Standing for continuous work, JIT for privilege-minting and money-moving | No second approver exists, or elevation latency causes customer harm — name the weakening |
| Central PDP vs embedded | Embedded evaluation, centralized authorship and versioned distribution | A decision needs data only a central component holds — then cache it and return `Indeterminate` on failure |
| Strong vs eventual consistency | Bounded staleness with a measured per-class number, subtractive changes on the fast path | Compromised Principal: fast path. Policy edit: deliberately staged |
| RBAC spine vs pure ABAC | RBAC spine plus ABAC conditions, because answerability is a requirement | Inherited hierarchical sharing — then ReBAC with consistency tokens |
| Static key vs federated | Federated short-lived, audience *and* subject pinned with anchored matching | Provider offers only a static key — then five named compensations |
| Cache decisions vs inputs | Inputs. The Grant cache TTL is the revocation latency | The "decision" is really a catalog lookup with no resource dependency |

Three meta-positions cut across all nine and explain the rest:

**Silent failures cost more than loud ones.** Over-permitting produces no error, no alert, and no ticket. Over-denying produces all three. Every ambiguity above resolves toward the loud failure, which is why fail-closed, deny-by-default, and reject-on-absent-claim are the defaults.

**Defense in depth is not redundancy.** Edge rate limiting, per-service Permission checks, structural tenant scoping, and Audit each catch a different failure.

**Security parameters must have numbers.** Token lifetime, cache TTL, staleness cap, elevation window, revocation latency, skew tolerance. A design that states these as numbers and justifies each against a blast radius is arguing. A design that states them as adjectives is describing.

## Interview Angle

- State the position, then the flip condition, unprompted. "Fail closed — and the version that survives an outage is degrading inputs to bounded-stale values with an absolute age cap, refusing privilege-minting operations" covers a position, a nuance, and an operational bound in one sentence.
- Interviewers frequently push back on fail-closed with "so you would rather the system go down?" The answer is the fail-open versus degraded-input distinction plus per-endpoint behavior. Conceding to fail-open under pressure is scored as not having held the position for a reason.
- Axis 5 is where candidates over-centralize most often, usually because a central authorization service sounds more architected. Doing the fan-out arithmetic aloud and naming the correlated failure domain reverses that impression immediately.
- Axis 6's direction asymmetry — additive changes may be eventually consistent, subtractive ones may not — is the most differentiating idea here, because most candidates treat all permission changes as one problem.
- Axis 9 is a small trap with a clean answer: caching decisions sounds like the obvious optimization and is a correctness bug, and saying the Grant cache's TTL *is* the revocation latency connects caching to blast radius in one move.
- Numbers matter more than mechanism names. "Sixty-second internal Token lifetime, five-minute Grant cache TTL, fifteen-minute absolute staleness cap, thirty-minute elevation window" is more convincing than any amount of discussion of statelessness.

## Key Takeaways

- Every axis in this book is the same two forces: blast radius wants state, verification, narrow scope, and short lifetimes, while availability and latency want the opposite. A position is a chosen point, and it needs a stated flip condition.
- Session versus Token is decided by where the verifier sits, not by a preference for statelessness — and every Token revocation remedy adds state back somewhere else.
- Authorization fails closed with no exception. Degrading an input to a bounded-stale value is defensible, skipping the decision is not, and the staleness cap is absolute.
- Enforcement is layered because the three placements see different things, and the resource-level check cannot precede the resource load.
- Standing privilege for continuous work, JIT for privilege-minting actions, with all five JIT components present — request, separate approver, reason, step-up, automatic expiry.
- Embedded evaluation with centralized authorship and versioned bundles. A central PDP on every request path is a correlated failure domain over every endpoint.
- RBAC stays the spine because answerability is a product requirement, with ABAC conditions for varying dimensions and ReBAC only for inherited hierarchical sharing.
- Federated short-lived credentials remove the rotation problem, and the trust policy must pin the audience as well as the subject.
- Cache inputs, never decisions. The resolved-Grant cache TTL is the revocation latency, and the tenant is the first component of the key.
- Next: [Interview Checklist](../05-interview-checklist/README.md) turns all of this into a scannable pass to run before declaring a design finished.
