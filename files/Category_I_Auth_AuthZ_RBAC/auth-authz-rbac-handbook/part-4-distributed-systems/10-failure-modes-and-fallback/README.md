# Failure Modes and Fallback

> A system that fails open under load has not chosen availability over security. It has handed the attacker a switch: induce the failure, and every check in the system stops running.

**Depends on:** [Policy](../../part-2-domain-model/06-policy/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md), [Session vs Token Architecture](../../part-3-architecture/08-session-vs-token-architecture/README.md), [SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md), [Distributed Authorization Caching](../06-distributed-authorization-caching/README.md), [Consistency of Permission Changes](../09-consistency-of-permission-changes/README.md)
**Used by:** [Part V — PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Part VI — SSO Portal for Enterprise](../../part-6-case-studies/08-sso-portal-for-enterprise/README.md), [Part VI — Bank-Grade MFA and Step-Up Auth](../../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md), [Part VII — Optimization and Tradeoffs](../../part-7-interview-guide/04-optimization-and-tradeoffs/README.md), [appendix/security-checklist.md](../../appendix/security-checklist.md)
**Trust relationship:** all three. Every relationship has a dependency that can be down — the Session store or IdP for a human, the token exchange service or mesh CA for a workload, a provider's token endpoint for an external call — and the correct degraded behaviour differs by *endpoint value*, not by relationship.

## Core Idea

**Authorization fails closed. This book takes that position without qualification.**

The argument is not that denial is pleasant. It is that fail-open is not a security posture at all: if a decision that cannot be computed resolves to permit, then **the authorization guarantee is only as strong as the availability of every dependency in the decision path**, and an attacker who can degrade any one of them — a PDP, an attribute source, a cache, a network link — has disabled every check in the system at once. That converts an availability incident into a total authorization bypass, and it is triggerable on demand.

What fail-closed obliges in return is real work, and it is the rest of this chapter. A component whose degradation mode is "deny every request in the system" is an availability problem wearing latency clothing ([Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md)), so fail-closed is only responsible when paired with three things: **stale inputs used within a stated age bound for low-value operations**, **a designed degraded mode per endpoint class rather than a framework default**, and **a rehearsed break-glass path** for the case where the failure locks out the humans who would fix it.

## Concept

### Why fail-open is not a tradeoff

```mermaid
flowchart TB
    subgraph OPEN["❌ FAIL-OPEN authorization"]
        O1["PDP unreachable → decision Indeterminate → PERMIT"]
        O2["An attacker who can make the PDP unreachable —<br/>a request flood, a connection-pool exhaustion,<br/>a DNS failure, a noisy neighbour — obtains<br/>UNIVERSAL ACCESS to every protected operation."]
        O3["The authorization guarantee is now:<br/>'enforced whenever every dependency is healthy.'<br/>An attacker chooses when that is."]
        O4["Worse: the bypass is SILENT. The requests<br/>succeed, look normal, and appear in no denial metric.<br/>Discovery is post-hoc, from the damage."]
        O1 --> O2 --> O3 --> O4
    end
    subgraph CLOSED["✅ FAIL-CLOSED authorization"]
        C1["PDP unreachable → Indeterminate → DENY + error signal"]
        C2["An attacker who degrades the PDP causes<br/>a DENIAL OF SERVICE. Bad, bounded, loud,<br/>and it buys them nothing they did not have."]
        C3["The guarantee is unconditional:<br/>no decision, no action."]
        C4["The obligation this creates: the denial must be<br/>DISTINGUISHABLE from a policy denial, or a<br/>dependency outage is diagnosed as a policy change<br/>hours late (Part II ch.6's Indeterminate)."]
        C1 --> C2 --> C3 --> C4
    end
    ASYM["The underlying asymmetry, from Part I ch.1 and the Threat Model:<br/>over-permitting is silent and unbounded#59; over-denying is loud and bounded.<br/>A design decision that resolves ambiguity toward the silent, unbounded<br/>outcome is wrong regardless of how the availability numbers look."]
    OPEN --> ASYM
    CLOSED --> ASYM
```

