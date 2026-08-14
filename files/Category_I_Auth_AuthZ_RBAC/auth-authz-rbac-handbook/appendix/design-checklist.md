# Design Checklist

The list to work through before and during the design of any authentication, authorization, RBAC, or privilege system, ordered so that each answer constrains the next.

This is the operational form of the seven-question decision framework in [Part I, Chapter 9](../part-1-foundations/09-glossary-and-decision-framework/README.md). That chapter explains *why* each question matters and which defect follows from skipping it; this list is what to actually tick off in a design review. It is a "did I consider X" reference, not new teaching — every item links to the chapter that develops it.

**Reference labels:** `I.7` = Part I, Chapter 7. `IV.9` = Part IV, Chapter 9. `VI.5` = Part VI, Case Study 5. And so on.

Sections mirror the book's parts. **Section 0** decides how many times the rest of the list must be run.

---

## Section 0 — Which relationship, and how many passes?

The single highest-signal question in the entire list, and the one most often skipped. A design that answers "our auth" once has silently picked UI-to-service. → [I.7](../part-1-foundations/07-trust-boundaries/README.md)

- [ ] Every **trust boundary crossing** in the system is enumerated — not every Credential. Crossings are few (typically 4–8); Credentials cluster onto them. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md)
- [ ] Each crossing is labelled with one of the **three trust relationships**: UI-to-service, service-to-service (internal), service-to-external-service. → [I.7](../part-1-foundations/07-trust-boundaries/README.md)
- [ ] Sections 1–7 below are run **once per crossing**, not once per system. A single answer covering all three relationships is the defect this book opens with. → [I.7](../part-1-foundations/07-trust-boundaries/README.md)
- [ ] The **inbound** direction of each external relationship is enumerated too — webhooks, callbacks, partner pushes. Teams design the outbound half and forget the inbound half, which is an unauthenticated write path from the internet. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] Non-HTTP hops are on the list: queue producers and consumers, scheduled jobs, batch runners, streaming connections, database access. These are the paths where propagation and enforcement quietly stop. → [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md), [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
- [ ] Where the boundary is drawn is **explicit in every architecture diagram** — public internet, edge/DMZ, internal network, third-party infrastructure. A diagram that does not mark them has omitted the design. → [BOOK_STYLE_GUIDE §7](../BOOK_STYLE_GUIDE.md)

---

## Section 1 — Identity and Credential design

**Artifact:** per crossing, a named Identity, a named Credential, and the verifier set.

- [ ] The **Identity** is named as a persistent referent — a person, a workload, a device, an organization — separately from any runtime Principal. → [I.2](../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [II.2](../part-2-domain-model/02-principal/README.md)
- [ ] **One Identity per workload, per device, per environment.** No credential shared across a fleet, an environment pair, or a set of services — sharing makes revocation and per-subject authorization *impossible*, not merely inconvenient. → [VI.11](../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] The **verifier set** is stated for each Credential: only the issuer, anyone with a shared secret (who can therefore forge), or anyone with a public key (who cannot). This decides whether verification can be distributed to every hop. → [I.3](../part-1-foundations/03-authentication-models/README.md), [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md)
- [ ] **What the verifier stores** is decided deliberately — a slow password hash for low-entropy secrets, a fast keyed digest with a KMS-held pepper for high-entropy API keys, a public key for asymmetric Credentials. → [II.3](../part-2-domain-model/03-credential/README.md), [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] Each Identity may hold **several independently revocable Credentials** (password, passkey, recovery code, API key), and revoking one does not revoke the others. → [II.3](../part-2-domain-model/03-credential/README.md)
- [ ] For human Identities: which **factors**, and whether any of them is phishing-resistant. TOTP and SMS are real second factors and are relay-able; an origin-bound hardware key is not. → [I.3](../part-1-foundations/03-authentication-models/README.md)
- [ ] **Account recovery** is designed, because it is the weakest link and the de-facto root of trust. A password reset that bypasses MFA has set the system's real assurance level. → [VI.10](../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md)
- [ ] For workloads: the **bootstrap problem** has an answer that is not "a secret in an environment variable" — platform attestation issuing a short-lived workload identity. → [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md)
- [ ] Where a long-lived static Credential is unavoidable, the **compensations are all present**: secret manager with runtime issuance, narrowest scope, one key per integration and environment, source restriction, two simultaneously-active keys, and a registered key prefix so scanners can report leaks. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md), [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] **Federation was considered before rotation.** Federating removes the rotation problem; rotating relocates it. → [VI.7](../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md)
- [ ] Credential **rotation is modelled as a lifecycle state**, with an overlap window, not as a maintenance task on a calendar. Compromise is a *different* transition from rotation, with a different overlap policy (none). → [II.3](../part-2-domain-model/03-credential/README.md)
- [ ] **Network position is nowhere in the Credential list.** A perimeter is defense in depth and never an authentication mechanism. → [I.7](../part-1-foundations/07-trust-boundaries/README.md), [IV.3](../part-4-distributed-systems/03-zero-trust-architecture/README.md)

---

## Section 2 — Session and Token architecture

**Artifact:** per crossing, Session or Token (or both), a carrier, a lifetime, and a revocation latency as a *number*.

- [ ] **Session or Token** is a decision with a stated reason, not a default. State + lookup buys immediate revocation and fresh claims; a signed artifact buys lookup-free verification and portability while freezing claims. → [I.6](../part-1-foundations/06-sessions-vs-tokens/README.md), [III.8](../part-3-architecture/08-session-vs-token-architecture/README.md)
- [ ] **Revocation latency is written as a number** and justified against blast radius — not described as "immediate" or "stateless." → [I.6](../part-1-foundations/06-sessions-vs-tokens/README.md), [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] The **carrier** is chosen per client type: `HttpOnly`/`Secure`/`SameSite` cookie for browsers, platform keystore for native apps, BFF-held Tokens for SPAs. No Token in `localStorage` without an explicit written acceptance of XSS exfiltration. → [III.2](../part-3-architecture/02-ui-to-service-auth-architecture/README.md)
- [ ] Every **Session field earns its place**: subject, created-at, last-seen, sliding *and* absolute expiry, authentication strength, elevation state, device binding. → [II.7](../part-2-domain-model/07-session/README.md)
- [ ] Both **clocks exist** — sliding expiration bounds idle exposure, absolute expiration bounds how long one Authentication keeps producing authority. Neither alone is sufficient. → [II.7](../part-2-domain-model/07-session/README.md)
- [ ] The **session identifier rotates at every privilege change** — login, step-up, impersonation start and end — which is the session-fixation defense. → [II.7](../part-2-domain-model/07-session/README.md), [VI.1](../part-6-case-studies/01-web-app-login-and-session/README.md)
- [ ] Device fingerprint and IP are used as **signals, not controls** — they produce risk adjustments and alerts, never a hard gate that breaks mobile roaming. → [II.7](../part-2-domain-model/07-session/README.md)
- [ ] Token **kinds are distinguished and not interchanged**: ID Token (proof of Authentication, for the client), Access Token (for the resource server), Refresh Token (for the Authorization Server only). Presenting an ID Token to an API is the routine misuse. → [II.8](../part-2-domain-model/08-token/README.md), [III.7](../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)
- [ ] Every Token is **audience-scoped** to exactly the verifier that should accept it. → [II.8](../part-2-domain-model/08-token/README.md), [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md)
- [ ] **Refresh Tokens are server-tracked and rotated on every use, with reuse detection revoking the family.** This is what a "stateless" architecture actually keeps state for, and saying so is the honest framing. → [I.6](../part-1-foundations/06-sessions-vs-tokens/README.md), [VI.2](../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)
- [ ] The **hybrid** was considered: stateless short-lived Access Token plus a server-tracked refresh family. It is the default answer for most UI-to-service systems. → [III.8](../part-3-architecture/08-session-vs-token-architecture/README.md)
- [ ] **Token size** is checked against header limits, especially where roles or permissions were put in claims. A Token is not a permission cache. → [II.8](../part-2-domain-model/08-token/README.md)
- [ ] **Logout is designed per client type and per artifact**, and what logout cannot do is stated — an already-issued Access Token survives unless a denylist or privilege-version check exists. → [I.6](../part-1-foundations/06-sessions-vs-tokens/README.md), [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] For federated systems: **two sessions with two clocks** (IdP and SP) are acknowledged, and the SP's session lifetime is treated as a security parameter because SLO is unreliable. → [III.6](../part-3-architecture/06-sso-and-federation/README.md), [VI.8](../part-6-case-studies/08-sso-portal-for-enterprise/README.md)

---

## Section 3 — Principal construction

**Artifact:** one `Principal` shape, built from every Authentication mechanism, consumed by every decision.

- [ ] Authentication **produces a Principal and authorizes nothing.** The two moments are separately named in the design even when one middleware performs both. → [I.2](../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md), [III.1](../part-3-architecture/01-layered-authn-authz-architecture/README.md)
- [ ] There is **one Principal shape**, produced identically by every mechanism (password, passkey, federated assertion, mTLS peer, API key, internal Token). Not a raw claims map passed by convention. → [II.2](../part-2-domain-model/02-principal/README.md), [V.3](../part-5-design-patterns/03-strategy-pattern-for-authn-providers/README.md)
- [ ] The Principal carries: subject, **tenant**, roles/permissions or a resolution handle, Scopes, `amr`/`acr` (strength and recency), elevation state, and `act` where someone else is driving. → [II.2](../part-2-domain-model/02-principal/README.md)
- [ ] The Principal carries **nothing secret** — no raw Credential, no refresh Token, no password hash. → [II.2](../part-2-domain-model/02-principal/README.md)
- [ ] The **three kinds of Principal** are distinguished where they behave differently: human, service account, and delegated human (a workload acting for a person). → [II.2](../part-2-domain-model/02-principal/README.md)
- [ ] **Two fields, never one**, for anything acting on behalf of another: `sub` (whose authority) and `act` (who is driving). Absence of `act` means "nobody is impersonating," not "they are the same." → [V.6](../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md)
- [ ] External IdP claims are **normalized by an adapter that asserts nothing new**, and identity linking is on `(issuer, subject)`, never on email. → [V.7](../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md), [VI.8](../part-6-case-studies/08-sso-portal-for-enterprise/README.md)
- [ ] **Group claims are input to a mapping the SP owns** — never Role names consumed directly from a directory the organization does not govern. → [VI.8](../part-6-case-studies/08-sso-portal-for-enterprise/README.md)
- [ ] Where in the request lifecycle the Principal is **built once** is named, and nothing downstream reconstructs it from headers. → [III.1](../part-3-architecture/01-layered-authn-authz-architecture/README.md)

---

## Section 4 — Authorization model choice

**Artifact:** a Policy model, a Permission vocabulary, a Role catalog, and a named resource-level check.

- [ ] The model is chosen deliberately: **RBAC spine by default**, ABAC conditions where decisions depend on resource or environment values, ReBAC where access follows relationships, ACL where sharing is per-resource and user-driven. → [I.4](../part-1-foundations/04-authorization-models/README.md)
- [ ] The **resource-level ownership/tenancy check is named**, and it runs *after* the resource loads. A design whose authorization stops at Role membership is IDOR-vulnerable by construction. → [I.4](../part-1-foundations/04-authorization-models/README.md), [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
- [ ] **Permission naming has one enforced order** (`resource:action` or `action:resource`, not both) and the vocabulary is treated as an API — because it appears in Tokens, Policies, logs, and third-party integrations. → [II.5](../part-2-domain-model/05-permission/README.md)
- [ ] Permissions are **atomic (action, resource-type) pairs**, not endpoints and not UI elements. One endpoint may require several. → [II.5](../part-2-domain-model/05-permission/README.md)
- [ ] **Wildcard semantics are defined**, including whether a wildcard can match a privilege-minting Permission (it must not). → [II.5](../part-2-domain-model/05-permission/README.md), [V.1](../part-5-design-patterns/01-rbac-engine-pattern/README.md)
- [ ] Roles are **composed only of Permissions**, never of other Roles-as-Permissions; hierarchy, where used, has an **effective-permission view** so inherited privilege is visible. → [II.4](../part-2-domain-model/04-role/README.md)
- [ ] **Assignment scope lives on the Grant, not in the Role name.** This is what prevents role explosion (`invoice_admin_emea`, `invoice_admin_apac`). → [II.4](../part-2-domain-model/04-role/README.md)
- [ ] For multi-tenant systems: **Role templates versus tenant-custom Roles** is decided, with an upgrade story for templates. → [II.4](../part-2-domain-model/04-role/README.md), [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
- [ ] Policy combining is explicit: **deny by default, explicit deny wins**, and **four outcomes** are representable — Permit, Deny, Indeterminate, NotApplicable. → [II.6](../part-2-domain-model/06-policy/README.md)
- [ ] **Indeterminate is not collapsed into Deny** at the decision layer, so a caller can degrade deliberately instead of guessing. Three-valued logic where Specifications are composed. → [II.6](../part-2-domain-model/06-policy/README.md), [V.8](../part-5-design-patterns/08-specification-pattern-for-policy-rules/README.md)
- [ ] Every decision returns a **reason code**, not a boolean. → [II.6](../part-2-domain-model/06-policy/README.md)
- [ ] **Policy is treated as software**: versioned, reviewed, tested, shadow-evaluated against live traffic, activated atomically, and rollback-able. → [II.6](../part-2-domain-model/06-policy/README.md), [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)
- [ ] The **PDP's boundary is stated**: what it decides and what it must not own (business rules, data filtering it cannot express, side effects). → [V.2](../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)
- [ ] Every **PIP lookup has a staleness budget and an Indeterminate path**, because each one turns expressiveness into a runtime dependency. → [V.2](../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)
- [ ] **Obligations** were considered where a decision must shape a response (field masking, mandatory logging, second-approval requirements) rather than only gate it. → [V.2](../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)

---

## Section 5 — Enforcement placement

**Artifact:** a named Enforcement Point per check, and a proof that no second path bypasses it.

- [ ] Each check is placed at a **named depth**: gateway/sidecar, middleware/interceptor, or business logic — chosen by what that depth can *see*. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
- [ ] The **three depths are not treated as redundant.** Only business logic sees the loaded resource; only the gateway refuses traffic before capacity is consumed. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
- [ ] **Deny-by-default routing** at the gateway: an unknown route is refused, not forwarded. This is the gateway's highest-value property. → [III.5](../part-3-architecture/05-api-gateway-and-bff-patterns/README.md)
- [ ] The gateway **strips all inbound identity headers** before anything downstream reads them. → [III.5](../part-3-architecture/05-api-gateway-and-bff-patterns/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **Bypass paths are enumerated and closed**: direct pod addressing, legacy load balancers, debug routes, queue consumers, scheduled jobs, internal method calls that skip the interceptor, SSRF hops. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [V.9](../part-5-design-patterns/09-proxy-pattern-for-gateways/README.md)
- [ ] Middleware is a **chain of single-reason links**, each with one typed rejection, ordered cheapest and most-stable first, composed per route. → [V.4](../part-5-design-patterns/04-chain-of-responsibility-for-middleware/README.md)
- [ ] Declarative permission checks (annotations, decorators) are **a build artifact that can be listed**, so "which endpoints have no declared requirement" is answerable mechanically rather than by review. → [V.5](../part-5-design-patterns/05-decorator-for-permission-checks/README.md)
- [ ] The **self-invocation bypass** is understood: an interceptor-based check does not fire on an internal method call, which dictates where the second check lives. → [V.5](../part-5-design-patterns/05-decorator-for-permission-checks/README.md)
- [ ] **Response shaping** is treated as a fourth enforcement site — field-level masking and filtered collections are authorization, not presentation. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
- [ ] Enforcement exists on **paths that skip HTTP entirely**: consumers, jobs, admin scripts, direct database access. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
- [ ] The PEP **applies and never decides**, including carrying out returned Obligations. → [V.2](../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)

---

## Section 6 — Multi-tenancy

**Artifact:** one authoritative source for "which tenant," and a structural enforcement point for it.

Skip only if the system genuinely has one tenant *and* will not acquire a second. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md)

- [ ] The acting tenant comes from the **verified Principal** — never a header, never a subdomain alone, never a request body field. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
- [ ] The tenant is **propagated across every internal hop** in a form the receiver can verify independently. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md)
- [ ] Enforcement is **structural, not per-call-site** — a data-access layer or row-level security that fails closed when no tenant context is set. Review does not scale to the nineteenth query. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] The **pooled-connection bug** is addressed: a per-tenant session variable is set and cleared within the request, on a connection that is not reused mid-request. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
- [ ] **Every shared surface is audited as a tenant boundary**: caches (key includes tenant), queues, search indexes, object storage prefixes, logs, metrics labels, exports, and generated file names. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md)
- [ ] The **cross-tenant Principal is explicit** — support, platform, billing — with per-tenant authorization, a reason, a time bound, and an Audit record naming both identities. Never a null tenant that disables the predicate. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
- [ ] The isolation model (pooled / bridge / silo) is understood as changing **blast radius, not the requirement** — the authorization check exists in all three. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md)
- [ ] **Tenant suspension** is designed as a fast-path subtractive change with a tenant-level version counter, because it affects every user in that tenant at once. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] Tenant-mismatch responses return **404 rather than 403**, because 403 confirms existence. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md), [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)

