# Threat Model for AuthN and AuthZ

> The attacks every mechanism in this book exists to stop, mapped onto the link of the causal chain each one breaks and the chapter that defends it.

**Depends on:** [Authentication Models](../03-authentication-models/README.md), [Privilege and Least Privilege](../05-privilege-and-least-privilege/README.md), [Sessions vs Tokens](../06-sessions-vs-tokens/README.md), [Trust Boundaries](../07-trust-boundaries/README.md)
**Used by:** [Glossary and Decision Framework](../09-glossary-and-decision-framework/README.md); [Part VII — Common Mistakes](../../part-7-interview-guide/02-common-mistakes/README.md); [appendix/security-checklist.md](../../appendix/security-checklist.md)
**Trust relationship:** all three — each threat below is tagged with the relationship(s) where it applies, because several are impossible in one relationship and routine in another

## Core Idea

A defense chosen without a named attacker is decoration. This chapter names the attacks concretely, locates each on the causal chain — Identity → Credential → Authentication → Session/Token → Principal → Authorization Decision → Enforcement → Privilege Boundary → Audit — and links forward to the mechanism that addresses it.

The organizing observation: **every one of these attacks works by making a system believe a claim it should not, or by making it skip a check it should have made.** There are only two ways to fail, and the attack catalogue is a list of routes to each.

## Concept

### Attacks mapped to the chain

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

    B -.-> T1["Credential stuffing<br/>Password spraying<br/>Phishing<br/>Leaked API keys"]
    C -.-> T2["MFA fatigue / SIM swap<br/>alg:none & algorithm confusion<br/>Missing iss/aud validation"]
    D -.-> T3["Session fixation<br/>Session hijacking (XSS/network)<br/>Token replay<br/>Refresh Token theft"]
    E -.-> T4["Forged identity headers<br/>Stale claims after revocation"]
    F -.-> T5["Missing permission check<br/>IDOR / horizontal escalation<br/>Mass assignment"]
    G -.-> T6["Gateway bypass routes<br/>Unauthenticated internal endpoints<br/>SSRF as an internal hop"]
    H -.-> T7["Confused deputy<br/>Over-scoped API keys<br/>Signing-key compromise<br/>Shared service accounts"]
    I -.-> T8["Unattributable actions<br/>Audit tampering / gaps"]
