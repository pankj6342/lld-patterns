# API Checklist

The review list for API surfaces on both sides of a boundary: APIs this system exposes to callers, and calls this system makes to other people's APIs. Two directions, because the mistakes are different in each.

The chapters that own the reasoning are [Part III, Chapter 4 — Service-to-External-Service](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md) for the outbound direction, [Part III, Chapter 9 — Enforcement Points](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) for where checks land, and two case studies that work an API platform end to end: [VI.4 — Third-Party API Integration](../part-6-case-studies/04-third-party-api-integration/README.md) and [VI.9 — Public API Platform with API Keys](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md).

**Reference labels:** `III.9` = Part III, Chapter 9. `VI.4` = Part VI, Case Study 4. And so on.

The one rule underneath every item: **an endpoint's authorization is a statement about a resource, not about a route.** A route check is necessary and never sufficient. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)

---

# Part A — APIs this system exposes

## Section A1 — Credential transmission

- [ ] Credentials travel in **headers, never in query strings or path segments.** URLs are logged by every proxy, land in browser history and `Referer`, and are echoed in error pages. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] The header is **standard**: `Authorization: Bearer <token>` for Tokens, `Authorization: <scheme> <key>` for keys. A bespoke `X-Api-Token` header is accepted only for backward compatibility and is documented as deprecated. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **One accepted credential form per endpoint class**, not "a Bearer Token or a cookie or an API key, whichever arrives." Multiple accepted forms multiply the verification paths, and one of them will miss a check. → [V.3](../part-5-design-patterns/03-strategy-pattern-for-authn-providers/README.md)
- [ ] **Credential selection is constrained by an allow-list per route**, not inferred from whichever header happens to be present. → [V.3](../part-5-design-patterns/03-strategy-pattern-for-authn-providers/README.md)
- [ ] **TLS is mandatory**, and a credential arriving over plaintext is treated as compromised, not merely rejected. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **Credentials never appear in logs, traces, error bodies, or metrics labels** — key ids do, key material does not. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] For browser clients: the carrier is an **`HttpOnly` cookie plus CSRF defense**, or a BFF holding the Token. Not a Bearer Token in JavaScript-reachable storage. → [III.2](../part-3-architecture/02-ui-to-service-auth-architecture/README.md), [III.5](../part-3-architecture/05-api-gateway-and-bff-patterns/README.md)
- [ ] The **API key format is typed and machine-detectable** — type, environment, key id, secret — so scanners can find leaks and verification is a primary-key lookup rather than a scan. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)

## Section A2 — Error responses

The distinction that proves both steps exist in the design, and the leak that a helpful error message becomes. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

| Status | Means | Retry with the same Credential | Chapter |
|---|---|---|---|
| **401** | No valid Credential was presented, or it expired — *re-authenticate* | Never useful | [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) |
| **403** | A valid Principal exists and is not permitted this action | Never useful — this is the tell that AuthZ ran separately from AuthN | [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md) |
| **404** | The resource does not exist **or the Principal may not know it does** | — | [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md) |
| **429** | Rate limit exceeded — adjacent to authorization, not part of it | Yes, after `Retry-After` | [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md) |
| **503** | An authorization dependency is unavailable and the system failed closed | Yes, later | [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md) |

- [ ] **401 and 403 are genuinely distinguished.** If every failure is one of them, one of the two steps of the chain is missing from the design. → [I.2](../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md)
- [ ] **Neither response leaks which internal check failed.** "Token expired" is acceptable — the client can act on it. "Signature invalid for key `k3`," "you lack `invoice:refund`," "tenant mismatch on resource 9932," and "the PDP timed out" are not: they are a map of the authorization model. The *reason code* is recorded in Audit, not returned to the caller. → [II.6](../part-2-domain-model/06-policy/README.md), [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
- [ ] **Cross-tenant and unauthorized-resource access returns 404, not 403**, because 403 confirms existence and turns an authorization failure into an enumeration oracle. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md), [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
- [ ] **Insufficient authentication strength is not a 403.** A high-value action attempted with a low-assurance Principal returns a challenge the client can act on — step-up required, with the tier needed — not a flat denial. → [VI.10](../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md)
- [ ] **A dependency failure is a 503 that fails closed**, with `dependency_unavailable` recorded separately so a denial flood is distinguishable from a Policy change. Never a 200 with reduced data and no indication. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] **Timing and response size do not differentiate** "no such resource" from "not yours." → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
- [ ] **Every denial is audited with its full reason**, which is exactly the information the response withholds. → [II.11](../part-2-domain-model/11-audit-log/README.md)

## Section A3 — Scope enforcement per endpoint