---

## Section 7 — Distributed concerns

**Artifact:** a propagation strategy, a key inventory, a revocation mechanism, a cache topology, and a stated failure behaviour.

- [ ] The **propagation strategy** is chosen per hop from three: pass-through (one audience only), token exchange (audience-scoped, RFC 8693), header-based identity forwarding (only where independently verifiable). → [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md)
- [ ] The **end-user Principal survives to the point of decision**, so the last hop authorizes the person rather than the intermediary. Otherwise the design contains a confused deputy. → [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md), [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md)
- [ ] Propagation across **asynchronous hops** has an answer that is not "forward the Token" — a Token outlives neither a queue's retention nor a retry window. → [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md), [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md)
- [ ] Internal calls carry **two layers**: mTLS answering "which workload," and a signed audience-scoped Token answering "on whose behalf." Neither substitutes for the other. → [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md), [IV.2](../part-4-distributed-systems/02-mtls-and-service-identity/README.md)
- [ ] Certificate **lifetime is the revocation mechanism** for workload identity, deliberately, instead of CRL/OCSP on the connection path. → [IV.2](../part-4-distributed-systems/02-mtls-and-service-identity/README.md)
- [ ] **Trust bundle distribution precedes issuer change** in any CA rotation, and CA rotation is a separate, staged procedure from leaf rotation. → [IV.2](../part-4-distributed-systems/02-mtls-and-service-identity/README.md)
- [ ] A **key inventory ranked by blast radius** exists, and the top entries (issuer signing key, mesh CA) have KMS/HSM custody and per-audience separation. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] Rotation is an **overlap via JWKS and `kid`**, and *routine* rotation is the rehearsal that makes emergency rotation work. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] A **revocation mechanism is chosen** from the four — short expiry, `jti` denylist, privilege version, revocation broadcast — with the cost of each stated, including what happens when its store is unreachable. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] The revocation fan-out is modelled with **acknowledgments**, and outstanding-acknowledgment count is the number of verifiers currently honouring stale privilege. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **Long-lived connections** (streams, websockets, gRPC channels) are on the revocation list, because they converge *never* unless explicitly closed. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] The **cache topology** is drawn: mandatory process-local L1, optional per-region L2 for stampede absorption, and the fact that two tiers compose their staleness. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Resource-level decisions are not cached** — only per-request memoization. A cached permit for one resource reused for another is IDOR with a hit-rate metric. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Clock skew has an explicit leeway** (30–60 s) and is measured from `iat` rather than assumed. Durations use a monotonic clock, deadlines the wall clock. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
- [ ] **Failure behaviour is fail-closed with a designed degraded mode**, per endpoint class, with `dependency_unavailable` as its own reason code and metric. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] The **IdP-outage scenario** has a designed answer, because it is the incident that locks an entire organization out. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] **Latency budget** for the authorization hot path is stated with a P99, and the decision path reads memory rather than the network. → [III.10](../part-3-architecture/10-scaling-authn-authz-services/README.md)
- [ ] **Centralized PDP versus embedded evaluation** is decided on the latency and correlated-failure argument, not on organizational preference. → [VII.4](../part-7-interview-guide/04-optimization-and-tradeoffs/README.md), [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)