```

Each cluster is developed below with the attack, the relationship it applies to, and the defending chapter.

### Credential-layer attacks

**Credential stuffing.** *(UI-to-service.)* Attackers replay username/password pairs from other services' breaches against the login endpoint, at scale, from distributed sources. It succeeds because password reuse is near-universal; hit rates of 0.1–2% against a large list are enough. It is the highest-*volume* authentication attack in existence and requires no vulnerability in the target.
**Defended by:** a second factor, ideally phishing-resistant — [Authentication Models](../03-authentication-models/README.md); per-account and per-source rate limiting with exponential backoff and breached-password corpus checks — [Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md); anomaly detection on authentication outcomes recorded in [Part II, Chapter 11](../../part-2-domain-model/11-audit-log/README.md).

**Password spraying.** *(UI-to-service.)* The inverse shape: a handful of very common passwords tried against many accounts, keeping per-account failures below lockout thresholds. Per-account lockout does not see it; per-source and global-anomaly detection do.
**Defended by:** the same layer, with detection keyed on aggregate failure rates rather than per-account counters — [Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md).

**Phishing and adversary-in-the-middle relay.** *(UI-to-service.)* A convincing page collects the password *and* relays the TOTP code or push approval to the real service within its validity window, then captures the resulting Session cookie. Modern phishing kits proxy the entire flow in real time, which defeats every transcribed second factor.
**Defended by:** origin-bound authentication — WebAuthn/passkeys, where the signature covers the origin the browser actually reached and cannot be produced for a look-alike domain — [Authentication Models](../03-authentication-models/README.md); Token binding (DPoP, mTLS-bound Tokens) so a relayed artifact is not usable by the relay — [Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md).

**MFA fatigue.** *(UI-to-service.)* With a valid password in hand, the attacker triggers push approvals repeatedly until the user taps accept out of irritation or confusion.
**Defended by:** number matching, which restores the binding between the approval and the specific login attempt, plus rate limiting on approval requests — [Authentication Models](../03-authentication-models/README.md).

**SIM swap and SS7 interception.** *(UI-to-service.)* The Credential behind SMS OTP is control of a phone number, reassignable by carrier staff and interceptable at the inter-carrier signalling layer. The relying party has no visibility into and no authority over either.
**Defended by:** not using SMS as the strongest factor or as the recovery path — [Authentication Models](../03-authentication-models/README.md).

**Leaked API keys and secrets.** *(Service-to-external-service.)* Long-lived keys reach public repositories, container images, CI logs, client bundles, and error trackers. Automated scanners find and exploit exposed cloud keys within minutes of publication.
**Defended by:** secret managers with runtime issuance rather than baked-in config, short-lived Tokens where the provider supports them, dual-key rotation — [Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md) and [Part III, Chapter 4](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md).

### Authentication-verification attacks

**Algorithm confusion and `alg: none`.** *(All three.)* A JWT library asked to "verify with the key in the header," or configured to accept the Token's own `alg`, can be tricked: `alg: none` removes verification entirely, and switching an `RS256` verifier to `HS256` lets an attacker sign with the *public* key as if it were an HMAC secret. Both are library-configuration failures, not cryptographic breaks.
**Defended by:** pinning the expected algorithm and key at the verifier, never reading `alg` or `jwk` from the Token — [Part II, Chapter 8](../../part-2-domain-model/08-token/README.md); RFC 8725.

**Missing `iss` / `aud` validation.** *(All three, worst internally.)* A signature check alone accepts a Token minted by any trusted issuer, for any recipient. Consequences: a staging issuer's Token accepted in production; a low-value service's Token replayed against a high-value one; in multi-tenant federation, one tenant's IdP authenticating as another tenant's user.
**Defended by:** mandatory `iss` and `aud` validation with a per-callee audience, re-minted at each hop — [Trust Boundaries](../07-trust-boundaries/README.md), [Part IV, Chapter 1](../../part-4-distributed-systems/01-token-propagation-across-services/README.md).

**SAML signature wrapping and XML canonicalization attacks.** *(UI-to-service, enterprise SSO.)* The assertion's signature is valid, but the parser reads a *different*, attacker-inserted assertion — a consequence of signing and parsing operating over different views of the document.
**Defended by:** using vetted implementations, verifying the signature over the exact element consumed, and preferring OIDC's narrower surface for new integrations — [Part III, Chapter 6](../../part-3-architecture/06-sso-and-federation/README.md).

### Session and Token attacks

**Session fixation.** *(UI-to-service.)* The attacker causes the victim's browser to hold a session identifier the attacker already knows — via a URL parameter, a subdomain-scoped cookie, or a permissive `Set-Cookie` path — and the application *keeps that identifier* through login. The Session is now authenticated as the victim and the attacker holds its reference.
**Defended by:** rotating the session identifier on every privilege change (login, step-up, logout), never accepting a session identifier from a URL, and scoping cookies tightly — [Part II, Chapter 7](../../part-2-domain-model/07-session/README.md), [Part VI, Case Study 1](../../part-6-case-studies/01-web-app-login-and-session/README.md).

**Session hijacking.** *(UI-to-service.)* Stealing a live session reference — by XSS reading a non-`HttpOnly` cookie or a Token in `localStorage`, by a malicious browser extension, or over an unencrypted hop — and replaying it. No Credential is needed; the reference *is* access.
**Defended by:** `HttpOnly` + `Secure` + `SameSite` cookies, HSTS, short idle timeouts, device/IP binding heuristics, and re-authentication for sensitive actions — [Sessions vs Tokens](../06-sessions-vs-tokens/README.md), [Part VI, Case Study 1](../../part-6-case-studies/01-web-app-login-and-session/README.md).

**Cross-site request forgery.** *(UI-to-service.)* Because browsers attach cookies automatically, a foreign origin can cause an authenticated state-changing request. The attacker never reads the Credential — they borrow its automatic attachment.
**Defended by:** `SameSite` cookies plus per-session CSRF tokens on state-changing requests — [Sessions vs Tokens](../06-sessions-vs-tokens/README.md), [Part III, Chapter 2](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md).

**Token replay.** *(All three.)* A bearer Token is, by definition, usable by whoever holds it. Captured from a log, a proxy, a browser extension, a referrer header, or a URL query string, it works until `exp` — and, with no denylist, logout does not stop it.
**Defended by:** short lifetimes and `aud` narrowing — [Sessions vs Tokens](../06-sessions-vs-tokens/README.md); sender-constrained Tokens that require proof of possession of a key (RFC 8705 mTLS binding, RFC 9449 DPoP) — [Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md); revocation propagation — [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md).

**Refresh Token theft.** *(UI-to-service.)* The long-lived half of the pair is the higher-value target: it mints fresh access Tokens indefinitely, and its theft from a mobile keystore or a compromised BFF is silent.
**Defended by:** single-use rotation with reuse detection — presentation of a superseded refresh Token revokes the entire family, which is the one reliable theft signal in the design — [Sessions vs Tokens](../06-sessions-vs-tokens/README.md), [Part VI, Case Study 2](../../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md).

**Authorization code interception.** *(UI-to-service, native and mobile clients.)* A malicious app registered for the same custom URL scheme receives the authorization code and redeems it, because a public client cannot hold a secret to prove it was the requester.
**Defended by:** PKCE — the code is redeemable only by the party that knows the verifier behind the challenge — plus exact redirect-URI matching — [Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md).

**Man-in-the-middle on service-to-service calls.** *(Service-to-service.)* Plaintext or one-way-TLS internal traffic can be intercepted by anything with network access — a compromised sidecar, a misconfigured mesh, a rogue node, a DNS or ARP hijack that redirects a service name. One-way TLS is insufficient because the *caller* does not verify the callee's identity, so a rogue endpoint that answers to the service name harvests credentials and Tokens.
**Defended by:** mTLS everywhere internally, with mutual verification against a mesh CA and short-lived workload certificates — [Part IV, Chapter 2](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md), [Trust Boundaries](../07-trust-boundaries/README.md).

### Principal-integrity attacks

**Forged identity headers.** *(Service-to-service.)* A service trusts `X-User-Id` or `X-Roles` from its caller. Anything able to reach that service — another compromised workload, an SSRF hop, a developer's port-forward — asserts any identity and any role, with no cryptography to break.
**Defended by:** signed short-lived internal assertions verified by the receiver, plus stripping all inbound identity headers at the edge — [Trust Boundaries](../07-trust-boundaries/README.md), [Part IV, Chapter 1](../../part-4-distributed-systems/01-token-propagation-across-services/README.md).

**Stale claims after revocation.** *(All three.)* Not an attack so much as an exploitable window: a fired administrator's Token, or a cached Principal, remains accepted after the Grant was removed. The attacker's action is simply to keep using what they already hold.
**Defended by:** short access-Token lifetimes with claim re-resolution at refresh — [Sessions vs Tokens](../06-sessions-vs-tokens/README.md); revocation propagation and privilege-version claims — [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md) and [Part IV, Chapter 9](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md).

### Authorization-decision attacks

**Missing permission check.** *(All three.)* An endpoint authenticates and never authorizes — the [Chapter 2](../02-identity-vs-authentication-vs-authorization/README.md) defect. Any authenticated Principal, including a freshly self-registered one, performs a privileged action. This is vertical escalation with no exploit required, and it accounts for a large share of real API breaches precisely because it is invisible in testing: the happy path works.
**Defended by:** deny-by-default enforcement where an endpoint without a declared Policy is refused rather than allowed — [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Part V, Chapter 5](../../part-5-design-patterns/05-decorator-for-permission-checks/README.md).

**IDOR / horizontal escalation.** *(All three.)* The Role check passes; the resource belongs to someone else. `GET /invoices/9932`, `GET /users/8830/documents`, or a list endpoint whose query omits its tenant predicate. Enumerable at API speed, so a single flawed endpoint exposes the entire dataset.
**Defended by:** resource-level authorization after the resource is loaded — [Identity vs Authentication vs Authorization](../02-identity-vs-authentication-vs-authorization/README.md), [Authorization Models](../04-authorization-models/README.md); structurally-enforced tenant scoping in the data-access layer so omission fails closed — [Part IV, Chapter 7](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md).

**Mass assignment / privilege field injection.** *(UI-to-service.)* A profile-update endpoint binds the whole request body onto the entity, and the body contains `{"role": "admin"}` or `{"tenant_id": "other"}`. The client-supplied claim was trusted, violating the UI-to-service rule from [Trust Boundaries](../07-trust-boundaries/README.md).
**Defended by:** explicit allowlisted input models, and treating any privilege change as its own audited operation with its own Policy — [Part II, Chapter 10](../../part-2-domain-model/10-grant-and-delegation/README.md).

### Enforcement-layer attacks

**Gateway bypass.** *(Service-to-service.)* Authorization is implemented at the edge, and a second path exists that does not traverse it: direct pod-to-pod addressing, a legacy load balancer, a debug route, a message-queue producer that writes straight into a processing pipeline. Every check at the gateway becomes optional.
**Defended by:** enforcement at the receiving service in addition to the edge, and mesh policy that refuses unauthenticated peer connections — [Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Part IV, Chapter 3](../../part-4-distributed-systems/03-zero-trust-architecture/README.md).

**Unauthenticated internal endpoints.** *(Service-to-service.)* Admin endpoints, health checks that dump configuration, metrics exposing Tokens, debug consoles, queue-management UIs, and databases with default credentials — all unprotected "because they are internal." Each is full capability behind a single network hop.
**Defended by:** authenticating every endpoint regardless of network placement — [Part IV, Chapter 3](../../part-4-distributed-systems/03-zero-trust-architecture/README.md).

**SSRF reaching internal auth endpoints.** *(Service-to-service.)* A feature that fetches a caller-supplied URL — image import, webhook tester, PDF renderer, link preview — is turned into a proxy. The attacker's requests then originate *inside* the perimeter, reaching cloud instance metadata endpoints (harvesting the workload's cloud credentials), internal token-issuance endpoints, and admin APIs that were exposed on the assumption that only internal callers exist. SSRF is the mechanism that converts every "it's internal, so it needs no auth" decision into a public vulnerability.
**Defended by:** egress allowlists, blocking link-local and private address ranges after DNS resolution, IMDSv2-style metadata protections, and — decisively — authenticating internal endpoints so an SSRF hop gains nothing it could not have gained legitimately — [Trust Boundaries](../07-trust-boundaries/README.md), [Part IV, Chapter 3](../../part-4-distributed-systems/03-zero-trust-architecture/README.md).

### Privilege-boundary attacks

**The confused deputy.** *(Service-to-service and service-to-external-service.)* A privileged intermediary performs an action on behalf of a less-privileged requester using *its own* authority, without checking whether the requester was entitled to it. The deputy is not compromised; it is obedient.

```mermaid
sequenceDiagram
    autonumber
    participant A as Attacker (low-privilege user)
    participant RS as Report service<br/>(holds broad DB credentials)
    participant DB as Data store

    Note over A,RS: ── public internet ──
    A->>RS: POST /reports {query: "all_invoices", tenant: "globex"}
    Note over RS: authenticates the caller ✓<br/>does NOT check the caller's<br/>entitlement to tenant globex ✗
    Note over RS,DB: ── internal network ──
    RS->>DB: SELECT … WHERE tenant='globex'<br/>(using the report service's own broad credentials)
    DB-->>RS: every invoice for globex
    RS-->>A: 200 — the deputy's Privilege, not the caller's
```

The pattern generalizes: an export service, a batch job runner, an admin API used by a low-privilege UI, a webhook dispatcher able to POST anywhere internal, a cloud role assumable by a service that accepts arbitrary parameters from users. AWS's `ExternalId` on cross-account role assumption exists to defeat exactly this in the third-party direction.
**Defended by:** carrying the original Principal to the point of decision and authorizing against *it*, never against the intermediary's identity — [Part IV, Chapter 1](../../part-4-distributed-systems/01-token-propagation-across-services/README.md); explicit delegation semantics such as OAuth2 token exchange and on-behalf-of — [Part II, Chapter 10](../../part-2-domain-model/10-grant-and-delegation/README.md) and [Part V, Chapter 6](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md).

**Over-scoped API keys.** *(Service-to-external-service, both directions.)* A key issued with far more Privilege than the integration uses — full account access for a read-only reporting job — because the provider's granularity is coarse or the integrating engineer took the key that worked. When it leaks, the loss is the provider's entire permitted surface, not the integration's.
**Defended by:** narrowest available scope at issuance, one key per integration and per environment, egress and source restrictions, dual-key rotation — [Part III, Chapter 4](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [Part VI, Case Study 9](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md).

**Signing-key compromise.** *(Service-to-service.)* Possession of the internal issuer's private key permits minting a valid Principal for any Identity, accepted by every service that trusts the issuer. This is the widest blast radius in a typical architecture, and no per-request check detects it — the Tokens are genuinely valid.
**Defended by:** KMS/HSM custody with non-exportable keys, regular rotation with overlapping validity, per-audience keys, and short Token lifetimes to bound the window — [Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md).

**Shared service accounts.** *(Service-to-service.)* One Credential used by many workloads has effective Privilege equal to the union of all their needs, and no action is attributable to a specific workload. Compromise of the least-protected consumer yields the Privilege of the most-privileged one.
**Defended by:** one identity per workload, provisioned by infrastructure — [Part IV, Chapter 2](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md), [Part VI, Case Study 7](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md).

**Privilege escalation via privilege-minting Permissions.** *(All three.)* `role:assign`, `secret:read`, `apikey:create`, deploy rights, and impersonation each confer, transitively, everything they can grant. An attacker holding one establishes persistence that survives disabling the original account.
**Defended by:** separating privilege-minting Permissions from operational Roles, JIT elevation with approval, and alerting on every privilege change — [Privilege and Least Privilege](../05-privilege-and-least-privilege/README.md), [Part II, Chapter 11](../../part-2-domain-model/11-audit-log/README.md).

### Audit-layer attacks

**Unattributable actions.** *(All three.)* The Audit trail says "payment-service issued a refund" because the end-user Principal was lost at the first internal hop. Post-incident questions — who did this, under what authority, was it authorized — are unanswerable, and the same gap prevents usage-driven privilege pruning.
**Defended by:** propagating the Principal to every decision point and recording the decision with its reason and the Grant that permitted it — [Part II, Chapter 11](../../part-2-domain-model/11-audit-log/README.md), [Part V, Chapter 10](../../part-5-design-patterns/10-observer-pattern-for-audit-events/README.md).

**Audit tampering and gaps.** *(All three.)* An attacker with administrative Privilege deletes or edits the record of their access; or Audit writes are best-effort and silently dropped under load, precisely when an incident is generating load.
**Defended by:** append-only storage with separate write authority from the application's, off-host shipping, and durability guarantees on Audit writes for privilege changes — [Part II, Chapter 11](../../part-2-domain-model/11-audit-log/README.md).

## Tradeoffs

Defenses are not free, and several trade against each other. The positions this book takes:

| Threat | Cheap defense | Stronger defense | Cost of the stronger one | Position |
|---|---|---|---|---|
| Credential stuffing | Rate limit + lockout | Passkeys (phishing-resistant, non-reusable) | Enrollment and recovery design | Passkeys for new systems; lockout alone invites both bypass and denial-of-service against real users |
| Token replay | Short lifetimes | Sender-constrained Tokens (mTLS-bound, DPoP) | Key handling in every client; broader library support needed | Short lifetimes as the baseline; sender constraint for high-value APIs and internal hops |
| Stale claims after revocation | Short lifetimes | Revocation broadcast or privilege-version claim | A lookup or a subscription per verifier — statelessness is partly surrendered | Version claim for privileged Principals; lifetime alone for low-value read scopes |
| IDOR | Code review and testing | Structural tenant scoping in the data-access layer | A data-access abstraction everyone must use | Structural. Review does not scale to the nineteenth call site, and the nineteenth is the one that leaks. |
| Missing permission check | Convention plus review | Deny-by-default routing: an endpoint with no declared Policy is refused | Every endpoint must declare a Policy, including public ones | Deny-by-default. The failure is otherwise silent and undetectable in tests. |
| SSRF reaching internal endpoints | Block private IP ranges | Authenticate every internal endpoint | Auth on health checks, metrics, admin tooling | Both, and authentication is the load-bearing one — address filtering is bypassed by DNS rebinding and redirects |
| Confused deputy | Document that callers must check | Propagate the Principal and authorize against it at the decision point | Identity propagation plumbing through every hop | Propagate. A deputy that authorizes with its own identity is a standing escalation path. |
| Over-scoped API key | Rotate periodically | One narrowly-scoped key per integration and environment, restricted by source | More keys to manage; provider granularity may not allow it | Narrow scope first; rotation is remediation, not prevention |
| Signing-key compromise | Key file with strict permissions | KMS/HSM non-exportable keys, rotation with overlap, per-audience keys | Operational complexity, KMS availability in the issuance path | KMS. This is the widest blast radius in the system and the least detectable compromise. |

Two general positions worth stating outright. **Fail closed** — every ambiguity in this catalogue resolves to deny, because over-permitting is silent and unbounded while over-denying is loud and bounded. And **defense in depth is not redundancy** — edge rate limiting, per-service authorization, structural tenant scoping, and Audit each catch different failures; removing one because another exists is how single-check architectures happen.

## Interview Angle

- Asked "what could go wrong with this design," a strong answer walks the chain rather than listing vulnerabilities: Credential, Authentication, Session/Token, Principal, Decision, Enforcement, Privilege Boundary, Audit. It is systematic and it finds the boring, high-frequency issues (missing authorization check, IDOR) rather than only the exotic ones.
- The confused deputy is the highest-value threat to be able to name and explain, because it is invisible in code review of any single service: each service behaves correctly, and the composition is the flaw.
- "Your JWT is stolen — what happens?" tests whether Token lifetime is understood as a security parameter. Volunteering sender-constrained Tokens (DPoP, mTLS binding) as the structural answer rather than "we'd shorten expiry" is a strong differentiator.
- Naming SSRF as an *authorization* problem rather than a web-input problem — because it converts an internal service into the attacker's hop and defeats every "internal means trusted" decision — shows the topology is being reasoned about.
- Distinguishing horizontal from vertical escalation, and asserting that horizontal is more common and structurally invisible to Role-only checks, connects the threat model back to the authorization model correctly.
- Interviewers notice when a candidate names Audit as a defense rather than as logging: the ability to answer "who did what, under what authority" is what makes an incident bounded rather than open-ended.

## Key Takeaways

- Every attack in this catalogue does one of two things: makes the system believe a claim it should not, or makes it skip a check it should have made. Locating an attack on the causal chain identifies the mechanism that defends it.
- Credential stuffing and phishing are the highest-volume attacks and require no vulnerability in the target. Only origin-bound authentication (WebAuthn) removes the phishing class; everything else raises its cost.
- Session fixation is fixed by rotating the identifier on every privilege change; session hijacking by `HttpOnly`/`Secure`/`SameSite` cookies and short idle timeouts; token replay by short lifetimes plus sender constraint.
- Missing permission checks and IDOR are the most common authorization breaches and both are silent — the happy path works. They are defended structurally (deny-by-default routing, tenant scoping in the data-access layer), not by review.
- The confused deputy is a composition flaw: a privileged intermediary acting on its own authority for a less-privileged requester. The defense is propagating the Principal to the decision point and authorizing against it.
- SSRF is the mechanism that turns every unauthenticated "internal" endpoint into a publicly reachable one, which is why network position can never substitute for authentication.
- The widest blast radii — the internal signing key and CI/CD credentials — are usually managed as infrastructure and therefore missed by authorization reviews.
- Audit is a defense, not logging: without a propagated Principal and recorded decision reasons, an incident's scope cannot be established and privilege pruning cannot be data-driven.
- Next: [Glossary and Decision Framework](../09-glossary-and-decision-framework/README.md) compresses Part I into the questions to ask about any new AuthN/AuthZ problem.

## Further Reading

- OWASP Top 10 — A01 Broken Access Control and A07 Identification and Authentication Failures; OWASP API Security Top 10 — API1 (BOLA/IDOR) and API5 (broken function-level authorization).
- RFC 6819 — OAuth 2.0 Threat Model and Security Considerations; the OAuth 2.0 Security Best Current Practice.
- RFC 8725 — JWT Best Current Practices (algorithm confusion, `alg: none`, mandatory claim validation).
- RFC 9449 (DPoP) and RFC 8705 (mTLS-bound access Tokens) — turning bearer Tokens into proof-of-possession artifacts.
- Norm Hardy, *The Confused Deputy* (1988) — the original statement of the problem.
