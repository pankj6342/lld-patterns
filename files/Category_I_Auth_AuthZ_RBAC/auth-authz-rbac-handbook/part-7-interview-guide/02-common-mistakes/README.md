# Common Mistakes

> Twelve mistakes this book named across six parts, clustered by the failure they share, each with the wrong pattern, the fix, and the chapter that develops the fix in full.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Threat Model for AuthN and AuthZ](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
**Used by:** [Follow-up Questions](../03-follow-up-questions/README.md), [Interview Checklist](../05-interview-checklist/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)
**Trust relationship:** all three — this chapter synthesizes across the whole book

## Core Idea

Every mistake below is a *decision* that sounded reasonable at the time, not a coding slip. They cluster into five families, and the families matter more than the individual entries: each family is one way of skipping a link in the causal chain, so recognizing the family catches mistakes this list does not name.

The five families, stated as the error each makes: treating Authentication as if it settled Authorization, believing a claim nobody verified, deciding without looking at the resource, issuing a Credential with no bound on its reach or lifetime, and having no designed answer for failure or forensics.

## Concept

```mermaid
flowchart TD
    A["Identity"] --> B["Credential"]
    B --> C["Authentication"]
    C --> D["Session / Token"]
    D --> E["Principal"]
    E --> F["Authorization Decision"]
    F --> G["Enforcement"]
    G --> H["Privilege Boundary"]
    H --> I["Audit"]

    C -.-> M1["Family 1 — the two questions collapsed<br/>1. AuthN treated as AuthZ<br/>2. all session actions equally authorized"]
    E -.-> M2["Family 2 — an unverified claim believed<br/>3. network position as a Credential<br/>4. client-supplied role or tenant claims<br/>5. unsigned webhooks"]
    F -.-> M3["Family 3 — decided without the resource<br/>6. no resource-level ownership check<br/>7. confused deputy"]
    H -.-> M4["Family 4 — unbounded Credential reach<br/>8. long-lived static credentials<br/>9. shared fleet-wide device credentials<br/>10. self-escalation with no second approver"]
    I -.-> M5["Family 5 — no answer for failure<br/>11. fail-open on dependency failure<br/>12. sampled or dropped Audit records"]
```

### Family 1 — the two questions collapsed into one

#### 1. Treating Authentication as if it settled Authorization

**The wrong pattern.** Middleware validates the Token, attaches the user, and the handler proceeds. "The JWT is valid, so we let the request through." The design has one step where it needs two, and nothing in the code names the missing one — which is why it survives review.

**The fix.** Authentication *produces* a Principal and authorizes nothing. A separate Policy evaluation against that Principal decides the action. The mechanical tell that both exist: 401 and 403 are distinguishable in the design, and the reason is statable — retrying a 403 with the same Credential can never succeed. Every claim validated on a Token — pinned algorithm and key, `iss`, `aud`, `exp` and `nbf`, revocation state — is Authentication, and after all five pass, the Principal has been authorized for nothing.

**Developed in full:** [Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [Principal](../../part-2-domain-model/02-principal/README.md), [Layered AuthN/AuthZ Architecture](../../part-3-architecture/01-layered-authn-authz-architecture/README.md).

#### 2. Treating every action in a session as equally authorized

**The wrong pattern.** The user logged in an hour ago with a password, and the same Session now authorizes reading a balance, adding a payee, and wiring £8,000. Authentication strength and recency were established once and never consulted again.

**The fix.** Authentication produced a Principal with a *strength* (`amr` — which factors, how phishing-resistant) and a *time*, and both are inputs to the Authorization Decision for high-value actions. Step-up is single-use, bound to the specific transaction's amount and payee, valid for minutes, and consumed atomically at execution — not a session-wide fifteen-minute upgrade. The attack-chain point that most candidates miss: payee addition needs the same assurance tier as the transfer, because it is the step that makes the transfer look routine.

**Developed in full:** [Bank-Grade MFA and Step-Up Auth](../../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md), [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md), [Authentication Models](../../part-1-foundations/03-authentication-models/README.md).

### Family 2 — believing a claim nobody verified

#### 3. Treating network position as a Credential

**The wrong pattern.** "It is internal, it is in the VPC, so it does not need authentication." Health checks that dump configuration, admin endpoints, metrics exposing Tokens, queue-management consoles — all reachable by anything on the network.

**The fix.** Network position fails on every axis a Credential is judged by: it cannot be rotated, cannot be revoked, is held identically by every workload including whatever an attacker has a foothold on, and cannot be attributed to a specific caller in Audit. A perimeter is defense in depth and never an authentication mechanism. The decisive argument is SSRF: any feature that fetches a caller-supplied URL turns an internal service into the attacker's hop, so "only internal callers can reach this" is false by construction. Authenticate every endpoint regardless of network placement, using mTLS with short-lived workload identity.

**Developed in full:** [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Zero Trust Architecture](../../part-4-distributed-systems/03-zero-trust-architecture/README.md), [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md).

#### 4. Trusting a client-supplied role, tenant, or identity claim

**The wrong pattern.** Two shapes, one error. Externally, a profile-update endpoint binds the whole request body onto the entity and the body contains `{"role": "admin"}` or `{"tenant_id": "other"}` — mass assignment. Internally, a service reads `X-User-Id` and `X-Roles` from its caller and believes them.

**The fix.** At the UI boundary, every client-supplied value is untrusted input, privilege changes are their own audited operation with their own Policy, and input models are explicitly allowlisted. At the internal boundary, a claim crossing a boundary must be independently verifiable by its receiver: a signed, `aud`-scoped, short-lived JWT qualifies, and a plain header never does at any layer. The gateway additionally **strips** all inbound `X-User-*` headers before anything reads them — without stripping, a downstream service cannot distinguish a header the gateway minted from one it forwarded.

**Developed in full:** [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [API Gateway and BFF Patterns](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md).

#### 5. Accepting unsigned webhooks

**The wrong pattern.** `POST /webhooks/processor` processes whatever arrives, on the reasoning that the URL is unguessable. That is an unauthenticated write path from the public internet, and it is the inbound half of the third-party relationship that teams forget because they were thinking about the outbound half.

**The fix.** Verify the provider's signature over the raw request bytes plus a timestamp inside the signed material, with a constant-time comparison against *all* currently active keys, then a single-use event id for replay protection — and only then a narrow Principal and an Authorization Decision. Two further points: the raw bytes matter because re-serializing the parsed body changes them, and accepting both active keys during an overlap window is what makes secret rotation something other than an outage. A verified webhook is still a notification, not an authoritative fact — money moves on an authoritative read against the provider, because the provider is outside the compromise domain.

**Developed in full:** [Third-Party API Integration](../../part-6-case-studies/04-third-party-api-integration/README.md), [Service-to-External-Service Auth Architecture](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md).

### Family 3 — deciding without looking at the resource

#### 6. Authorizing by Role and never checking ownership or tenancy

**The wrong pattern.** Middleware confirms the Principal holds `invoice:read`, the handler loads invoice 9932 by primary key, and returns it. The Role check passed. The invoice belongs to a different customer. The same defect in list form is a query with no tenant predicate.

**The fix.** Role membership cannot express ownership, so a design whose authorization stops at Role membership is IDOR-vulnerable by construction. The resource-level check reads the resource's attributes and therefore *cannot* happen before the resource is loaded — that single data dependency is why edge-only enforcement is structurally insufficient rather than merely incomplete. For list endpoints there is no single resource to check, so the check *is* the query predicate, and the only durable fix is a data-access layer that fails closed without a tenant context. Review does not scale to the nineteenth call site, and the nineteenth is the one that leaks. Return 404 rather than 403, because 403 confirms existence.

**Developed in full:** [Authorization Models](../../part-1-foundations/04-authorization-models/README.md), [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md).

#### 7. The confused deputy

**The wrong pattern.** A privileged intermediary — a report service, an export job, a webhook dispatcher, a batch runner — authenticates its caller and then performs the work using *its own* broad authority, without checking whether the caller was entitled to the specific resource. The deputy is not compromised. It is obedient.

**The fix.** Carry the original Principal to the point of decision and authorize against *it*, never against the intermediary's identity. Where an intermediary genuinely acts for someone, the semantics are explicit: token exchange or on-behalf-of, with the delegated authority always an *intersection* of the delegator's, enforced at issuance rather than assumed. Delegation is not privilege transfer.

This is the highest-value mistake to be able to explain, because it is invisible in a code review of any single service: each service behaves correctly and the composition is the flaw.

**Developed in full:** [Threat Model for AuthN and AuthZ](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Delegation and Impersonation Pattern](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md), [Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md).

### Family 4 — a Credential with no bound on reach or lifetime

#### 8. Long-lived static credentials where short-lived tokens are available

**The wrong pattern.** A cloud access key pasted into CI secrets. A partner API key issued once in 2021 with full account scope. A database password in an environment variable, in an image, in Terraform state. Rotation is a scheduled intention rather than a rehearsed procedure, so it does not happen.

**The fix.** Federate rather than store: the CI provider signs a short-lived OIDC Token, the cloud trust policy pins both the audience *and* the subject to a specific repository and environment with an anchored exact match, and the workload receives a fifteen-minute credential. A trust policy that checks the subject without pinning the audience is the misconfiguration that grants the Role to strangers. Federation beats rotation because it *removes* the rotation problem rather than relocating it — the provider rotates its own signing keys behind a JWKS endpoint and nothing on the consuming side changes. Where only a static key exists, the compensations are: secret manager with runtime issuance, narrowest available scope, one key per integration and environment, source restriction, two simultaneously-active keys so rotation is not an outage, and a registered key prefix so public scanners can report leaks.

**Developed in full:** [CI/CD Pipeline Service Accounts](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md), [Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md), [Public API Platform with API Keys](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md), [Credential](../../part-2-domain-model/03-credential/README.md).

#### 9. Shared credentials across a fleet, an environment, or a set of workloads

**The wrong pattern.** One symmetric key baked into a million device firmwares. One service account used by every workload in an environment. One credential shared between staging and production.

**The fix.** One Identity per workload, per device, per environment, provisioned by infrastructure rather than chosen by a human. The shared-key blast radius has three consequences and naming only the first is the weak answer: one resold or desoldered device compromises the fleet, *revocation becomes impossible* because revoking the key bricks everything, and *per-device authorization becomes impossible* because there is no distinguishable subject to authorize. For devices that means per-device keypairs generated on-device in a secure element, a birth certificate issued against a manufacturing order, and a topic-authorization template so one device cannot publish as the whole fleet. For workloads it means workload identity with hourly certificates, where certificate *lifetime* is the revocation mechanism.

**Developed in full:** [IoT Device Identity and Provisioning](../../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md), [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md), [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md).

#### 10. Self-service privilege escalation with no second approver

**The wrong pattern.** An engineer holding `role:assign` grants themselves the `finance_admin` Role at 02:00 during an incident, uses it, and leaves it in place. Or the admin console lets any administrator edit their own Grants. The Permission that mints Permissions was treated as one operational Permission among many.

**The fix.** Privilege-minting Permissions — `role:assign`, `secret:read`, `apikey:create`, deploy rights, impersonation, Policy authorship — confer transitively everything they can grant, and an attacker holding one establishes persistence that survives disabling the original account. They are separated from operational Roles and granted Just-In-Time with a distinct approver, a stated reason, a step-up requirement, and an `expires_at` that needs no cleanup job. Break-glass exists for when the elevation service itself is down, and it is a control rather than a backdoor with a nickname only with an independent credential path, split custody, an alarm on use, time-boxed automatic revocation, and a rehearsal schedule.

**Developed in full:** [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md).

### Family 5 — no designed answer for failure or forensics

#### 11. Failing open when an authorization dependency fails

**The wrong pattern.** The PDP times out, the permission cache is cold, the IdP is unreachable — and the middleware logs a warning and calls `next()`. Usually introduced during an outage, as a temporary measure, and never removed.

**The fix.** Authorization fails closed, because fail-open makes the guarantee conditional on the availability of every dependency, and an attacker who can degrade one has disabled every check at once — silently, with no denial metric moving. The distinction that demonstrates precision: **failing open** means no decision was computed and the action proceeded, while **degrading an input** means the decision *was* computed against an explicit unknown or a bounded-stale value and was still enforced. Everything defensible is the second thing. Fail-closed is paired with a designed degraded mode: low-value reads served from bounded-stale inputs with an *absolute* age cap, high-value and privilege-minting operations refused, and `dependency_unavailable` given its own reason code and metric so a denial flood is not indistinguishable from a Policy change.

**Developed in full:** [Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [Threat Model for AuthN and AuthZ](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md).

#### 12. Sampling, buffering best-effort, or dropping Audit records

**The wrong pattern.** Authorization decisions are logged through the same best-effort path as application logs, sampled at 1% for volume, into a table the application can also update — and dropped under load, which is exactly when an incident is generating load.

**The fix.** Audit is a control, not logging. Two write paths with different guarantees: **privilege changes commit in the same transaction as the change itself**, because a Grant that exists with no record of who created it is the attacker's persistence mechanism, while decisions are buffered durably rather than best-effort and tiered rather than sampled — denies are the security signal, permits are the compliance record. Tamper-evidence is ranked: separate write authority first, because an attacker who owns the application owns any log the application can edit, then hash chaining, then WORM storage. A record answers the four-part question or it is not Audit: who, what, under what authority (deciding rule, Policy version, Grant id), when.

**Developed in full:** [Audit Log](../../part-2-domain-model/11-audit-log/README.md), [Observer Pattern for Audit Events](../../part-5-design-patterns/10-observer-pattern-for-audit-events/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md).

## Tradeoffs

Each mistake has a seductive argument. Naming the argument and why it loses is more convincing than naming the mistake.

| Mistake | The argument for it | Why it loses |
|---|---|---|
| 1. AuthN as AuthZ | One middleware, one check, fewer moving parts | The missing step has no name in the code, so its absence is invisible in review and in tests — the happy path works |
| 2. Uniform session authority | Re-prompting users hurts conversion | Assurance is an authorization input. Without it, one stolen Session cookie is a wire transfer rather than a page view |
| 3. Network position | The perimeter genuinely does stop most traffic | It is unrotatable, unrevocable, unattributable, and SSRF hands it to the attacker for free |
| 4. Client-supplied claims | The client already knows its tenant and role — why re-derive? | The claim is an assertion, and any party able to set it can set it to anything |
| 5. Unsigned webhooks | The URL is unguessable and the provider is reputable | Unguessable is not unauthenticated, and an inbound write path from the internet is the definition of exposure |
| 6. Role-only authorization | The Role check is where the Permission lives | Role membership has no opinion about *which* invoice, so the endpoint enumerates the dataset at API speed |
| 7. Confused deputy | The caller was authenticated and the intermediary is trusted | Authenticated is not entitled. The intermediary's Privilege becomes everyone's |
| 8. Long-lived static credentials | Simple, works everywhere, no federation setup | Rotation is never rehearsed so it never happens, and scanners find published keys in minutes |
| 9. Shared credentials | One key to provision, one key to configure | Revocation and per-subject authorization both become impossible, not merely inconvenient |
| 10. Self-service elevation | Incidents need speed, approvers are asleep | The elevation path is the most attractive target in the system, and it grants persistence |
| 11. Fail-open | Availability of the product outranks a single check | It makes every check conditional on every dependency, and the failure is silent |
| 12. Sampled Audit | Volume and cost are real | An incident's scope becomes unestablishable, and privilege pruning cannot be data-driven |

Two positions cut across the whole table. **Silent failures outrank loud ones in cost**: over-permitting produces no error, no alert, and no ticket, while over-denying produces all three, which is why every ambiguity in this book resolves to deny. And **defense in depth is not redundancy** — edge rate limiting, per-service Permission checks, structural tenant scoping, and Audit each catch a different failure, so removing one because another exists is exactly how single-check architectures happen.

## Interview Angle

- Mistake 1 is usually baited with "the JWT is valid, so we let the request through." The pass condition is naming the Principal as the *output* of validation and a separate Policy evaluation as the next step, then adding that the resource-level check comes after the resource loads.
- Mistake 3 is baited with "how do you secure service-to-service calls?" — "they are in a VPC" is the answer the question exists to elicit. Two layers, two questions: mTLS for which workload, a signed audience-scoped Token for on whose behalf, plus an authorization check at the callee.
- Mistake 6 is best demonstrated by narrating the walkthrough rather than naming the acronym: a legitimately authenticated admin of tenant B requests tenant A's resource id, the Permission check passes because it never saw the object, and the load has no tenant predicate. Every component is individually correct.
- Mistake 7 is the highest-value one to volunteer unprompted, because interviewers use it to separate people who reason about composition from people who review services one at a time.
- Mistake 11 draws the counter-question "so you would rather the whole system go down than let one request through?" The answer is the fail-open versus degraded-input distinction plus a per-endpoint degraded mode — not a global switch.
- Eight of these twelve are invisible in tests because the happy path works. That is the argument for structural controls — deny-by-default routing, tenant scoping in the data layer, one identity per workload — over process and review.

## Key Takeaways

- Authentication produces a Principal and authorizes nothing. Every Token claim validated is Authentication, and 401 versus 403 is the tell that both steps exist in the design.
- Authentication strength and recency are authorization inputs. Step-up is single-use, transaction-bound, and minutes long — not a session-wide upgrade.
- Network position is not a Credential: unrotatable, unrevocable, unattributable, and handed to an attacker by any SSRF.
- A claim crossing a Trust Boundary must be independently verifiable by its receiver. A signed audience-scoped Token qualifies. `X-User-Id` never does, and the gateway strips it.
- An unverified webhook endpoint is an unauthenticated write path from the internet, and a verified one is still a notification rather than an authoritative fact.
- Role membership cannot express ownership. The resource-level check must run after the resource loads, and for list endpoints the check *is* the query predicate — enforced in a data-access layer that fails closed without a tenant context.
- The confused deputy is a composition flaw: each service is individually correct. Authorize against the propagated Principal, never against the intermediary's own identity.
- Federated short-lived credentials remove the rotation problem instead of relocating it, and one Identity per workload or device is what makes revocation and per-subject authorization possible at all.
- Privilege-minting Permissions are separately governed, JIT, approved by a second party, and expiring — because they grant persistence that survives disabling the original account.
- Authorization fails closed. Degrading an input to a bounded-stale value is defensible; skipping the decision is not.
- Audit is a control: privilege changes in the transaction, decisions durable and tiered rather than sampled, write authority separate from the application's.
- Next: [Follow-up Questions](../03-follow-up-questions/README.md) covers the probes interviewers reach for once a design has survived these twelve.
