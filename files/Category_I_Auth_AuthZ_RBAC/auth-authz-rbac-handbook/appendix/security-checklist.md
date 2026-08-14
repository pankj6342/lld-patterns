# Security Checklist

The security-specific review list: credential storage, token validation, revocation readiness, signature verification, secrets and key custody, audit completeness, and a blast-radius review per credential type.

This is the adversarial pass over a design that [Design Checklist](design-checklist.md) has already made structurally sound. Where that list asks "did I consider this," this one asks "what does an attacker get, and which check is actually missing." The two chapters it draws on most are [Part I, Chapter 8 — Threat Model](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), which maps attack families onto each link of the causal chain, and [Part VII, Chapter 2 — Common Mistakes](../part-7-interview-guide/02-common-mistakes/README.md), which names the twelve decisions that produce them.

**Reference labels:** `I.8` = Part I, Chapter 8. `IV.4` = Part IV, Chapter 4. `VI.9` = Part VI, Case Study 9. And so on.

Sections follow the causal chain, because the threat model does: an attack is always against one link. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)

---

## Section 1 — Credential storage and handling

- [ ] **Passwords stored with a memory-hard hash** (Argon2id, scrypt, or bcrypt), per-row salt, tuned cost, and a documented upgrade path when cost parameters change. → [II.3](../part-2-domain-model/03-credential/README.md), [I.3](../part-1-foundations/03-authentication-models/README.md)
- [ ] **API keys stored as a fast keyed digest** — HMAC-SHA256 with a KMS-held pepper — *not* with a password hash. The input is 128 bits of CSPRNG output, so offline brute force is not the threat, and a slow hash costs 50–100 ms on every API call. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] **No Credential is ever stored in a form the verifier could replay elsewhere.** What the verifier stores is the axis that decides everything. → [II.3](../part-2-domain-model/03-credential/README.md)
- [ ] **Constant-time comparison** for every secret comparison — digests, HMAC signatures, single-use codes. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **Login and credential-verification responses do not distinguish "no such account" from "wrong password"**, and the timing does not either. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
- [ ] **Rate limiting on credential verification** is keyed per identifier *and* per source, so both credential stuffing and password spraying are covered. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
- [ ] **Breach-password screening** at set time, in preference to complexity rules that push users toward predictable transformations. → [I.3](../part-1-foundations/03-authentication-models/README.md)
- [ ] **At least one phishing-resistant factor is available** for privileged Principals — origin-bound WebAuthn — and the design does not treat TOTP and hardware keys as equivalent. → [I.3](../part-1-foundations/03-authentication-models/README.md), [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] **Account recovery cannot bypass the assurance level** the account otherwise requires. Recovery is the weakest link and therefore sets the real tier. → [VI.10](../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md)
- [ ] **Device private keys are generated on-device and never leave** — secure element or platform keystore. A key that can be exported is a key that will be copied. → [VI.11](../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md)
- [ ] **No shared Credential across a fleet, an environment pair, or a set of workloads.** Sharing does not merely widen blast radius: it makes revocation and per-subject authorization impossible. → [VI.11](../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **Credential lifecycle events are audited** — created, rotated, compromised, revoked — as one of the five event families. → [II.11](../part-2-domain-model/11-audit-log/README.md)

---

## Section 2 — Token signing and validation

This is the section naive implementations skip, item by item. Every check below is **Authentication**; after all of them pass, the Principal has been authorized for nothing. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

| # | Check | Skipping it means | Chapter |
|---|---|---|---|
| 1 | **Algorithm is pinned** by the verifier per issuer, not read from the Token's `alg` header | `alg: none` accepted, or an RSA public key used as an HMAC secret — algorithm confusion | [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) |
| 2 | **Key selected by `kid` from a pinned JWKS**, never from a URL inside the Token | An attacker supplies both the key and the signature | [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md) |
| 3 | **`iss` matches an expected issuer** exactly | Any issuer the verifier happens to trust can mint any Principal | [II.8](../part-2-domain-model/08-token/README.md) |
| 4 | **`aud` matches this verifier** exactly | A Token minted for one service becomes authority at another — the most-skipped check in the list | [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md) |
| 5 | **`exp` checked**, with a bounded negative leeway | Indefinite Token validity | [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md) |
| 6 | **`nbf` checked**, with the same leeway | The claim that skew breaks first — fresh Tokens rejected, looking like an outage | [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md) |
| 7 | **`iat` sanity-checked** and used to measure skew | The free skew telemetry is discarded | [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md) |
| 8 | **Revocation state consulted** where the design promised it — `jti` denylist, or privilege-version comparison | The revocation latency in the design document is fiction | [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md) |
| 9 | **Token kind checked** — an ID Token is refused at an API, a Refresh Token is refused anywhere but the AS | The routine misuse: proof of Authentication accepted as API authority | [III.7](../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md) |
| 10 | **`nonce` verified** for ID Tokens, **`state`** for the authorization request | Replay of an assertion, and CSRF on the login flow itself | [III.7](../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md) |
| 11 | **Scopes enforced at the endpoint**, not merely present on the Token | A Scope is documentation until something checks it | [II.9](../part-2-domain-model/09-scope-and-claim/README.md) |
| 12 | **Claim size and shape validated** before use — no unbounded arrays consumed into a permission set | Claim-driven memory and parsing amplification | [II.8](../part-2-domain-model/08-token/README.md) |

Additional Token-layer items:

- [ ] **Validation is one library, one code path, used by every service.** A second hand-rolled verifier is where check 4 goes missing. → [V.3](../part-5-design-patterns/03-strategy-pattern-for-authn-providers/README.md)
- [ ] **Failures are typed and distinguishable in logs** (`token_expired`, `audience_mismatch`, `signature_invalid`, `unknown_kid`) so a skew incident is not indistinguishable from an attack. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
- [ ] **A 401 says re-authenticate and a 403 says the authenticated Principal is not permitted** — and neither leaks *which* internal check failed. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [API Checklist](api-checklist.md)
- [ ] **Sender-constrained Tokens were considered** (mTLS-bound or DPoP) for anything whose theft would be high-value. Bearer semantics are a decision, not a default. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md)
- [ ] **SAML validation is delegated to a hardened library** and checks issuer, the signed element actually consumed, `InResponseTo`, `NotOnOrAfter`, and audience restriction. XML signature wrapping is not defended by hand-written code. → [VI.8](../part-6-case-studies/08-sso-portal-for-enterprise/README.md)
- [ ] **Nothing downstream re-derives identity from an unsigned header.** `X-User-Id` is not a Credential at any layer, and the gateway strips inbound copies. → [I.7](../part-1-foundations/07-trust-boundaries/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

---

## Section 3 — Session security

- [ ] Cookies are **`HttpOnly`, `Secure`, and `SameSite`** — the first makes XSS a session-*use* problem rather than a session-*theft* problem. → [III.2](../part-3-architecture/02-ui-to-service-auth-architecture/README.md)
- [ ] **CSRF is defended structurally**: `SameSite` plus an anti-CSRF token for cookie-authenticated state-changing requests. → [III.2](../part-3-architecture/02-ui-to-service-auth-architecture/README.md), [VI.1](../part-6-case-studies/01-web-app-login-and-session/README.md)
- [ ] **The session identifier rotates at login, at step-up, and at impersonation start and end** — session fixation defense. → [II.7](../part-2-domain-model/07-session/README.md)
- [ ] **Session identifiers come from a CSPRNG** with adequate length, and are never derived from user data or a sequence. → [II.7](../part-2-domain-model/07-session/README.md)
- [ ] Both **sliding and absolute expiry** are set, so no Authentication event produces authority indefinitely. → [II.7](../part-2-domain-model/07-session/README.md)
- [ ] **Concurrent-session policy is decided**: enumerable, individually revocable, with a per-Identity cap where the domain requires it. → [II.7](../part-2-domain-model/07-session/README.md)
- [ ] **"Remember me" is a second Credential with its own lifecycle**, not a longer Session — and using it produces a lower-assurance Principal that cannot perform high-value actions without step-up. → [VI.1](../part-6-case-studies/01-web-app-login-and-session/README.md)
- [ ] **Tokens are not in `localStorage`** unless XSS exfiltration has been explicitly accepted in writing. The BFF exists to avoid this. → [III.2](../part-3-architecture/02-ui-to-service-auth-architecture/README.md), [III.5](../part-3-architecture/05-api-gateway-and-bff-patterns/README.md)
- [ ] **Native clients keep Tokens in the platform keystore**, and biometric unlock gates *local* Token use while asserting nothing to the server. → [VI.2](../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)

---

## Section 4 — Revocation readiness

The test is not "can we revoke" but "how long until every verifier stops honouring it, and how do we know." → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)