- [ ] **Every endpoint declares the Scope(s) it requires**, and "which endpoints declare none" is answerable from a build artifact rather than by review. → [V.5](../part-5-design-patterns/05-decorator-for-permission-checks/README.md)
- [ ] **Scope is checked in addition to Permission, not instead of it.** A Scope is a ceiling on what one Token may use of the Principal's Privilege; the effective authority is the intersection. Checking only the Scope grants whatever the Token asked for. → [II.9](../part-2-domain-model/09-scope-and-claim/README.md)
- [ ] **Scope granularity matches the endpoint set** — read and write separated, high-value actions (refund, transfer, delete, key creation) carrying their own Scope rather than riding a general write Scope. → [II.9](../part-2-domain-model/09-scope-and-claim/README.md)
- [ ] **Scope names are part of the public contract** and are versioned as such, because clients request them by name and third parties encode them. → [II.5](../part-2-domain-model/05-permission/README.md)
- [ ] **No account-wide default Scope.** An API key or Token that arrives with everything makes narrowing impossible after the fact. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] **Client-credentials Tokens have no user intersection to narrow against**, so their Scope must be pinned at registration — the one place the four-narrowings rule does not apply. → [II.9](../part-2-domain-model/09-scope-and-claim/README.md), [III.7](../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)
- [ ] **The route-level check at the gateway is understood as coarse.** It sees a route string and a Scope, never a loaded resource. → [III.5](../part-3-architecture/05-api-gateway-and-bff-patterns/README.md)

## Section A4 — Resource-level authorization

- [ ] **Every endpoint that takes a resource identifier performs an ownership/tenancy check after loading it.** The check reads the resource's attributes, so it cannot happen earlier — which is why edge-only enforcement is structurally insufficient. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [I.4](../part-1-foundations/04-authorization-models/README.md)
- [ ] **Identifiers are not authorization.** A UUID is not a Credential; unguessability is not authorization. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
- [ ] **Nested resources are checked at every level.** `/accounts/{a}/invoices/{i}` verifies that invoice `i` belongs to account `a` *and* that the Principal may act on account `a` — checking only the leaf permits a mismatched pair. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
- [ ] **Write payloads cannot move a resource across an ownership boundary** — no client-supplied `tenant_id`, `owner_id`, or `account_id` is honoured on create or update. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **Input models are explicitly allowlisted** so a privileged field cannot be bound from a request body. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
- [ ] **Bulk operations authorize per item, not per request.** A batch of fifty ids is fifty authorization questions, and a single up-front check on the batch endpoint is the list-endpoint defect in write form. → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)
- [ ] **Response fields are filtered by permission** where a resource contains fields with different sensitivity. Response shaping is authorization, not presentation. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [V.2](../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md)

## Section A5 — List, filter, and pagination endpoints

The single most under-designed authorization surface in any API, because the pattern that works for `GET /invoices/{id}` does not apply at all. → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)

- [ ] **A list endpoint filters by permission — it does not merely check permission to call the endpoint.** There is no single resource to check, so the authorization *is* the query predicate. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **The predicate is structural**, enforced in a data-access layer or row-level security that fails closed with no tenant context. Review does not reach the nineteenth query, and the nineteenth is the one that leaks. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md), [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
- [ ] **Filtering happens in the query, not after retrieval.** Post-filtering a fetched page is correct-looking and produces short pages, wrong counts, and a database that read data the caller may not see. → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)
- [ ] **Partial evaluation is used where the Policy is non-trivial**: compile the Policy against the known subject and action with an unknown resource, yielding a filter expression rather than N decisions. → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)
- [ ] **Counts, aggregates, and totals honour the same predicate.** A total that includes invisible rows is an information leak in numeric form. → [VI.6](../part-6-case-studies/06-multi-tenant-saas-authorization/README.md)
- [ ] **Client-supplied filter and sort fields are allowlisted**, so a filter parameter cannot reach a column the caller may not read or turn into an oracle. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
- [ ] **Cursor pagination tokens are integrity-protected and Principal-bound**, so a cursor is not a portable handle to another Principal's page. → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)
- [ ] **A permission change mid-pagination degrades safely** — the next page is filtered by the current predicate, and the client is not promised a stable snapshot the authorization model cannot honour. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)
- [ ] **Search indexes and exports carry the same predicate as the primary store.** Every shared surface is a tenant boundary, and a search index is the one most often forgotten. → [IV.7](../part-4-distributed-systems/07-multi-tenant-isolation/README.md)

## Section A6 — Rate limiting and quotas

