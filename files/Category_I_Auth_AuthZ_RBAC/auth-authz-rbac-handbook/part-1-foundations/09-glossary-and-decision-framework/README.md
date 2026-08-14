# Glossary and Decision Framework

> Part I compressed: the vocabulary in one table, and the seven questions that turn any new authentication or authorization problem into a filled-in template.

**Depends on:** all of Part I — [1](../01-understanding-authentication-and-authorization-systems/README.md), [2](../02-identity-vs-authentication-vs-authorization/README.md), [3](../03-authentication-models/README.md), [4](../04-authorization-models/README.md), [5](../05-privilege-and-least-privilege/README.md), [6](../06-sessions-vs-tokens/README.md), [7](../07-trust-boundaries/README.md), [8](../08-threat-model-for-authn-and-authz/README.md)
**Used by:** [Part VII — Decision Tree](../../part-7-interview-guide/01-decision-tree/README.md), [Part VII — Interview Checklist](../../part-7-interview-guide/05-interview-checklist/README.md), [appendix/design-checklist.md](../../appendix/design-checklist.md); the full glossary for the whole book is [appendix/glossary.md](../../appendix/glossary.md)

## Core Idea

Part I introduced roughly twenty terms and one causal chain. This chapter compresses them into a lookup table and then converts them into a procedure: an ordered list of questions whose answers *are* the design. Answer all seven and the authentication and authorization architecture is specified; leave one blank and the implementation will invent an answer, inconsistently, at each call site.

## Concept

### Part I glossary

Only the terms Part I introduced, in dependency order rather than alphabetical order, because the definitions build on each other. The full book glossary — including terms from Parts II–VI such as PDP, PIP, PAP, zookie, and workload identity — is [appendix/glossary.md](../../appendix/glossary.md).

