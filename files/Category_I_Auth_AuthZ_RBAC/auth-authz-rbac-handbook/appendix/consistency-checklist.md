# Consistency and Concurrency Checklist

The timing review: token expiry and clock skew, revocation propagation budgets, cache invalidation on Grant and Role changes, races in concurrent permission changes, per-operation consistency choices, and idempotency of privilege grants.

The chapter that owns the reasoning is [Part IV, Chapter 9 — Consistency of Permission Changes](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), which establishes the two ideas everything here depends on: an authorization system is a **bounded-staleness** system rather than a strongly consistent one, and the required bound follows from a change's **direction** and the **privilege's value**, never from its frequency or which admin screen produced it. The surrounding chapters supply the mechanisms — [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md) for propagation, [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md) for the copies, [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md) for clocks, [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md) for what happens when a bound is exceeded.

**Reference labels:** `IV.9` = Part IV, Chapter 9. `VI.5` = Part VI, Case Study 5. And so on.

---

## Section 1 — State the promise before checking anything

The deliverable of this checklist is a small table that lives in the architecture document and on a dashboard. Everything below exists to fill it in. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

- [ ] The consistency model is stated as **bounded staleness with a measured bound**, not as "immediate" or "strongly consistent." Claiming immediacy is the defect, because no distributed transaction spans every cache, Token, consent, and device. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Every copy of authorization state is enumerated**: the authoritative store, each L2 regional cache, every process-local L1, issued Access Tokens, internal audience-scoped Tokens mid-chain, third-party Tokens and consents, long-lived connections, and each other region. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] The convergence bound is computed as the **maximum over every path**, not the average and not the fast path. The slowest path is usually one nobody listed — a long-lived stream, a scaled-to-zero consumer, a partner's Token lifetime. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **A per-change-class table exists** with a promised bound, how it is measured, and what happens when it is exceeded. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Long-lived connections appear in the table with "never, unless explicitly closed"** as their honest convergence, and a mechanism to close them. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **Improving a fast path that is not the maximum is recognized as buying nothing.** Adding push invalidation to a system whose real limit is a 15-minute Access Token is not a measurable improvement. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

---

## Section 2 — Classify every change by direction

The classification happens at **write** time, from the change's direction and the privilege's value — not from how urgent the operator felt. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

- [ ] **Additive changes are routed to the normal path** and ride the cache TTL. Their staleness under-permits, fails closed, and produces a 403 the user reports within a minute. Zero security cost, so no machinery. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Subtractive changes have a stated bound**, because their staleness over-permits and is *silent* — nobody reports successful access. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Lateral changes (role swaps) inherit the subtractive requirement**, and are expressed as **one privilege-version transition** so no verifier ever holds the union of the old and new privilege sets. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Broad changes invert the urgency.** A Policy or Role-composition change affects every holder at once, so propagating faster spreads a mistaken predicate faster. Those get staged activation with shadow evaluation, and the fast path is reserved for the *rollback*. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [II.6](../part-2-domain-model/06-policy/README.md)
- [ ] The classification is **implemented in the write path**, not left to the operator's judgement at the console. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

The target bounds this book argues for, as a reference the design should either match or consciously deviate from: → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

| Change | Direction | Target bound | Mechanism |
|---|---|---|---|
| Compromised admin credential revoked | Subtractive, highest value | **One request** | `pv` check per request + push invalidation + Session deletion |
| Employee terminated | Subtractive, high | Seconds | Push invalidation + Session deletion + refresh-family revocation (SP session lifetime may dominate in a federation → [III.6](../part-3-architecture/06-sso-and-federation/README.md)) |
| Tenant suspended | Subtractive, high — every user in the tenant | Seconds | Tenant-keyed push invalidation + a tenant-level version counter |
| JIT elevation expires | Subtractive | At `expires_at` ± cache TTL | Evaluated at decision time from the Grant's own `expires_at` — no propagation needed |
| Consent revoked by a user | Subtractive, medium | Their Token's `exp` | Consent Grant revoked → next refresh fails; the live Token survives and this is *stated* to the user |
| Routine role downgrade | Subtractive, low urgency | Normal TTL, 30–60 s | Nothing. Riding the TTL is correct |
| Role granted to a joiner | Additive | Normal TTL — minutes is fine | Nothing |
| Permission added to a Role | Additive | Catalog TTL — minutes | Nothing |
| Permission removed from a Role | Subtractive, **broad** | Seconds, staged | Catalog invalidation + shadow evaluation before activation |
| Policy rule change | Either, **broadest** | Deliberately slow | Versioned bundle → shadow evaluation → diff review → staged atomic activation |