- [ ] **Every artifact that must be retracted is enumerated**: Session rows, Access Tokens, Refresh Token families, consent Grants, API keys, certificates, cached Grant sets, and open long-lived connections. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] The **revocation mechanism is chosen with its cost stated**, from short expiry, `jti` denylist, privilege version, or broadcast — and the denylist's unreachable-store behaviour is answered explicitly. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] Privileged Principals carry a **privilege-version check per request**, because it is a *pull* and therefore cannot be lost — which is what makes convergence in one request possible. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Routine revocations run through the fast path** so it is exercised continuously rather than annually. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Long-lived connections are explicitly closed** on revocation; otherwise they converge never. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **Service-account revocation has a plan**, acknowledging it is harder than human revocation: no interactive session to kill, and often a running workload that will retry. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **Offboarding revokes everywhere** — IdP, every SP session, refresh families, API keys, personal access tokens, and standing Grants — and the SP session lifetime is known to dominate in a federation. → [VI.8](../part-6-case-studies/08-sso-portal-for-enterprise/README.md)
- [ ] **Quarantine exists as a state between active and revoked**, so a suspected leak becomes an investigation rather than an availability decision. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md), [VI.11](../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md)
- [ ] The **revocation bound is measured by a synthetic probe**, not asserted. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

---

