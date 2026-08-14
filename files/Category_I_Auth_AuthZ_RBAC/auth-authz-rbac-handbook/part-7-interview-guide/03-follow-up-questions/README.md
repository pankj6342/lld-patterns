# Follow-up Questions

> The probes an interviewer reaches for after the initial design holds up, grouped by theme, each with what a strong answer covers and where the full treatment lives.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Common Mistakes](../02-common-mistakes/README.md), [Threat Model for AuthN and AuthZ](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), [Part IV — Distributed Systems](../../part-4-distributed-systems/01-token-propagation-across-services/README.md)
**Used by:** [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md), [Interview Checklist](../05-interview-checklist/README.md), [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md)
**Trust relationship:** all three — this chapter synthesizes across the whole book

## Core Idea

Follow-ups are not random. Each is a consequence of a choice already made, which makes them predictable from the design itself: choosing a Token invites the revocation question, choosing a central PDP invites the availability question, choosing multi-tenancy invites the cache-key question.

Answers below are compressed to the two or three points that actually score. The reasoning lives in the linked chapter.

## Concept

```mermaid
flowchart LR
    subgraph CHOICES["Choice made in the initial design"]
        C1["Token instead of Session"]
        C2["Federated or external IdP"]
        C3["Central PDP or authorization service"]
        C4["Permission cache anywhere"]
        C5["Multi-tenant"]
        C6["Service accounts or workload identity"]
        C7["Third-party integration"]
        C8["RBAC catalog owned by customers"]
    end

    subgraph PROBES["The follow-up it invites"]
        P1["Revocation, logout, stale claims"]
        P2["IdP outage, break-glass, deprovisioning lag"]
        P3["Correlated failure domain, tail latency"]
        P4["Invalidation, coherence, staleness composition"]
        P5["Cross-tenant leakage, cache keys, acting tenant"]
        P6["Blast radius, over-scoping, rotation"]
        P7["Outbound Credential custody, webhook verification"]
        P8["Role explosion, template upgrades, auditor queries"]
    end

    C1 --> P1
    C2 --> P2
    C3 --> P3
    C4 --> P4
    C5 --> P5
    C6 --> P6
    C7 --> P7
    C8 --> P8
```

The practical use of this map is pre-emption. Naming the consequence at the moment the choice is made — "Token here, so logout retracts nothing already minted, and the bound is the sixty-second lifetime" — removes the follow-up from the interviewer's list and buys time for a harder one.

## Architecture / Flow

### Distributed-systems follow-ups

#### "How do you revoke a JWT before it expires?"

- A Token is not inside any aggregate the system controls, so every remedy adds state back somewhere else. Saying that plainly is what separates this from a tutorial answer.
- Three mechanisms, ranked: short lifetimes as the bound, a **privilege-version claim** compared against one small keyed read for privileged Principals, and a `jti` denylist for the targeted case. The version claim is the default because any Grant change bumps it, so it invalidates automatically rather than requiring a message to be delivered.
- The caveat: a denylist reintroduces a per-request lookup, and the next question is what the verifier does when that store is unreachable — fail closed for privileged operations, bounded-stale for low-value reads.
- [Token](../../part-2-domain-model/08-token/README.md), [Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md)

#### "The user clicks log out. What actually stops working?"

- Enumerate the copies rather than answering with one delete: Session rows, refresh Token families, access Tokens already on devices, cached Grants per process, long-lived connections, the federated IdP session, third-party consents.
- Give a number that is the **maximum over all paths**, not the minimum — and note that the dominating path is usually unlisted, typically a stream authenticated at connect time or a partner's Token lifetime.
- Long-lived connections are the detail almost nobody raises: a WebSocket survives revocation indefinitely unless its lifetime is bounded and the handler subscribes to revocation events.
- [Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), [Session](../../part-2-domain-model/07-session/README.md), [UI-to-Service Auth Architecture](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md)

#### "An admin revokes a Role. When does it take effect?"

