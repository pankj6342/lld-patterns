# Interview Checklist

> The pass to run before saying "I think that's the design" — organized by the book's parts, with the conditional sections gated so nothing irrelevant gets covered.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Common Mistakes](../02-common-mistakes/README.md), [Follow-up Questions](../03-follow-up-questions/README.md), [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md), [Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md)
**Used by:** [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)
**Trust relationship:** all three — this chapter synthesizes across the whole book

## Core Idea

A design is not finished when it works on the happy path — it is finished when the eight links of the causal chain each have a named answer and the failure and Audit questions are answered. This chapter is that pass in checkbox form, ordered so it can be run in roughly ninety seconds of silent reading or two minutes of narration.

Sections A through F mirror the book's parts. Sections marked **gated** are skipped deliberately when the prompt does not reach them, and saying the skip out loud is a scoping signal rather than a gap.

## Concept

```mermaid
flowchart TD
    A["A. Foundations — Part I<br/>relationship, AuthN/AuthZ separation,<br/>Credential, blast radius"] --> B["B. Domain model — Part II<br/>Principal, Role vs Grant, Scope,<br/>Session or Token, Audit shape"]
    B --> C["C. Architecture — Part III<br/>enforcement placement, bypass audit,<br/>gateway and BFF, per-relationship design"]
    C --> D{"Does a Principal cross a<br/>process boundary?"}
    D -->|No| E["Skip section D out loud.<br/>Propagation, fan-out revocation,<br/>and cache coherence do not exist"]
    D -->|Yes| DD["D. Distributed — Part IV<br/>propagation, workload identity,<br/>revocation, cache, tenancy, skew, keys"]
    E --> F["E. Failure and Audit<br/>fail-closed, degraded mode,<br/>reason codes, Audit answers four questions"]
    DD --> F
    F --> G["F. Prompt-specific block — Part VI<br/>the four or five items this<br/>particular system always needs"]
    G --> H["Close: positions taken with their<br/>deciding property, gaps named<br/>with the mechanism that closes them"]
```

## Architecture / Flow

### A. Foundations — always run this section

- [ ] I have **named which of the three trust relationships** are in scope, out loud, before naming any mechanism. ([Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md))
- [ ] If more than one relationship is in scope, I answered the design **per relationship** rather than once for "our auth."
- [ ] **Authentication and Authorization are separate steps** in my description, with a Principal existing as the output of the first before the second is evaluated. ([Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md))
- [ ] I can state what a 401 means versus a 403 in this design, and why retrying a 403 with the same Credential can never succeed.
- [ ] For each Credential in the design I named **who is able to verify it** — only the issuer, anyone with a shared secret, or anyone with a public key — because that decides whether verification can be distributed. ([Authentication Models](../../part-1-foundations/03-authentication-models/README.md))
- [ ] I stated the **blast radius** of each Credential in one sentence: which resources, which actions, for how long, detectable how, bounded by which specific design decision. ([Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md))
- [ ] I used the terms precisely: Identity is not Principal, Credential is not Token, Permission is not Privilege. ([Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md))
- [ ] I named at least one threat this design specifically stops, rather than listing mechanisms with no attacker. ([Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md))

### B. Domain model — always run this section

- [ ] The **Principal** is an object carrying Identity plus claims — roles, scopes, tenant, assurance — not a raw map passed by convention. ([Principal](../../part-2-domain-model/02-principal/README.md))
- [ ] **Session versus Token** is decided and justified by where the verifier sits, not by "stateless scales." ([Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md))
- [ ] I stated the **revocation latency as a number** for every Session and Token in the design. ([Session](../../part-2-domain-model/07-session/README.md), [Token](../../part-2-domain-model/08-token/README.md))
- [ ] If Tokens are used, I named what is validated: pinned algorithm and key, `iss`, `aud`, `exp` and `nbf`, revocation state — and said that all of it is Authentication.
- [ ] If a Session is used, the identifier **rotates on login and on every privilege change**, atomically. ([Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md))
- [ ] The **Role versus Grant** distinction exists in the model: the Grant carries `granted_by`, `reason`, `expires_at`, `scope`, and the granter's authenticated Credential. ([Role](../../part-2-domain-model/04-role/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md))
- [ ] **Permissions** are `(action, resource-type)` pairs and Roles are bundles of them — never the reverse. ([Permission](../../part-2-domain-model/05-permission/README.md))
- [ ] Where a third party or a delegated client is involved, **Scope** narrows the bearer to less than the underlying Principal could do. ([Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md))
- [ ] **Audit** is a distinct record from application logs, and I said what a single record contains. ([Audit Log](../../part-2-domain-model/11-audit-log/README.md))