## Section 5 — Webhook and signature verification

The inbound half of the external relationship — an unauthenticated write path from the public internet until proven otherwise. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)

- [ ] **The signature is verified over the raw request bytes**, before any parsing. Re-serializing a parsed body changes the bytes and the signature will not match — or worse, a lenient implementation will make it match something else. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **A timestamp is inside the signed material** and is checked against a narrow window, so a captured request is not replayable indefinitely. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **Comparison is constant-time, against all currently active keys**, which is what makes secret rotation something other than an outage. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **A single-use event id provides replay protection** beyond the timestamp window. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **Verification order is fixed and enforced**: signature → timestamp → replay → Principal construction → Authorization Decision → business processing. Any reordering does work on unauthenticated input. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **A verified webhook is treated as a notification, not an authoritative fact.** Money moves on an authoritative read back to the provider, because the provider is outside the compromise domain. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **The webhook produces a narrow Principal** and passes through an Authorization Decision like any other request — not a bypass into business logic. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **Unsigned inbound callbacks are refused**, and "the URL is unguessable" is recorded as not being an authentication mechanism. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

---

## Section 6 — Outbound calls and egress

- [ ] **Nothing internal crosses outward**: no internal Token, no session cookie, no internal Principal identifiers, no internal error detail. The Credential presented to a third party identifies the *organization*. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **An egress allowlist restricts which hosts a workload may reach at all**, which is the only control that bounds where a leaked outbound Credential can be sent and the practical SSRF containment. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [V.9](../part-5-design-patterns/09-proxy-pattern-for-gateways/README.md)
- [ ] **Only one service identity is permitted to make each external call**, so the credential's usable location is bounded. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md)
- [ ] **The external Credential is fetched at runtime from a secret manager**, never baked into an image, a config file, or Terraform state. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **The narrowest available Scope is requested**, and the fact that the external party's authorization model is opaque and non-negotiable is acknowledged in the blast-radius sentence. → [I.7](../part-1-foundations/07-trust-boundaries/README.md), [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **Outbound calls are recorded with the originating end-user Principal** plus the provider's identifiers, so the external action stays attributable to a person. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **Idempotency keys accompany money-moving outbound calls**, so a retry after an ambiguous failure is not a second charge. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)

---

## Section 7 — Secrets management and key rotation

- [ ] A **key inventory exists, ranked by blast radius.** The issuer signing key and the mesh CA are at the top: one mints any Principal, the other mints any workload identity. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **Private keys live in a KMS or HSM** for anything high in that ranking, so no process ever holds key material — only signing operations. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **Keys are separated per audience and per purpose**, so compromise of one does not mint Tokens for every service. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **Rotation is an overlap, not a cutover**: publish the new public key to JWKS, wait for verifier refresh, then start signing with the new `kid`. Forward-looking by default. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **Emergency rotation is a different procedure from routine rotation** — no overlap, immediate invalidation, and the consequences are known in advance rather than discovered. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **Routine rotation actually runs on a schedule**, because it is the rehearsal that makes emergency rotation work. An unrehearsed procedure fails the day it is needed. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **Symmetric secrets rotate with a dual-active window** — both accepted, one used for signing — for API keys, webhook secrets, and internal HMAC keys. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md), [II.3](../part-2-domain-model/03-credential/README.md)
- [ ] **CA rotation distributes the new trust bundle before any issuer uses the new CA**, and the ordering error is recognized as a fleet-wide outage. → [IV.2](../part-4-distributed-systems/02-mtls-and-service-identity/README.md)
- [ ] **Root-of-trust rotation is planned for long-lived fleets**, where the root outlives several generations of hardware. → [VI.11](../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md)
- [ ] **JWKS refresh is single-flight and jittered**, and an unknown `kid` triggers at most one refresh rather than one per request. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [III.10](../part-3-architecture/10-scaling-authn-authz-services/README.md)
- [ ] **Key ids appear in logs; key material never does.** Nor does a Token, a raw API key, an Authorization header, or a signature secret. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **Secret-scanning is enabled and the key format is registered** with scanning providers, because that is how most leaks are actually discovered. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)

