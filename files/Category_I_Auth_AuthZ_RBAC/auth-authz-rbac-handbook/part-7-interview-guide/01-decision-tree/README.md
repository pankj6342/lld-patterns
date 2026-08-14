# Decision Tree

> The seven questions from Part I, drawn as branches, so that any "design an authentication and authorization system" prompt can be walked out loud from the trust relationship down to the failure mode.

**Depends on:** [Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Threat Model for AuthN and AuthZ](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), [Domain Model Consolidated](../../part-2-domain-model/12-domain-model-consolidated/README.md), [Layered AuthN/AuthZ Architecture](../../part-3-architecture/01-layered-authn-authz-architecture/README.md)
**Used by:** [Common Mistakes](../02-common-mistakes/README.md), [Follow-up Questions](../03-follow-up-questions/README.md), [Interview Checklist](../05-interview-checklist/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)
**Trust relationship:** all three — this chapter synthesizes across the whole book

## Core Idea

This chapter is an index, not a lesson. Every branch resolves to a decision an earlier chapter already justified — the value here is the *order*, because each answer constrains the next one, and answering out of order is how a Session cookie ends up forwarded to a payment processor.

The branch numbering matches the seven questions of [Part I, Chapter 9](../../part-1-foundations/09-glossary-and-decision-framework/README.md), with one gate added (S6, distributed concerns) because a single-service prompt should not spend fifteen minutes on token propagation, and a microservices prompt cannot skip it.

## Concept

### How to use it live

The tree is walked aloud. Step S1 is *asked* of the interviewer whenever the prompt is a one-liner, because the prompt almost never says which relationships are in scope and the answer reshapes everything after it. Steps S2 through S7 are *answered* by the candidate and confirmed.

Four rules separate using the tree from reciting it.

**S1 is not optional and is not a formality.** "Design an authentication system" answered purely as a login form has answered one third of the question when the system has internal services and third-party integrations, which every real system does. Naming the relationships in scope is the single highest-signal sentence available in this interview.

**Answer S2 through S7 per relationship, not per system.** A system with all three relationships has three Credentials, three revocation stories, and three blast radii. One combined answer is the [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) defect in verbal form.

**Never let S4 be answered by Role membership alone.** Role membership cannot express ownership, so a design whose authorization story stops at "check the role" is IDOR-vulnerable by construction ([Authorization Models](../../part-1-foundations/04-authorization-models/README.md)). The resource-level check is part of the answer to S4, not a detail deferred to implementation.

**Do not enter S6 unprompted for a single-deployable prompt.** Token propagation, revocation fan-out, and cache coherence are real problems and they do not exist in a monolith with a Session table. Saying "these questions collapse because there is one process holding the Session store" is a scoping signal, not a gap.

### The tree