The steelman is worth stating so it can be answered precisely. There *are* dependencies whose failure should not deny, and they are not the authorization decision — they are **individual inputs** to it. A device-posture source being unreachable can legitimately resolve to "posture unknown," which a [Policy](../../part-2-domain-model/06-policy/README.md) then evaluates: permit reads, deny approvals. That is not failing open; it is a rule that has an explicit branch for a missing attribute, and the *decision* is still computed and still enforced. The distinction is exact:

- **Failing open** = no decision was computed, and the action proceeded.
- **Degrading an input** = a decision was computed, using an explicitly-modelled "unknown" or a stale value, within a stated bound, and recorded as such.

Everything defensible lives in the second category.

### Dependency-by-dependency: what can degrade and what must hard-fail

| Dependency down | Serve from stale/local? | What continues | What must hard-fail |
|---|---|---|---|
| **Central PDP** | Yes — last-known-good Policy bundle evaluated in-process | Everything the local bundle can decide. If bundles are distributed, a PDP outage is a non-event for the hot path | Rules that genuinely need data only the PDP holds (a relationship graph) |
| **Attribute source (PIP)** — `refund_limit`, posture | Yes — cached value, with a hard age bound, or an explicit "unknown" branch | Reads and low-value writes | Any rule where the attribute *is* the control: amount limits, posture-gated approvals |
| **Grant store** | Yes — cached resolved Grants, past their normal TTL, within a stated maximum age | Reads. Routine writes, cautiously | Privilege-minting operations (`role:assign`, `apikey:create`), money movement, anything for a Principal whose `pv` cannot be confirmed |
| **Privilege-version counter** | No — this is the freshness oracle | Non-privileged traffic (which does not consult it) | Privileged Principals. If staleness cannot be ruled out, deny — [Chapter 9](../09-consistency-of-permission-changes/README.md)'s "refuse to decide" |
| **Distributed cache (L2)** | Yes — L1 absorbs it | Everything, at a higher miss rate against the authority | Nothing, if single-flight prevents a stampede from taking the authority down too |
| **JWKS endpoint** | Yes — keys cached for an hour | All verification with known `kid`s | Tokens signed with a *new* `kid` that was never fetched — which is exactly why the rotation ordering in [Chapter 4](../04-key-management-and-rotation/README.md) requires convergence before the switch |
| **Denylist / revocation store** | **This is the hard one** | Non-privileged reads, if the design says so *in advance* | Privileged operations. A verifier that cannot check revocation state cannot distinguish a live Token from a revoked one |
| **Token exchange service (STS)** | No — it mints, and nothing else can | In-flight requests holding valid Tokens complete; cached exchanged Tokens keep working ([Chapter 1](../01-token-propagation-across-services/README.md)) | New delegation. Chains that need a fresh audience stall |
| **Session store** | Only if sessions were locally cached, which is usually not the design | Token-based traffic | All Session-based authenticated traffic. This is the coupling [Part III, Chapter 8](../../part-3-architecture/08-session-vs-token-architecture/README.md) says to state in the design rather than discover |
| **Identity Provider / federated IdP** | Yes, in the specific sense below | **All existing sessions and Tokens** — the availability inversion that makes Token architectures survivable | All new logins. This is the enterprise lockout scenario |
| **KMS** | Signing cannot be cached | Verification (public keys are cached), and any request holding a Token | New Token minting, new certificate issuance. Grace = half a certificate lifetime ([Chapter 2](../02-mtls-and-service-identity/README.md)) |
| **Mesh CA / identity server** | Yes — existing SVIDs remain valid | All traffic, for up to half a certificate lifetime | Renewals. After the grace window, the fleet stops being able to call anything |
| **Revocation topic** | Yes — TTLs still expire entries | Everything | Nothing immediately, but the convergence bound reverts to the TTL floor, and an unacknowledged revocation is a paged incident ([Chapter 5](../05-revocation-and-logout-everywhere/README.md)) |