---

## Section 8 — Authorization-decision integrity

- [ ] **Every endpoint has a declared requirement**, and "which endpoints have none" is answerable mechanically from a build artifact rather than by review. → [V.5](../part-5-design-patterns/05-decorator-for-permission-checks/README.md), [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
- [ ] **The resource-level check exists and runs after the resource loads.** Role-only authorization is IDOR by construction. → [I.4](../part-1-foundations/04-authorization-models/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **List endpoints filter by permission** — the check *is* the query predicate — enforced in a data-access layer that fails closed with no tenant context. → [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md), [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)
- [ ] **No confused deputy**: every intermediary authorizes against the propagated original Principal, never against its own identity. → [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md), [V.6](../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md)
- [ ] **Client-supplied role, tenant, and identity values are never authorization inputs**, and input models are explicitly allowlisted against mass assignment. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **Privilege changes are their own audited operation with their own Policy** — never a field on a profile update. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **Authorization fails closed**, and the design distinguishes failing open (no decision computed) from degrading an input (decision computed against a bounded-stale or explicitly-unknown value, and still enforced). → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] **`dependency_unavailable` has its own reason code and metric**, so a denial flood is distinguishable from a Policy change. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] **Cache keys include tenant and privilege version**, because a cache key is an authorization surface. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Resource-level decisions are not cached** beyond a per-request memo. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Policy changes are shadow-evaluated and staged**, because their blast radius is every holder and faster propagation spreads a mistake faster. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [II.6](../part-2-domain-model/06-policy/README.md)

---

## Section 9 — Privilege boundary and self-escalation

- [ ] **Privilege-minting Permissions are enumerated and separately governed**, because holding one grants persistence that survives disabling the original account. → [I.5](../part-1-foundations/05-privilege-and-least-privilege/README.md), [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] **No Principal can grant itself privilege**, and no requester approves its own elevation. → [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] **No Grant can exceed the grantor's own Privilege.** → [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] **Elevation requires step-up, a reason, an approver, and an `expires_at`.** → [I.5](../part-1-foundations/05-privilege-and-least-privilege/README.md)
- [ ] **Impersonation carries both identities everywhere** and grants a narrower set than the operator's own. → [V.6](../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md)
- [ ] **Break-glass has split custody, an alarm on use, automatic time-boxed revocation, and a rehearsal schedule.** → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] **Wildcards cannot expand to a privilege-minting Permission.** → [II.5](../part-2-domain-model/05-permission/README.md)
- [ ] **The administration surface authenticates more strictly than anything it manages.** → [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)

---

## Section 10 — Audit completeness

- [ ] Every record answers **who, what, under what authority, when** — including the deciding rule, the Policy version, and the Grant id. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] **Privilege changes commit in the same transaction as the change.** A Grant that exists with no record of who created it is an attacker's persistence mechanism. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] **Decisions are durable and tiered, never sampled.** Denies are the security signal, permits the compliance and pruning record. Dropping under load drops exactly during an incident. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **The application cannot edit the Audit Log** — separate write authority ranks above hash chaining, which ranks above WORM. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] **Authentication attempts record the factor and the device**, not just success or failure. → [VI.1](../part-6-case-studies/01-web-app-login-and-session/README.md)
- [ ] **All five event families are present.** → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] **No Observer on the audit path can veto, block, or slow a decision.** → [V.10](../part-5-design-patterns/10-observer-pattern-for-audit-events/README.md)
- [ ] **Retention is set per family, PII is referenced rather than embedded**, and the record still answers the four incident questions after redaction. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] **Clock skew does not corrupt Audit ordering** — records carry the issuer's and the receiver's view where they differ. → [II.11](../part-2-domain-model/11-audit-log/README.md), [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)

---

## Section 11 — Blast-radius review, per credential type

One row per Credential in the design. If a row cannot be filled in, the Credential has not been designed. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md), [I.5](../part-1-foundations/05-privilege-and-least-privilege/README.md)