---

## Section 8 — Privilege, delegation, and elevation

**Artifact:** a blast-radius sentence per Credential, a set of separately-governed Permissions, and an elevation path.

- [ ] **One sentence of blast radius per Credential**: which resources, which actions, for how long, detectable how, bounded by which specific decision. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md), [I.5](../part-1-foundations/05-privilege-and-least-privilege/README.md)
- [ ] **Privilege-minting Permissions are enumerated** — `role:assign`, `secret:read`, `apikey:create`, Policy authorship, impersonation, deploy rights — and separately governed from operational Roles. → [I.5](../part-1-foundations/05-privilege-and-least-privilege/README.md), [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] **Self-escalation is structurally impossible**: no Principal may edit its own Grants, the requester of an elevation is never its approver. → [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] Sensitive Grants are **time-bounded by default**, with `expires_at` evaluated at decision time so no cleanup job is load-bearing. → [II.10](../part-2-domain-model/10-grant-and-delegation/README.md), [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] **JIT elevation** exists for high-value privilege, with an approver, a reason, a step-up requirement, and automatic expiry — instead of standing Roles. → [I.5](../part-1-foundations/05-privilege-and-least-privilege/README.md)
- [ ] **Break-glass** is a designed control, not a nicknamed backdoor: independent credential path, split custody, alarm on use, time-boxed revocation, rehearsal schedule. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] **Step-up is single-use and transaction-bound**, valid for minutes, consumed atomically at execution — not a session-wide upgrade. And the *preparatory* action (adding a payee) requires the same tier as the action it enables. → [VI.10](../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md)
- [ ] **Delegated authority is an intersection**, computed at issuance, never assumed. Four narrowings for a user-delegated Token: client registration, consent, the user's own Privilege, the request. → [II.9](../part-2-domain-model/09-scope-and-claim/README.md), [II.10](../part-2-domain-model/10-grant-and-delegation/README.md)
- [ ] **Transitive delegation** is either forbidden or bounded with a depth limit and a recorded chain. → [II.10](../part-2-domain-model/10-grant-and-delegation/README.md)
- [ ] **Impersonation rules** are all present: its own Grant, its own approval, a time bound, both identities in every Token and Audit record, a visible indicator, and a narrower privilege set than the operator's own. → [V.6](../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md), [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] Scopes are **narrower than the Principal's Privilege by construction**, and third-party Tokens never carry account-wide authority by default. → [II.9](../part-2-domain-model/09-scope-and-claim/README.md), [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] **Privilege creep has a mechanism against it** that is not periodic review alone — expiring Grants plus usage-based pruning from Audit data. → [I.5](../part-1-foundations/05-privilege-and-least-privilege/README.md)
- [ ] An **effective-privilege view and a blast-radius preview** exist on the administration surface, so a Grant is a reviewed decision rather than a name picked from a dropdown. → [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] The **PAP is the most privileged surface** and is protected accordingly: stricter Authentication than anything it manages, its own Audit stream, separation of duties. → [V.2](../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)