Two patterns run through the table. **Verification degrades gracefully and minting does not** — public keys, cached bundles, and cached Grants let verifiers keep working, while anything that must produce a *new* credential is hard-blocked by its authority being down. And **the split between "continues" and "hard-fails" is drawn by endpoint value, not by dependency**: the same Grant-store outage permits a read and refuses a refund.

### Degraded mode, designed rather than defaulted

A degraded mode is a set of explicit rules, written before the incident, about which stale inputs may be used, for how long, for which operations. Three parameters, per endpoint class:

```mermaid
flowchart TB
    subgraph CLASSES["Endpoint classes — the axis that actually decides behaviour"]
        R["READ, low value<br/>e.g. list my invoices<br/>Stale Grants: allowed up to 15 min<br/>Stale attributes: allowed<br/>Missing pv check: allowed for non-privileged<br/>→ SERVE, and stamp the Audit record 'degraded'"]
        W["WRITE, ordinary<br/>e.g. update a description<br/>Stale Grants: allowed up to 5 min<br/>Stale attributes: only if not the control<br/>→ SERVE, degraded, and rate-limit"]
        V["HIGH VALUE<br/>money movement · data export ·<br/>anything for another tenant<br/>Stale anything: NOT allowed<br/>→ DENY with reason dependency_unavailable"]
        P["PRIVILEGE-MINTING<br/>role:assign · apikey:create ·<br/>secret:read · impersonation<br/>→ DENY, always, no degraded mode exists.<br/>These are the operations an attacker wants during<br/>exactly the confusion an outage creates."]
    end
    subgraph RULES["The three parameters, stated per class"]
        P1["① MAXIMUM STALENESS AGE — an absolute cap,<br/>independent of the normal TTL. A cache entry may<br/>be served past its TTL, but never past this age.<br/>Without a cap, 'use the cache' means 'forever.'"]
        P2["② EXPLICIT UNKNOWN BRANCHES — a Policy that can<br/>evaluate with posture=unknown or limit=unknown,<br/>rather than an evaluator that throws."]
        P3["③ AUDIT MARKING — every decision made on degraded<br/>inputs is recorded as such, with the input's age.<br/>This is what makes post-incident scoping possible:<br/>'which permits were granted on stale privilege?'<br/>is then a query rather than an unanswerable question."]
    end
    CLASSES --> RULES
    NOTE["Parameter ③ is the one that is always missing and is the cheapest to add.<br/>Without it, a degraded mode is indistinguishable from normal operation<br/>in the record, and the incident review cannot bound what happened."]
    RULES -.-> NOTE
```

The **maximum staleness age** is worth dwelling on because it is the difference between a designed degraded mode and an unbounded one. "On a Grant-store outage, serve from cache" without a cap means a multi-hour outage serves privilege that was revoked at the start of it. A cap of fifteen minutes for reads converts that into a bounded exposure whose size was chosen deliberately — which is the same reasoning as choosing a Token lifetime.

**Audit marking** is the parameter that turns an incident from open-ended into scoped. A decision record carrying `degraded: true, inputs_age: 340s` lets the review answer "which permits were issued on stale privilege, for which Principals, during the window" — the question that otherwise consumes a week and ends in an assumption.

### Fail-closed under overload, and why the denial must be legible

Fail-closed has one dangerous interaction: **a slow decision path becomes a denial flood**, and a denial flood looks exactly like a policy misconfiguration or an attack. If they are not distinguishable, the outage is diagnosed hours late — the failure [Policy](../../part-2-domain-model/06-policy/README.md) introduces `Indeterminate` to prevent.

Four mechanics make it legible and survivable:

- **Distinct reason codes and distinct metrics.** `permission_not_held` is a policy denial. `dependency_unavailable` is an outage. They must never share a counter, and the second one pages while the first one is a dashboard.
- **Aggressive timeouts with a designed fallback per endpoint class.** The framework default is always too long, and a decision path that holds a connection and a task slot for thirty seconds amplifies the tail non-linearly across every endpoint at once.
- **A circuit breaker in front of the remote decision path**, so that once it is clearly down, requests fail fast into the degraded-mode rules rather than each waiting out a timeout. Fast failure is what preserves capacity for the traffic the degraded mode *can* serve.
- **Load shedding that is authorization-aware.** When capacity is short, shed low-value reads before privileged operations — and never shed the *check* while admitting the request, which is fail-open by another name.