- [ ] **Rate limiting is keyed per Credential** — per API key, per Principal, per client — never only per IP, which pools unrelated callers behind one NAT and lets one client consume another's budget. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] **It is understood as adjacent to authorization, not part of it.** It protects capacity and slows credential attacks, and it never answers whether a Principal may perform an action. → [III.5](../part-3-architecture/05-api-gateway-and-bff-patterns/README.md)
- [ ] **Authentication endpoints have their own stricter limits**, keyed per identifier and per source. → [I.8](../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)
- [ ] **Expensive authorization paths are limited separately** — deep relationship-graph queries, wide list endpoints, bulk decision calls. → [III.10](../part-3-architecture/10-scaling-authn-authz-services/README.md)
- [ ] **429 carries `Retry-After`**, and quota state is exposed in response headers so clients can back off before being refused. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] **Limits are per key, so quarantining or rotating one key does not affect another** — which is part of what makes per-integration keys worth the administrative cost. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)

## Section A7 — Versioning of token formats and claims

- [ ] **Claim names are a public contract.** Custom claims are namespaced (`https://handbook.example/roles`) rather than bare, so a future standard claim cannot collide with one of ours. → [BOOK_STYLE_GUIDE §5](../BOOK_STYLE_GUIDE.md)
- [ ] **Adding a claim is backward compatible; changing the meaning of one is not.** A semantic change requires a new claim name and an overlap period, not a redefinition. → [II.9](../part-2-domain-model/09-scope-and-claim/README.md)
- [ ] **Verifiers ignore unknown claims** rather than rejecting them, so an issuer can roll a new claim forward before every verifier understands it. → [II.8](../part-2-domain-model/08-token/README.md)
- [ ] **The rollout order is fixed: verifiers first, issuers second.** Every verifier must understand a claim before any issuer depends on it — the same ordering discipline as JWKS key rotation and trust-bundle distribution. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md), [IV.2](../part-4-distributed-systems/02-mtls-and-service-identity/README.md)
- [ ] **Permission and Scope vocabularies are versioned and deprecated with an overlap**, because they appear in Tokens, Policies, logs, and third-party configuration. Renaming `invoice:refund` is an API break. → [II.5](../part-2-domain-model/05-permission/README.md)
- [ ] **Tokens in flight during a deploy remain valid** across the entire rollout, including a rollback. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)
- [ ] **An API version change does not silently widen authorization.** A new version's default Scope set is reviewed as a privilege change. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)

## Section A8 — Idempotency and state-changing calls

- [ ] **Money-moving and privilege-changing endpoints require an idempotency key**, so a retry after an ambiguous failure is not a second effect. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **A privilege Grant is idempotent by `(subject, role, scope, grantor, request-id)`**, so a double-click does not create two Grants with two expiry times. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [II.10](../part-2-domain-model/10-grant-and-delegation/README.md)
- [ ] **Step-up assertions are single-use and consumed atomically at execution**, so a replayed approval cannot authorize a second transaction. → [VI.10](../part-6-case-studies/10-bank-grade-mfa-and-step-up-auth/README.md)
- [ ] **Revocation endpoints are idempotent** — revoking an already-revoked Credential succeeds. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **The authorization decision is re-evaluated on a replay** rather than replayed from a cached response, because privilege may have been revoked in between. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

## Section A9 — Documentation and client experience

- [ ] **Every endpoint documents the Scope and Permission it requires**, so a client integrating does not discover authorization by trial and error against production. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] **The key format, its prefix, and its rotation procedure are published**, including that two keys may be active at once. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] **Token lifetimes and the refresh contract are documented**, including reuse detection revoking the family — so a client does not treat a 401 after a refresh race as a transient error to retry blindly. → [VI.2](../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)
- [ ] **Revocation semantics are stated honestly**: what a logout or a consent revocation does and does not retract, and the remaining lifetime of already-issued Tokens. → [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
- [ ] **Sandbox/test credentials cannot touch production data**, enforced by the environment segment of the key rather than by convention. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)

---

# Part B — Calls this system makes to other APIs

The direction with fewer conventions and more leaked secrets. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)

## Section B1 — Choosing and holding the credential