```mermaid
flowchart TD
    START["Prompt: design a login system / an authorization system /<br/>service-to-service auth / an admin console / an API platform"]

    START --> S1{"S1. Which of the three trust<br/>relationships are in scope?"}
    S1 -->|"Human via browser or mobile app"| U["UI-to-service<br/>MFA and step-up exist here and nowhere else.<br/>A Session is expressible.<br/>Every client-supplied value is untrusted input"]
    S1 -->|"Internal workload to internal workload"| V["Service-to-service<br/>Two layers, two questions:<br/>which workload, and on whose behalf"]
    S1 -->|"Our workload to a provider we do not operate"| W["Service-to-external-service<br/>The Credential identifies the organization.<br/>Their Policy model applies, not ours"]
    S1 -->|"More than one — the usual case"| ALL["Walk S2 to S7 once per relationship.<br/>One combined answer for 'our auth'<br/>means one relationship was assumed"]

    U --> S2
    V --> S2
    W --> S2
    ALL --> S2

    S2{"S2. What is the Identity, what is the<br/>Credential, and who can verify it?"}
    S2 -->|"Only the issuer<br/>password · opaque token · API key"| S2A["Every verification is a call to one service.<br/>That service is now availability-critical"]
    S2 -->|"Anyone with a shared secret<br/>HMAC · TOTP"| S2B["Every verifier is also a forger.<br/>Acceptable between two parties, not across many"]
    S2 -->|"Anyone with a public key<br/>JWT · X.509 · WebAuthn"| S2C["Verification at every hop with no lookup.<br/>Cost: no natural revocation"]

    S2A --> S3
    S2B --> S3
    S2C --> S3

    S3{"S3. Session or Token —<br/>and what is the revocation latency?"}
    S3 -->|"Browser-facing, one organization owns the surface"| S3A["Session. HttpOnly + Secure + SameSite cookie,<br/>CSRF token, identifier rotated on every<br/>privilege change. Latency: one request"]
    S3 -->|"Mobile, SPA, or a boundary the store cannot reach"| S3B["Token. Short access Token plus rotating<br/>refresh Token with reuse detection.<br/>Latency: Token lifetime, stated as a number"]
    S3 -->|"Internal hop"| S3C["Token, re-minted per callee with a narrow aud<br/>and a seconds-to-minutes lifetime"]

    S3A --> S4
    S3B --> S4
    S3C --> S4

    S4{"S4. What is the Policy model —<br/>and where is the resource-level check?"}
    S4 -->|"Job function determines capability"| S4A["RBAC. Role bundles Permissions,<br/>Grant records the assignment"]
    S4 -->|"Decision depends on resource or<br/>environment values — amount, region, hour"| S4B["RBAC plus ABAC conditions.<br/>Accept the cost: 'who can refund' becomes<br/>an enumeration problem"]
    S4 -->|"Access follows relationships and hierarchy"| S4C["ReBAC. Relationship graph with a<br/>consistency token on the read path"]
    S4 -->|"Per-resource, flat, user-driven sharing"| S4D["ACL on the resource"]

    S4A --> RES
    S4B --> RES
    S4C --> RES
    S4D --> RES
    RES["MANDATORY, whichever branch was taken:<br/>the tenancy and ownership check<br/>evaluated AFTER the resource is loaded.<br/>Role membership cannot express ownership"]

    RES --> S5{"S5. Where is the Enforcement Point —<br/>and what bypasses it?"}
    S5 --> S5A["Edge gateway: route exposure and coarse<br/>role checks. Deny-by-default routing"]
    S5 --> S5B["Middleware: the declared Permission<br/>for this handler. Deny-by-default handlers"]
    S5 --> S5C["Business logic: tenancy, ownership,<br/>amount limits, assurance level —<br/>everything that needs the resource"]
    S5A --> BYPASS
    S5B --> BYPASS
    S5C --> BYPASS
    BYPASS["Name the second path out loud:<br/>direct pod addressing · legacy load balancer ·<br/>debug route · queue consumer · scheduled job ·<br/>SSRF hop · internal method call"]

    BYPASS --> S6{"S6. Does the request cross a<br/>process boundary after Authentication?"}
    S6 -->|"No — one deployable, one Session store"| SKIP["Say so and skip S6.<br/>Propagation, cache coherence, and fan-out<br/>revocation do not exist yet"]
    S6 -->|"Yes"| DIST["Answer six sub-questions:<br/>1. propagation format — signed, aud-scoped, re-minted<br/>2. workload identity — mTLS, short-lived certs<br/>3. revocation fan-out — version claim plus push<br/>4. cache — inputs not decisions, TTL is revocation latency<br/>5. tenancy — absent tenant claim rejected, not widened<br/>6. clock skew and key rotation — overlapping keys, JWKS"]

    SKIP --> S7
    DIST --> S7

    S7{"S7. What happens when a<br/>dependency fails — and what is recorded?"}
    S7 --> FC["Fail closed. Degrade inputs, never skip decisions.<br/>Bounded-stale reads for low-value paths,<br/>refusal for privilege-minting ones,<br/>an absolute staleness cap, degraded flag in Audit"]
    S7 --> AUD["Audit answers: who did what,<br/>under what authority, when.<br/>Principal survived every hop · decision reason ·<br/>the Grant that permitted it · append-only"]
    S7 --> BR["Blast radius per Credential, in one sentence:<br/>which resources, which actions, how long,<br/>detectable how, bounded by which decision"]
```

### Where each branch is developed in full

