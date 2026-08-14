# Service-to-External-Service Auth Architecture

> Two directions, one relationship. Outbound, the architecture is about custody of a Credential that identifies the whole organization. Inbound, it is about verifying a signature from a party whose infrastructure is not ours — because an unverified webhook is an unauthenticated write endpoint on the public internet.

**Depends on:** [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Service-to-Service Auth Architecture](../03-service-to-service-auth-architecture/README.md), [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md), [Credential](../../part-2-domain-model/03-credential/README.md)
**Used by:** [OAuth2/OIDC Flows Deep Dive](../07-oauth2-oidc-flows-deep-dive/README.md), [Part IV — Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md), [Part VI — Third-Party API Integration](../../part-6-case-studies/04-third-party-api-integration/README.md), [Part VI — Public API Platform with API Keys](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)
**Trust relationship:** service-to-external-service. An internally-owned workload calling — or being called by — a service the organization does not operate. The Credential identifies the *organization*, not any user, and the far side's authorization model is opaque and non-negotiable.

## Core Idea

This relationship differs from the other two in a way that changes the whole architecture: **there is nothing to authenticate on the outbound path except ourselves, and no Policy of ours applies on the far side.** The design questions are therefore custody questions — which component holds the organization's Credential, how it got there, how narrowly it is scoped, how it rotates without an outage, and what stops anything that authenticates *inside* the perimeter from leaking outward.

The inbound direction is the same relationship reversed and is routinely forgotten. A third party calling a callback URL is an external party performing a write on internal state, and the only thing standing between that and an anonymous internet caller is a signature verification the receiver has to implement.

## Concept

### What must never cross this boundary outward

Stated first because it is the highest-consequence rule in the chapter, and it is a design error rather than a configuration error:

| Artifact | Why it must not go outward |
|---|---|
| Session cookie | Grants access to the organization's own systems as a specific human, for the Session's lifetime |
| Internal access Token | Same, plus its claims (tenant, roles, `amr`) are disclosed to a party with its own logs, error trackers, and subprocessors |
| Workload certificate / private key | Impersonates an internal workload inside the mesh |
| The end user's identity, beyond what the provider genuinely needs | Data minimization. If the provider needs a customer reference, it gets an opaque identifier, not a Principal |

What crosses is a Credential belonging to the organization, fetched from a secret manager at runtime, scoped as narrowly as the provider permits. If an integration seems to require forwarding an internal Token, the requirement is wrong: either the provider supports its own delegated flow (in which case use it), or the call should be made with the organization's Credential and the end user represented as data.

### API keys: the architecture around an unavoidable weakness

An API key is a long-lived reusable bearer secret verifiable only by its issuer. Nothing in the architecture makes it *good*; the architecture exists to bound what it costs.

**Where it lives.** In a secret manager, fetched at runtime by a workload whose identity the secret manager authenticates — the workload identity from [Chapter 3](../03-service-to-service-auth-architecture/README.md) is what makes this possible without a bootstrap secret. Not in the container image, not in an environment variable baked at build time, not in a config map, not in Terraform state, not in CI variables that every pipeline can read. Each of those is a place secret scanners and incident post-mortems reliably find keys.

**Why keys must differ per environment.** This looks like hygiene and is actually a boundary: a shared key means the staging environment — with looser access control, wider developer access, test data, and debug logging — holds a Credential that acts on production at the provider. Compromise of the least-protected environment yields the Privilege of the most-protected one, which is the shared-service-account failure from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) crossing an organizational boundary. One key per integration per environment, and ideally one per *workload*, so an incident's scope is bounded and its source is attributable.

**Rotation architecture.** Rotation is only possible if two keys can be live simultaneously; otherwise rotation is an outage, so it never happens, so keys are years old. The four-phase shape:

```mermaid
flowchart LR
    P1["① Provision<br/>request key B from the provider<br/>while key A stays active.<br/>Two keys valid at the provider —<br/>this is the capability that<br/>makes everything else possible"]
    P2["② Distribute<br/>write B into the secret manager<br/>as the new primary,<br/>A demoted to secondary.<br/>Workloads pick it up on their<br/>next refresh — no redeploy"]
    P3["③ Verify<br/>confirm zero traffic is still<br/>using A, via provider-side key-id<br/>metrics or our own outbound<br/>call telemetry"]
    P4["④ Revoke<br/>delete A at the provider.<br/>Only now is the old key dead"]
    P1 --> P2 --> P3 --> P4
    P4 -.->|"on a schedule, and immediately on suspicion"| P1
```

Phase ③ is the one that gets skipped and the one that makes the process safe: revoking before confirming zero usage turns a routine rotation into an incident. It requires either provider-side per-key usage metrics or the organization's own telemetry tagging which key identifier each outbound call used — which is a reason to prefer providers whose keys have visible identifiers.

**What the architecture cannot fix:** the key is a bearer secret, so anything that can read a request or a log can replay it, and its permissions were decided by the provider. The compensating controls are narrow scope at issuance, source-IP or mTLS restriction where offered, egress control on our side, and monitoring for the shape of abuse that matters (refund volume, send volume, spend).

### OAuth2 client credentials: machine-to-machine, no user anywhere

The client-credentials grant exchanges a client identifier and a Credential (secret, or better, a private-key JWT assertion or an mTLS certificate) for a short-lived access Token. There is **no user, no browser, no redirect, and no consent** — and that distinction from the authorization-code grant is worth drawing precisely, because the two are confused constantly:

| | **Authorization Code (+ PKCE)** | **Client Credentials** |
|---|---|---|
| Who is authenticated | A **human**, at the authorization server | The **client application** only |
| Who consents | The resource owner, on a consent screen | Nobody — an administrator configured it once |
| Browser involved | Yes, necessarily — the human must see the real origin | No, ever. A redirect URI is meaningless here |
| `sub` of the resulting Token | The human | The client itself |
| What Scope means | A *cap* on privilege the human already holds — the intersection from [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md) | **The entire privilege surface.** There is nothing to intersect against, so a broad scope *is* an over-privileged Principal |
| Refresh Token | Yes | No — just request a new Token, the Credential is always available |
| Relationship | UI-to-service | **Service-to-external-service** (and sometimes internal) |
| Full treatment | [Chapter 7](../07-oauth2-oidc-flows-deep-dive/README.md) | Here |

The architectural implications of "no user" are three:

**Token caching is mandatory and belongs in the caller.** A Token valid for an hour must not be re-fetched per request: that adds a hop to the provider's token endpoint on every call, makes the provider's authentication path an availability dependency of every outbound request, and frequently trips rate limits. The correct shape is an in-process cache keyed by (client, scope, audience), refreshed proactively at ~75% of lifetime, with a small jitter so a fleet does not stampede the token endpoint on a synchronized boundary.

**Scope review is privilege review.** With no consent step and no human privilege to intersect against, the scope set attached at client registration is the complete answer to "what can this Credential do." It must be reviewed as a privilege grant, not as configuration — the over-scoped-API-key threat with a shorter-lived Token.

**Prefer private-key JWT or mTLS client authentication over a shared client secret.** A shared secret has the API key's properties. A private-key JWT (RFC 7523) means the provider holds only a public key, so the provider's own breach does not yield the ability to impersonate the organization; mTLS client authentication (RFC 8705) additionally allows the issued Token to be sender-constrained, so a stolen Token is useless without the private key.

### HMAC request signing

Some providers — cloud APIs, payment processors, exchanges — require each request to be signed rather than accompanied by a bearer secret. The caller computes `HMAC-SHA256(shared_secret, canonical_request)` where the canonical request covers method, path, sorted query, selected headers, a timestamp, a nonce, and a digest of the body. The verifier recomputes it.

The architectural payoff and the architectural cost are both specific:

**Payoff.** The reusable secret never crosses the network, so it cannot be captured from transport, from a log, from a proxy, or from an error report. And because the signature covers a timestamp and a body digest, replay is bounded (reject outside a few minutes of skew, reject repeated nonces) and tampering is detected. A leaked *signature* is worth one request within the skew window; a leaked bearer key is worth everything.