### The IdP outage — the incident that locks out an organization

This is the scenario that most needs rehearsing, and it follows directly from [Part III, Chapter 6](../../part-3-architecture/06-sso-and-federation/README.md)'s blast-radius note: one Identity Provider compromise is a compromise of every federated Service Provider, and by the same topology **one IdP outage is an authentication outage for every federated application at once.** For an enterprise that federated its workforce access to a single IdP, that is every employee, including the people who would remediate it.

```mermaid
sequenceDiagram
    autonumber
    participant EMP as Employee (browser)
    participant SP as Our application (SP)
    participant SS as SP Session store
    participant IDP as 🏛️ Identity Provider — DOWN<br/>(separate trust domain)
    participant BG as Break-glass path
    participant AUD as Audit store

    Note over EMP,IDP: ── 🌐 the IdP is unreachable. It is not ours to fix. ──
    EMP->>SP: GET /invoices (existing SP session cookie)
    SP->>SS: resolve session
    SS-->>SP: active — created before the outage
    SP-->>EMP: 200
    Note over SP: ✅ THE INVERSION THAT SAVES THE DAY:<br/>existing sessions do not consult the IdP.<br/>An IdP outage stops NEW logins, not current traffic<br/>(Part III ch.8's failure-radius inversion).

    Note over EMP,IDP: ── an hour later, sessions start hitting their absolute lifetime ──
    EMP->>SP: GET /invoices
    SP->>SS: resolve
    SS-->>SP: expired (absolute lifetime reached)
    SP->>IDP: redirect to /authorize
    IDP--xSP: unreachable
    SP-->>EMP: cannot authenticate — and now the org is progressively locked out<br/>as each session ages out. The lockout is a SLOW LEAK, not a cliff.

    rect rgb(235, 245, 235)
        Note over SP,AUD: MITIGATION 1 — cached grace-period sessions
        Note over SP: A PRE-AUTHORIZED, BOUNDED extension:<br/>· only for sessions that were already active<br/>· absolute lifetime extended by a fixed grace (e.g. +4 h)<br/>· read-only, or excluding high-value + privilege-minting operations<br/>· ONLY while the IdP is confirmed unreachable<br/>· every extended session stamped 'degraded' in Audit
        SP->>SS: extend within grace, marked degraded
        SP-->>EMP: 200 (reduced capability, banner shown)
        Note over SP: This is a DECISION MADE IN ADVANCE.<br/>Improvised during the incident it becomes<br/>'disable auth until the vendor is back.'
    end

    rect rgb(235, 245, 235)
        Note over EMP,BG: MITIGATION 2 — break-glass local accounts
        EMP->>BG: break-glass login (a handful of named accounts,<br/>local credential store, hardware factor, NOT federated)
        BG->>AUD: 🚨 alert on USE — page security, notify a channel,<br/>record which account, which operator, which reason
        BG-->>EMP: elevated session, time-boxed (e.g. 60 min), auto-expiring
        Note over BG: Purpose is remediation, not business continuity.<br/>Enough accounts to fix the outage. Not enough to run the company.
    end
```

**Break-glass design, stated concretely**, because it is the control most often listed and least often built properly:

- **A small, named set of accounts** — enough to remediate, not enough to operate the business. Their existence is documented and reviewed.
- **A credential path that shares nothing with the failed dependency.** Local password plus a hardware factor, verified by the application itself. A break-glass account that authenticates through the IdP is not a break-glass account.
- **Split custody and sealed storage.** The credential and its second factor held by different people, in a way that requires two humans to combine.
- **Loud on use.** Using it pages, posts to a channel, and creates a ticket automatically. The alert is the primary control, because the account's privilege is necessarily broad.
- **Time-boxed and auto-revoking.** A session from a break-glass login expires in minutes to an hour and does not renew, so a forgotten break-glass session is not a permanent backdoor.
- **Rehearsed on a schedule.** A credential nobody has tried in eighteen months is, with high probability, expired, rotated, or in a safe nobody can open. Quarterly exercise, with the result recorded.
- **Audited as a privilege event.** Break-glass use is a [Grant](../../part-2-domain-model/10-grant-and-delegation/README.md)-level event in [Audit](../../part-2-domain-model/11-audit-log/README.md), with reason, duration, and actions taken under it.

Two further structural mitigations, chosen for cost tolerance: **a secondary IdP or a second authentication method** at the same SP, configured and tested rather than theoretically available — which is much cheaper if the adapter boundary from [Part V, Chapter 7](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md) already exists — and **shorter SP absolute session lifetimes for sensitive applications**, accepting that the tradeoff runs the other way here: short sessions bound deprovisioning latency and *accelerate* lockout during an IdP outage. That tension is real and should be resolved explicitly per application rather than by choosing one number for everything.

## Architecture / Flow

### The degraded-mode decision, drawn

```mermaid
flowchart TD
    REQ["Request arrives. Principal authenticated."]
    REQ --> D1{"Can the decision be<br/>computed with FRESH inputs?"}
    D1 -->|Yes| OK["Normal path — decide and enforce"]
    D1 -->|No| D2{"Endpoint class?"}
    D2 -->|"PRIVILEGE-MINTING<br/>role:assign · apikey:create ·<br/>secret:read · impersonation"| HARD["DENY — reason dependency_unavailable.<br/>No degraded mode exists for these.<br/>An outage is exactly when an attacker<br/>wants them."]
    D2 -->|"HIGH VALUE<br/>money · export · cross-tenant"| HARD2["DENY — reason dependency_unavailable.<br/>Page. A refund is not worth a<br/>stale-privilege bet."]
    D2 -->|"ORDINARY WRITE"| D3{"Cached inputs younger<br/>than the stated cap?"}
    D2 -->|"LOW-VALUE READ"| D4{"Cached inputs younger<br/>than the stated cap?"}
    D3 -->|Yes| SERVE1["Decide on stale inputs.<br/>SERVE. Stamp Audit degraded=true<br/>with input age. Rate-limit."]
    D3 -->|No| HARD3["DENY — reason stale_inputs_exceeded_cap"]
    D4 -->|Yes| SERVE2["Decide on stale inputs.<br/>SERVE. Stamp Audit degraded=true."]
    D4 -->|No| HARD4["DENY — reason stale_inputs_exceeded_cap"]
    HARD --> SIG["Every branch here emits an<br/>OUTAGE signal distinct from<br/>policy-denial metrics. A denial flood must<br/>never be indistinguishable from a<br/>policy change or an attack."]
    HARD2 --> SIG
    SERVE1 --> SIG
    SERVE2 --> SIG
    HARD3 --> SIG
    HARD4 --> SIG
```

### One PDP outage, three endpoints