- One committed row immediately, then every cached copy converging within a stated bound — Token lifetime, cache TTL, bundle refresh — compressible to a single request with a privilege-version comparison.
- The **direction asymmetry** is the strongest idea here: additive changes can be eventually consistent because their staleness under-permits and therefore fails closed, while subtractive changes over-permit silently and need the fast path.
- Ask *which* revocation before quoting a latency. A compromised administrator is one request, a reorg downgrade rides the sixty-second TTL, and a Policy change should be deliberately slow and staged because faster propagation spreads a mistake faster.
- [Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md)

#### "What happens if your IdP is down?"

- Name the inversion first: existing Sessions continue, new logins fail, so the outage presents as a slow leak as Sessions age out rather than an immediate total failure.
- Two mitigations: a pre-authorized bounded grace extension, and a break-glass path with an independent credential path, split custody, an alarm on use, time-boxed automatic revocation, and a rehearsal schedule. Listing break-glass without those controls describes a backdoor with a nickname.
- State the tension rather than hiding it: short service-provider Sessions bound deprovisioning latency and simultaneously accelerate lockout during the outage.
- [Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md), [SSO Portal for Enterprise](../../part-6-case-studies/08-sso-portal-for-enterprise/README.md)

#### "How do you invalidate an authorization cache?"

- The cache holds decision **inputs**, not decisions. Caching `(principal, action, resource)` results is a correctness bug in the general case and has a poor hit rate, so it loses on both sides.
- Versioned keys as the default: a version bump makes the stale entry unaddressable, so correctness requires no message to arrive anywhere — which is what makes it hold across regions and across a partition. Ordering is commit, bump, emit.
- Coherence separates people who have operated this: invalidating the shared cache does nothing to two hundred process-local caches, and a consumer-group subscription reaches one replica out of twenty.
- [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md)

#### "One node's clock is ninety seconds fast. What breaks?"

- `exp` and `nbf` are evaluated on each verifier's own clock, so skew is a correctness dependency of stateless verification rather than an operational nuisance. A fast verifier rejects valid Tokens, a slow one accepts expired ones.
- Mitigations are bounded: a tolerance measured in seconds, NTP as a monitored dependency with skew alarming, and internal Token lifetimes large enough to exceed plausible skew — which is the practical floor on how short they can be.
- [Clock Skew and Token Expiry](../../part-4-distributed-systems/08-clock-skew-and-token-expiry/README.md), [Token](../../part-2-domain-model/08-token/README.md)

#### "Rotate the signing key. Walk me through it with no outage."

- Overlapping validity: publish the new public key at JWKS with a distinct `kid` and let verifiers fetch it *before* anything signs with it, then cut over signing, then retire the old key after the longest-lived Token issued under it expires.
- Verifier obligations: select by `kid`, cache JWKS with a bounded TTL, and never trust an algorithm or key named by the Token itself — that is algorithm confusion, not a convenience.
- Custody is the point of the question: a leaked issuer key mints any Principal, including administrators, accepted everywhere that trusts the issuer, and no per-request check detects it because those Tokens are genuinely valid. Hence KMS or HSM, non-exportable.
- [Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md), [Adapter Pattern for External IdPs](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md)

#### "How does the end-user identity survive five hops?"

- Re-minted per hop as a signed JWT with `aud` set to the specific callee, lifetime in seconds. One omni-audience internal Token means any service holding it can call any other as the user.
- The workload's identity is a separate layer answering a separate question — mTLS for *which workload*, the assertion for *on whose behalf* — and neither substitutes for the other. Losing the user at hop one and authorizing from the service's identity is the confused deputy.
- The Audit consequence is why it matters commercially: with propagation the refund is attributable to a person, without it every downstream record reads `payment-service`.
- [Token Propagation Across Services](../../part-4-distributed-systems/01-token-propagation-across-services/README.md), [Microservices mTLS + JWT Mesh](../../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md)

### Security and threat-model follow-ups

#### "How do you prevent a compromised service account from accessing everything?"