---

## Section 9 — Audit

**Artifact:** five event families, two write paths, a retention policy, and a four-question test that passes.

- [ ] Audit answers **"who did what, under what authority, when"** — including the deciding rule, the Policy version, and the Grant id. A record that cannot answer all four is not Audit. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] All **five event families** are covered: authentication events, authorization decisions, privilege changes, credential lifecycle, administrative data access. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] **Two write paths with different guarantees**: privilege changes commit *in the same transaction* as the change; decisions are buffered durably and tiered rather than sampled. → [II.11](../part-2-domain-model/11-audit-log/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **Denies and permits are both recorded**, for different reasons — denies are the security signal, permits are the compliance and pruning record. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] **Tamper-evidence is ranked correctly**: separate write authority first, then hash chaining, then WORM. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] Audit is **decoupled from the decision path** — Observers subscribe to a decision event, and no Observer can veto, block, or slow a decision. → [V.10](../part-5-design-patterns/10-observer-pattern-for-audit-events/README.md)
- [ ] **PII is referenced rather than embedded**, with retention per event family, so Audit does not become the largest uncontrolled personal-data store. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] The **four incident-response questions** are answerable from the recorded fields: what did this Principal reach, who granted this privilege, which requests used this Credential, and what changed just before the anomaly. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] Outbound external calls record the **originating end-user Principal** alongside the provider's identifiers, so an external action stays attributable to a person. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)

---

## Section 10 — Review sweep

Run once at the end, against the whole design.

- [ ] Every one of the **seven framework questions** has a written answer per boundary crossing, with no blanks. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md)
- [ ] The design is checked against the **twelve common mistakes** and their five families. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] The **nine tradeoff axes** each have a chosen position and a stated reason. → [VII.4](../part-7-interview-guide/04-optimization-and-tradeoffs/README.md)
- [ ] Every **diagram marks its trust boundaries** and every arrow says what is actually transmitted. → [BOOK_STYLE_GUIDE §7](../BOOK_STYLE_GUIDE.md)
- [ ] Terminology is used precisely, especially the six pairs: Identity/Principal, Credential/Token, AuthN/AuthZ, Role/Permission, Scope/Permission, Grant/Role. → [Glossary](glossary.md)
- [ ] The three companion checklists have been run: [Security](security-checklist.md), [API](api-checklist.md), [Consistency](consistency-checklist.md).
- [ ] Point decisions were made with the trees rather than by habit: [Decision Trees](decision-trees.md).