| Term | Definition | Most confused with | Chapter |
|---|---|---|---|
| **Identity** | The persistent real-world referent a system reasons about — a person, a workload, a device, an organization. Exists independently of any session. | Principal | [2](../02-identity-vs-authentication-vs-authorization/README.md) |
| **Credential** | Something presented to prove control of an Identity — password, private key, certificate, shared secret. Verified once, at Authentication time. | Token | [3](../03-authentication-models/README.md) |
| **Authentication (AuthN)** | Verifying that a presented Credential proves control of the claimed Identity. Answers "who is this," nothing more. | Authorization | [2](../02-identity-vs-authentication-vs-authorization/README.md) |
| **Authorization (AuthZ)** | Deciding whether an already-authenticated Principal may perform a specific action on a specific resource. Meaningless without a prior Authentication that produced a Principal. | Authentication | [2](../02-identity-vs-authentication-vs-authorization/README.md) |
| **Principal** | The runtime representation of "who is making this request" — an Identity plus claims (roles, scopes, tenant, attributes, authentication strength) resolved at Authentication time and consulted at Authorization time. One Identity yields different Principals in different sessions. | Identity | [2](../02-identity-vs-authentication-vs-authorization/README.md) |
| **Session** | Server-held state letting a Principal be recognized across requests without re-presenting a Credential, referenced by an opaque value (usually a cookie). Revocable by one write; requires a lookup per request. | Token | [6](../06-sessions-vs-tokens/README.md) |
| **Token** | A self-contained, portable, usually signed artifact carrying a Principal's claims, verifiable by a party that never contacted the issuer. Claims are frozen at issue time; not natively revocable. | Session | [6](../06-sessions-vs-tokens/README.md) |
| **Role** | A named, reusable bundle of Permissions assigned to Principals so Privilege is granted and revoked in bulk. | Permission | [4](../04-authorization-models/README.md) |
| **Permission** | The smallest unit of authorized capability — an (action, resource-type) pair such as `invoice:refund`. Roles are composed of Permissions; Permissions are never composed of Roles. | Role | [4](../04-authorization-models/README.md) |
| **Policy** | A rule or rule set that a Policy Decision Point evaluates against a Principal's claims and a resource's attributes to produce an Authorization Decision. RBAC, ABAC, and ReBAC are three evaluation strategies, not three unrelated systems. | Role | [4](../04-authorization-models/README.md) |
| **Scope** | A claim, usually on a Token, narrowing what its bearer may do — deliberately less than the underlying Principal could do via a Session. The mechanism behind least-privilege delegation to third-party clients. | Permission | [5](../05-privilege-and-least-privilege/README.md) |
| **Grant** | A recorded instance of a Principal being given a Role, Permission, or Scope — the row answering "why does this Principal have this," as distinct from the definitions themselves. | Role | [5](../05-privilege-and-least-privilege/README.md) |
| **Privilege** | The total set of actions a Principal can actually perform at a given moment across every Role, Grant, Scope, and Policy in force — the effective evaluated union, including implicitly-held Credentials such as database access. | Permission | [5](../05-privilege-and-least-privilege/README.md) |
| **Least Privilege** | The principle that effective Privilege at any moment should be the minimum needed for the task at hand — enforced by narrow Scopes, time-bounded Grants, and Just-In-Time elevation, not by broad standing Roles. | — | [5](../05-privilege-and-least-privilege/README.md) |
| **Standing privilege** | Privilege held continuously whether or not it is being exercised. Exposed during every compromise of the holder. | Just-In-Time elevation | [5](../05-privilege-and-least-privilege/README.md) |
| **Just-In-Time (JIT) elevation** | Granting a sensitive Privilege only for the window in which it is used, on request, with an approver, a reason, and automatic expiry. | Standing privilege | [5](../05-privilege-and-least-privilege/README.md) |
| **Privilege escalation** | Gaining Privilege not granted. **Vertical:** a higher Privilege level (admin endpoint with no check, mass assignment, privilege-minting Permission). **Horizontal:** the same level applied to another Principal's resources (IDOR, cross-tenant leakage). | — | [5](../05-privilege-and-least-privilege/README.md), [8](../08-threat-model-for-authn-and-authz/README.md) |
| **Blast radius** | What a single compromised Credential reaches: which resources, which actions, for how long, detectable or not. Fixed by design decisions taken long before the compromise. | — | [5](../05-privilege-and-least-privilege/README.md) |
| **Enforcement Point** | The specific place in a request's path where an Authorization Decision is actually applied — edge gateway, mesh sidecar, middleware, or in-process business logic. Distinct from where the decision is *computed*. | Policy Decision Point | [1](../01-understanding-authentication-and-authorization-systems/README.md) |
| **Policy Decision Point (PDP)** | The component evaluating a Policy against a Principal and a resource, returning permit/deny. May be in-process or a separate service. | Enforcement Point | [1](../01-understanding-authentication-and-authorization-systems/README.md) |
| **Trust Boundary** | A line across which an identity or permission claim is no longer taken at face value and must be re-verified. Not the same as a network boundary. | Network boundary | [7](../07-trust-boundaries/README.md) |
| **UI-to-service** | Trust relationship: a human, via a client the organization does not control, to a service it owns. The only relationship with a human available to challenge, so the only one where MFA and step-up exist. | — | [7](../07-trust-boundaries/README.md) |
| **Service-to-service (internal)** | Trust relationship: one internally-owned workload to another inside a controlled perimeter. Needs two layers: workload identity (who is calling) and a propagated assertion (on whose behalf). | — | [7](../07-trust-boundaries/README.md) |
| **Service-to-external-service** | Trust relationship: an internally-owned workload to a service the organization does not operate. The Credential identifies the organization, and the external party's authorization model is opaque and non-negotiable. | — | [7](../07-trust-boundaries/README.md) |
| **Revocation** | Invalidating a Session or Token before its natural expiry, and the distributed problem of making every party that trusted it stop promptly. | Expiry | [6](../06-sessions-vs-tokens/README.md) |
| **Revocation latency** | The window between "access should have ended" and "access actually ends." A design parameter with a number, chosen from blast radius. | — | [6](../06-sessions-vs-tokens/README.md) |
| **Confused deputy** | A privileged intermediary performing an action on behalf of a less-privileged requester using its *own* authority, without checking the requester's entitlement. A composition flaw: each service is individually correct. | Privilege escalation | [8](../08-threat-model-for-authn-and-authz/README.md) |
| **Audit** | The durable, ordered record of authentication attempts, authorization decisions, and privilege changes — kept to answer "who did what, under what authority, when" after the fact. Distinct from application logs. | Application logging | [1](../01-understanding-authentication-and-authorization-systems/README.md) |

