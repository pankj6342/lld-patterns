# Delegation and Impersonation Pattern

> Two identities, one request, and one rule that makes everything downstream work: the acting identity and the on-behalf-of identity are separate fields on the Principal, and no code path is allowed to collapse them into one.

**Depends on:** [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Principal](../../part-2-domain-model/02-principal/README.md), [Audit Log](../../part-2-domain-model/11-audit-log/README.md), [Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md)
**Used by:** [Observer Pattern for Audit Events](../10-observer-pattern-for-audit-events/README.md), [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [Part VI — Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md), [Part VII — Common Mistakes](../../part-7-interview-guide/02-common-mistakes/README.md)
**Trust relationship:** skewed, unlike most of Part V. **Impersonation is a UI-to-service and admin-tooling concern** — a human support agent operating a console as a customer, with consent, notification, and time-boxing as the controls. **On-behalf-of delegation is a service-to-service concern** — the propagation shape that lets the eleventh internal hop authorize against the original end user rather than against its own workload identity ([Token Propagation](../../part-4-distributed-systems/01-token-propagation-across-services/README.md)). Both produce the same two-field Principal, which is why they share a pattern.

## Core Idea

[Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md) established the domain concept: delegation is a Grant whose subject and beneficiary differ, impersonation and on-behalf-of are distinct modes with distinct rules, and delegated authority is an intersection rather than a transfer. [Audit Log](../../part-2-domain-model/11-audit-log/README.md) then named the defect that appears when the code shape does not match that model — **the unattributable action**: an audit record naming a customer who was asleep, because the support agent who actually did it was never carried anywhere the record could read.

[Token Propagation](../../part-4-distributed-systems/01-token-propagation-across-services/README.md) named the same defect from the other direction: subject fidelity must survive every hop, or the eleventh service authorizes against the caller's authority instead of the user's, which is the confused deputy.

This chapter is the structural fix, and it is almost embarrassingly small: **the Principal has two identity fields, both first-class, and the type system prevents their merger.** Everything else — which one authorization evaluates against, which one quotas count, which one the audit record names, which one the UI displays — follows from having kept them apart. Systems that collapse them into a single "effective user" cannot recover the distinction later, at any price, because the information was discarded at construction time.

## Concept

### The collapse, and its four disguises

The defect always looks like a simplification. Four common forms:

| Shape | What it looks like | What is lost |
|---|---|---|
| **"Log in as user"** | The support tool mints an ordinary Session for the customer's Identity | Everything. The system genuinely cannot distinguish the agent's actions from the customer's — including in the customer's own security log |
| **Overwritten subject** | `principal.setSubject(customerId)` on the agent's Principal | The acting identity, silently, at one line that looked like a convenience |
| **Side-channel actor** | The agent's id in a thread-local or an MDC log field, not on the Principal | The pairing survives synchronous logging and is lost at the first thread-pool boundary, async hop, or queue publish |
| **Actor dropped at hop 2** | The first service sees both, mints a downstream Token with only `sub` | Attribution for everything past hop 1, which is where the money movement usually happens |

The third row is the most insidious because it *works in testing*. Impersonation appears correctly attributed in local logs and loses the actor exactly where the action is durable — inside an async worker, an outbound event, or a downstream service.

### The shape: two fields, never one

```mermaid
flowchart TB
    subgraph P["Principal — one object, two identities"]
        S["subject<br/>WHO THE ACTION IS ABOUT<br/>· authorization evaluates against<br/>  this identity's Privilege<br/>· tenant is resolved from here<br/>· the customer, or the end user"]
        A["actor  (optional)<br/>WHO IS REALLY DOING IT<br/>· the support agent, or the calling workload<br/>· never null-coalesced into subject<br/>· absent means 'nobody is delegating',<br/>  which is a different fact from<br/>  'actor equals subject'"]
        M["mode<br/>IMPERSONATE | ON_BEHALF_OF<br/>— the two have different rules,<br/>per Part II ch.10"]
        G["grantId + expiresAt<br/>the delegation Grant that authorized this,<br/>so it is revocable and it expires<br/>without anyone acting"]
        C["allowsWrite<br/>false by default for impersonation"]
    end
    Q["Consumers, and which field each one reads"]
    Q1["Authorization: subject's Privilege<br/>∩ actions the actor is permitted<br/>— never a union, never the actor's alone"]
    Q2["Audit: BOTH, in separate columns<br/>subject_id and actor_id"]
    Q3["Quotas and rate limits: the ACTOR<br/>— otherwise one agent's fan-out<br/>is charged to many customers"]
    Q4["UI: the actor sees a persistent banner<br/>naming the subject and the remaining time"]
    Q5["Notification: the SUBJECT is told<br/>an impersonation occurred"]
    P --> Q
    Q --> Q1
    Q --> Q2
    Q --> Q3
    Q --> Q4
    Q --> Q5
```

Two of those consumer rows are easy to get wrong in opposite directions.

**Authorization reads the subject, bounded by the actor.** Evaluating against the actor's own Privilege is the confused deputy; evaluating against the subject's alone permits an agent to do anything the customer could, including things the agent is specifically not trusted with. The rule from [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md) is an intersection — `subject_privilege ∩ actor_permitted_actions` — and delegation never amplifies upward.

**Quotas count the actor.** This is rarely stated and matters operationally: an agent scripting against forty customer accounts should exhaust *their* budget, not distribute the load across forty innocent quota buckets where no threshold ever trips.

### Absence is not equality

`actor == subject` and `actor == null` must remain distinguishable. A Principal with no actor is a direct action. A Principal whose actor equals its subject is a self-delegation, which is either a bug in the issuer or an attempt to launder an impersonated session into a direct one. Two structural defenses:

- The delegated Principal is produced by a **different factory** than the direct one, and the direct factory has no actor parameter to pass.
- **There is no setter.** The Principal is immutable, so `subject` cannot be overwritten after construction and the actor cannot be dropped by a later mutation.

This is the same argument as data-carrying states in the sibling State-Machine handbook: a field that must not exist in one shape should be absent from that shape rather than present and null.

### Policy conditions the pattern makes possible

Once `actingAs` is a claim rather than a log field, the delegation rules from [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md) become Policy conditions instead of scattered `if` statements — which means they are reviewable, testable, and shadow-evaluatable ([ch.2](../02-pep-pdp-pip-pap-pattern/README.md)):

| Rule | Condition | Why it is a rule and not a convention |
|---|---|---|
| Read-only under impersonation | `actingAs.mode == IMPERSONATE ∧ action.isMutating` → **Deny** | "See what the user sees" covers nearly all legitimate use; writes deserve a separate, higher-approval Grant |
| Never mint privilege while impersonating | `actingAs.present ∧ action ∈ {role:assign, apikey:create, mfa:reset, email:change}` → **Deny**, unconditionally | These are the actions that convert a 15-minute session into permanent access. Account-takeover-via-support is the specific attack |
| No privilege amplification | required Permission ∉ actor's own permitted set → **Deny** | An agent impersonating an administrator must not thereby administer |
| Delegation expiry is enforced at decision time | `now > actingAs.expiresAt` → **Deny** | The Grant expires with no cleanup job, and a long-lived carrier must not outlive it |
| Cross-tenant impersonation is refused | `actingAs.subjectTenant ≠ actor's may_act scope` → **Deny** | A global impersonation capability held by hundreds of agents is an unreviewed cross-tenant privilege |

The second row is worth stating as a position: **privilege-minting actions are denied under any delegation, regardless of Grants.** The distinction between a support session and a permanent compromise is precisely the ability to change a Credential, an email address, an MFA enrolment, or a Role while acting as someone else.

### Propagation: the pair must survive every hop

An impersonated action does not stop at the first service. The [Token Propagation](../../part-4-distributed-systems/01-token-propagation-across-services/README.md) rules apply with one addition: the delegation chain is part of what must be preserved and non-amplified.

```mermaid
flowchart LR
    subgraph EDGE["🛡️ Edge"]
        T1["Token minted for the impersonation session<br/>sub = c_88213 (customer)<br/>act = { sub: u_2201 } (agent)<br/>grant = g_9f2 · exp = +15m"]
    end
    subgraph INT["🏢 Internal network — every hop is its own trust boundary"]
        H1["Hop 1: order-service<br/>verifies the Token · reads BOTH identities<br/>exchanges for a narrower one"]
        T2["Exchanged Token<br/>sub = c_88213 · act = { sub: svc:order-service,<br/>act: { sub: u_2201 } } — the chain NESTS<br/>aud = billing-service · scope ⊆ incoming scope"]
        H2["Hop 2: billing-service<br/>authorizes against c_88213's Privilege<br/>bounded by u_2201's permitted actions<br/>records the whole chain in Audit"]
    end
    BAD["❌ The failure: hop 1 mints sub = c_88213 with NO act.<br/>Everything from hop 2 onward is attributed to a customer<br/>who did nothing, and the record cannot be repaired later."]
    T1 --> H1 --> T2 --> H2
    H1 -.-> BAD
    RULES["Three constraints, from Part II ch.10:<br/>· depth bounded at two or three hops<br/>· no amplification — each hop ⊆ the previous<br/>· shortest expiry in the chain wins"]
    T2 --- RULES
```

The nesting is what RFC 8693 token exchange standardizes, and the reason to use the standard shape rather than a custom header is that every hop already knows how to verify a signed Token and no hop needs to be taught to trust a bespoke `X-Impersonated-By`.

## Architecture / Flow

### An impersonation session, with both identities visible throughout

```mermaid
sequenceDiagram
    autonumber
    participant AG as Support agent (browser)
    participant EL as Delegation service
    participant GS as Grant store
    participant AS as Token issuer
    participant SVC as Business service
    participant PDP as PDP
    participant AUD as Audit store
    participant CU as Customer (notification)

    Note over AG,EL: ── public internet ──
    Note over AG: baseline Principal { subject: u_2201, actor: absent,<br/>roles [(support_agent, tenant:acme)] }
    AG->>EL: act as c_88213 for 15 min · reason "ticket 4412"
    EL->>GS: may_act Grant covering u_2201 → tenant acme customers?
    GS-->>EL: yes — tenant-scoped, read-only
    EL->>AG: step-up challenge (phishing-resistant factor)
    AG-->>EL: WebAuthn assertion
    EL->>GS: INSERT delegation Grant g_9f2 { subject c_88213,<br/>actor u_2201, mode IMPERSONATE, write false, +15m }
    Note over GS,AUD: Grant write and its Audit record commit in ONE transaction
    EL->>AUD: GRANT_CREATED · subject c_88213 · actor u_2201 ·<br/>approver · reason · via_credential
    EL->>CU: notification: a support agent accessed your account
    EL->>AS: issue carrier for the delegated Principal
    AS-->>AG: Token { sub c_88213, act {sub u_2201}, grant g_9f2, exp +15m }

    Note over AG,SVC: ── internal network ──
    AG->>SVC: GET /invoices/9f2 (both identities in the carrier)
    Note over SVC: Principal { subject c_88213, actor u_2201,<br/>mode IMPERSONATE, allowsWrite false }
    SVC->>PDP: decide(principal, invoice:read, resource)
    Note over PDP: evaluates against c_88213's Privilege,<br/>bounded by u_2201's permitted actions
    PDP-->>SVC: Permit (reason customer_owns_invoice)
    SVC->>AUD: AUTHZ_PERMIT · subject_id c_88213 · actor_id u_2201 ·<br/>grant_id g_9f2 · reason · roles_at_time
    SVC-->>AG: 200 (UI shows a banner: acting as c_88213, 12m left)

    AG->>SVC: POST /invoices/9f2/refund
    SVC->>PDP: decide(principal, invoice:refund, resource)
    PDP-->>SVC: Deny (reason impersonation_read_only, deciding rule D2)
    SVC->>AUD: AUTHZ_DENY · subject_id c_88213 · actor_id u_2201 · reason
    SVC-->>AG: 403

    AG->>SVC: POST /customers/c_88213/mfa/reset
    SVC->>PDP: decide(principal, mfa:reset, resource)
    PDP-->>SVC: Deny (reason privilege_minting_under_delegation, rule D3)
    SVC->>AUD: AUTHZ_DENY — high-fidelity: this attempt is a security signal
    SVC-->>AG: 403
    Note over GS: at +15m the Grant expires with no human action.<br/>The carrier is worthless past its exp regardless.
```

Three properties of this flow are the pattern, and each one is a field that had to exist:

**Every Audit row has two identity columns populated.** `subject_id = c_88213`, `actor_id = u_2201`. The question "who really did it" is answered by a column, not by correlating a session id against a support tool's own log.

**The refund denial is legible.** `impersonation_read_only` with a deciding rule tells the agent what happened and tells an investigator that the control worked. A bare 403 would have generated a support ticket claiming the system is broken.

**The MFA-reset attempt is a signal, not just a denial.** An attempt to mint privilege while impersonating is the account-takeover shape, and it is worth alerting on rather than counting.

### The read path: where each field is consumed

```mermaid
flowchart TB
    PR["Principal { subject, actor, mode, grantId, expiresAt, allowsWrite }"]
    subgraph DEC["Decision"]
        D1["PDP: subject's Privilege<br/>∩ actor's permitted actions<br/>− delegation denies (read-only,<br/>privilege-minting, expiry)"]
    end
    subgraph OBS["Observation"]
        O1["Audit: subject_id AND actor_id<br/>AND grant_id — all three, always"]
        O2["Metrics: impersonation minutes per agent<br/>— a number to drive DOWN, because<br/>routine impersonation means missing admin tooling"]
    end
    subgraph OPS["Operational"]
        P1["Quota and rate limit: keyed on the ACTOR"]
        P2["UI: persistent banner naming subject<br/>and remaining time"]
        P3["Customer-visible security log entry"]
    end
    subgraph PROP["Propagation"]
        R1["Token exchange preserves the nested chain,<br/>intersects scope, keeps the shortest expiry"]
    end
    PR --> DEC
    PR --> OBS
    PR --> OPS
    PR --> PROP
    NOTE["Every one of these consumers is impossible<br/>if the two identities were collapsed at construction."]
    OBS --- NOTE
```

The metrics box is the operational tell worth building on day one. Impersonation minutes per agent per week is a number that should trend downward; when it does not, the honest reading is that admin tooling is missing and impersonation is being used as a substitute, per [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md)'s last rule.

## Code

The shape, with the collapse made unrepresentable.

```java
package com.handbook.authzrbac.principal;

public record ActingAs(
    String actorId,            // WHO IS REALLY DOING IT
    Mode mode,                 // IMPERSONATE | ON_BEHALF_OF — different rules, per Part II ch.10
    String grantId,            // the delegation Grant: revocable, and it expires on its own
    Instant expiresAt,
    boolean allowsWrite,       // false by default for IMPERSONATE
    List<ActingAs> chain       // nested delegation, depth-bounded
) {}

public record Principal(
    String subjectId,                  // WHO THE ACTION IS ABOUT — authorization evaluates against this
    PrincipalType type,
    String tenantId,                   // resolved from the SUBJECT, never from the actor
    List<RoleAssignment> roles,
    Set<String> scopes,
    List<String> amr,
    Optional<ActingAs> actingAs        // absent ≠ actor equal to subject
) {
    // Two factories. The direct one has no actor parameter to pass, so collapse
    // is not something a caller can do by accident — or at all.
    public static Principal direct(String subjectId, /* ... */) { /* ... actingAs = Optional.empty() */ }
    public static Principal delegated(String subjectId, ActingAs actingAs, /* ... */) { /* ... */ }

    // No setters. Immutable. subjectId can never be overwritten, actingAs can never be dropped.
}
// Policy condition, expressed once instead of at nineteen call sites:
//   actingAs.present ∧ action ∈ PRIVILEGE_MINTING            → Deny(privilege_minting_under_delegation)
//   actingAs.mode == IMPERSONATE ∧ action.isMutating         → Deny(impersonation_read_only)
//   now > actingAs.expiresAt                                 → Deny(delegation_expired)
// ...
```

Four choices carry the pattern. `Optional<ActingAs>` rather than a nullable `actorId` field makes "no delegation" a distinct value rather than a sentinel that `equals` comparisons will eventually confuse with equality. Two factories mean the direct construction path has no way to express an actor, so an accidental collapse is a compile error rather than a code-review finding. Immutability means no later line can overwrite the subject — the single line that produced the "log in as user" defect in every system that has it. And `tenantId` is documented as resolved from the subject, because resolving it from the actor is how an agent's own tenant leaks into a customer's data scope.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Identity representation | One effective-user field / separate subject and actor | Separate, immutably. A collapse discards information that cannot be recovered at any later point, including during the incident that needs it. |
| Actor storage | Thread-local or log MDC / a field on the Principal | On the Principal. Side channels survive synchronous logging and vanish at the first thread-pool, async, or queue boundary — exactly where durable actions happen. |
| Absent actor | `actor == subject` for uniformity / `Optional.empty()` | Optional. Self-delegation is either an issuer bug or an attempt to launder an impersonated session, and it must stay detectable. |
| Which identity authorization reads | Actor's Privilege / subject's Privilege / intersection | Intersection: subject's Privilege bounded by the actor's permitted actions. The actor's alone is the confused deputy; the subject's alone lets an agent inherit an administrator. |
| Mutations under impersonation | Allowed if the target could / denied unless separately granted | Denied by default. "See what the user sees" is nearly all legitimate use; writes deserve their own approval. |
| Privilege-minting actions under delegation | Governed by ordinary Grants / denied unconditionally | Denied unconditionally. Credential, email, MFA, and Role changes are what turn a 15-minute session into permanent access. |
| Propagation | Drop the actor after the first hop / preserve the nested chain via token exchange | Preserve. Dropping it attributes every downstream action to someone who did nothing, and the record cannot be repaired retroactively. |
| Chain depth | Unbounded / two or three hops with no amplification and shortest-expiry-wins | Bounded. An unbounded chain is unreviewable and inflates every carrier. |
| Quota accounting | Charge the subject / charge the actor | Actor. Otherwise one agent's fan-out is spread across many customers' buckets and no threshold trips. |
| Impersonation authority | A capability of the support tool / a `may_act` Grant held by the Principal, tenant-scoped | A Grant. "The tool can impersonate" is a global capability nobody reviews; "this agent may act for this tenant's customers, until Friday" is reviewable. |
| Visibility to the impersonated party | Silent for operational convenience / notification plus a customer-visible security log entry | Visible, and tenant-configurable in enterprise deployments so a tenant can require it. |
| Operating measure | Count impersonation sessions for capacity / track impersonation minutes as a number to reduce | Track it downward. Routine impersonation is a missing-admin-tooling signal, not a feature. |

## Interview Angle

- The one-sentence answer that lands: an impersonated Principal carries both identities as separate immutable fields, because authorization needs the subject, quotas need the actor, and [Audit](../../part-2-domain-model/11-audit-log/README.md) needs both — and a collapse cannot be undone afterwards.
- Expect "how does support see what a customer sees?" A complete answer names a tenant-scoped `may_act` Grant, step-up before the session, read-only by default, minutes not hours, both identities on every audit record, and notification to the customer.
- Volunteering that privilege-minting actions — MFA reset, email change, Role assignment, API key creation — are denied under any delegation regardless of Grants shows the account-takeover-via-support path was considered. Most candidates stop at read-only.
- The propagation question separates levels: what happens at hop 2? The strong answer nests the delegation chain through token exchange, bounds depth, intersects scope, and keeps the shortest expiry.
- Quota accounting on the actor is a small detail that signals operational experience: it is what stops one agent's scripted fan-out from hiding inside forty customers' rate-limit budgets.
- A weak answer implements impersonation as "issue the customer a session and hand it to the agent." It is worth saying plainly why: the system loses the ability to distinguish the agent's actions from the customer's, permanently, including in the customer's own security log.
- Another weak answer keeps the actor in a logging context. The follow-up — "what happens when the action continues in a worker thread or a queue consumer?" — collapses it.

## Key Takeaways

- The pattern is one structural rule: acting identity and on-behalf-of identity are separate, immutable fields on the Principal, and no code path can collapse them.
- Absence of an actor is a different fact from an actor equal to the subject. Two construction factories and no setters make the collapse unrepresentable rather than merely discouraged.
- Authorization evaluates against the subject's Privilege bounded by the actor's permitted actions. The actor's alone is the confused deputy; the subject's alone lets an agent inherit privileges they were never trusted with.
- The delegation rules from [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md) become Policy conditions once `actingAs` is a claim: read-only by default, privilege-minting denied unconditionally, expiry enforced at decision time, cross-tenant refused.
- Every Audit record carries `subject_id`, `actor_id`, and `grant_id`. That is what turns "who really did it" into a column rather than a correlation exercise.
- The pair must survive propagation. Token exchange nests the chain, bounds its depth, intersects scope, and takes the shortest expiry — dropping the actor at hop 1 makes everything downstream unattributable and unrepairable.
- Quotas and rate limits key on the actor, so an agent's fan-out cannot hide inside many customers' budgets.
- The right to impersonate is a tenant-scoped, expiring `may_act` Grant held by a Principal, not a capability of a support tool.
- Impersonation is visible: a persistent banner for the agent, a notification and a security-log entry for the customer, and impersonation minutes tracked as a number to drive down.
- Next: [Adapter Pattern for External IdPs](../07-adapter-pattern-for-external-idps/README.md) — normalizing where the subject identity comes from when it is asserted by a party in another trust domain.