| Credential | Reaches what | For how long | Detected how | Bounded by which decision | Chapter |
|---|---|---|---|---|---|
| **Session cookie** | One human's standing Privilege in one client | Until revocation (one write) or absolute expiry | Anomalous device/IP, concurrent-session view | `HttpOnly` + `SameSite`, absolute expiry, step-up on high-value actions | [VI.1](../part-6-case-studies/01-web-app-login-and-session/README.md) |
| **Access Token** | One audience, the granted Scopes | Its `exp` — the floor on exposure | Denial patterns, `pv` mismatch | Short lifetime, `aud` scoping, narrow Scope | [II.8](../part-2-domain-model/08-token/README.md) |
| **Refresh Token** | Continuous re-issuance of Access Tokens | Until family revocation | **Reuse detection** — the primary signal | Rotation on every use, server-side family tracking | [VI.2](../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md) |
| **Password** | Everything that Identity can reach, plus recovery paths | Until changed | Impossible-travel, stuffing patterns | MFA, breach screening, rate limiting | [I.3](../part-1-foundations/03-authentication-models/README.md) |
| **Workload certificate** | One workload's peer identity | Its lifetime — hours, and *that is* the revocation mechanism | Mesh authorization denials | Short lifetime, per-workload identity, mesh policy | [IV.2](../part-4-distributed-systems/02-mtls-and-service-identity/README.md) |
| **Internal signing key** | **Mint any Principal system-wide** | Until rotation | Anomalous `kid`, unexpected claim shapes | KMS custody, per-audience separation, rotation with overlap | [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md) |
| **Mesh CA key** | **Mint any workload identity** | Until CA rotation | Unknown workload identities in mesh logs | HSM custody, staged CA rotation, trust-bundle discipline | [IV.2](../part-4-distributed-systems/02-mtls-and-service-identity/README.md) |
| **API key (ours, held by a client)** | That client's Scopes on that account | Until rotated or quarantined | Secret scanning by prefix, usage anomalies per key id | Typed prefix, per-integration keys, narrow Scope, rate limit | [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md) |
| **API key (theirs, held by us)** | Whatever the provider's opaque model allows | Until the provider rotates — often hours to days | Provider-side alerts, our egress logs | Secret manager, egress allowlist, single calling identity, dual-key rotation | [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md) |
| **Webhook signing secret** | Ability to forge inbound events | Until rotated | Failed-verification spikes, duplicate event ids | Dual-active keys, timestamp window, authoritative read-back | [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md) |
| **CI/CD federated Token** | Exactly what the cloud trust policy pins | 15 minutes | Cloud audit trail per repository and environment | **Audience *and* subject pinned** with an anchored exact match | [VI.7](../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md) |
| **Static cloud access key** | Every permission on its Role, indefinitely | Until someone remembers | Public scanners, usually after publication | Federation instead — this row is the argument for removing it | [VII.2](../part-7-interview-guide/02-common-mistakes/README.md) |
| **Device birth certificate** | Ability to obtain operational certificates for one device | Device lifetime — years | Provisioning anomalies against the manufacturing order | On-device key generation, per-device identity, quarantine path | [VI.11](../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md) |
| **Shared fleet key** | **The entire fleet, unrevocably** | Forever, because revoking bricks everything | Barely — there is no distinguishable subject | Nothing. This row exists to be eliminated from the design | [VI.11](../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md) |
| **Break-glass credential** | Everything, by design | Its time box | Alarm on every use | Split custody, alarm, automatic revocation, rehearsal | [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md) |

Two rules the table encodes. **The top two rows by reach are keys, not user credentials** — an issuer signing key and a mesh CA outrank any individual's password, which is why their custody is the highest-leverage security decision in the architecture. And **a row whose "detected how" column reads "barely" is a design defect**, not an accepted risk: undetectable compromise has unbounded duration. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)

---

## Section 12 — The twelve-mistake sweep

A final pass, mapped to the five families. Each is a decision that sounded reasonable at the time. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

- [ ] **1.** Authentication is not treated as settling Authorization — 401 and 403 are distinguishable in the design.
- [ ] **2.** Not every action in a session is equally authorized — `amr`/`acr` and recency are authorization inputs.
- [ ] **3.** Network position is nowhere used as a Credential.
- [ ] **4.** No client-supplied role, tenant, or identity claim is trusted, and the gateway strips identity headers.
- [ ] **5.** No unsigned webhook is accepted.
- [ ] **6.** No endpoint authorizes by Role alone without an ownership or tenancy check.
- [ ] **7.** No intermediary acts on its own authority for a caller — no confused deputy.
- [ ] **8.** No long-lived static credential where federation is available.
- [ ] **9.** No credential shared across a fleet, an environment pair, or a set of workloads.
- [ ] **10.** No self-service privilege escalation without a second approver.
- [ ] **11.** No fail-open on an authorization dependency failure.
- [ ] **12.** No sampled, best-effort, or application-editable Audit.