**Cost.** Canonicalization is where integrations fail. Header ordering, whether the empty body hashes to the digest of the empty string, trailing slashes, percent-encoding of reserved characters, whether the port appears in the host header, and how a proxy might rewrite any of the above — every mismatch between signer and verifier is a 403 that looks like a permissions problem and is not. AWS SigV4's specification length is a fair measure of the real cost.

The architectural rules that follow: **sign as late as possible** (after any proxy or SDK has finished mutating the request, or the signature covers a request that is not what arrives), **derive per-request signing keys where the scheme allows it** (SigV4 chains the secret through date, region, and service, so a derived key's leak is bounded in time and scope), and **carry a key identifier alongside the signature** so the verifier knows which secret to use — which is what makes rotation possible at all.

### Inbound webhooks: the direction people forget

A webhook is an external party performing a write against internal state, arriving unsolicited from the public internet. Four verification layers, in the order they must execute:

```mermaid
flowchart TB
    IN["POST /webhooks/processor<br/>arriving from the public internet"]
    IN --> L1["① Signature verification<br/>HMAC-SHA256 over timestamp ‖ raw body,<br/>compared in CONSTANT TIME against<br/>the provider's signature header.<br/>Uses the RAW bytes — not a re-serialized<br/>parse of the JSON"]
    L1 -->|"mismatch"| R1["401 · drop · no processing,<br/>no parsing beyond what verification needs"]
    L1 --> L2["② Timestamp freshness<br/>reject outside ±5 minutes.<br/>Without this, a captured valid request<br/>is replayable forever"]
    L2 -->|"stale"| R2["400 · drop"]
    L2 --> L3["③ Replay / idempotency check<br/>has this event id or nonce been<br/>processed before?"]
    L3 -->|"seen"| R3["200 · acknowledge without<br/>re-applying the effect"]
    L3 --> L4["④ Business validation<br/>does this event refer to a real object<br/>in a state where it makes sense?<br/>The payload is DATA, not a decision"]
    L4 --> ENQ["Enqueue for asynchronous processing,<br/>then return 200 quickly.<br/>Slow handlers cause provider retries,<br/>which cause duplicate effects"]
```

Four details that decide whether this works:

**Verify over the raw body.** Frameworks that parse JSON before the handler runs destroy the exact byte sequence the provider signed — key ordering, whitespace, and Unicode escaping all change. The middleware chain must retain the raw bytes, and doing so requires deliberate configuration in most frameworks. This is the single most common cause of webhook verification failing in ways that tempt engineers to disable it.

**Constant-time comparison.** A byte-by-byte early-exit comparison of signatures leaks, over many attempts, which prefix was correct. The comparison uses a constant-time function, always.

**A 200 means "received," not "processed."** Providers retry on non-2xx and on timeout. Verifying synchronously and then enqueueing means retries are rare, and the replay check in layer ③ makes them harmless when they occur — which is the Event/Notification handbook's delivery-and-idempotency problem, and it is why [Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md) borrows that vocabulary for a related job.

**The payload is data, never a decision.** `{"verified": true, "amount": 100}` from a third party is an assertion about the third party's state. Anything material — that a payment settled, that an identity check passed — is confirmed by calling the provider's API for the authoritative object, or at minimum validated against internal expectations. A webhook whose contents are applied directly is an external party writing to the database through a thin adapter.

**IP allowlists are a supplement, not the mechanism.** Provider egress ranges change, often without notice, and an allowlist without a signature check means anyone who can spoof or share that range's source address is authenticated. Signature first; allowlist as an additional filter where the provider publishes stable ranges.

### Egress architecture

The last piece is on our side and it bounds everything above. Without egress control, a compromised internal service is a general-purpose internet client holding the organization's Credentials. With it, that service can reach a small, monitored list of hosts.

An explicit egress proxy is worth the operational weight for three reasons beyond the allowlist itself: it is the natural place to record every outbound call for [Audit](../../part-2-domain-model/11-audit-log/README.md) correlation, it can enforce per-service destination policy (only `payment-service` may reach the processor), and — the strongest form — it can **inject the Credential itself**, so the application never holds it at all. That last option converts a leaked application memory dump from a credential compromise into nothing, at the cost of a proxy that is now a high-value target and must be treated as one.

## Architecture / Flow

### Components, with the DMZ and third-party boundaries drawn

```mermaid
flowchart TB
    subgraph INT["🏢 INTERNAL NETWORK"]
        SVC["Payment service<br/>· workload identity (mTLS)<br/>· authorizes the propagated<br/>end-user Principal FIRST<br/>· never holds a long-lived key"]
        SM[("Secret manager<br/>authenticates workload identity,<br/>issues credentials at runtime,<br/>holds primary + secondary during rotation")]
        TC["Client-credentials Token cache<br/>keyed by (client, scope, audience),<br/>refreshed at ~75% of lifetime<br/>with jitter"]
        WHH["Webhook handler<br/>① signature ② timestamp<br/>③ replay ④ business validation"]
        Q["Work queue<br/>asynchronous processing<br/>after a fast 200"]
        AUD[("Audit store<br/>outbound calls correlated to the<br/>end-user Principal that triggered them")]
    end

    subgraph DMZ["🛡️ EDGE / DMZ"]
        EP["Egress proxy<br/>· allowlist per service identity<br/>· TLS to the provider<br/>· records every outbound call<br/>· optionally injects the credential<br/>so the app never holds it"]
        IGW["Ingress gateway<br/>· TLS termination<br/>· preserves the RAW body for<br/>signature verification<br/>· rate limits the webhook path"]
    end

    subgraph EXT["🏦 THIRD-PARTY INFRASTRUCTURE — not operated by us"]
        TE["Provider token endpoint<br/>/oauth2/token"]
        API["Provider API<br/>their authorization model applies,<br/>and it is not ours to change"]
        WHS["Provider webhook sender<br/>signs callbacks, retries on non-2xx"]
    end

    SVC -->|"fetch credential (workload-authenticated)"| SM
    SVC --> TC
    TC -->|"POST /token grant_type=client_credentials<br/>+ private_key_jwt assertion"| EP
    EP -->|"── organizational boundary ──"| TE
    TE -->|"access Token, ~1h, scope-limited"| EP
    SVC -->|"API call + Authorization: Bearer<br/>+ Idempotency-Key"| EP
    EP -->|"── organizational boundary ──"| API
    WHS -->|"POST /webhooks/processor<br/>+ Signature: t=...,v1=HMAC-SHA256(secret, t ‖ raw body)"| IGW
    IGW --> WHH
    WHH --> Q
    SVC -.->|"outbound call + originating Principal"| AUD
    WHH -.->|"verification outcome, event id"| AUD
```

Three placements this diagram argues for:

**The Credential is fetched at runtime by an identity the secret manager authenticates.** There is no bootstrap secret because the workload identity from [Chapter 3](../03-service-to-service-auth-architecture/README.md) already exists. This is the single most important structural improvement available to any integration.

**The Token cache is in the caller, not in a shared service.** A shared token service would make itself an availability dependency of every outbound call and would blur which internal service used which Credential. Caching locally keeps the dependency graph honest.

**The webhook path terminates at an ingress that preserves raw bytes and rate limits separately.** The webhook endpoint is a public write path, so it needs its own limits — a provider incident that produces a retry storm should not consume the capacity that serves users.

### Outbound: client-credentials call, boundary drawn

```mermaid
sequenceDiagram
    autonumber
    participant U as End user (browser)
    participant SVC as Payment service (internal)
    participant SM as Secret manager
    participant TC as Token cache (in-process)
    participant EP as Egress proxy (DMZ)
    participant TE as Provider token endpoint
    participant API as Provider API
    participant AUD as Audit store

    Note over U,SVC: ── internal request path — the end user is already authenticated<br/>and authorized before anything leaves the perimeter ──
    U->>SVC: refund request (via gateway, internal JWT, decision already Permit)
    SVC->>TC: access Token for (processor, scope=charges.write refunds.write)
    alt cached and not near expiry
        TC-->>SVC: cached Token
    else absent or within 25% of expiry
        TC->>SM: fetch the client's signing key (workload-authenticated)
        SM-->>TC: private key handle (KMS-backed — the key itself never materializes)
        Note over TC: build a private_key_jwt assertion:<br/>{iss: client_id, sub: client_id, aud: token endpoint, exp: +60s, jti}
        TC->>EP: POST /oauth2/token<br/>grant_type=client_credentials&scope=...&client_assertion=...
        Note over EP,TE: ── 🌐 ORGANIZATIONAL BOUNDARY ── egress allowlist checked here
        EP->>TE: forwarded over TLS
        TE-->>EP: {access_token, expires_in: 3600, scope}
        EP-->>TC: Token
        Note over TC: cache keyed by (client, scope, audience),<br/>proactive refresh at ~75% with jitter
        TC-->>SVC: Token
    end
    SVC->>EP: POST /v1/refunds<br/>Authorization: Bearer <access_token><br/>Idempotency-Key: rfnd_9f2_01<br/>body carries an OPAQUE customer reference, not a Principal
    Note over EP,API: ── 🌐 ORGANIZATIONAL BOUNDARY ──<br/>nothing that authenticates inside the perimeter crosses:<br/>no Session cookie, no internal JWT, no workload certificate
    EP->>API: forwarded
    Note over API: the provider authenticates OUR organization<br/>and applies ITS authorization model to that client
    API-->>EP: 201 {refund_id: re_88213}
    EP-->>SVC: 201
    SVC->>AUD: outbound call recorded: provider, endpoint, idempotency key,<br/>refund_id, AND the originating end-user Principal
```

The idempotency key and the Audit correlation are the two details that make this production-grade rather than illustrative. A network timeout on an outbound money-moving call is indistinguishable from a failure, so retries are inevitable and the key is what makes them safe. And the Audit row is what turns "the payment service issued a refund" into "Priya issued this refund, which became provider refund `re_88213`" — the cross-boundary attribution requirement from [Audit Log](../../part-2-domain-model/11-audit-log/README.md).

### Inbound: webhook arrival, boundary drawn

```mermaid
sequenceDiagram
    autonumber
    participant WHS as Provider webhook sender
    participant IGW as Ingress gateway (DMZ)
    participant WHH as Webhook handler (internal)
    participant SM as Secret manager
    participant DEDUP as Replay store
    participant Q as Work queue
    participant API as Provider API
    participant AUD as Audit store

    Note over WHS,IGW: ── 🌐 PUBLIC INTERNET — the caller is a party we do not control,<br/>and the URL's obscurity authenticates nothing ──
    WHS->>IGW: POST /webhooks/processor<br/>Signature: t=1786512000,v1=5f2a...<br/>body: {"type":"refund.settled","id":"evt_771",...}
    Note over IGW: TLS terminated. RAW body preserved —<br/>a parsed-and-reserialized body will not verify.<br/>Webhook path has its own rate limit.
    IGW->>WHH: forward with raw bytes intact
    WHH->>SM: current + previous webhook signing secret<br/>(both accepted during rotation)
    SM-->>WHH: {secret_v2, secret_v1}
    Note over WHH: ① recompute HMAC-SHA256(secret, "t.rawbody")<br/>compare in CONSTANT TIME against v1,<br/>trying secret_v2 then secret_v1
    alt no secret matches
        WHH-->>IGW: 401 — dropped, nothing parsed further
        WHH->>AUD: verification failure (source ip, event id if present)
    else signature valid
        Note over WHH: ② timestamp within ±5 min?<br/>Otherwise a captured request replays forever
        WHH->>DEDUP: has evt_771 been processed?
        alt already seen
            DEDUP-->>WHH: yes
            WHH-->>IGW: 200 — acknowledge WITHOUT re-applying the effect
        else first time
            DEDUP-->>WHH: no — recorded
            Note over WHH: ③ the payload is DATA, not a decision
            WHH->>API: GET /v1/refunds/re_88213 — confirm authoritative state
            Note over WHH,API: ── 🌐 ORGANIZATIONAL BOUNDARY ── outbound leg,<br/>authenticated with OUR client credential
            API-->>WHH: {status: settled, amount: 42000}
            WHH->>Q: enqueue the state change
            WHH-->>IGW: 200 quickly — slow handlers cause retry storms
            WHH->>AUD: event verified and accepted (event id, provider, secret version)
        end
    end
```

Two secrets are accepted simultaneously in step 4, for the same reason two API keys are: without overlap, rotating the webhook secret drops events, so it is never rotated. And the confirmation call in step 11 is what stops a forged-but-somehow-valid or simply stale event from mutating internal state on the strength of a payload alone.

## Data Shape

Two small structures, both about *managing* external Credentials rather than storing them, because the secrets themselves live in the secret manager.

```
external_credentials            -- metadata only; the secret value lives in the secret manager
  id            uuid PK
  provider      text            -- 'payment_processor'
  environment   text            -- 'prod' | 'staging' — never shared across
  integration   text            -- one credential per integration, not per organization
  key_id        text            -- the provider's visible identifier, for usage attribution
  role          text            -- PRIMARY | SECONDARY — two live rows enable rotation
  scopes        text[]          -- reviewed as a privilege grant, not as configuration
  activated_at  timestamptz
  retire_after  timestamptz     -- drives the rotation schedule

webhook_events                  -- the replay/idempotency guard
  provider      text
  event_id      text            -- the provider's identifier
  received_at   timestamptz
  secret_version text           -- which signing secret verified it
  PRIMARY KEY (provider, event_id)
```

The `role` column is the entire rotation capability: two `PRIMARY`/`SECONDARY` rows mean the four-phase rotation above is expressible, and a schema with one credential per provider quietly makes rotation an outage. `key_id` exists so phase ③ — confirming zero traffic on the old key — is answerable from data rather than from optimism.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Outbound Credential type | Long-lived API key / client-credentials Token with a shared secret / client-credentials with private-key JWT or mTLS | Take the provider's strongest option. Private-key JWT or mTLS client authentication means the provider holds only a public key, so their breach does not yield the ability to impersonate us. |
| Credential storage | Config / environment variable / secret manager with runtime issuance | Secret manager, fetched at runtime by an authenticated workload identity. Everything else ends up in images, CI logs, and Terraform state. |
| Keys across environments | One key, simpler / one per environment per integration | One per environment per integration, ideally per workload. A shared key means staging compromise yields production Privilege at the provider. |
| Rotation | On suspicion only / scheduled with dual-key overlap | Scheduled, with overlap and a verification phase before revoking the old key. Without overlap, rotation is an outage and therefore never happens. |
| Client-credentials Token handling | Fetch per request / cache with proactive refresh | Cache keyed by (client, scope, audience), refresh at ~75% of lifetime with jitter. Per-request fetching makes the provider's token endpoint an availability dependency of every call. |
| Request authentication style | Bearer key / HMAC signing | HMAC where the provider offers it: the reusable secret never crosses the network, and replay and tampering are bounded by the timestamp and body digest. Accept the canonicalization cost. |
| Webhook verification | IP allowlist / signature verification / both | Signature verification always, allowlist as a supplement. Provider IP ranges change, and an allowlist alone authenticates anyone inside that range. |
| Webhook body handling | Parse then verify / preserve raw bytes and verify first | Raw bytes, verified before anything else parses the payload. Re-serialized JSON does not reproduce the signed bytes, and that failure is what tempts teams to disable verification. |
| Webhook processing | Process synchronously / verify then enqueue | Verify synchronously, enqueue, return 200 fast. Slow handlers cause provider retries, which cause duplicate effects unless the replay guard is present. |
| Trusting webhook payloads | Apply the payload / confirm against the provider's API | Confirm anything material. A third party's `"verified": true` is data about their state, not an authorization decision. |
| Egress | Any service may reach any host / allowlist per service identity / proxy that injects the credential | Allowlist at minimum. Credential injection at the proxy is stronger and makes the proxy a high-value target that must be treated as one. |
| End-user identity outbound | Forward the internal Token so the provider can attribute / send an opaque reference | Opaque reference. Nothing that authenticates inside the perimeter crosses outward, and the internal Token's claims are disclosure as well as access. |

## Interview Angle

- "Can you just forward the user's JWT to the third-party API?" is the trap, and the answer is no with a precise reason: that Token authenticates inside our perimeter, and handing it to an outside party gives it — and its logs and subprocessors — internal access. The outbound call uses an organization Credential from a secret manager, and the user appears as an opaque reference.
- Rotation is the fastest way to distinguish people who have operated integrations. The four phases, and specifically the requirement that two keys be live simultaneously and that usage on the old key be confirmed zero before revoking, is the part that gets skipped.
- Client credentials versus authorization code is a reliable probe. The distinguishing facts: no user, no consent, no browser, no refresh Token, and — the important one — Scope is the *entire* privilege surface rather than a cap on a human's, because there is nothing to intersect against.
- The inbound direction is frequently forgotten entirely. Volunteering that an unverified webhook is an unauthenticated write endpoint on the public internet, then naming the four layers (signature over raw bytes, timestamp freshness, replay guard, business validation), is a strong differentiator.
- The raw-body detail is a genuine implementation trap worth naming: frameworks that parse before the handler runs destroy the signed bytes, and the resulting verification failures are what push teams into disabling the check.
- Egress control reframes a compromised service from a general-purpose internet client into one with a small monitorable reach. Mentioning it unprompted shows blast radius is being reasoned about rather than recited.
- A weak answer treats HMAC signing as "the same as an API key but more annoying." The difference is that the reusable secret never crosses the network and a captured signature is worth one request inside the skew window.

## Key Takeaways

- Outbound, the Credential identifies the organization and the far side's authorization model is not ours. The design questions are custody: which component holds it, how it got there, how narrowly it is scoped, and how it rotates without an outage.
- Nothing that authenticates inside the perimeter crosses this boundary outward — no Session cookie, no internal Token, no workload certificate. The end user is represented as an opaque reference, not as a Principal.
- Credentials are fetched at runtime from a secret manager by an authenticated workload identity, which removes the bootstrap secret entirely. One credential per integration per environment, because a shared key means the least-protected environment holds the most-protected environment's Privilege.
- Rotation requires two live credentials, a verification phase confirming zero traffic on the old one, and only then revocation. Without overlap it is an outage and therefore never performed.
- The client-credentials grant has no user, no consent, and no browser. Its Scope set is the whole privilege surface with nothing to intersect against, so scope review *is* privilege review. Prefer private-key JWT or mTLS client authentication over a shared client secret.
- HMAC signing keeps the reusable secret off the network and bounds replay and tampering via a timestamp and body digest. Its real cost is canonicalization, so sign after all mutation, carry a key identifier, and derive per-request keys where the scheme supports it.
- Inbound webhooks are the same relationship reversed and are a public write path. Verify the signature over the raw bytes in constant time, check timestamp freshness, deduplicate by event id, validate the business meaning, then enqueue and return 200 quickly.
- A webhook payload is data, not a decision. Anything material is confirmed against the provider's authoritative API.
- Egress allowlisting per service identity converts a compromised internal service from a general-purpose internet client into one with a small, monitorable reach — and an egress proxy that injects the Credential means the application never holds it.
- Next: [API Gateway and BFF Patterns](../05-api-gateway-and-bff-patterns/README.md) returns to the edge and develops the centralized Enforcement Point in full.

## Further Reading

- RFC 6749 §4.4 — the OAuth 2.0 client-credentials grant; RFC 7523 — JWT client authentication and authorization grants.
- RFC 8705 — OAuth 2.0 mutual-TLS client authentication and certificate-bound access tokens.
- AWS Signature Version 4 signing specification — the reference example of thorough HMAC request signing, including per-request key derivation.
- RFC 9421 — HTTP Message Signatures, the standardization of what most providers previously invented per-API.