Three distinctions from this table cause more design errors than the rest combined, and are worth memorizing as pairs: Identity ≠ Principal (one Identity, many Principals), Credential ≠ Token (one is verified, the other is issued as a consequence), and Permission ≠ Privilege (one is granted, the other is the evaluated union).

### The seven questions

Any authentication/authorization problem — a login flow, an internal RPC, a webhook receiver, an admin console, a CI pipeline's cloud access — is specified by answering these in order. The order matters: each answer constrains the next, and answering question 4 before question 1 is how designs end up with a session cookie forwarded to a payment processor.

```mermaid
flowchart TD
    Q1["1. Which of the three trust relationships is this?<br/>UI-to-service · service-to-service · service-to-external-service<br/>(if more than one, answer 2–7 separately for each)"]
    Q2["2. What is the Identity, and what is the Credential —<br/>and who is able to verify it?<br/>only the issuer · anyone with a shared secret (who can therefore forge) ·<br/>anyone with a public key (who cannot)"]
    Q3["3. Session or Token — and what is the revocation latency?<br/>state + lookup + immediate revocation, or<br/>signature + no lookup + claims frozen until exp"]
    Q4["4. What is the Policy model, and where is the resource-level check?<br/>RBAC · +ABAC conditions · ReBAC · ACL<br/>— plus the mandatory tenancy/ownership check after the resource loads"]
    Q5["5. Where is the Enforcement Point, and can it be bypassed?<br/>edge · sidecar · middleware · business logic<br/>— is there a second path that skips it?"]
    Q6["6. What is the blast radius if this Credential leaks?<br/>which resources, which actions, for how long,<br/>detectable how, bounded by which decision"]
    Q7["7. What does Audit record, and can it answer<br/>'who did what, under what authority, when'?<br/>Principal · decision · reason · Grant · timestamp"]
    Q1 --> Q2 --> Q3 --> Q4 --> Q5 --> Q6 --> Q7
```

**1. Which of the three trust relationships is this?** Answer first, always. It determines whether MFA is even applicable, whether a Session can exist, whether the Credential belongs to a human or to the organization, and how fast revocation can possibly be. A system usually has all three, and each gets its own pass through questions 2–7 — a single answer covering "our auth" is a sign one relationship has been silently assumed ([Chapter 7](../07-trust-boundaries/README.md)).

**2. What is the Identity, and what is the Credential — and who is able to verify it?** The verifier set is the architectural question, not the algorithm. *Only the issuer* (password, API key, opaque token) forces every verification through one service, making it availability-critical. *Anyone with a shared secret* (HMAC, TOTP) means every verifier is also a potential forger — fine between two parties, unacceptable across many. *Anyone with a public key* (JWT, X.509, WebAuthn) permits verification at every hop with no lookup, at the cost of no natural revocation ([Chapter 3](../03-authentication-models/README.md)).

**3. Session or Token — and what is the revocation latency?** Not a style choice: state plus a lookup buys immediate revocation and fresh claims but cannot cross a boundary where the store is unreachable; a signed artifact buys lookup-free verification and portability but freezes claims and cannot be un-issued. Whichever is chosen, state the revocation latency as a *number* and justify it against question 6's answer ([Chapter 6](../06-sessions-vs-tokens/README.md)).

**4. What is the Policy model, and where is the resource-level check?** RBAC by default; ABAC conditions when decisions depend on resource or environment values; ReBAC when access follows relationships and hierarchies; ACLs when sharing is per-resource, flat, and user-driven. The second half of the question is not optional: Role membership cannot express ownership, so a system with only Role checks has an IDOR vulnerability by construction ([Chapter 4](../04-authorization-models/README.md)).

**5. Where is the Enforcement Point, and can it be bypassed?** Name the physical place. Then look for the second path: direct pod-to-pod calls, a legacy load balancer, a debug route, a queue producer, an SSRF hop. Enforcement placed on a path can be routed around; enforcement at the receiving service cannot ([Chapter 7](../07-trust-boundaries/README.md), [Chapter 8](../08-threat-model-for-authn-and-authz/README.md)).

**6. What is the blast radius if this Credential leaks?** One sentence per Credential in the design: which resources, which actions, for how long, detectable how, and which specific decision bounds it. This question converts vague unease into a design change — it is what makes Token lifetime a security parameter, Scope narrowing mandatory, and privilege-minting Permissions separately governed ([Chapter 5](../05-privilege-and-least-privilege/README.md)).