| Branch | Full treatment |
|---|---|
| S1 — relationship | [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Part III ch. 2](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md), [ch. 3](../../part-3-architecture/03-service-to-service-auth-architecture/README.md), [ch. 4](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md) |
| S2 — Identity, Credential, verifier set | [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Credential](../../part-2-domain-model/03-credential/README.md), [SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md), [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md) |
| S3 — Session or Token | [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Session](../../part-2-domain-model/07-session/README.md), [Token](../../part-2-domain-model/08-token/README.md), [Session vs Token Architecture](../../part-3-architecture/08-session-vs-token-architecture/README.md) |
| S4 — Policy model | [Authorization Models](../../part-1-foundations/04-authorization-models/README.md), [Role](../../part-2-domain-model/04-role/README.md), [Permission](../../part-2-domain-model/05-permission/README.md), [Policy](../../part-2-domain-model/06-policy/README.md), [RBAC Engine Pattern](../../part-5-design-patterns/01-rbac-engine-pattern/README.md) |
| S4 — resource-level check | [Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [Specification Pattern for Policy Rules](../../part-5-design-patterns/08-specification-pattern-for-policy-rules/README.md) |
| S5 — Enforcement Point | [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [API Gateway and BFF Patterns](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md), [PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Chain of Responsibility for Middleware](../../part-5-design-patterns/04-chain-of-responsibility-for-middleware/README.md) |
| S6 — distributed concerns | [Token Propagation](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [Clock Skew and Token Expiry](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md), [Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md) |
| S7 — failure and Audit | [Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [Audit Log](../../part-2-domain-model/11-audit-log/README.md), [Observer Pattern for Audit Events](../../part-5-design-patterns/10-observer-pattern-for-audit-events/README.md), [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md) |

### The three branches that decide the most

Everything downstream of these three is largely mechanical.

| Branch | If left | If right | Downstream consequence |
|---|---|---|---|
| S1 — which relationship | UI-to-service: MFA, CSRF, cookie flags, step-up all become live topics | Service-to-service or external: MFA becomes meaningless, and workload identity plus Credential custody become the whole conversation | Decides which half of the book applies. Getting it wrong wastes the interview on the wrong mechanisms |
| S3 — Session or Token | Session: revocation is one delete, but the store must be reachable from the Enforcement Point | Token: verification needs no lookup, but claims are frozen until `exp` and logout retracts nothing | Decides the achievable revocation latency, which decides whether S7's blast radius is acceptable |
| S4 — resource-level check present or absent | Present: the design is defensible | Absent: every list and fetch endpoint is an enumeration oracle over the whole dataset | Decides whether the design has a horizontal-escalation vulnerability by construction ([Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)) |

S4 is the expensive one to get wrong, because the fix is structural. A design that authorizes by Role in middleware and loads resources by primary key in handlers cannot be repaired by review — the nineteenth call site is the one that leaks. The correction is a data-access layer that fails closed without a tenant context, which is a change to how every query is written.

## Architecture / Flow

Three prompts, walked through the same tree, resolving differently at almost every branch. Terseness is the point: this is what a filled-in answer sounds like.

### Prompt A — "design a login system"

| Branch | Resolution |
|---|---|
| **S1** | UI-to-service only, and worth confirming out loud: browser, mobile, or both? Both changes S3. |
| **S2** | Identity: a human. Credential: passkey (WebAuthn) as primary, password plus TOTP as fallback. Verifier set: anyone holding the registered public key — and the signature is origin-bound, which is what removes the phishing class rather than raising its cost ([Authentication Models](../../part-1-foundations/03-authentication-models/README.md)). |
| **S3** | Session for the browser, referenced by an `HttpOnly` + `Secure` + `SameSite` cookie with a per-session CSRF token. Identifier rotated atomically on login and on any privilege change — two simultaneously valid identifiers for one Session is session fixation, not a migration path ([Session](../../part-2-domain-model/07-session/README.md)). Token pair for mobile, obtained via authorization code with PKCE in the system browser, refresh Token single-use with reuse detection revoking the family. Revocation latency: one request for the Session, access-Token lifetime for mobile. |
| **S4** | Barely an RBAC question — most endpoints authorize on "is this the Session's own account." Which is precisely the resource-level check, and saying so links login to authorization correctly ([Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md)). |
| **S5** | Middleware resolving the cookie to a Principal, then per-handler declared Permissions, then the ownership check in the handler. Bypass check: no route serves account data without the middleware, and there is no second host. |
| **S6** | Skipped, and the skip is stated: one deployable, one Session store, so propagation and cache coherence do not exist. |
| **S7** | Rate limiting is the load-bearing control here, because credential stuffing consists entirely of well-formed requests ([Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md)). Session store unreachable means unauthenticated, not "allow through." Audit records every authentication attempt with factor and device, because that record is the anomaly-detection input. |

The unprompted additions that carry the most weight: `localStorage` is refused with the reason ([UI-to-Service Auth Architecture](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md)), and account recovery is named as the weakest link in the whole design — a strong login flow behind a weak email reset has the security of the reset ([Bank-Grade MFA and Step-Up Auth](../../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md)).

### Prompt B — "design an authorization system for a multi-tenant SaaS"

| Branch | Resolution |
|---|---|
| **S1** | Primarily UI-to-service, but the tenant claim must survive into service-to-service hops, so both. Named explicitly, because the tenancy answer differs at each. |
| **S2** | Identity: a human who may belong to several tenants. Credential: whatever the tenant's IdP uses — which means enterprise SSO, so the verifier set is "anyone with that IdP's published key," and per-tenant issuer pinning becomes mandatory ([SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md)). |
| **S3** | Token, carrying exactly one **acting** tenant, not a list. Multi-tenant membership is resolved into a pinned acting tenant with an explicit switch operation that rotates the Session identifier ([Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)). |
| **S4** | RBAC with vendor-supplied Role templates plus tenant-authored custom Roles restricted to a published Permission vocabulary, ABAC conditions where amount or record state matters, ReBAC only if resources nest and sharing is inherited ([Role](../../part-2-domain-model/04-role/README.md)). Resource-level check: the tenant predicate in the data-access layer with row-level security as a backstop — and an absent tenant claim is rejected, never treated as "all tenants" ([Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md)). |
| **S5** | Gateway for route exposure, middleware for the declared Permission, data-access layer for tenancy. The tenancy check is structural rather than reviewed, because it must hold on the nineteenth query too. |
| **S6** | Entered, and tenancy dominates it: the tenant is the first component of every authorization cache key, or the cache is itself a cross-tenant channel ([Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md)). Permission changes are bounded-stale with the additive/subtractive asymmetry stated ([Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)). |
| **S7** | Fail closed per endpoint, not globally. A missing tenant context in the data layer returns nothing loudly rather than everything silently. Audit is per-tenant readable, because tenants will ask for their own access records. |

The highest-value narration here is the IDOR walkthrough: a legitimately authenticated admin of tenant B requests tenant A's resource id, the Permission check passes because it never saw the object, and the load has no tenant predicate. Every component is individually correct. Also worth volunteering: 404 rather than 403, because 403 confirms existence.

### Prompt C — "design service-to-service auth for microservices"

| Branch | Resolution |
|---|---|
| **S1** | Service-to-service, with the edge crossing from UI-to-service named as the source of the end-user Principal. |
| **S2** | Two Identities per call, not one. The workload: a short-lived X.509 certificate naming a workload identity, issued by the mesh CA after node and workload attestation. The end user: an internally-signed JWT. Verifier set for both is "anyone with the CA root or issuer public key," which is what makes per-hop verification possible without a central call ([mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md)). |
| **S3** | Token, with no Session concept internally. Re-minted at each hop with `aud` set to the specific callee and a lifetime in seconds — a single omni-audience internal Token turns any one compromised service into every service ([Token Propagation](../../part-4-distributed-systems/01-token-propagation-across-services/README.md)). |
| **S4** | Two decisions per hop, and both are needed. Is `order-svc` an allowed caller of this operation, *and* does the propagated end-user Principal hold the Permission for this resource. Collapsing them is the confused deputy ([Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), [Delegation and Impersonation Pattern](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md)). |
| **S5** | Sidecar for peer authentication, in-process middleware for the Permission, business logic for the resource. The sidecar check is not sufficient on its own: a same-pod process, a port-forward, a permissive-mode misconfiguration, or a second route reaches the app port without it ([Service-to-Service Auth Architecture](../../part-3-architecture/03-service-to-service-auth-architecture/README.md)). |
| **S6** | The centre of the answer, not an appendix. Certificate lifetime *is* the revocation mechanism inside a mesh, which is why CRLs are largely absent there. Signing keys live in a KMS with overlapping rotation and a published JWKS with `kid` ([Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md)). Clock skew becomes a correctness dependency the moment `exp` is evaluated on each verifier's own clock ([Clock Skew and Token Expiry](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)). |
| **S7** | Fail closed, with the honest consequence stated: a slow decision path degrades into denying every request in the system, so decision latency is an availability concern ([Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)). Audit records both the calling workload and the propagated end-user Principal, so the refund is attributable to a person rather than to `payment-service`. |

The blast-radius answer to volunteer, because the interviewer will otherwise ask it: a leaked workload key impersonates one workload for at most the certificate lifetime, while a leaked **issuer signing key** mints any Principal, including administrators, accepted everywhere that trusts the issuer. That asymmetry is the argument for KMS custody and per-audience narrowing, and it is the widest blast radius in a typical architecture.

### Same tree, different shape

| | A — login | B — multi-tenant SaaS | C — microservices |
|---|---|---|---|
| S1 relationships | One | Two | Two, with the internal one dominant |
| S2 Identity | A human | A human, plus a tenant | A workload **and** a human |
| S3 artifact | Session (browser), Token (mobile) | Token with one acting tenant | Token, re-minted per hop |
| S4 dominant concern | Ownership of one's own account | Tenancy as a Policy term, enforced structurally | Two decisions per hop |
| S5 hardest placement | Middleware plus handler | The data-access layer | The callee, not the sidecar alone |
| S6 | Skipped, explicitly | Cache keys and staleness | The whole conversation |
| S7 headline risk | Credential stuffing and account recovery | Cross-tenant leakage | Issuer signing key compromise |

One tree, three designs. If two of these prompts produce the same answer, S1 was skipped.

## Tradeoffs

| Branch | Default answer | Override when |
|---|---|---|
| S1 — relationship | Ask. Never assume | Only when the prompt names it explicitly |
| S2 — Credential | Public-key verification wherever a claim crosses more than one boundary | Shared-secret HMAC is acceptable strictly between two parties, e.g. an inbound webhook |
| S3 — Session or Token | Session for browser-facing surfaces the organization owns end to end | Token when the verifier cannot reach the Session store, or when the client is a mobile or third-party app |
| S3 — revocation latency | State a number and justify it against blast radius | Never answer "immediately" for a Token-based design — logout retracts nothing already minted |
| S4 — Policy model | RBAC, with ABAC conditions added rather than new Roles invented | ReBAC when access is inherited through a hierarchy — accept the consistency-token cost |
| S4 — resource check | Always present, always after the resource loads | No exception. An endpoint with no resource still needs the tenancy term in its query predicate |
| S5 — placement | All three layers, because each sees something the others cannot | Single-layer enforcement only in a single-deployable system with no second route — and say that is why |
| S6 — distributed | Skip for a monolith, and say the skip is deliberate | Enter fully the moment a Principal crosses a process boundary |
| S7 — failure | Fail closed, degrade inputs, cap staleness absolutely | Never fail open on an authorization dependency. Bounded-stale inputs are the defensible version of the same instinct |
| S7 — Audit | Answer the four-part question: who, what, under what authority, when | No override. Fifteen seconds of answer, and almost nobody gives it |

The one branch candidates take for the wrong reason is S3. A Token is chosen because "stateless scales," and the revocation cost is discovered when the interviewer asks about logout. The correct reason to choose a Token is that a verifier exists which cannot reach the Session store — a different service, a different region, a partner's infrastructure. Statelessness is the mechanism, not the motivation, and every revocation remedy (denylist, privilege-version claim, broadcast) adds state back somewhere else ([Token](../../part-2-domain-model/08-token/README.md)).

## Interview Angle

- Opening with S1 rather than with a mechanism is the strongest available move and takes one sentence. It also hands the interviewer three places to steer, which is what they want from the first two minutes.
- S4's second half — the resource-level check after the resource loads — is where mid-level and senior answers diverge most reliably. Volunteering it as part of the Policy answer rather than as an implementation detail is worth more than any amount of discussion about RBAC schemas.
- Stating revocation latency as a number, per relationship, pre-empts the logout follow-up entirely: one request for a Session, sixty seconds for internal Tokens bounded by lifetime, hours for a third-party key bounded by provider-side rotation.
- Skipping S6 deliberately, with the reason, scores better than covering it reflexively. A candidate who discusses cache coherence for a single-deployable login system has demonstrated recall rather than judgment.
- S7 is the most-skipped step and the one interviewers hold in reserve. Two sentences — fail closed with a designed degraded mode, and Audit answering "who did what under what authority when" — close a design credibly.
- The tree is also a recovery tool. When stuck mid-interview, walking S1 through S7 aloud produces a structured answer under pressure, which is what the exercise measures.

## Key Takeaways

- The tree is Part I's seven questions with the branches drawn. Its value is the ordering, because each answer constrains the next.
- S1 comes first and is asked, not assumed. The relationship determines whether MFA is applicable, whether a Session is expressible, whose Credential is at stake, and the fastest achievable revocation.
- S2's real content is the verifier set — only the issuer, anyone with a shared secret, anyone with a public key — because that decides whether verification can happen at every hop or must stay centralized.
- S3 is chosen from where the verifier sits, not from a preference for statelessness, and its answer includes a revocation latency expressed as a number.
- S4 has two halves. The Policy model, and the tenancy or ownership check evaluated after the resource loads. A design missing the second half has a horizontal-escalation vulnerability by construction.
- S5 is answered with all three placements plus the bypass audit, because enforcement on a path can be routed around while enforcement at the resource cannot.
- S6 is gated on whether a Principal crosses a process boundary. Skipping it deliberately for a monolith is a scoping signal.
- S7 is fail-closed with a designed degraded mode, a blast-radius sentence per Credential, and an Audit trail that names the human rather than the service.
- Next: [Common Mistakes](../02-common-mistakes/README.md) collects the wrong turns taken at each of these branches and the specific chapter that fixes each one.
