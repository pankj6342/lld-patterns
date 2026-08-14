# Audit Log

> One question, asked after the fact and never answerable retroactively: who did what, under what authority, when. An application log that happens to contain some of the answer is not an Audit Log.

**Depends on:** [Principal](../02-principal/README.md), [Policy](../06-policy/README.md), [Grant and Delegation](../10-grant-and-delegation/README.md), [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
**Used by:** [Domain Model Consolidated](../12-domain-model-consolidated/README.md), [Part V — Observer Pattern for Audit Events](../../part-5-design-patterns/10-observer-pattern-for-audit-events/README.md), [Part VI — Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [appendix/security-checklist.md](../../appendix/security-checklist.md)
**Trust relationship:** all three — and the hardest requirement is that a single record spans them, attributing an outbound third-party call to the human whose UI action triggered it

## Core Idea

An **Audit Log** is the durable, ordered record of authentication attempts, authorization decisions, and privilege changes, kept specifically to answer *who did what, under what authority, when*. It is the last link of the causal chain, and the only one whose value is entirely retrospective.

That retrospective nature is why it is designed in rather than added: everything it needs — the [Principal](../02-principal/README.md) propagated to the decision point, the [Policy](../06-policy/README.md) decision's reason and deciding rule, the [Grant](../10-grant-and-delegation/README.md) that justified the Role — is only available at the moment the action happens. An Audit requirement discovered during an incident cannot be satisfied by that incident's data.

## Concept

### Five event families

| Family | Records | Why it is required |
|---|---|---|
| **Authentication outcomes** | Success *and* failure: which Identity, which [Credential](../03-credential/README.md), which factors, device, source, and the failure reason | Failures are the signal. Credential stuffing, password spraying, and MFA fatigue are visible only in aggregate failure patterns, and per-account counters do not see spraying ([Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)) |
| **Authorization decisions** | The Principal, action, resource, decision, reason code, deciding rule, Policy version, and the Grant that justified a permit | Denies are the intrusion signal; permits are the compliance record. Both are needed, for different consumers |
| **Privilege changes** | Every Grant created, modified, revoked, or expired: subject, object, scope, expiry, granter, approver, reason | This is the family an attacker most wants missing, because a self-granted Role is their persistence mechanism |
| **Catalog and Policy changes** | [Role](../04-role/README.md) composition edits, [Permission](../05-permission/README.md) vocabulary changes, Policy bundle activations | A Role composition change silently alters what every holder can do, with no per-subject record anywhere else |
| **Sensitive access and boundary crossings** | Bulk exports, PII reads, impersonated actions, and outbound calls to external services with the originating Principal attached | The only place a third-party charge is attributable to a person rather than to `payment-service` |

The fourth family is the one most often absent, and its absence is structural rather than careless: Role and Policy edits go through an admin console that logs to the application log, while Grant changes go through an authorization service that logs to Audit. The result is that "why could this person suddenly refund invoices" has two possible answers — a new Grant or a changed Role — and only one of them is in the record.

### Why it is not the application log

The two are frequently merged on the reasoning that both are "logs," and every row below is a reason that merge fails.

| | Application log | Audit Log |
|---|---|---|
| Purpose | Diagnose behaviour and performance | Establish accountability after the fact |
| Consumer | Engineers, during and shortly after an incident | Security, compliance, legal, auditors — months to years later |
| Schema | Free-form, changes with the code | Stable and versioned; a schema change breaks historical queries |
| Retention | Days to weeks | Years, set by regulation, not by cost |
| Sampling | Normal and necessary at volume | **Forbidden** for privilege changes; a sampled audit trail is not a trail |
| Mutability | Rotated, truncated, deleted freely | Append-only |
| Write authority | The application, freely | Separate from the application's, so application compromise does not confer edit access |
| PII | Minimized and scrubbed | Deliberately identifying — the record's purpose is naming who acted |
| Loss under load | Acceptable | Unacceptable for privilege changes; incidents *generate* load |
| Completeness | Best-effort | Provable for the families that matter |

The rows that make the merge unsafe rather than merely untidy are sampling, write authority, and loss under load. An application log pipeline is designed to drop data under pressure — that is a feature, and it is precisely wrong for a record whose gap coincides with the attack. And a log an application can rewrite is a log an attacker who owns the application can rewrite, which is the "audit tampering" threat from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md).

A note on terminology, since this book sits in a series: an Audit Log is **not** a Transition Log. The State-Machine and Lifecycle handbook uses "Transition Log" for the history of an entity's state changes — a domain history, owned by the domain, used for business queries. An Audit Log records *who was permitted to do what and under whose authority*, and it exists for accountability rather than for reconstructing an entity's value. A system frequently needs both, and they are not the same table.

### Record denies, and record permits too — for different reasons

Denies are the security signal. A single 403 is noise; a Principal generating denies across forty resource identifiers in ninety seconds is enumeration, and the reason code makes the pattern legible (`tenant_mismatch` forty times is an IDOR probe; `insufficient_role` forty times is a misconfigured integration). Denies are also low-volume in a healthy system, which makes them cheap to keep in full and alertable without tuning.

Permits are the compliance record, and they are the high-volume family. "Show every access to this customer's records in the last two years" is a permit query, and it is the one regulators and legal discovery ask. Volume management is the real design problem here, and the answer is tiering rather than sampling:

| Tier | Content | Retention | Volume |
|---|---|---|---|
| Privilege changes, admin actions, catalog and Policy edits | Full detail, every event | Years; regulatory | Tiny |
| Denies | Full detail, every event, with reason codes | Months to years | Small |
| Permits on sensitive resources (PII, money, exports, impersonated actions) | Full detail | Years | Moderate |
| Permits on ordinary reads | Aggregated or summarized per session, unless a regime requires per-access | Weeks to months | Enormous |

The fourth row is where honest engineering happens. Recording every authenticated read of every list endpoint at full fidelity is achievable and expensive, and for most systems the value does not justify it. Recording *no* permits is indefensible. Deciding the boundary explicitly, per resource class, and writing it down as a policy is the deliverable — and marking sensitive resource classes in the [Permission](../05-permission/README.md) catalog is what lets the boundary be enforced by configuration rather than by discipline at each call site.

### Immutability and tamper-evidence

"Immutable" is a spectrum with real cost differences, and the controls are worth ranking by value per unit of effort.

```mermaid
flowchart TB
    L1["① Append-only at the application layer<br/>no UPDATE or DELETE code path exists"] --> L2
    L2["② Separate write authority<br/>the application's database role can INSERT into audit<br/>and nothing else; nobody's application credential can edit it"] --> L3
    L3["③ Ship off-host immediately<br/>a compromised host cannot reach what has already left it"] --> L4
    L4["④ Hash chaining<br/>each record includes the previous record's hash;<br/>any deletion or edit breaks the chain detectably"] --> L5
    L5["⑤ WORM / object-lock storage<br/>the storage layer itself refuses modification<br/>for the retention period"] --> L6
    L6["⑥ External anchoring<br/>periodically publish the chain head somewhere<br/>outside the organization's control"]
    L2 -.->|"the load-bearing control:<br/>without it, everything above<br/>is a convention"| NOTE1["An attacker who owns the application<br/>owns any log the application can edit."]
    L4 -.->|"cheapest strong guarantee:<br/>a hash column and an ordering"| NOTE2["Turns silent tampering into<br/>detectable tampering. Detection is<br/>what makes the record usable as evidence."]
```

The positions worth taking: **② is mandatory** and is the control most often missing, because it requires the audit store to be reachable by a credential the application does not otherwise hold. **④ is cheap and should be default** — one hash column plus a strict ordering converts undetectable tampering into detectable tampering, and detectability is what the word "evidence" requires. **⑤ and ⑥ are for regulated environments** where an auditor must be convinced by a mechanism rather than by a process description; for everyone else they buy little beyond ② through ④.

The threat this defends against is specific and is not exotic: an attacker with administrative [Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md) removing the record of their own access. Every step above is designed against the *insider or post-compromise* case, not against disk corruption.

### The two write paths

Audit writes have conflicting requirements: privilege changes must not be lost, and decision records must not add latency to every request. One pipeline cannot satisfy both, so there are two.

```mermaid
flowchart LR
    subgraph P1["Path A — transactional, tiny volume"]
        A1["Grant created / revoked ·<br/>Role composition edited ·<br/>Policy bundle activated ·<br/>Credential enrolled or retired"]
        A2["Written in the SAME transaction<br/>as the change itself"]
        A3["If the audit write fails,<br/>the privilege change fails.<br/>No unrecorded privilege change exists."]
        A1 --> A2 --> A3
    end
    subgraph P2["Path B — buffered, high volume"]
        B1["Authentication outcomes ·<br/>authorization decisions ·<br/>sensitive reads"]
        B2["Written to a durable local buffer,<br/>shipped asynchronously"]
        B3["Lag is acceptable (seconds).<br/>LOSS is not: the buffer is durable,<br/>and buffer-full is an alert,<br/>never a silent drop."]
        B1 --> B2 --> B3
    end
    P1 --> S["Same append-only store,<br/>same schema, same retention rules"]
    P2 --> S
```

The asymmetry is deliberate and is the single most useful design decision in this chapter. A privilege change with no record is indistinguishable from an attacker's self-grant, so it must not be possible — hence the shared transaction, per the aggregate rules in [Chapter 1](../01-entities-aggregates-relationships/README.md). A decision record arriving three seconds late costs nothing, so paying request latency for it is waste. What is not acceptable in either path is silent loss, which is why the buffer is durable and its saturation is an alert: the moment audit writes start dropping is the moment traffic is anomalous, which is exactly when the record is needed.

### PII, and the retention paradox

An Audit Log's purpose is to name who acted, which puts it in direct tension with data-minimization and erasure regimes. The tension is real and has a standard resolution:

- **Store a stable pseudonymous subject reference** (`sub`), not a name or email. The record says `u_5512`, and the mapping to a person lives in the identity registry, where access to it is itself governed and audited.
- **Keep the identifying mapping separately and for its own retention period.** An erasure request removes the mapping, and the audit records survive as pseudonymous — which preserves the security record while honouring the deletion, and is the approach regulators have generally accepted for records kept under a legal obligation.
- **Never store request or response bodies.** An audit record needs the resource identifier and the decision, not the customer's data. Bodies turn an audit store into the largest unencrypted copy of production data in the organization.
- **Treat the audit store as a high-value target with its own access controls.** Read access to "every action every employee took" is itself a significant capability, and it should be granted narrowly, be time-bounded, and — recursively — be audited.

### Incident response: four questions, and the fields that answer them

The test of an Audit design is not its schema but whether it answers these without inference:

| Question | Fields required | Consequence of absence |
|---|---|---|
| **Who?** | `subject`, `subject_type`, and for delegated actions `actor` | An impersonated action attributed to the customer, who did nothing — the unattributable-action defect |
| **What?** | `action`, `resource_type`, `resource_id`, `tenant_id` | "A refund happened" without knowing which invoice |
| **Under what authority?** | `roles_at_time`, `grant_id`, `policy_version`, `reason_code`, `scope`, `amr` | The permit cannot be justified or challenged; a wrongly-permitted action looks identical to a correctly-permitted one |
| **When, and in what order?** | `occurred_at` plus a monotonic sequence, and correlation identifiers (`request_id`, `jti`, `session_id`) | Cannot order events across services with skewed clocks, so causality is guessed |

The third row is what separates an Audit Log from a request log, and it is the one that must be captured at decision time or not at all. `roles_at_time` is deliberately denormalized onto the record, per [Principal](../02-principal/README.md): the Role may be renamed, the Grant revoked, and the Session deleted long before anyone reads this row, and a record that says "see the grants table" answers nothing.

The fourth row's correlation identifiers are what make the record span trust boundaries. One `request_id` threads the browser request, the gateway's authentication, three internal decisions, and the outbound call to the payment processor — which is how "Priya, authenticated with a passkey at 14:02, permitted by Policy bundle v41 at 14:07, executed charge `ch_882` at the processor" becomes one query instead of four correlated guesses. Clock skew makes wall-clock ordering unreliable across services, so a per-record monotonic sequence from the audit store, plus the causal chain of correlation identifiers, is what establishes order.

## Data Shape

```
audit_events                    -- append-only; no UPDATE or DELETE code path exists
  id             uuid PK
  seq            bigserial      -- monotonic, store-assigned: ordering that survives clock skew
  occurred_at    timestamptz    -- when it happened (emitter's clock)
  recorded_at    timestamptz    -- when the store accepted it; the gap is the buffering lag
  event_type     text           -- AUTHN_SUCCESS | AUTHN_FAILURE | AUTHZ_PERMIT | AUTHZ_DENY |
                                -- GRANT_CREATED | GRANT_REVOKED | ROLE_MODIFIED |
                                -- POLICY_ACTIVATED | CREDENTIAL_ENROLLED | EXTERNAL_CALL
  subject_id     text           -- pseudonymous; the name lives in the identity registry
  subject_type   text           -- HUMAN | WORKLOAD | CLIENT
  actor_id       text NULL      -- set for delegated or impersonated actions
  tenant_id      text
  action         text           -- 'invoice:refund'
  resource_type  text
  resource_id    text
  decision       text NULL      -- PERMIT | DENY | NOT_APPLICABLE | INDETERMINATE
  reason_code    text NULL      -- stable: 'tenant_mismatch', 'impersonation_read_only'
  policy_version int NULL
  deciding_rule  text NULL
  grant_id       uuid NULL      -- the Grant that justified a permit
  roles_at_time  text[]         -- denormalized ON PURPOSE: readable after renames and revocations
  amr            text[]
  session_id     text NULL
  jti            text NULL
  request_id     text           -- threads one user action across every boundary it crossed
  source_ip      inet
  prev_hash      text           -- hash chain over (prev_hash ‖ this record) — tamper-evidence
```

One paragraph on the shape. The `occurred_at`/`recorded_at` pair makes the buffering lag observable, which is what lets "audit is falling behind" be an alert rather than a discovery. `seq` exists because wall clocks across services are not ordered and causality must be. `roles_at_time` and `reason_code` are the two columns that make a record self-contained six months later, when the Role has been renamed and the Policy rewritten. `request_id` is what makes cross-boundary attribution a single query. And `prev_hash` is the cheapest available upgrade from "we have records" to "we can show the records were not edited." No request or response bodies appear, deliberately.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Audit vs application log | One pipeline / two | Two. Application pipelines sample, rotate, and drop under load by design, and all three are wrong for a record whose gap coincides with the attack. |
| Write coupling | All events fire-and-forget / privilege changes transactional, decisions buffered | Split. A privilege change with no record is indistinguishable from an attacker's self-grant; a decision record three seconds late costs nothing. |
| Permit volume | Record every permit / record none / tier by resource sensitivity | Tier, with the boundary written down and driven by a sensitivity flag in the Permission catalog rather than by per-call-site judgement. |
| Sampling | Sample uniformly at volume / never sample privilege changes and denies | Never sample those two. Sample ordinary reads if necessary, and say so explicitly. |
| Tamper-evidence | Trust the database / hash chain / WORM / external anchoring | Separate write authority is mandatory; hash chaining is cheap and should be default; WORM and external anchoring for regulated environments only. |
| Audit write failure on a privilege change | Proceed and log the failure / fail the operation | Fail the operation. It is the only family where the record matters more than the availability of the change. |
| PII in records | Store names and emails for readability / pseudonymous subject references | Pseudonymous, with the mapping held separately under its own retention. It satisfies erasure requests without destroying the security record. |
| Bodies | Store request/response payloads for context / identifiers and decisions only | Identifiers only. Bodies make the audit store the largest unprotected copy of production data in the organization. |
| Access to the audit store | Broad read for engineering convenience / narrow, time-bounded, and itself audited | Narrow. "Every action every employee took" is a significant capability, and reading it is an event worth recording. |
| Ordering | Wall-clock timestamps / store-assigned monotonic sequence plus correlation ids | Both. Clocks across services are not ordered; causality must be reconstructable regardless. |

## Interview Angle

- Naming Audit as a *control* rather than as logging is the framing that lands. The specific claim: without a propagated [Principal](../02-principal/README.md) and a recorded decision reason, an incident's scope cannot be established, and usage-driven privilege pruning is impossible.
- The strongest single detail is the two-write-path asymmetry: privilege changes in the same transaction as the change, decisions buffered durably. It shows the difference between "we log authorization events" and having thought about what must never be lost.
- Expect "what do you record on an authorization decision?" A complete answer includes the reason code, the deciding rule, the Policy version, and the Grant that justified a permit — and states that `roles_at_time` is denormalized on purpose because the Role will be renamed and the Grant revoked before anyone reads the row.
- Volunteering that denies are the security signal and permits are the compliance record, with different volumes and different consumers, pre-empts the usual "log everything / that's too expensive" dead end and replaces it with tiering.
- Tamper-evidence has a ranked answer: separate write authority first (an attacker who owns the app owns any log the app can edit), then hash chaining, then WORM. Reaching straight for blockchain-style anchoring without mentioning write authority is a weaker answer.
- The PII paradox is a good senior probe: audit must identify people, erasure regimes want deletion. Pseudonymous subject references with a separately-retained mapping resolves it, and knowing that resolution exists signals having faced a compliance review.
- A weak answer describes an audit trail that lives in the same table the application writes and updates. That is a history table, and the distinction from a Transition Log in the sibling State-Machine handbook is worth making explicitly.

## Key Takeaways

- An Audit Log answers one question — who did what, under what authority, when — and every input it needs exists only at the moment of the action. It cannot be reconstructed later.
- Five families: authentication outcomes including failures, authorization decisions especially denies, privilege changes, catalog and Policy changes, and sensitive access plus boundary crossings. The fourth is the one usually missing, because Role edits go through a different service than Grant changes.
- It is not the application log. Application pipelines sample, rotate, and drop under load; an audit record's gap coincides with the attack. And it is not a Transition Log — that is the sibling handbook's term for domain state history, kept for different reasons.
- Two write paths: privilege changes commit in the same transaction as the change and fail the change if they fail; decisions are buffered durably with lag acceptable and loss never acceptable.
- Denies are the intrusion signal and are cheap to keep in full; permits are the compliance record and are the volume problem. Tier by resource sensitivity, marked in the Permission catalog, and never sample privilege changes.
- Separate write authority is the load-bearing tamper control: an attacker who owns the application owns any log the application can edit. Hash chaining is cheap and turns silent tampering into detectable tampering.
- Records must be self-contained: `roles_at_time`, `reason_code`, `policy_version`, and `grant_id` are denormalized because the Role will be renamed and the Grant revoked before anyone reads the row.
- Store pseudonymous subject references with the identifying mapping held separately, and never store request or response bodies.
- Correlation identifiers plus a store-assigned monotonic sequence are what let one record span all three trust boundaries and survive clock skew.
- Next: [Domain Model Consolidated](../12-domain-model-consolidated/README.md) — the whole of Part II in one diagram and one request.