**7. What does Audit record?** The test is a question, not a schema: can the system answer "who did what, under what authority, when"? That requires the end-user Principal to have survived every internal hop, the decision to have recorded a reason and the Grant that permitted it, and the record to be append-only and separately writable from the application's normal path ([Chapter 8](../08-threat-model-for-authn-and-authz/README.md)).

### The framework applied

Three worked passes, each terse, to show what a filled-in answer looks like. These are the same three systems from [Chapter 1](../01-understanding-authentication-and-authorization-systems/README.md)'s comparison table, now answered as designs.

| | **Back-office console** | **Internal refund RPC** | **Payment processor call** |
|---|---|---|---|
| **1. Relationship** | UI-to-service | Service-to-service (internal) | Service-to-external-service |
| **2. Identity + Credential + verifier set** | Human employee; passkey (WebAuthn) with password as fallback; verifiable by anyone with the registered public key, and origin-bound so phishing-resistant | Workload `order-svc`; short-lived X.509 cert from the mesh CA, plus an internally-signed JWT carrying the end-user Principal; both verifiable offline by any holder of the CA root / issuer public key | The organization; OAuth2 client-credentials access Token obtained with a secret from the secret manager; verifiable only by the processor |
| **3. Session/Token + revocation latency** | Session, `HttpOnly`/`Secure`/`SameSite` cookie + CSRF token; latency ≈ one request | Token, `aud: payments`, 60s lifetime; latency ≤ 60s, no denylist needed | Token, ~1h lifetime; revocation requires processor-side rotation — latency in hours, so the secret's custody carries the weight |
| **4. Policy model + resource check** | RBAC (`support_agent`, `refund_approver`) with ABAC conditions on amount, invoice state, and `amr`; resource check: invoice tenant == Principal tenant | Two checks: is `order-svc` an allowed caller of `POST /charge`, **and** does the propagated end-user Principal hold `invoice:refund` for this invoice's tenant | Not ours — the processor's model applies. Our control is Scope at issuance: charge and refund on one merchant account only |
| **5. Enforcement Point + bypass check** | Gateway: coarse route/role check. Payment service: full check after loading the invoice. Bypass audit: no route reaches payment service without the mesh sidecar; direct pod addressing refused by mesh policy | Callee-side sidecar (peer authentication) + in-process middleware (permission) + business logic (amount, ownership). Bypass: none — mesh denies unauthenticated peers | Egress allowlist restricts which hosts the payment service may reach at all; outbound call permitted only from that one service identity |
| **6. Blast radius on leak** | Stolen Session cookie → one employee's standing Privilege until revocation; refunds still blocked without a fresh `amr`, elevation needs an approver | Stolen workload key → impersonate `order-svc` for ≤ 1h. Stolen **issuer signing key** → mint any Principal system-wide: KMS custody, per-audience keys, rotation with overlap | Stolen processor secret → refunds and charges on that merchant account until rotation. Bounded by Scope, dual-key rotation, source restriction, and monitoring on refund volume |
| **7. Audit** | Authentication attempt with factor and device; every authorization decision with permit/deny, reason, and Grant id | Both decisions recorded: caller workload identity and end-user Principal, so the refund is attributable to a person, not to `payment-service` | Outbound call recorded with the idempotency key, the processor's charge id, and the originating end-user Principal — the correlation that makes the external action attributable |

The columns differ in every row, which is the point: one system, three relationships, three genuinely different designs derived from the same seven questions.

### Where each answer is deepened