- One Identity per workload, provisioned by infrastructure, so effective Privilege is that workload's needs rather than the union of everyone's — and so the compromise is attributable at all.
- Short-lived credentials with lifetime as the revocation mechanism, per-callee audience narrowing, and an egress allowlist that converts a compromised service from a general-purpose internet client into one with a small monitorable reach.
- Authorization at the callee, not only authentication: workload identity says who is calling, and a Policy still decides whether that caller may invoke this operation for this Principal.
- Service-account revocation is the hard half: no refresh boundary, no human to re-authenticate, and revoking breaks something — which is exactly why per-workload identity plus a one-hour certificate is the real answer rather than a denylist.
- [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md), [Zero Trust Architecture](../../part-4-distributed-systems/03-zero-trust-architecture/README.md), [Service-to-Service Auth Architecture](../../part-3-architecture/03-service-to-service-auth-architecture/README.md)

#### "Your access Token is stolen. What happens?"

- A bearer Token is by definition usable by whoever holds it, so the answer is bounded by lifetime, `aud`, and Scope — three parameters chosen at design time, which reframes lifetime as a security parameter.
- The structural answer rather than the incremental one: sender-constrained Tokens (DPoP, mTLS-bound) require proof of possession of a key, so a captured artifact is unusable by the captor. Reaching for that instead of "shorten the expiry" is the differentiator.
- Add where Tokens leak in practice — logs, proxies, referrer headers, query strings, browser extensions, error trackers — because the query-string prohibition follows from it.
- [Threat Model for AuthN and AuthZ](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), [OAuth2/OIDC Flows Deep Dive](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)

#### "How do you prevent cross-tenant access?"