---

## Section 3 — Token expiry and clock skew

- [ ] **`exp`, `nbf`, and `iat` are all checked**, with a bounded explicit **leeway of 30–60 s** — not a longer Token lifetime, which trades a skew problem for a revocation-window problem. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
- [ ] **Both skew directions are considered.** A verifier behind the issuer rejects freshly-minted Tokens on `nbf`; a verifier ahead of it rejects Tokens early on `exp`. The first looks like an outage and is the one that surprises people. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
- [ ] **Skew is measured, not assumed** — `iat` on every inbound Token gives it for free, and the failure mode is one drifting host rather than a fleet-wide offset. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
- [ ] **Realistic skew per clock location is accounted for**: a datacenter host with NTP, a mobile device with a user-settable clock, an embedded device that lost power. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md), [VI.2](../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)
- [ ] **Durations use a monotonic clock, deadlines use the wall clock.** A device that slept, or a host that stepped its clock, otherwise produces nonsense. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
- [ ] **A client never decides its own Token is still valid from its own clock** for anything security-relevant — the verifier decides. → [VI.2](../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)
- [ ] **Internal Token lifetimes (~60 s) are checked against the leeway**, so leeway is not a large fraction of lifetime. If it is, the lifetime is too short for the measured skew. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md), [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md)
- [ ] **Everything else clock-dependent is enumerated**: cache TTLs, HMAC timestamp windows, TOTP steps, certificate validity, Grant `expires_at`, step-up validity, rate-limit windows. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
- [ ] **Expiry failures have their own reason code** so a clock incident is diagnosable and not mistaken for an attack or an outage. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
- [ ] **Token lifetimes are jittered** so a fleet's Tokens do not all expire on the same round timestamp and refresh simultaneously. → [III.10](../part-3-architecture/10-scaling-authn-authz-services/README.md)
- [ ] **Audit records survive skew** — the ordering of security events does not depend on comparing two hosts' wall clocks. → [II.11](../part-2-domain-model/11-audit-log/README.md)

---

## Section 4 — Revocation propagation budgets