| Question | Deepened in |
|---|---|
| 1 — Which relationship | [Part III, Chapters 2–4](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md) |
| 2 — Identity, Credential, verifier | [Part II, Chapters 2–3](../../part-2-domain-model/02-principal/README.md), [Part III, Chapters 6–7](../../part-3-architecture/06-sso-and-federation/README.md), [Part IV, Chapter 2](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md) |
| 3 — Session/Token, revocation | [Part II, Chapters 7–8](../../part-2-domain-model/07-session/README.md), [Part III, Chapter 8](../../part-3-architecture/08-session-vs-token-architecture/README.md), [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md) |
| 4 — Policy model | [Part II, Chapters 4–6](../../part-2-domain-model/04-role/README.md), [Part V, Chapters 1–2](../../part-5-design-patterns/01-rbac-engine-pattern/README.md) |
| 5 — Enforcement Point | [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Part V, Chapters 4–5](../../part-5-design-patterns/04-chain-of-responsibility-for-middleware/README.md) |
| 6 — Blast radius | [Part II, Chapters 9–10](../../part-2-domain-model/09-scope-and-claim/README.md), [Part IV, Chapters 4 and 7](../../part-4-distributed-systems/04-key-management-and-rotation/README.md) |
| 7 — Audit | [Part II, Chapter 11](../../part-2-domain-model/11-audit-log/README.md), [Part V, Chapter 10](../../part-5-design-patterns/10-observer-pattern-for-audit-events/README.md) |

## Tradeoffs

The framework's own limits, stated honestly:

| Concern | Reality | How to use the framework anyway |
|---|---|---|
| Seven questions is more than fits in a 45-minute interview | True. Questions 1, 4, and 6 carry the most signal per minute | Lead with the relationship (1), name the Policy model plus the resource check (4), and volunteer blast radius (6). Fill in 2, 3, 5, 7 as follow-ups arrive. |
| Question order is not always achievable | Sometimes the Credential is fixed by an external party before the relationship is analyzed | Answer in order anyway and record the constraint as such. "The provider only offers a long-lived API key" is a bounded compensation problem, not a reason to skip question 6. |
| The answers interact | Choosing a Token (3) changes the achievable revocation latency, which changes acceptable blast radius (6), which may force a shorter lifetime | Expect one iteration. The loop terminates quickly because question 6 has a numeric answer that either satisfies the requirement or does not. |
| A system has many Credentials | A realistic architecture has 5–15, and answering all seven questions for each is a large document | Answer per *trust boundary crossing*, not per Credential. Crossings are few; Credentials cluster onto them. |

## Interview Angle

- Opening with "which of the three trust relationships are we designing for?" reframes the entire conversation and is the single highest-signal sentence available in an auth design interview. It also prevents the most common failure — designing a login form when the question was about a service mesh.
- Questions 4 and 6 are where mid-level and senior answers diverge. Naming the resource-level ownership check as part of the Policy (not as an afterthought in business logic), and quantifying blast radius per Credential, are both things most candidates never do unprompted.
- Never conflate the pairs: Identity vs Principal, Credential vs Token, Permission vs Privilege. Interviewers use these words loosely to see whether the candidate does too, and precise usage reads as experience rather than pedantry.
- Stating revocation latency as a number — "≤ 60 seconds, bounded by access Token lifetime, and administrative Principals additionally carry a privilege-version claim" — is more convincing than any amount of discussion about statelessness.
- Audit (question 7) is almost always forgotten and takes fifteen seconds to answer. Saying "the refund is attributable to Priya, not to payment-service, because the Principal is propagated to the decision point" closes a design credibly.
- The framework is also a debugging tool during an interview: when stuck, walk questions 1–7 out loud. It produces a structured answer under pressure, which is what the exercise is measuring.

## Key Takeaways

- Three pairs of terms carry most of Part I's precision: Identity ≠ Principal (one Identity, many Principals), Credential ≠ Token (verified vs issued), Permission ≠ Privilege (granted vs effective union).
- Question 1 comes first for a reason: the trust relationship determines whether MFA applies, whether a Session is even expressible, whose Credential is at stake, and the fastest achievable revocation.
- "Who is able to verify this Credential" — only the issuer, anyone with a shared secret, anyone with a public key — decides whether verification can be distributed to every hop or must stay centralized.
- Revocation latency is a number, not a philosophy, and it is chosen from blast radius rather than from a preference for statelessness.
- A Policy model answer is incomplete without the resource-level ownership/tenancy check. Role membership cannot express ownership, and RBAC-only designs are IDOR-vulnerable by construction.
- Naming the Enforcement Point is only half of question 5; the other half is proving no second path bypasses it.
- Answer the seven questions per trust boundary crossing rather than per Credential — the crossings are few, and Credentials cluster onto them.
- Part I is complete. [Part II](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) turns this vocabulary into concrete entities — Principal, Credential, Role, Permission, Policy, Session, Token, Scope, Grant, Audit — with the relationships between them made explicit.