```mermaid
sequenceDiagram
    autonumber
    participant U as User
    participant SVC as Business service<br/>(local bundle + cached Grants, both stale)
    participant PDP as Central PDP — DOWN
    participant AUD as Audit store

    Note over U,SVC: ── 🏢 INTERNAL — the PDP has been unreachable for 6 minutes ──

    U->>SVC: GET /invoices (low-value read)
    SVC->>PDP: decide(...)
    PDP--xSVC: timeout (aggressive — 50 ms, then the breaker opens)
    Note over SVC: degraded rules: low-value read, cached Grants 6 min old,<br/>cap for reads is 15 min → within cap
    SVC-->>U: 200
    SVC->>AUD: permit · degraded=true · inputs_age=6m · breaker=open

    U->>SVC: PATCH /invoices/9f2 (ordinary write)
    Note over SVC: breaker already open — fails FAST, no timeout wait.<br/>Write cap is 5 min → 6 min exceeds it
    SVC--xU: 403 reason stale_inputs_exceeded_cap
    SVC->>AUD: deny · reason stale_inputs_exceeded_cap · inputs_age=6m

    U->>SVC: POST /invoices/9f2/refund (high value)
    Note over SVC: no degraded mode for money movement, at ANY input age
    SVC--xU: 403 reason dependency_unavailable
    SVC->>AUD: deny · reason dependency_unavailable · 🚨 paged

    U->>SVC: POST /roles/assign (privilege-minting)
    Note over SVC: never degraded. This is the operation an attacker<br/>most wants during the confusion of an outage.
    SVC--xU: 403 reason dependency_unavailable
    SVC->>AUD: deny · 🚨 paged, and flagged as an attempted privilege change during an outage

    Note over U,AUD: One outage, four different correct answers — decided by ENDPOINT VALUE,<br/>not by the dependency and not by a global switch.
```

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Authorization on an uncomputable decision | Fail open / fail closed | **Fail closed, unconditionally.** Fail-open makes the guarantee conditional on availability, and an attacker chooses when that holds. |
| A missing individual input | Throw and deny / an explicit unknown branch in the Policy | Explicit branch. That is degrading an input, not failing open — the decision is still computed and enforced. |
| Stale cached inputs during an outage | Never use them / use them with a hard maximum age, per endpoint class | Use them within a stated cap. "Serve from cache" with no cap means serving privilege revoked hours ago. |
| Which operations get a degraded mode | All / low-value reads and ordinary writes only | Reads and ordinary writes. High-value operations and privilege-minting operations have no degraded mode, at any input age. |
| Recording degraded decisions | Same record as normal / marked with `degraded` and the input age | Marked. It is the cheapest parameter to add and the only thing that makes post-incident scoping a query rather than an assumption. |
| Denial reason codes during an outage | Reuse the policy-denial code / a distinct `dependency_unavailable` | Distinct, with distinct metrics and paging. Otherwise a dependency outage is diagnosed as a policy change hours late. |
| Remote decision timeouts | Framework default / aggressive with a circuit breaker | Aggressive plus a breaker. Once the dependency is down, failing fast preserves the capacity that the degraded mode can still serve. |
| Load shedding | Shed uniformly / shed low-value traffic first, never shed the check | Value-aware shedding. Admitting a request while skipping its check is fail-open by another name. |
| Session store availability coupling | Accept it implicitly / state it and design the degraded mode | State it. With Sessions, the store's availability *is* the availability of authenticated traffic. |
| IdP outage handling | Wait for the vendor / pre-authorized grace extension plus break-glass | Both, decided in advance. Improvised mid-incident, "extend sessions" becomes "disable authentication until the vendor returns." |
| Grace-period extension scope | Extend everything / existing sessions only, reduced capability, bounded, audited | Existing sessions only, excluding high-value and privilege-minting operations, time-capped, and marked degraded. |
| Break-glass accounts | Not needed, everything is federated / a small named set with independent credentials | A small set, independent credential path, split custody, alarmed on use, time-boxed, auto-revoking, and rehearsed quarterly. |
| Break-glass sizing | Enough to keep the business running / enough to remediate | Enough to remediate. Business-continuity sizing turns break-glass into a parallel unmonitored authentication system. |
| SP absolute session lifetime | One number everywhere | Per application. Short bounds deprovisioning latency and accelerates lockout during an IdP outage — the tension is real and is resolved per application, not globally. |
| Secondary IdP | Theoretical fallback / configured and tested | Configured and tested, and much cheaper when an adapter boundary already exists. An untested fallback is documentation. |
| Rehearsal | Runbook exists / game-day exercised | Exercised. A break-glass credential nobody has used in eighteen months is probably expired, rotated, or in a safe nobody can open. |

## Interview Angle