- [ ] **Each revocation class has a latency budget with a number**, derived from blast radius rather than from a preference for statelessness. → [I.6](../part-1-foundations/06-sessions-vs-tokens/README.md), [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **The mechanism matches the budget.** Short expiry sets a floor and cannot go below it; a `jti` denylist buys precision at the cost of a per-request lookup; a privilege version converges in one request; broadcast converts lifetime into propagation delay. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **Push and pull are combined for security-critical revocation.** Push provides *speed* and can be lost; a version comparison provides *correctness* and cannot, because it is a pull. Convergence in one request comes from the pull. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **The privilege-version check is scoped to privileged Principals**, not applied fleet-wide to every request — otherwise it is a Session store with extra cryptography. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [III.8](../part-3-architecture/08-session-vs-token-architecture/README.md)
- [ ] **The normal path's TTL stays short after a fast path is built**, because the fast path's failure mode *is* the normal path and only the TTL bounds an unhealthy subscriber. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Routine revocations are routed through the fast path** so it is exercised continuously — the same argument as routine key rotation rehearsing emergency rotation. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **The fan-out is modelled with acknowledgments**, and the count of subscribers with outstanding acknowledgments is monitored — it *is* the number of verifiers currently honouring stale privilege. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **A lagging or restarting subscriber does not produce unbounded staleness**, because the version check does not depend on delivery. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Ordering hazards are handled by version rather than by ordering.** Two revocation events arriving out of order must not resurrect privilege — a monotonic version does this without requiring ordered delivery. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **Cross-region propagation is a separate fan-out with its own delay**, and appears as its own row in the bound table. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **The denylist's unreachable-store behaviour is decided explicitly** — accept or reject — and it is a fail-closed decision like any other. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] **Service-account revocation is treated as harder**: no interactive session to kill, and a running workload that will retry with the same Credential. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)

---

## Section 5 — Cache invalidation on Grant and Role changes

- [ ] **The resolved-Grant cache's TTL is understood as the revocation latency**, which makes it a *security* parameter sitting next to Token lifetime in the design, not a performance knob. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Invalidating L2 does not invalidate any L1.** A design that deletes the shared key and calls it done has left every process-local copy serving traffic. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Two-tier staleness composes.** With L1 at 30 s and L2 at 5 min the honest worst case is the sum, unless L2 is versioned or invalidated on write. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **The invalidation strategy is chosen among the three** — TTL, push invalidation, version-keyed reads — with version-keyed reads preferred where possible because a version bump makes old entries *unaddressable* rather than needing a delete to arrive. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Invalidation is a write-path obligation**, published from the same transaction (via an outbox) as the Grant change — never a best-effort call after the response is returned. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Cache keys include tenant and privilege version.** A key is an authorization surface: omit the tenant and one Principal's answer serves another's request. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md)
- [ ] **Resource-level decisions are not cached** beyond a per-request memo where the resource is identical and the window is microseconds. A cached permit for one resource reused for another is IDOR with a hit-rate metric. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **ReBAC/graph caches are invalidated by relationship writes**, not by TTL alone, because a removed membership otherwise keeps granting access. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Negative results are cached for seconds** — unknown Principal, deleted Role, unknown `kid` — otherwise the miss path is a trivially available amplification vector. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Stampedes are addressed** where invalidation is push-based: jitter on TTLs, single-flight on refills, and awareness that invalidating a universally-held Role drops the entry in every process at once. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Policy bundles are versioned and activated atomically, never merged**, so two processes never evaluate different rule sets for the same request. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [II.6](../part-2-domain-model/06-policy/README.md)
- [ ] **Each PIP attribute has an explicitly stated staleness budget**, and under-caching is understood to make decisions Indeterminate rather than merely slower. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [V.2](../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)
- [ ] **JWKS is cached with refresh on unknown `kid`**, single-flight, and that refresh is not per-request. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)

---

## Section 6 — Races in concurrent permission changes

- [ ] **Two concurrent Grant writes for the same subject cannot interleave into a set neither operator intended.** Serialize per subject, or make the resulting privilege version a single monotonic transition. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [II.10](../part-2-domain-model/10-grant-and-delegation/README.md)
- [ ] **A revoke concurrent with a grant does not resurrect the revoked privilege.** Ordering by version rather than by arrival is what guarantees this. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **A role swap is one atomic change**, not a remove followed by an add — the interleaving produces a moment with neither, and a stale verifier can observe a union. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **The Grant write and its Audit record commit in the same transaction.** A Grant with no record of who created it is an attacker's persistence mechanism. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] **The privilege-version bump is in the same transaction as the Grant change**, so no window exists in which the change is committed but the version says otherwise. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **A decision in flight while privilege changes has defined behaviour.** The decision was correct for the state it read; the next request sees the new state. This is stated rather than left to be discovered. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **A check-then-act gap on a privileged operation is closed**, so an elevation that expires between the authorization check and the effect does not complete on stale authority. Long-running operations re-check, or carry a decision valid for a stated window. → [I.5](../part-1-foundations/05-privilege-and-least-privilege/README.md), [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] **Step-up approval is consumed atomically at execution**, so two concurrent transactions cannot both spend one approval. → [VI.10](../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md)
- [ ] **Concurrent refresh attempts from one client do not revoke the family spuriously.** Reuse detection must distinguish a genuine replay from a client racing itself — a short grace on the immediately-previous Token, or serialized refresh in the client. → [VI.2](../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)
- [ ] **Concurrent key rotations cannot both promote a signing key.** Rotation is serialized, and the active `kid` has one writer. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **Tenant context cannot leak between concurrent requests** through a pooled connection, a thread-local, or a shared client. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
- [ ] **Impersonation start and end rotate the session identifier**, so a concurrent request cannot land between them with an ambiguous Principal. → [V.6](../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md)

---