- [ ] **The mechanism is chosen deliberately** — API key, OAuth2 client-credentials, or HMAC request signing — and not simply accepted as whatever the provider's quickstart shows. See [Decision Trees](decision-trees.md). → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **The Credential identifies the organization, not a user**, and this is understood: the provider's authorization model is opaque and non-negotiable, so *our* control is Scope at issuance and custody. → [I.7](../part-1-foundations/07-trust-boundaries/README.md)
- [ ] **It is fetched at runtime from a secret manager**, never in an image, a config file, an environment variable baked at build time, or Terraform state. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **One credential per integration and per environment.** Sharing across environments means a staging incident is a production incident. → [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **Only one service identity may make each external call**, and the egress allowlist restricts which hosts it may reach at all. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [V.9](../part-5-design-patterns/09-proxy-pattern-for-gateways/README.md)
- [ ] **Two credentials are provisioned where the provider supports it**, so rotation is a sequence of steps rather than a synchronized outage. → [II.3](../part-2-domain-model/03-credential/README.md)
- [ ] **The rotation procedure is written down and rehearsed**, including who at the provider must be involved and how long it takes. → [IV.4](../part-4-distributed-systems/04-key-management-and-rotation/README.md)

## Section B2 — Making the call

- [ ] **Nothing internal crosses outward**: no internal Token, no session cookie, no internal identifiers, no internal error text. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **The narrowest Scope the provider offers is requested**, and the residual reach appears in the blast-radius table. → [Security Checklist](security-checklist.md)
- [ ] **The provider's TLS certificate is verified properly** — no disabled verification, no blanket trust-all client for one stubborn endpoint. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **Client-credentials Tokens are cached until shortly before `exp`** rather than re-fetched per call, and the refresh is single-flight. → [III.10](../part-3-architecture/10-scaling-authn-authz-services/README.md)
- [ ] **A 401 from the provider triggers one re-authentication, not a retry storm**, and a 403 is not retried at all. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)
- [ ] **Idempotency keys accompany money-moving calls**, and the key is derived deterministically so a retry reuses it. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **The originating end-user Principal is recorded alongside the provider's identifiers**, so the external action stays attributable to a person rather than to a service name. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **Provider outages fail closed for high-value operations** and degrade explicitly for low-value ones — never a silent success. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)

## Section B3 — Receiving from them: webhooks and callbacks

- [ ] **Signature over raw bytes, timestamp inside the signed material, constant-time comparison against all active keys, single-use event id — in that order, before any parsing or business logic.** → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **The webhook produces a narrow Principal and passes an Authorization Decision** like every other request. It is not a side door into business logic. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)
- [ ] **A verified webhook is a notification, not an authoritative fact.** Money moves on an authoritative read back to the provider. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **Out-of-order and duplicate deliveries are handled**, because delivery is at-least-once and ordering is not guaranteed. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **The endpoint is rate-limited and size-capped**, since it is publicly reachable by construction. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
- [ ] **Failed verifications are alarmed**, because a spike is either a rotation someone forgot or an attacker probing. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)
- [ ] **OAuth2 redirect callbacks validate `state` and match `redirect_uri` exactly** — no prefix or wildcard matching, which is an open-redirect-to-token-theft chain. → [III.7](../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)

---

## Section C — Internal APIs

Internal HTTP and RPC surfaces are a third API class, and the one most often left unauthenticated on the reasoning that they are internal. → [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md)

- [ ] **Every internal endpoint authenticates its caller**, regardless of network placement. Health checks, metrics, admin routes, and queue-management consoles included. → [IV.3](../part-4-distributed-systems/03-zero-trust-architecture/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)
- [ ] **Two layers are verified independently**: mTLS peer identity for "which workload," and a signed audience-scoped Token for "on whose behalf." → [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md), [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md)
- [ ] **The callee authorizes both**: is this caller allowed to invoke this operation, *and* does the propagated end-user Principal hold the required Permission for this resource. → [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md)
- [ ] **The Token's `aud` names this service**, so a Token minted for a peer is refused here. → [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md)
- [ ] **Identity headers from callers are ignored** and stripped at the boundary. → [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md)
- [ ] **Asynchronous hops carry identity in the message envelope**, verifiably, with a designed answer for what happens when the Token would have expired before the consumer runs. → [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md)
- [ ] **Enforcement exists on paths that skip HTTP**: consumers, schedulers, admin scripts, and direct database access. → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
- [ ] **The PDP's own API is authenticated and authorized**, and it is not a component anyone on the network may query for arbitrary decisions. → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)
- [ ] **The decision API has all three shapes it needs**: single check, batch check, and filter/partial evaluation. Lacking the third forces N calls per list endpoint. → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)

---

## The five-minute version

If there is time for only five checks on an API surface:

1. **Headers, not URLs**, for every Credential. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
2. **401 versus 403 distinguished, and neither says which check failed.** → [III.9](../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)
3. **Every resource endpoint checks ownership after loading the resource.** → [I.4](../part-1-foundations/04-authorization-models/README.md)
4. **Every list endpoint filters by permission in the query, structurally.** → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md)
5. **`aud` is verified on every Token, at every hop.** → [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md)