- Reframe first: cross-tenant leakage is an authorization failure, not a data bug, because tenancy is a condition in the Policy. That classification is what makes the fix structural rather than a review note.
- Four layers: the tenant established from a verified claim at the edge, propagated verbatim in every exchanged Token, a term in every decision, and enforced structurally at the store with row-level security as a backstop.
- The strongest single detail: an **absent** tenant claim is rejected rather than treated as "all tenants." And the tenant is the first component of every cache key, or the caching layer is a cross-tenant channel.
- [Multi-Tenant Isolation](../../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [Multi-Tenant SaaS Authorization](../../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)

#### "How does support see what a customer sees?"

- A tenant-scoped `may_act` Grant rather than a global admin mode, step-up before the session, read-only by default, minutes rather than hours, both identities on every Audit record, and notification to the customer.
- Privilege-minting actions — MFA reset, email change, Role assignment, API key creation — are denied under any delegation regardless of Grants, because that is the account-takeover-via-support path. Most candidates stop at read-only.
- Distinguish impersonation from on-behalf-of: the latter is the confused-deputy defense, and a delegated authority is always an *intersection* of the delegator's, enforced at issuance.
- [Delegation and Impersonation Pattern](../../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md)

#### "How would you find out that an API key leaked?"

- Publish and register the key prefix so public secret scanners can match and report it — that is a mechanism, whereas waiting for the customer to notice is the default.
- Per-key usage baselines and per-key rate limits, so anomalous volume is visible for one key rather than averaged across the account. `last_used_at` per key is what makes dual-key rotation safe to complete.
- The assumption to state out loud: narrow scoping, per-key limits, dual-key rotation, and leak detection all exist because the key *will* leak.
- [Public API Platform with API Keys](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md), [Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md)

#### "How do you stop credential stuffing?"

- Rate limiting is the only defense, because every individual attempt is a well-formed request — which is why it belongs at the edge as a distinct concern from authorization, with a different subject, store, and response code.
- Per-account lockout alone misses password spraying, which keeps per-account failures below the threshold, so detection is keyed on per-source and aggregate failure rates too.
- The structural fix removes password reuse from the threat model: passkeys are origin-bound, non-reusable, and phishing-resistant, and no amount of rate limiting achieves that.
- [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md), [Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md)

#### "Can you forward the user's Token to the payment API?"

- No. The Token authenticates *inside* the perimeter, and the outbound call is on behalf of the **organization**, not the user — handing it out hands it to that party's logs, error trackers, and subprocessors.
- The outbound Credential comes from a secret manager at runtime, narrowly scoped, never in an image or config. If the provider needs an end-user reference it gets an opaque customer identifier, which is data rather than a Credential.
- Worth adding unprompted: the inbound direction is the same boundary reversed, so webhook signature verification is part of the same answer.
- [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Third-Party API Integration](../../part-6-case-studies/04-third-party-api-integration/README.md), [Service-to-External-Service Auth Architecture](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)

### Scale follow-ups

#### "Your authorization check adds three milliseconds. Is that acceptable?"

- Do the arithmetic out loud: decisions per **user action**, not per edge request. With eight decisions per action, a check slow 1% of the time makes roughly 8% of user actions slow, so the check's P99 sits closer to the request's P92.
- Authentication and Authorization have opposite profiles — rare and deliberately expensive versus constant and nearly free — so they get separate capacity models, SLOs, and scaling policies.
- Name the fail-closed consequence: a slow decision path degrades into denying every request, so decision latency is an availability concern rather than a performance nicety.
- [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md), [Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)

#### "Would you build a central authorization service?"

- In-process or sidecar evaluation for hot paths, fed by versioned Policy bundles, with the central service reserved for rules needing data only it holds — always behind a local cache.
- The decisive argument is the failure domain: a central PDP on every request path is a correlated failure domain covering every endpoint, and because authorization fails closed its unavailability is total unavailability. It also still does not bind Tokens already issued.
- Keep the four roles separate even when co-located. The question that breaks a single blended "auth service" is "which version of the rules did that decision use, and can you replay it?"
- [PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md), [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md)

#### "A marketplace app wants to read nine hundred merchants' orders. What do you issue?"

- OAuth2 with a Grant per install, not nine hundred API keys. The reasons are the substance: a consent record per merchant, per-install revocation, and no third-party vault of account-wide Credentials.
- Scope narrows the bearer to deliberately less than the underlying Principal could do — the mechanism behind least-privilege delegation, and why a delegated authority is an intersection rather than a copy.
- Per-install quota accounting on the *actor* stops one integration's scripted fan-out from hiding inside nine hundred individual rate-limit budgets.
- [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md), [Public API Platform with API Keys](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md), [OAuth2/OIDC Flows Deep Dive](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)

#### "Audit volume is enormous. What do you keep?"

- Tier rather than sample: denies are the security signal, permits are the compliance record — different volumes, consumers, and retention.
- Two write paths with different guarantees — privilege changes in the same transaction as the change, decisions buffered durably — because Audit volume spikes precisely during an incident.
- [Audit Log](../../part-2-domain-model/11-audit-log/README.md), [Observer Pattern for Audit Events](../../part-5-design-patterns/10-observer-pattern-for-audit-events/README.md)

### Product and tradeoff follow-ups

#### "Every customer wants their own Roles."

- Vendor-supplied Role templates plus tenant-authored custom Roles restricted to a published Permission vocabulary. The vocabulary constraint keeps the product's Permission surface reviewable.
- Volunteer the template upgrade path and what happens to tenants who edited their copy — the question the design must answer eighteen months later.
- Role explosion's actual cause is resource and environment dimensions encoded into Role *names*. The fix is Grant scope plus ABAC conditions, not a deeper hierarchy.
- [Role](../../part-2-domain-model/04-role/README.md), [Admin RBAC Console](../../part-6-case-studies/05-admin-rbac-console/README.md), [RBAC Engine Pattern](../../part-5-design-patterns/01-rbac-engine-pattern/README.md)

#### "An auditor asks who can issue refunds. How do you answer?"

- This separates the Policy models faster than anything else: under RBAC it is a query, under pure ABAC it is an enumeration problem that must have been designed for. Volunteering that asymmetry is a senior signal.
- It is also the strongest argument for RBAC as the spine with ABAC conditions layered on — answerability is a product requirement, asked quarterly.
- The Grant completes the answer: who granted it, when, why, until when, and under which authenticated Credential the granter was acting.
- [Authorization Models](../../part-1-foundations/04-authorization-models/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Policy](../../part-2-domain-model/06-policy/README.md)

#### "Should Roles inherit, and how do you delete one?"

- Bounded inheritance is acceptable, with the cost named in the same breath: effective Privilege stops being readable off the screen, and the reach of an edit is largest for the *least* privileged-looking Role.
- Deletion is deprecation — refuse new Grants, keep existing ones visible. A hard delete that orphans Grants destroys the record of who had access, not merely the access.
- A Role check must be scope-aware: flattening tenant-scoped Roles into a list of names on the Principal quietly promotes them to global, and the resulting cross-tenant access requires no exploit at all.
- [Role](../../part-2-domain-model/04-role/README.md), [Permission](../../part-2-domain-model/05-permission/README.md), [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md)

#### "Do service accounts need MFA?"

- No, and the reason is the shape of the relationship rather than an exemption: there is nobody to challenge. MFA and step-up exist only in UI-to-service, and strength elsewhere comes from short-lived infrastructure-provisioned keys.
- The failure mode to name: MFA policies written for humans get mechanically applied to service accounts, producing either an exemption that quietly becomes the norm or an outage. Revocation expectations transfer just as badly — "we can log anyone out instantly" is false at the external boundary, where rotation is a multi-hour cross-organizational process.
- [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Credential](../../part-2-domain-model/03-credential/README.md), [CI/CD Pipeline Service Accounts](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md)

## Tradeoffs

Some follow-ups are traps in the sense that the *fluent* answer is the wrong one.

| Follow-up | The fluent wrong answer | What it misses |
|---|---|---|
| Revoke a JWT | "We keep a denylist, so JWTs are revocable" | True and incomplete — it reintroduces a per-request lookup, and the next question is what happens when that store is down |
| Prevent cross-tenant access | "Each tenant gets its own database" | Concentrates risk into whichever service reaches every store, and does nothing about the cache, the queue, or the search index |
| Speed up authorization | "Cache the decisions" | Caching results is a correctness bug in the general case with a poor hit rate — cache the near-immutable inputs |
| Handle IdP outage | "We have break-glass accounts" | Without independent credential path, split custody, alarm on use, and rehearsal, that is a backdoor with a nickname |
| Protect a high-value action | "We require MFA at login" | Assurance decays. The action needs strength *and* recency at execution, bound to the transaction |
| Verify a webhook | "We check the HMAC" | Over which bytes, against how many active keys, in what timestamp window, compared how, replay-protected by what |
| Session or JWT for a new product | "JWT, because stateless scales" | The relationship was never named, and revocation was never priced |

## Interview Angle

- Pre-emption beats answering. Naming a consequence at the moment the choice is made removes the follow-up from the list the interviewer is drawing from — which is the map at the top of this chapter.
- When a latency or revocation question arrives, ask *which* one first. "How fast must revocation take effect?" has three correct answers depending on whether the subject is a compromised administrator, a routine downgrade, or a Policy change.
- Answering with a number, a bound, and the path that dominates the bound reads as operational experience. A mechanism name alone reads as recall.
- A second question in the same area is the grading signal. Two questions about revocation means the remaining time belongs to revocation, not to the part of the design that feels more comfortable.
- Three follow-ups are worth answering before they are asked, because they are the most commonly held in reserve: what logout does not stop, what happens when the authorization dependency fails, and what Audit can reconstruct afterwards.

## Key Takeaways

- Follow-ups are deterministic consequences of design choices, so they are predictable and pre-emptable from the design itself.
- Token revocation has three ranked mechanisms and every one adds state back somewhere else. Say that, then pick the privilege-version claim.
- Logout is a fan-out problem answered by enumerating copies and quoting the maximum bound, and the dominating path is usually an unlisted long-lived connection.
- Permission-change consistency is directional: additive changes may be eventually consistent because they fail closed, subtractive changes over-permit silently and need the fast path.
- Authorization caches hold inputs, are keyed with the tenant first, and are invalidated by version bumps so correctness never depends on a message arriving.
- Compromised-service-account containment is five mechanisms, not one: per-workload identity, short lifetimes, per-callee audiences, egress allowlists, and authorization at the callee.
- Scale answers use decisions per user action rather than per request, and name the fail-closed consequence that decision latency is an availability concern.
- Next: [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md) states the book's position on each recurring axis and the conditions under which each position flips.