## Section 7 — Per-actor guarantees worth offering

Global consistency is unachievable; these two are achievable and cover most of what is actually perceived. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

- [ ] **Read-your-writes for the administrator.** An admin who revokes a Role sees it reflected on the next screen — read from the primary, and have the write return the new privilege version the subsequent read must observe. Without it the admin re-clicks, duplicating operations, or escalates to a blunter action mid-incident. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Monotonic reads for the affected Principal.** Privilege must not flap — permitted, denied, permitted — as requests land on differently-converged nodes, because that teaches users to retry until it works, which is both an availability and a security problem. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **A verifier that knows its inputs are superseded refuses to decide** rather than serving the cached answer — failing closed on one subject, which is the `Indeterminate` instinct applied to staleness instead of to unavailability. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [II.6](../part-2-domain-model/06-policy/README.md)
- [ ] **A ReBAC store's consistency token (zookie) is used** where relationship writes must be visible to the caller's own next check. → [I.4](../part-1-foundations/04-authorization-models/README.md)
- [ ] **The user-facing promise is stated honestly** where it cannot be immediate — "your session on other devices ends within a minute," not "you have been logged out everywhere." → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)

---

## Section 8 — Idempotency of privilege operations

- [ ] **Granting is idempotent.** The same grant request twice produces one Grant, not two with two expiry times — keyed on `(subject, role, scope, grantor, request-id)`. → [II.10](../part-2-domain-model/10-grant-and-delegation/README.md)
- [ ] **Revoking is idempotent.** Revoking an already-revoked Grant, Credential, or Session succeeds. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **A replayed grant does not extend a time bound.** A retried JIT elevation returns the existing window rather than sliding `expires_at` forward, which would otherwise turn a retry loop into standing privilege. → [VI.5](../part-6-case-studies/05-admin-rbac-console/README.md)
- [ ] **Duplicate invalidation messages are harmless**, which version-keyed reads give for free. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **The Audit record for an absorbed replay is distinguishable from a fresh operation**, so "granted twice" is not read as two decisions by two people. → [II.11](../part-2-domain-model/11-audit-log/README.md)
- [ ] **An authorization decision is re-evaluated on an idempotent replay**, never replayed from a cached response — privilege may have been revoked in between. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Outbound money-moving calls carry a deterministic idempotency key**, so a retry after an ambiguous failure is not a second charge. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **Webhook processing is idempotent by event id**, because delivery is at-least-once. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)

---

## Section 9 — Measurement

A bound that is not measured is a claim. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

- [ ] **A synthetic probe grants, revokes, and measures when each takes effect** at a sampled verifier, turning the promise into a monitored SLI. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Outstanding-acknowledgment count is a dashboard metric**, because it is literally the number of verifiers currently honouring stale privilege. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **Cache hit rate and effective staleness are monitored per cached item class**, not as one aggregate. → [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
- [ ] **Measured clock skew is a dashboard metric** derived from `iat` on inbound Tokens, with an alert on a single drifting host. → [IV.8](../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md)
- [ ] **Bundle-version adoption across the fleet is visible**, and Policy activation blocks until adoption is complete. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Denial reason codes are separately counted**, so `dependency_unavailable` spikes are distinguishable from `permission_not_held` spikes. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] **Each bound has a defined action when exceeded** — page for security-critical revocation and termination, alert only for routine changes, block activation for Policy bundles. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **P99 rather than mean is the authorization latency and convergence metric**, because the tail is what users and attackers both experience. → [III.10](../part-3-architecture/10-scaling-authn-authz-services/README.md)

---

## The one-paragraph version

Authorization is bounded-staleness, and the bound is the maximum over every copy — caches, Tokens, consents, streams, regions. Additive changes ride the TTL because their staleness fails closed. Subtractive changes need a stated bound, and the security-critical ones converge in one request because of a *pull* (a privilege-version comparison) rather than a push, which can be lost. Clocks get a bounded leeway and are measured rather than trusted. Cache keys carry tenant and version, resource-level decisions are not cached at all, and invalidation is a write-path obligation. Grants and revocations are idempotent, role swaps are one atomic version transition, and the whole promise is a table with a synthetic probe behind it. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