- Take the position and defend it: authorization fails closed, because fail-open makes the guarantee conditional on the availability of every dependency, and an attacker who can degrade one has disabled every check at once — silently, with no denial metric moving.
- The distinction that demonstrates precision: failing open means no decision was computed and the action proceeded; degrading an input means the decision *was* computed on an explicit unknown or a bounded-stale value and was still enforced. Everything defensible is the second thing.
- Expect "so you'd rather the whole system go down than let one request through?" The answer is that fail-closed is paired with a designed degraded mode: low-value reads served from bounded-stale inputs, high-value and privilege-minting operations refused. It is a per-endpoint answer, not a global switch.
- The maximum-staleness cap is a strong specific. "Serve from cache during the outage" without an absolute age cap means a three-hour outage serves privilege revoked at its start.
- Volunteering the Audit marking — `degraded: true` with input age — is a cheap detail that reframes an incident review from an unanswerable question into a query, and almost nobody raises it.
- Distinct reason codes and distinct metrics for `dependency_unavailable` versus `permission_not_held` is the operational point: a denial flood that is indistinguishable from a policy change is diagnosed hours late.
- The IdP outage question is the best available test of blast-radius thinking. The strong answer names the inversion (existing sessions continue, new logins fail, so the lockout is a slow leak as sessions age out), then the two mitigations — pre-authorized bounded grace extension and a properly-built break-glass path — and then the tension that short SP sessions bound deprovisioning latency while accelerating lockout.
- A weak answer lists "break-glass accounts" without the controls. Independent credential path, split custody, alarm on use, time-boxed auto-revocation, and quarterly rehearsal are what separate a control from a backdoor with a nickname.

## Key Takeaways

- Authorization fails closed. Fail-open makes the guarantee conditional on every dependency's availability, hands the attacker a trigger, and produces a bypass that moves no denial metric.
- Failing open is not the same as degrading an input. An unreachable attribute source can legitimately resolve to an explicit "unknown" that a Policy evaluates — the decision is still computed and enforced.
- Verification degrades gracefully and minting does not: cached public keys, Policy bundles, and Grants keep verifiers working, while anything that must produce a new credential is blocked by its authority being down.
- The split between "continues" and "hard-fails" is drawn by endpoint value, not by which dependency failed. One Grant-store outage permits a read, refuses a refund, and never permits a privilege-minting operation.
- A degraded mode has three stated parameters: a maximum staleness age per endpoint class, explicit unknown branches in Policies, and Audit marking of every degraded decision with the input's age.
- The maximum staleness cap is what makes "serve from cache" bounded. Without it, a long outage serves privilege that was revoked at its start.
- Fail-closed under overload becomes a denial flood, so `dependency_unavailable` needs a distinct reason code, distinct metrics, and a page — otherwise an outage is diagnosed as a policy change hours late.
- Aggressive timeouts plus a circuit breaker preserve the capacity the degraded mode can still serve, and load shedding is value-aware. Admitting a request while skipping its check is fail-open under another name.
- One IdP outage is an authentication outage for every federated application. The saving inversion is that existing sessions continue and only new logins fail, which makes the lockout a slow leak as sessions age out rather than a cliff.
- The two mitigations are decided in advance: a bounded, capability-reduced, audited grace extension for already-active sessions, and break-glass accounts with an independent credential path, split custody, alarms on use, automatic expiry, and quarterly rehearsal — sized to remediate, not to run the business.
- Short SP absolute sessions bound deprovisioning latency and accelerate lockout during an IdP outage. That tension is resolved per application, explicitly, rather than with one global number.
- **Part IV is complete.** Part III's architectures have now been run across many nodes, regions, tenants, clocks, and failures: identity propagated per hop, credentials rotated continuously, revocation fanned out and measured, caches invalidated by version, tenancy enforced structurally, and every ambiguity resolved toward denial. [Part V](../../part-5-design-patterns/01-rbac-engine-pattern/README.md) turns the recurring shapes in all of this — the engine that evaluates Roles, the PEP/PDP/PIP/PAP split, the chain of enforcement handlers, the delegation wrapper, the provider adapter — into reusable patterns, now that the pain each one solves has been felt.