### C. Architecture — always run this section

- [ ] I named the **Enforcement Point** as a physical place — edge gateway, sidecar, middleware, business logic — for each check in the design. ([Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md))
- [ ] I addressed **resource-level authorization, not just Role-level**, and located it after the resource is loaded. ([Authorization Models](../../part-1-foundations/04-authorization-models/README.md))
- [ ] For **list endpoints**, the check is the query predicate, enforced in a data-access layer that fails closed without a tenant context.
- [ ] I ran the **bypass audit** out loud: direct pod addressing, legacy load balancer, debug route, queue consumer, scheduled job, internal method call, SSRF hop.
- [ ] **Deny-by-default** at two layers: an undeclared route is refused at the gateway, an undeclared handler is refused in middleware. ([API Gateway and BFF Patterns](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md))
- [ ] The gateway **strips inbound identity headers** before anything reads them.
- [ ] For UI-to-service: the browser does not hold a Token in `localStorage` — `HttpOnly` cookie or a BFF, with the reason stated. ([UI-to-Service Auth Architecture](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md))
- [ ] For UI-to-service: CSRF defense wherever cookie-borne authentication exists, and PKCE plus the system browser for native clients.
- [ ] For service-to-service: **two layers** — workload identity for which workload, a signed audience-scoped assertion for on whose behalf — and an authorization check at the callee for both. ([Service-to-Service Auth Architecture](../../part-3-architecture/03-service-to-service-auth-architecture/README.md))
- [ ] For service-to-external-service: nothing that authenticates inside the perimeter crosses outward, the outbound Credential comes from a secret manager at runtime, and **inbound webhooks are signature-verified** over raw bytes with a timestamp and replay protection. ([Service-to-External-Service Auth Architecture](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [Third-Party API Integration](../../part-6-case-studies/04-third-party-api-integration/README.md))
- [ ] Rate limiting is present at the edge as a **distinct concern** from authorization — different subject, different store, different response code. ([Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md))

### D. Distributed systems — gated on a Principal crossing a process boundary

Skip this section explicitly for a single deployable, and say why.

- [ ] The end-user Principal is **propagated as a signed Token re-minted per hop** with `aud` set to the specific callee, seconds-to-minutes lifetime. ([Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md))
- [ ] Workload identity is **one Identity per workload**, provisioned by infrastructure, with certificate lifetime as the revocation mechanism. ([mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md))
- [ ] No endpoint is unauthenticated on the grounds of being internal — including health checks, metrics, admin routes, and queue consoles. ([Zero Trust Architecture](../../part-4-distributed-systems/03-zero-trust-architecture/README.md))
- [ ] **Revocation** has an enumerated fan-out: Session rows, refresh families, access Tokens in flight, cached Grants per process, long-lived connections, the federated IdP session, third-party consents — and a stated maximum bound. ([Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md))
- [ ] The **authorization cache holds inputs, not decisions**, its TTL is acknowledged as the revocation latency, and version bumps are the invalidation mechanism. ([Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md))
- [ ] The **tenant is the first component of every cache key**, and an absent tenant claim is rejected rather than widened. ([Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md))
- [ ] **Clock skew** is named as a correctness dependency of stateless verification, with a bounded tolerance and NTP as a monitored dependency. ([Clock Skew and Token Expiry](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md))
- [ ] **Key rotation** works without an outage: overlapping validity, JWKS with `kid`, verifier never trusting an algorithm or key named by the Token, KMS custody for the issuer key. ([Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md))
- [ ] Permission-change consistency is stated as a **bounded staleness per change class**, with subtractive changes on a faster path than additive ones. ([Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md))

### E. Failure mode and Audit — always run this section

- [ ] The design **fails closed** on every authorization dependency failure, and I distinguished that from degrading an input. ([Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md))
- [ ] There is a **designed degraded mode**, per endpoint: bounded-stale inputs for low-value reads, refusal for high-value and privilege-minting operations.
- [ ] Degraded operation has an **absolute maximum staleness cap**, not just a TTL.
- [ ] `dependency_unavailable` has a distinct reason code and metric from `permission_not_held`.
- [ ] Audit records are marked `degraded: true` with input age when a decision used stale inputs.
- [ ] **Audit answers the four-part question**: who, what, under what authority (deciding rule, Policy version, Grant id), when. ([Audit Log](../../part-2-domain-model/11-audit-log/README.md))
- [ ] The end-user Principal **survived every hop** to the point of decision, so actions are attributable to a person rather than to a service.
- [ ] Two Audit write paths with different guarantees: **privilege changes in the same transaction** as the change, decisions buffered durably rather than best-effort.
- [ ] Audit write authority is **separate from the application's**, and records are append-only.
- [ ] Denies and permits are **tiered rather than sampled** — denies as the security signal, permits as the compliance record.
- [ ] There is a break-glass path, and it has an independent credential path, split custody, an alarm on use, time-boxed automatic revocation, and a rehearsal schedule.

### F. Prompt-specific blocks — run the one that matches

Each block is the four or five items that particular system always needs, and that are easy to miss when reasoning generically.

**Login or web session** ([case study](../../part-6-case-studies/01-web-app-login-and-session/README.md))
- [ ] Cookie flags: `HttpOnly`, `Secure`, `SameSite`, plus a per-session CSRF token.
- [ ] Session identifier rotation on login and privilege change, and a bounded idle timeout.
- [ ] Rate limiting keyed per account *and* per source, plus breached-password corpus checks.
- [ ] **Account recovery named as the weakest link**, with cooling-off and capability restriction rather than a stronger email link.

**Mobile or SPA** ([case study](../../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md))
- [ ] Authorization code with PKCE in the **system browser**, not a WebView.
- [ ] Refresh Token single-use with rotation and reuse detection revoking the family.
- [ ] OS keystore rather than app storage, and the app treated as untrusted regardless of authorship.

**Microservices or mesh** ([case study](../../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md))
- [ ] Bootstrap answered: how a fresh pod gets its first Credential (node attestation, then workload attestation).
- [ ] `aud` re-minted per hop, and the app re-verifies rather than trusting the sidecar alone.
- [ ] Issuer signing-key blast radius stated, with KMS custody and per-audience narrowing.

**Multi-tenant SaaS** ([case study](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md))
- [ ] One pinned **acting tenant**, not a list, with rotation on switch.
- [ ] Tenant predicate in the data-access layer, row-level security as backstop, and `SET LOCAL` rather than `SET` on pooled connections.
- [ ] 404 rather than 403, to avoid an existence oracle.
- [ ] Cross-tenant support access via an explicit, time-boxed, audited acting-tenant Grant.

**Admin console or RBAC management** ([case study](../../part-6-case-studies/05-admin-rbac-console/README.md))
- [ ] Privilege-minting Permissions separated from operational Roles.
- [ ] **A second approver** on elevation, plus step-up, reason, and automatic expiry.
- [ ] Role deletion is deprecation — existing Grants stay visible rather than being orphaned.
- [ ] Every privilege change alerts and is recorded transactionally.

**Third-party integration or public API** ([case studies](../../part-6-case-studies/04-third-party-api-integration/README.md), [API keys](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md))
- [ ] Outbound: short-lived client-credentials Token where offered, narrow Scope, secret manager, egress allowlist.
- [ ] Inbound: signature over raw bytes, timestamp in the signed material, constant-time comparison against all active keys, single-use event id.
- [ ] Dual-key rotation with `last_used_at`, and a registered key prefix for leak scanning.
- [ ] Per-key rate limits and Scope, because the key will leak.

**CI/CD or machine identity** ([case study](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md))
- [ ] OIDC federation rather than a stored access key.
- [ ] Trust policy pins **audience and subject**, anchored exact match on repository and environment.
- [ ] Branch protection and environment approvals named as part of the authorization design.

**Enterprise SSO** ([case study](../../part-6-case-studies/08-sso-portal-for-enterprise/README.md))
- [ ] Per-tenant issuer and audience pinning, so one tenant's IdP cannot authenticate another tenant's user.
- [ ] Deprovisioning latency stated, and the tension with IdP-outage lockout acknowledged.
- [ ] Just-in-time provisioning mapped to Roles by claim, with unmapped claims denied rather than defaulted.

**High-value transactions or MFA** ([case study](../../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md))
- [ ] Assurance level and recency are **authorization inputs**, not login-time facts.
- [ ] Step-up is single-use, **transaction-bound** to amount and payee, minutes long, consumed atomically.
- [ ] Payee addition treated at the same assurance tier as the transfer.

**Devices or IoT** ([case study](../../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md))
- [ ] Per-device keypair generated on-device in a secure element, never a shared fleet key.
- [ ] Renewal initiated by the device well before expiry, jittered, commit-after-proof.
- [ ] Topic or resource authorization template, so one device cannot act as the fleet.
- [ ] Root-of-trust expiry planned against the fleet's service life.

### The ninety-second version

When time is nearly gone, these eight are the ones that carry the score:

- [ ] Which trust relationship(s).
- [ ] AuthN and AuthZ named as two steps.
- [ ] Session or Token, with a revocation latency in numbers.
- [ ] Resource-level check after the resource loads.
- [ ] Enforcement Point named, plus the bypass audit.
- [ ] Blast radius per Credential, one sentence each.
- [ ] Fail closed, with a designed degraded mode.
- [ ] Audit answers who, what, under what authority, when.

## Tradeoffs

What to cut when the clock is against the checklist, and what never to cut.

| Under time pressure | Cut | Never cut |
|---|---|---|
| Prompt is a single service | All of section D, out loud | The resource-level check, which exists in a monolith too |
| Prompt is internal-only | UI-to-service items in section C | The two-layer answer for service-to-service |
| Prompt is UI-only | Workload identity and mesh items | Cookie flags, CSRF, session rotation |
| Fifteen minutes left | The prompt-specific block's fourth and fifth items | The failure mode and the Audit answer, which take two sentences |
| Five minutes left | Everything except the ninety-second version | Naming a gap with the mechanism that would close it |

The two items candidates cut first and should cut last are the failure mode and Audit. Both take a single sentence, both are almost always forgotten, and both are what an interviewer uses to distinguish a design from a diagram. Conversely, the item most often over-covered is the Policy model's internal structure — the join tables and inheritance rules — which produces far less signal per minute than "here is what happens when the PDP is unreachable."

## Interview Angle

- Running the checklist aloud as a closing pass is itself a strong move: "before I stop, let me check the four things I always check — relationship, resource-level authorization, revocation latency, failure mode." It takes forty seconds and catches the omissions the interviewer was about to name.
- Skipping section D explicitly reads as judgment. Covering it for a single-deployable prompt reads as recall.
- The single highest-yield unchecked box across most candidates is the resource-level check. The second is the failure mode. The third is Audit. All three are one sentence each.
- Naming a gap with its mechanism converts an omission into evidence of knowing the landscape: "I have not covered how the Policy bundle is versioned across evaluators — the mechanism is a content-hashed bundle with a version pinned per evaluator."
- The prompt-specific blocks are where interviewers find the details that distinguish having built a system from having read about one — `SET LOCAL` on pooled connections, `last_used_at` for dual-key rotation, `aud` pinning in a CI trust policy, jittered device renewal.
- A checklist read robotically is worse than three items named with their reasons. Use it as a coverage test, not a script.

## Key Takeaways

- The pass is ordered by the book's parts: relationship and separation first, domain model second, enforcement placement third, distributed concerns only if a Principal crosses a process boundary, then failure and Audit, then the prompt-specific block.
- Section A's first box is the trust relationship, and everything else changes shape depending on the answer.
- The three boxes most often left unchecked are resource-level authorization, the failure mode, and Audit — and each takes one sentence to check.
- Revocation latency, staleness cap, Token lifetime, and elevation window are checked as **numbers**, not as adjectives.
- Section D is gated. Skipping it deliberately for a single-service prompt is a scoping signal, and covering it reflexively is not.
- Each prompt-specific block contains the four or five details that generic reasoning misses, and those details are what read as production experience.
- The ninety-second version — eight boxes — is what to run when the clock is nearly out.
- Next: [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md) covers the process around this content: time allocation, what to narrate, and how to recover from a wrong first answer.
