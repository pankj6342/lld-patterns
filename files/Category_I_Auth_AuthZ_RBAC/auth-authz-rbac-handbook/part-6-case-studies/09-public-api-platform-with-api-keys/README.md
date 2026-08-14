# Public API Platform with API Keys

> The reverse direction of case study 4: external developers calling in. A Credential the organization issues, cannot control the custody of, and must be able to scope, rate-limit, rotate, and quarantine without breaking anyone's production integration.

**Depends on:** [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Credential](../../part-2-domain-model/03-credential/README.md), [Scope and Claim](../../part-2-domain-model/09-scope-and-claim/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Service-to-External-Service Auth Architecture](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [API Gateway and BFF Patterns](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md), [Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md)
**Used by:** [Generic Authorization Engine](../12-generic-authorization-engine/README.md)
**Trust relationship:** service-to-external-service, inbound. An external organization's workload authenticates to the platform as *itself* — not as a human. The platform is the verifier, holds the Credential's digest, and controls scoping, rate limiting, rotation, and revocation, but has no visibility into how the holder stores it.

## Core Idea

Being the API key *issuer* inverts every assumption from [Third-Party API Integration](../04-third-party-api-integration/README.md). There, the organization held a Credential and tried to protect it. Here, thousands of external developers hold Credentials the organization issued and will store them in environment variables, in git, in Postman collections, in a Slack message to a colleague, and occasionally in a public repository.

The design consequence: **assume every issued key will eventually leak, and make that a bounded, detectable, recoverable event.** Four mechanisms do that work, and none of them is optional at scale — narrow Scope so a leaked key cannot do everything the account can, per-key rate limits so a leaked key cannot do everything at once, dual active keys so rotation is not an outage, and per-key usage baselines so a leak is noticed by the platform rather than reported by the victim.

The fifth mechanism is knowing when an API key is the wrong Credential entirely. A key identifies the developer's own organization. The moment an integration needs to act on *another* party's data — a marketplace app reading a merchant's orders — a key is structurally wrong, and three-legged OAuth2 is the answer.

## Concept

### The system

A commerce platform's public API. 4,000 registered developer organizations, of which ~600 are actively calling production. Three integration shapes, and they need different Credentials:

| Shape | Example | Whose data | Correct mechanism |
|---|---|---|---|
| First-party backend integration | A merchant's own ERP syncing their inventory | The key holder's own | API key, scoped |
| Marketplace app | An analytics app installed by 900 merchants | Someone else's, per install | OAuth2 authorization code, one Grant per merchant |
| Server-to-server partner | A shipping carrier receiving fulfilment requests | Shared, contractually defined | OAuth2 client credentials + mTLS |

Conflating the first two is the most expensive mistake on this list and gets its own section below.

### Key format is a security design decision

An API key is a long-lived shared secret — the weakest Credential class in [Part II, Chapter 3](../../part-2-domain-model/03-credential/README.md). The format is what recovers some of that ground:

```
sk_live_7Fq2_9d41c8a6f2b34e7590ab1c2d3e4f5061
│  │    │    └── secret: 128+ bits from a CSPRNG
│  │    └── key id (public): indexes the row — enables O(1) lookup and appears in logs
│  └── environment: live | test — different data, different limits, different blast radius
└── type: sk (secret, server-side only) | pk (publishable, safe in a client)
```

Every segment earns its place:

- **The `sk_live_` prefix makes the key machine-detectable.** Secret-scanning services and the platform's own scanners can find it in public repositories and in paste sites, which is how most leaks are actually discovered. An opaque 40-character random string cannot be distinguished from a hash or a UUID, so it is invisible to scanning. Publishing the key format and registering it with scanning providers is a security feature.
- **The embedded key id removes the need to search.** Verification is a primary-key lookup, not a scan of every key's digest.
- **`live` versus `test` separation** means a developer pasting a key into a public tutorial usually pastes a test key, and the platform can enforce that test keys touch only test data.
- **`sk` versus `pk`** encodes the intended custody in the artifact itself, so a scanner can distinguish "a secret in a public repository" from "a publishable key doing its job."

**Storage:** the digest, never the key. But not with bcrypt or Argon2 — and the reason is worth stating because it inverts the standard password advice. Password hashing is deliberately slow because passwords have low entropy and must resist offline brute force. An API key is 128 bits of CSPRNG output, so brute force is not a threat model, and a slow hash on the verification path would cost 50–100 ms on every single API call. The correct choice is a fast keyed hash — HMAC-SHA256 with a server-side pepper held in a KMS — which is preimage-resistant against a database-only compromise and adds microseconds. [Part II, Chapter 3](../../part-2-domain-model/03-credential/README.md)'s framing applies: what the verifier stores is the axis that decides everything, and the entropy of the input decides which digest is appropriate.

### The Principal an API key produces

A key authenticates an *integration*, and the Principal reflects that:

```
Principal {
  sub:      "int_88213"                   // the integration, not a human
  account:  "acct_acme_erp"               // the owning developer organization
  key_id:   "7Fq2"                        // WHICH key — needed for revocation and Audit
  scopes:   ["orders:read", "inventory:write"]
  resource_restrictions: { store_ids: ["st_991"] }
  env:      "live"
  rate_tier: "growth"
  act:      null                          // no delegation — see the OAuth2 section
}
```

Three fields distinguish this from a session Principal. `key_id` is present because an integration typically holds two keys during rotation and the Audit trail must say which one was used. `resource_restrictions` narrows below the account's own reach — a key for one store, not for all of the merchant's stores. And `act` is explicitly null: this integration acts for nobody, which is what makes it the wrong tool for the marketplace shape.

### Scope, and the account-wide key problem

The default that ships everywhere: one key per account, all capabilities. It fails on three axes simultaneously.

| Property | Account-wide key | Scoped key |
|---|---|---|
| Leak consequence | Everything the account can do — read customers, mutate prices, issue refunds, delete data | Only the scoped actions on the scoped resources |
| Blast radius per integration | One key shared by the ERP sync, the reporting script, and a contractor's prototype | Three keys, three scopes, independently revocable |
| Attribution | "The account called this" | "The reporting key called this" — anomaly detection becomes possible |
| Revocation cost | Revoking breaks every integration at once | Revoke one, the others continue |

Scope here is [Part II, Chapter 9](../../part-2-domain-model/09-scope-and-claim/README.md)'s Scope exactly: a claim that narrows what the bearer may do to *less* than the underlying account could. The platform's obligations to make it real:

1. **Scopes are declared at key creation and are immutable.** Widening a key's scope is creating a new key, because a mutable scope means a compromised developer-portal session can widen every existing key silently.
2. **Deny-by-default.** A new endpoint requires a new scope, and existing keys do not gain access to it. This is the single most important property for a platform that ships endpoints continuously.
3. **The scope taxonomy is a public API contract.** Renaming or merging scopes breaks integrations, so the vocabulary gets the same design attention as the endpoints ([Part II, Chapter 5](../../part-2-domain-model/05-permission/README.md)).
4. **Resource restrictions are separate from scopes.** `orders:read` is a capability; "store `st_991` only" is a resource predicate evaluated after the resource loads. Encoding the store id into the scope string produces a combinatorial explosion and a scope vocabulary nobody can read.

### API key or OAuth2 — the decision, not the preference

```mermaid
flowchart TD
    A["An external integration<br/>needs to call the platform"] --> B{"Whose data does it touch?"}
    B -->|"only the caller's own account"| C{"Can the caller keep a secret<br/>server-side?"}
    B -->|"another party's data,<br/>per that party's consent"| D["✅ OAuth2 authorization code<br/>· one Grant per installing merchant<br/>· merchant sees a consent screen<br/>· merchant can revoke independently<br/>· scopes narrowed per install<br/>· short access Token + rotating refresh<br/>(Part III ch.7, Part II ch.10)"]
    C -->|"yes — a backend service"| E["✅ Scoped API key (sk_live)<br/>· simplest thing that works<br/>· or client-credentials if the platform<br/>  wants short-lived bearer tokens"]
    C -->|"no — a browser or mobile app"| F["✅ Publishable key (pk) for<br/>non-sensitive reads only,<br/>+ authorization code + PKCE<br/>for anything user-specific"]
    D --> G{"Is the partner high-trust and<br/>contractually onboarded?"}
    E --> G
    G -->|yes| H["Add mTLS client certificates<br/>and an IP allow-list on top —<br/>the key alone stops being the<br/>only thing standing in the way"]
    G -->|no| I["Key/Token + rate limits +<br/>anomaly detection"]

    J["❌ THE MISTAKE:<br/>a marketplace app collects each merchant's<br/>API key and stores 900 of them"] --> K["· no consent record — the merchant cannot<br/>  see what was granted<br/>· merchant cannot revoke the app without<br/>  breaking their other integrations<br/>· the app's database is now a vault of 900<br/>  account-wide Credentials<br/>· one breach of the app = 900 merchant breaches<br/>· scope is whatever each merchant's key had"]
```

The bottom path is the failure this decision tree exists to prevent, and it is extremely common in young platforms because collecting a key is easier to build than an OAuth2 server. The structural problem is that an API key has no notion of delegation: there is no `act` field, no per-install Grant, no consent record, and no revocation path scoped to one relationship. [Part II, Chapter 10](../../part-2-domain-model/10-grant-and-delegation/README.md)'s Grant is precisely the entity missing, and adding OAuth2 later means migrating 900 relationships that were never recorded as relationships.

### Rate limiting is adjacent to authorization, and per-key is the point

[Part III, Chapter 5](../../part-3-architecture/05-api-gateway-and-bff-patterns/README.md) separates the two: a rate limit is not an Authorization Decision, and a 429 is not a 403. But on a public API the limiter carries security weight for two reasons.

**It bounds a leaked key's throughput.** An attacker with a stolen `orders:read` key and a 100-requests-per-second limit can exfiltrate a large dataset in hours rather than minutes, which is often the difference between detection and completion.

**It stops one tenant of the API from degrading the rest.** Limits are keyed by `key_id` first and `account` second — per-key so a runaway script does not consume the account's whole budget, per-account so 50 keys are not 50× the quota.

The response matters as much as the limit: `429` with `Retry-After`, plus `X-RateLimit-Limit`, `-Remaining`, and `-Reset` headers on *every* response so a well-behaved client can pace itself before being throttled. A platform that only signals the limit by rejecting has guaranteed that its clients will hammer it.

### Rotation without downtime, and quarantine

An integration holds **two** active keys by design ([Part II, Chapter 3](../../part-2-domain-model/03-credential/README.md)'s dual-credential rotation). Rotation is then a four-step process a developer can perform during business hours without an outage: create the second key, deploy configuration preferring it, watch `last_used_at` on the old key go stale, revoke the old key.

`last_used_at` is what makes step three possible and is the single highest-value operational field on the key row. Without it, "is anything still using this key?" is unanswerable, so nobody revokes anything, so keys accumulate forever.

Quarantine is the fast path for a leak:

- Platform scanners or a provider's secret-scanning webhook finds `sk_live_7Fq2...` in a public repository.
- The key is immediately moved to `quarantined` — it now returns `401` with a specific error code (`key_quarantined`, not a generic auth failure) so the developer's logs tell them what happened.
- The account owner is notified through the portal, by email, and — for high-volume integrations — by the account manager.
- Audit records every call made with that key in the 30 days before quarantine, so the developer can assess exposure.

Quarantine rather than deletion, because a deleted key cannot be investigated and because an operator occasionally needs to reverse a false positive.

## Architecture / Flow

### Components, with the platform boundary drawn

```mermaid
flowchart TB
    subgraph EXTD["🌍 EXTERNAL DEVELOPERS — outside our compromise domain"]
        ERP["Merchant's ERP backend<br/>holds sk_live key in ITS secret manager<br/>(custody is invisible to us)"]
        MKT["Marketplace app backend<br/>holds OAuth2 access + refresh Tokens,<br/>one pair per installing merchant"]
        SCRIPT["A contractor's script<br/>holds a separate, narrower key"]
        REPO["🔴 A public repository where<br/>sk_live_7Fq2... was committed"]
    end

    subgraph EDGE["🛡️ OUR EDGE — every inbound crossing terminates here"]
        GW["API Gateway<br/>1 extract credential (header ONLY)<br/>2 authenticate: key_id lookup + HMAC compare<br/>3 coarse scope check for the route<br/>4 rate limit by key_id, then account<br/>5 strip every client-supplied identity header"]
        KCACHE[("Key cache<br/>key_id → {digest, scopes, restrictions,<br/>status, tier} · 30s TTL ·<br/>invalidated on revoke/quarantine")]
    end

    subgraph INT["🏢 INTERNAL NETWORK"]
        KEYS[("Key store<br/>key_id, hmac_digest, account, scopes,<br/>restrictions, status, created_at,<br/>last_used_at, rotated_from")]
        PEPPER["KMS<br/>holds the HMAC pepper —<br/>a DB dump alone cannot verify keys"]
        OA["OAuth2 authorization server<br/>marketplace installs → per-merchant Grants,<br/>consent records, revocation per install"]
        SVCS["Business services<br/>resource-level authorization AFTER the load:<br/>does this order belong to a permitted store?"]
        PDP["PDP<br/>scope ∩ account privilege ∩ restrictions"]
        ANOM["Anomaly service<br/>per-key baseline: endpoint mix, geography,<br/>volume, hour-of-day, error ratio"]
        SCAN["Leak scanner + provider webhooks<br/>matches the published sk_live_ pattern"]
        PORTAL["Developer portal<br/>key creation, rotation, scope selection,<br/>usage dashboards, last_used_at"]
        AUD[("Audit store<br/>every call: key_id, account, scopes,<br/>decision, source ip")]
    end

    ERP -->|"③ Authorization: Bearer sk_live_7Fq2_...<br/>over TLS 1.3 — never in a query string"| GW
    SCRIPT -->|"③ a DIFFERENT key, narrower scopes"| GW
    MKT -->|"③ Authorization: Bearer <access_token><br/>issued per merchant install"| GW
    REPO -.->|"leaked key discovered"| SCAN
    GW --> KCACHE
    KCACHE --> KEYS
    GW --> PEPPER
    GW -->|"② mTLS + internal JWT carrying the<br/>integration Principal + scopes"| SVCS
    SVCS --> PDP
    PDP --> KEYS
    MKT -.->|"③ token refresh"| OA
    OA --> KEYS
    SCAN -->|"quarantine key_id 7Fq2"| KEYS
    KEYS -.->|"invalidate"| KCACHE
    ANOM --> AUD
    ANOM -.->|"auto-quarantine on severe deviation"| KEYS
    PORTAL --> KEYS
    GW -.-> AUD
    SVCS -.-> AUD
```

Four decisions:

**Credential extraction is header-only.** Query-string keys appear in access logs, in referrer headers, in CDN logs, in browser history, and in bug-report screenshots. Accepting them "for convenience" guarantees keys in logs forever, and removing the support later breaks integrations. Refuse from day one.

**The key cache is at the edge with a 30-second TTL and explicit invalidation.** Verification is on the hot path for every request on the platform, so a database round trip per call is not viable ([Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md)). The 30 seconds is the revocation latency for a quarantined key, and quarantine additionally publishes an invalidation so the practical latency is sub-second ([Part IV, Chapter 6](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md)).

**The HMAC pepper lives in a KMS.** A stolen database gives an attacker digests they cannot verify keys against, because computing the digest requires the pepper. This is cheap and it materially changes what a read-only database compromise is worth.

**Resource restrictions are enforced in the services, after the load.** The gateway can check that a key holds `orders:read`; only the order service can check that order `o-8841` belongs to store `st_991`. Same two-depth structure as every other case study in this part ([Part III, Chapter 9](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md)).

### One API call, end to end

```mermaid
sequenceDiagram
    autonumber
    participant ERP as Merchant ERP (external)
    participant GW as API Gateway (our edge)
    participant KC as Key cache
    participant KMS as KMS (pepper)
    participant SVC as order-service
    participant PDP as PDP
    participant ANOM as Anomaly service
    participant AUD as Audit store

    Note over ERP,GW: ══ boundary ③ inbound ══ public internet, TLS 1.3, no session concept
    ERP->>GW: GET /v2/orders?store=st_991&updated_since=...<br/>Authorization: Bearer sk_live_7Fq2_9d41c8a6...
    GW->>GW: parse: type sk · env live · key_id 7Fq2 · secret part
    GW->>KC: lookup 7Fq2
    KC-->>GW: {hmac_digest, account acct_acme_erp, scopes [orders:read],<br/>restrictions {store_ids: [st_991]}, status active, tier growth}
    GW->>KMS: HMAC-SHA256(pepper, presented_secret)
    KMS-->>GW: digest
    GW->>GW: constant-time compare against stored digest ✓
    Note over GW: ── Authentication complete → Principal {sub: int_88213,<br/>account, key_id: 7Fq2, scopes, restrictions, env: live} ──
    GW->>GW: coarse scope check: route /v2/orders GET requires orders:read ✓
    GW->>GW: rate limit: key_id 7Fq2 → 41/100 rps ✓, then account → ✓
    GW->>GW: strip every inbound X-* identity header
    Note over GW,SVC: ══ boundary ② internal ══ mTLS + internal JWT
    GW->>SVC: GET /orders?store=st_991<br/>Bearer {sub: int_88213, account, scopes, restrictions, aud: order-service}
    SVC->>PDP: decide {principal, orders:read, store st_991}
    Note over PDP: effective Privilege = key scopes ∩ account's own privilege<br/>∩ resource restrictions. INTERSECTION, never union
    PDP-->>PDP: st_991 ∈ restrictions ✓ · st_991 owned by acct_acme_erp ✓
    PDP-->>SVC: permit {rule: scoped_key_store_match}
    SVC->>SVC: query WHERE store_id = 'st_991' — predicate, not post-filter
    SVC->>AUD: api.call {key_id 7Fq2, account, orders:read, store st_991,<br/>ip, 200, 84 rows}
    SVC-->>GW: 200 + orders
    GW-->>ERP: 200<br/>X-RateLimit-Limit: 100 · Remaining: 59 · Reset: 1755000060
    GW->>KC: touch last_used_at (batched write — not one UPDATE per call)
    AUD-->>ANOM: stream
    Note over ANOM: baseline for 7Fq2: 2 endpoints, 1 store, EU IPs, 09:00-18:00.<br/>Deviation → score. Severe deviation → auto-quarantine
```

`last_used_at` is written through a batched, coalesced path rather than an update per request — a per-call write on the hottest row in the system is a self-inflicted contention problem, and minute-granularity is entirely sufficient for the question it answers.

### Rotation and quarantine

```mermaid
sequenceDiagram
    autonumber
    participant DEV as Developer (portal)
    participant PORTAL as Developer portal
    participant KEYS as Key store
    participant ERP as Merchant ERP
    participant GW as API Gateway
    participant SCAN as Leak scanner
    participant AUD as Audit store

    Note over DEV,PORTAL: ── planned rotation, no downtime ──
    DEV->>PORTAL: "Rotate key 7Fq2" (session step-up required)
    PORTAL->>KEYS: INSERT key {key_id: 9Kd8, same scopes, same restrictions,<br/>rotated_from: 7Fq2, status: active}
    Note over KEYS: BOTH keys are now active. This is the whole mechanism —<br/>rotation with one active key is an outage, so it never happens
    PORTAL-->>DEV: sk_live_9Kd8_... shown ONCE, never retrievable again
    DEV->>ERP: deploy config preferring 9Kd8
    ERP->>GW: calls with 9Kd8
    DEV->>PORTAL: check last_used_at for 7Fq2
    PORTAL->>KEYS: read
    KEYS-->>PORTAL: 7Fq2 last used 4 days ago → safe to revoke
    DEV->>PORTAL: revoke 7Fq2
    PORTAL->>KEYS: status = revoked
    KEYS-->>GW: cache invalidation published
    PORTAL->>AUD: credential.revoked {key_id 7Fq2, actor, reason: rotation}

    Note over SCAN,KEYS: ── unplanned: the key leaked ──
    SCAN->>SCAN: match on the published sk_live_ pattern in a public repo
    SCAN->>KEYS: status = quarantined {reason: public_exposure, evidence url}
    KEYS-->>GW: invalidate immediately — do not wait for the 30s TTL
    SCAN->>AUD: credential.quarantined {key_id, source, detected_at}
    ERP->>GW: call with the quarantined key
    GW-->>ERP: 401 {"error": "key_quarantined",<br/>"docs": "...", "support_ref": "Q-4471"}
    Note over GW: a SPECIFIC error code, not a generic 401 — the developer's<br/>logs must explain what happened without a support ticket
    SCAN->>PORTAL: notify account owner + surface the exposure report<br/>(every call made with 7Fq2 in the last 30 days)
```

## Code

Verification, where the standard password advice produces the wrong answer.

```java
// ❌ WRONG on two counts.
Optional<ApiKey> found = keys.findAll().stream()                     // 1. scans every key
        .filter(k -> BCrypt.checkpw(presented, k.digest()))          // 2. ~80ms EACH
        .findFirst();
// At 3,000 keys that is minutes per request. Teams "fix" it by storing keys
// in plaintext, which is the actual disaster this was meant to avoid.

// ✅ RIGHT — the key id makes it a primary-key lookup, and because the secret
// is 128 bits of CSPRNG output (not a human-chosen password) a fast keyed
// hash is the correct primitive: preimage-resistant against a DB-only
// compromise, microseconds on the hot path.
ParsedKey pk = ApiKeyFormat.parse(header);          // sk | live | key_id | secret
ApiKey k = keys.findByKeyId(pk.keyId())             // O(1), indexed
        .orElseThrow(AuthenticationFailedException::new);
byte[] digest = kms.hmacSha256(PEPPER_KEY_ID, pk.secretBytes());   // pepper never in the DB
if (!MessageDigest.isEqual(digest, k.digest()))     // constant time
    throw new AuthenticationFailedException("key mismatch");
if (k.status() != ACTIVE)                            // revoked | quarantined | expired
    throw new AuthenticationFailedException(k.status().errorCode());   // specific code
Principal p = Principal.forIntegration(k);           // scopes + restrictions, act = null
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| One account-wide key with full access | It is the simplest thing to ship | A leak is a total account compromise, and no integration can be revoked independently |
| Mutable key scopes | The portal has an edit form | A compromised portal session silently widens every existing key |
| Keys accepted in query strings | "Convenient for testing" | Keys permanently in access logs, CDN logs, and referrer headers. Removing support later breaks clients |
| Keys stored in plaintext | Needed for the "show my key" feature | A database read is every customer's Credential. Show it once at creation and never again |
| bcrypt/Argon2 on the verification path | Correct advice for passwords, applied to the wrong input | 80 ms per request, then someone "optimizes" by storing plaintext |
| Digest with no pepper | The digest seems sufficient | A read-only database compromise yields verifiable keys |
| No key prefix | A random string looks fine | Undetectable by secret scanners, which is how most leaks are actually found |
| No `live`/`test` separation | One environment is simpler | Production keys in tutorials, blog posts, and public sandboxes |
| No `last_used_at` | It is one more write | "Is anything still using this key?" is unanswerable, so nothing is ever revoked |
| `last_used_at` written per request | Correctness instinct | Contention on the hottest row on the platform. Batch it |
| One active key at a time | Rotation "should" be atomic | Rotation is an outage, so keys are never rotated |
| Generic `401` for a quarantined key | It is technically an auth failure | The developer cannot distinguish a leak response from a typo, so they open a ticket instead of fixing it |
| Rate limits by account only | One quota per customer feels fair | A runaway script consumes the quota their production integration needs |
| No rate-limit headers | The 429 says everything | Clients cannot pace themselves and will hammer until throttled |
| 429 conflated with 403 | Both are rejections | Clients retry a 403 forever or treat a 429 as permanent. They are different conditions |
| API keys used for multi-tenant delegated access | OAuth2 is more work to build | 900 account-wide Credentials in a third party's database, no consent record, no per-install revocation |
| Scope strings encoding resource ids | It seems more precise | Combinatorial scope explosion and an unreadable vocabulary. Restrictions are a separate field |
| Resource restrictions checked at the gateway only | It is where the key was parsed | The gateway cannot know which store owns order `o-8841` |
| No expiry option on keys | Developers dislike expiry | Keys from decommissioned integrations stay valid for years |
| No per-key anomaly baseline | Volume monitoring exists | A stolen key used from a new continent at 3 a.m. against a new endpoint mix looks like ordinary traffic in aggregate |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Credential type for first-party backends | API key / client-credentials Token / mTLS | Scoped API key. Simplest correct thing for the 600 developers who just need one, with client-credentials offered for those who want short-lived bearers |
| Credential for multi-tenant apps | Collected API keys / OAuth2 authorization code per install | OAuth2, always. There is no way to bolt consent, per-install revocation, and delegation onto a key |
| Key storage | Plaintext / slow hash / fast keyed hash with a KMS pepper | HMAC-SHA256 with a KMS pepper. The input is high-entropy, so slow hashing buys nothing and costs the hot path |
| Key format | Opaque random / structured with type, env, and key id | Structured and published. Scannability is a security feature, and the key id makes verification a point lookup |
| Scope model | Account-wide / per-key scopes plus separate resource restrictions | Per-key scopes plus restrictions. Two different questions, two different fields |
| Scope mutability | Editable / immutable, rotate to change | Immutable. Editable scopes make the portal a privilege-escalation surface |
| Key expiry | Never / optional / mandatory with renewal | Optional by default, mandatory for elevated scopes such as `payments:write`. Mandatory everywhere would be ignored or worked around |
| Active keys per integration | One / two | Two. This is what makes rotation a business-hours task instead of an outage |
| Verification caching | None / 30 s TTL with explicit invalidation | Cached with invalidation. Per-call database verification does not survive platform scale |
| Rate-limit keying | Account / key / key then account | Both, key first. Isolates integrations from each other inside one account |
| Leaked-key response | Delete / quarantine with a specific error | Quarantine. Preserves forensics, allows reversal, and tells the developer what happened |
| Anomaly response | Alert only / auto-quarantine on severe deviation | Auto-quarantine above a high threshold, alert below it. A stolen key's exfiltration window is measured in minutes |
| High-trust partners | Key only / key plus mTLS plus IP allow-list | Layered for named partners. The key stops being the only thing between the internet and the data |
| Publishable keys | Do not offer / offer with read-only non-sensitive scope | Offer, clearly marked, and enforce that `pk` keys can never hold write or PII-reading scopes |

## Interview Angle

- "Design an API key system" is answered shallowly with generate-store-compare. The expected depth is scoping, per-key rate limits, dual-key rotation, and leak detection — the four mechanisms that assume the key *will* leak.
- The hashing question is a genuine discriminator: bcrypt is right for passwords and wrong here, because 128 bits of CSPRNG output has no brute-force threat model and the verification is on every request. Candidates who reach for bcrypt reflexively have not separated the two cases.
- "How does a developer rotate a key without downtime?" Two simultaneously-active keys plus `last_used_at`. A candidate who describes create-then-immediately-delete has described an outage, which is why real keys are never rotated.
- Expect "a marketplace app wants to read 900 merchants' orders. What do you issue?" OAuth2 with a Grant per install. Collecting 900 API keys is the wrong answer and the reasons — no consent record, no per-install revocation, a third-party vault of account-wide Credentials — are the answer's substance.
- "How do you find out a key leaked?" Publish and register the key prefix so scanners can match it, plus per-key usage baselines. Waiting for the customer to notice is the default and is not a mechanism.
- Naming the query-string prohibition, the specific `key_quarantined` error code, and `X-RateLimit-*` headers on every response are three small details that read as having operated a public API.

## Key Takeaways

- Being the issuer means assuming every key leaks. The design goal is bounded, detectable, recoverable — not prevented.
- Key format is security design: a published prefix makes leaks machine-detectable, an embedded key id makes verification a point lookup, `live`/`test` separation limits what a pasted key touches, and `sk`/`pk` encodes intended custody.
- Store an HMAC digest with a KMS-held pepper, not a slow password hash. The input is high-entropy, brute force is not the threat, and the verification is on every request.
- Scope narrows a key below the account's own reach, is immutable, is deny-by-default for new endpoints, and is separate from resource restrictions — which are evaluated in the service after the load.
- Two active keys per integration, plus `last_used_at`, is what makes rotation a business-hours task. With one active key, rotation is an outage and therefore never happens.
- Rate limits are keyed per key and then per account. They are not Authorization Decisions, but they bound a stolen key's throughput and isolate integrations from each other.
- Leak response is quarantine, not deletion, with a specific error code so the developer's own logs explain the failure, plus an exposure report of what the key did.
- An API key identifies the holder's own organization and has no delegation semantics. The moment an integration acts on another party's data, OAuth2 with a per-install Grant is the only correct answer, and retrofitting it later means migrating relationships that were never recorded.
- Next: [Bank-Grade MFA and Step-Up Auth](../10-bank-grade-mfa-and-step-up-auth/README.md) — back to a human, where the question is not whether they are authenticated but whether they are authenticated *enough for this action*.
