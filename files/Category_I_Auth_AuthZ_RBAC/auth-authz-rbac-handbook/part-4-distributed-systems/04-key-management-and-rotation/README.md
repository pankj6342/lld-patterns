# Key Management and Rotation

> Rotation is forward-looking. A new key changes what will be signed from now on and does nothing to what was already signed — which is why short Token lifetimes are what make key rotation a routine operation instead of a mass logout.

**Depends on:** [Credential](../../part-2-domain-model/03-credential/README.md), [Token](../../part-2-domain-model/08-token/README.md), [Service-to-External-Service Auth Architecture](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [mTLS and Service Identity](../02-mtls-and-service-identity/README.md), [Token Propagation Across Services](../01-token-propagation-across-services/README.md)
**Used by:** [Revocation and Logout Everywhere](../05-revocation-and-logout-everywhere/README.md), [Clock Skew and Token Expiry](../08-clock-skew-and-token-expiry/README.md), [Failure Modes and Fallback](../10-failure-modes-and-fallback/README.md), [Part VI — Public API Platform with API Keys](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md), [Part VI — CI/CD Pipeline Service Accounts](../../part-6-case-studies/07-cicd-pipeline-service-accounts/README.md)
**Trust relationship:** all three. A signing key is the one component every relationship depends on simultaneously: the same issuer key validates a browser user's access Token, an internal hop's audience-scoped Token, and — where the organization is the API provider — an external client's credential.

## Core Idea

Every claim this book trusts is trusted because a key signed it. That makes the key set the highest-leverage material in the architecture: possession of the internal issuer's private key mints a valid [Principal](../../part-2-domain-model/02-principal/README.md) for *any* Identity, accepted by every service that trusts the issuer, and no per-request check detects it because the Tokens are genuinely valid ([Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)).

Two structural facts organize everything that follows. First, **rotation is an overlap, never a cutover**: multiple keys are simultaneously valid for verification while exactly one is used for signing, and the `kid` header plus a cached JWKS is the mechanism that makes this work without coordinating a deploy. Second, **rotation is forward-looking**: replacing the signing key does not invalidate already-issued Tokens, which continue to verify against the retained old public key until they expire. Retroactive invalidation is a *different* operation — removing the old key from the JWKS — and it logs out everyone holding a Token signed with it, at once.

## Concept

### The key inventory, ranked by blast radius

A design that says "we rotate our keys" without enumerating them has rotated the easy ones. The realistic inventory, with what each one's compromise buys:

```mermaid
flowchart TB
    subgraph CATASTROPHIC["💥 UNBOUNDED BLAST RADIUS — compromise mints trust the whole system accepts"]
        K1["Internal issuer signing key<br/>→ any Principal, any Identity, any tenant,<br/>accepted at every hop.<br/>Genuinely valid Tokens — undetectable per request.<br/>Custody: KMS/HSM, non-exportable. Rotate: 90 days."]
        K2["Mesh root CA key (ch.2)<br/>→ any workload identity in the trust domain.<br/>Custody: HSM or offline. Signs intermediates only."]
        K3["IdP signing key (federation, Part III ch.6)<br/>→ authenticate as anyone at every federated SP.<br/>Custody: the IdP's HSM — often NOT ours."]
    end
    subgraph WIDE["🔥 WIDE — compromise buys one organization's or one tenant's surface"]
        K4["External provider API keys / client secrets<br/>→ everything that provider permits us.<br/>Custody: secret manager, runtime issuance.<br/>Rotate: dual-key, provider-dependent."]
        K5["Inbound webhook HMAC secrets<br/>→ forge events from a provider we trust.<br/>Custody: secret manager. Rotate: dual-secret window."]
        K6["Refresh-token hashing pepper<br/>→ offline verification of stolen digests.<br/>Rotate: with a re-hash-on-use migration."]
    end
    subgraph NARROW["⚡ NARROW — bounded by design"]
        K7["Workload SVID private keys<br/>→ one workload, ≤ 1 hour (ch.2)"]
        K8["Per-tenant data encryption keys<br/>→ one tenant's data at rest (ch.7)"]
        K9["Session CSRF / cookie signing keys<br/>→ one application's cookie integrity"]
    end
    NOTE["The ranking is the point. Rotation effort should be<br/>proportional to blast radius — and in most organizations it is<br/>inverted: SVIDs rotate hourly and automatically, while the<br/>internal issuer key has not been rotated since it was created,<br/>because rotating it was never rehearsed."]
    CATASTROPHIC -.-> NOTE
```

The inversion in that final note is the common real state. Automated, short-lived credentials rotate constantly because the platform does it. The three keys with unbounded blast radius rotate rarely or never, because rotating them requires a procedure that touches every verifier — which is exactly the procedure this chapter is about making boring.

### Where the private key lives

One decision with two options and a clear position.

| | **In application memory** (loaded from a file or secret manager) | **In a KMS/HSM, non-exportable** |
|---|---|---|
| Signing latency | ~50–200 µs local | 1–10 ms per call, network dependent |
| Throughput ceiling | CPU only | **Provider request quota** — a real and surprising ceiling under internal fan-out |
| Compromise of the host | Key is exfiltrated. The attacker mints Tokens *forever*, offline, undetectably | Attacker can *request signatures* while access persists, and stops the moment the host's credential is revoked |
| Detectability | None — offline minting produces no trace anywhere | KMS audit log shows every signature request, including the attacker's |
| Rotation | Distribute new key material to every signer | Create a new key version; signers reference a handle |
| Verdict | Acceptable only for narrow, short-lived, low-blast-radius keys | **Required for the three unbounded-blast-radius keys** |

The row that decides it is detectability. An exfiltrated key is a permanent, silent capability that survives every subsequent remediation — rotating the host, revoking the service account, redeploying the image — because the attacker holds the material itself. A KMS-held key converts that into a *bounded, logged* capability: the attacker can sign only while they retain access to the calling identity, and every signature they requested is in an audit log that establishes the incident's scope.

The cost is real and must be designed around. KMS signing quotas are the ceiling named in [Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md), and per-hop Token minting multiplies signature requests by internal fan-out. The mitigations, in order: cache exchanged Tokens per `(subject, audience, scope)` as [Chapter 1](../01-token-propagation-across-services/README.md) describes, size internal Token lifetime so one user action does not sign a dozen times, and — where the provider supports it — use a data-key or session-key pattern in which the KMS signs a short-lived intermediate that the issuer then uses locally for a bounded window, accepting a smaller, time-boxed version of the memory-resident risk.

What must not happen: putting the signing key in a config map, an environment variable, a container image, or source control. Each of those is the leaked-API-key failure from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) applied to the single highest-value secret in the system.

### JWKS and `kid` — the mechanism that makes rotation an overlap

The JSON Web Key Set is a public document listing the issuer's currently-valid *public* keys, each with a key identifier. Every Token header names the `kid` it was signed with, and every verifier selects the matching key from its cached copy.

Four rules turn that into a working distributed mechanism:

**Cache aggressively — one hour is the standard.** A verifier that fetches the JWKS per request has made the issuer an availability dependency of *all* traffic, which is the exact coupling stateless verification exists to remove.

**Refresh on an unknown `kid`, with rate limiting and negative caching.** This is what makes a new key usable before the cache expires. It is also an amplification vector: an attacker sending Tokens with random `kid` values triggers a JWKS fetch per request unless unknown identifiers are negatively cached and refreshes are rate-limited to something like one per key per minute.

**Never accept key material from the Token itself.** A `jku` or `jwk` header pointing at a URL or embedding a key is an instruction to trust the attacker's key. The verifier's key source is configured, not discovered per request.

**Pin the algorithm at the verifier.** `alg` is read from configuration, never from the header, which closes `alg: none` and the RS256→HS256 confusion class (RFC 8725).

The `kid` naming choice is small and worth getting right: an opaque random identifier, never a semantic one like `prod-2026-signing`. A semantic `kid` tells an attacker which keys exist, which are old, and when the next rotation is due, and it invites the mistake of verifiers matching on the *name* rather than on the key set.

### Rotation as an overlap, drawn

```mermaid
sequenceDiagram
    autonumber
    participant OP as Operator / automation
    participant KMS as KMS (private keys, non-exportable)
    participant ISS as Token issuer
    participant JWKS as JWKS endpoint
    participant V1 as Verifier — cache refreshed 5 min ago
    participant V2 as Verifier — cache refreshed 55 min ago

    Note over OP,V2: ── PHASE 1 (T+0): publish the new PUBLIC key, sign nothing with it ──
    OP->>KMS: create key version 2 (kid: k9f2)
    KMS-->>JWKS: public key for k9f2 added
    Note over JWKS: keys = [k4a1 (signing), k9f2 (not yet used)]
    V1->>JWKS: scheduled refresh
    JWKS-->>V1: both keys — V1 can now verify k9f2
    Note over V2: still holds only k4a1. It CANNOT yet verify a k9f2 Token.<br/>This is the window that makes ordering non-negotiable.

    Note over OP,V2: ── PHASE 2 (T+1h, one full cache TTL later): switch signing ──
    OP->>ISS: signing key = k9f2
    Note over V2: has refreshed by now — the TTL guaranteed it.<br/>Convergence is bounded by the cache TTL, plus a margin.
    ISS-->>V1: new Tokens carry kid: k9f2
    Note over V1: verifies with k9f2 ✓
    Note over V1: Tokens signed with k4a1 minutes ago STILL VERIFY —<br/>k4a1 remains in the JWKS. Rotation is FORWARD-LOOKING.

    Note over OP,V2: ── PHASE 3 (T+1h + max Token lifetime + margin): retire the old key ──
    OP->>OP: confirm no live Token could still carry kid k4a1<br/>(max issued lifetime has elapsed since Phase 2)
    OP->>JWKS: remove k4a1
    Note over JWKS: keys = [k9f2]
    Note over V1,V2: any straggler Token signed with k4a1 is now rejected —<br/>the intended end state, reached without a single<br/>invalid rejection along the way.

    Note over OP,V2: ── the failure to avoid ──
    Note over OP: Phase 2 before every verifier has k9f2 = valid Tokens rejected<br/>fleet-wide by the verifiers that have not refreshed.<br/>Same ordering error as CA rotation in ch.2.
```

The phase durations are the design content. **Phase 1 → Phase 2 must exceed the JWKS cache TTL**, because that TTL is the convergence bound for verifiers. **Phase 2 → Phase 3 must exceed the maximum Token lifetime**, because that is how long a Token signed with the old key can still legitimately arrive. Two waits, each derived from a number already chosen elsewhere in the design — which is why short Token lifetimes make rotation fast: a 60-second internal Token means Phase 3 can begin a couple of minutes after Phase 2, while a 24-hour Token means the old key must stay published for a day.

### Rotation is forward-looking — and what to do when it must not be

The property is worth stating twice because so much confusion depends on it: **rotating the signing key does not invalidate anything already issued.** Old Tokens carry the old `kid`, the old public key is still in the JWKS, and they verify normally until `exp`. Routine rotation therefore has *zero* user-visible effect, which is exactly what makes it safe to do on a schedule.

Emergency key revocation is the opposite operation and needs to be named separately:

| | **Routine rotation** | **Emergency revocation (key compromise)** |
|---|---|---|
| Trigger | A schedule — 90 days for the issuer key | Suspected or confirmed private-key exposure |
| Old key stays in the JWKS | Yes, until every Token signed with it has expired | **No — removed immediately** |
| Effect on issued Tokens | None | Every Token signed with that key is rejected at once |
| User-visible effect | None | Mass invalidation: everyone re-authenticates simultaneously |
| Secondary risk | None | **Thundering herd against the login path** — the most expensive path in the system ([Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md)) |
| Prerequisite | Automation | The routine path having been rehearsed, so the emergency path is a parameter change rather than an improvisation |

Two things follow. **Login-path headroom is part of the key-compromise response plan**, not an afterthought: invalidating every Token in a system with 500,000 daily actives means a login spike measured in thousands per second against an Argon2 or WebAuthn path. And **a rotation that has never been performed is not a control.** The organization that has never rotated its issuer key does not have a 90-day rotation policy; it has a document, and during an incident it will discover which verifier hardcoded a single key, which service fetches the JWKS once at startup, and which offline consumer never fetches it at all.

### Per-audience and per-purpose key separation

One key signing everything means one compromise reaching everything. Splitting the key set along the boundaries that already exist bounds it:

- **Separate keys per environment.** Non-negotiable. A shared staging/production signing key means a staging compromise mints production Principals, and `iss` validation does not save a verifier that trusts one issuer for both.
- **Separate keys per audience class** — user-facing access Tokens versus internal propagation Tokens versus external partner Tokens. It bounds a compromise to one class and lets the classes rotate on different cadences (internal Tokens live 60 seconds, so their key retires within minutes).
- **Separate keys per tenant** only where a tenant genuinely requires cryptographic isolation and is willing to pay for it. Otherwise the key count becomes a distribution problem worse than the risk it addresses, and tenant isolation is better served by the mechanisms in [Chapter 7](../07-multi-tenant-isolation/README.md).
- **Never one key for signing and encryption.** Different operations, different rotation cadences, and reuse across purposes weakens both.

### Symmetric secrets rotate differently

Asymmetric rotation works because verifiers hold only public material and can hold several. A shared HMAC secret — inbound webhook verification, some partner integrations — has no such structure: the verifier holds the same secret the signer does, so rotation is a coordinated change with a **dual-acceptance window**.

The pattern from [Credential](../../part-2-domain-model/03-credential/README.md) applies directly: accept signatures valid under either the old or the new secret for a bounded overlap, switch signing, then drop the old. Where the far side controls the schedule — a provider's webhook secret — the overlap is dictated by them, and the design requirement is simply that the verifier can hold two secrets at once. A verifier that can hold only one turns every rotation into a window of rejected webhooks, which is why rotation then never happens.

The related position, argued in [Part III, Chapter 4](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md) and restated here as a key-management rule: **dual-key support is the prerequisite for rotation ever occurring.** A credential that cannot be rotated without an outage will not be rotated, and its age will be measured in years.

## Architecture / Flow

### Key material, and who ever sees it

```mermaid
flowchart TB
    subgraph HSM["🔐 KMS / HSM — private keys, non-exportable. Nothing below this line ever holds them."]
        KV1["issuer key v1 — kid k4a1 · state: RETIRING"]
        KV2["issuer key v2 — kid k9f2 · state: ACTIVE for signing"]
        KV3["mesh root CA key · signs intermediates only"]
        LOG[("KMS audit log —<br/>every signature request, by which identity.<br/>This is what bounds an incident's scope.")]
    end
    subgraph ISSUE["🏢 INTERNAL — the only components that can request a signature"]
        ISS["Token issuer / STS<br/>holds key HANDLES, never key bytes.<br/>Its own workload identity is what KMS authorizes."]
        CAI["Mesh intermediate CA<br/>issues 1 h SVIDs"]
    end
    subgraph PUBLISH["Public material — distributed widely, cached everywhere"]
        JW["JWKS endpoint<br/>keys = [k4a1, k9f2]<br/>static hosting / CDN — must not be a<br/>per-request dependency"]
        TB["Mesh trust bundle<br/>watched by every node agent (ch.2)"]
    end
    subgraph VERIFY["🏢 Verifiers — hold PUBLIC material only"]
        V1["orders-service · JWKS cached 1 h, kid-selected"]
        V2["payments-service · JWKS cached 1 h"]
        V3["Edge gateway · JWKS cached 1 h"]
        V4["🏦 External partner verifying OUR Tokens<br/>— fetches our JWKS across an<br/>organizational boundary, on their own schedule<br/>we cannot observe"]
    end

    ISS -->|"sign(header.payload) — request, not retrieval"| KV2
    CAI --> KV3
    KV2 -.-> LOG
    KV1 --> JW
    KV2 --> JW
    KV3 --> TB
    JW -.->|"cached, refreshed on unknown kid"| V1
    JW -.->|cached| V2
    JW -.->|cached| V3
    JW -.->|"── 🌐 crosses an organizational boundary ──<br/>their cache TTL is unknown to us, so key retirement<br/>must allow for it generously"| V4
    NOTE["Read the arrows: private key material has exactly one<br/>consumer (a signature request) and never leaves the box.<br/>Public material has many consumers and is cached everywhere,<br/>which is why adding a key is fast and removing one is slow."]
    VERIFY -.-> NOTE
```

Three properties this fixes. The issuer holds a **handle**, so compromising the issuer host yields the ability to *request* signatures — logged, and revocable by removing the host's KMS access — rather than the key itself. The JWKS is served as static content, because a verifier's hourly fetch must not depend on the issuer being healthy. And the external verifier's arrow is drawn deliberately: once a public key crosses an organizational boundary, **key retirement is bounded by a cache TTL the organization does not control**, so a published-to-partners key stays in the JWKS far longer than an internal-only one.

### The two rotation modes, side by side

```mermaid
flowchart LR
    subgraph ROUTINE["Routine rotation — invisible"]
        R1["publish new public key"] --> R2["wait > JWKS cache TTL"] --> R3["switch signing"] --> R4["wait > max Token lifetime"] --> R5["remove old public key"]
        R6["User-visible effect: none.<br/>Failed verifications: zero.<br/>Cadence: 90 days, automated.<br/>This being boring is the ENTIRE control."]
    end
    subgraph EMERGENCY["Emergency revocation — loud, and rehearsed only if routine was"]
        E1["confirm exposure"] --> E2["publish new key AND<br/>switch signing immediately"] --> E3["remove the compromised key<br/>from the JWKS NOW —<br/>skipping both waits"] --> E4["every Token signed with it<br/>is rejected on the next request"]
        E5["Consequences to plan for:<br/>· simultaneous re-authentication by every user<br/>· login-path CPU spike (Argon2 / WebAuthn)<br/>· in-flight internal calls failing mid-chain<br/>· KMS audit log review to scope the incident"]
        E4 --> E5
    end
    BR["The bridge: the emergency path is the routine path<br/>with both waits set to zero. If the routine path is not<br/>automated and rehearsed, the emergency path is an<br/>improvisation performed under maximum pressure."]
    ROUTINE -.-> BR
    EMERGENCY -.-> BR
```

## Data Shape

Key metadata is small and worth persisting, because "which key signed this" must be answerable long after the key is gone.

```
signing_keys
  kid           text PK        -- opaque, non-semantic; matches the JWT header
  purpose       text           -- USER_ACCESS | INTERNAL_PROPAGATION | PARTNER | WEBHOOK_HMAC
  environment   text           -- never shared across environments
  algorithm     text           -- ES256 | RS256; pinned at verifiers, never read from the header
  kms_key_ref   text           -- a handle. Private material is NEVER a column here
  state         text           -- PENDING | ACTIVE | RETIRING | RETIRED | COMPROMISED
  published_at  timestamptz    -- when the public key entered the JWKS
  activated_at  timestamptz    -- when signing switched to it (must be > published_at + cache TTL)
  retired_at    timestamptz    -- when the public key left the JWKS
```

The `state` column is the operationally load-bearing one, because it distinguishes the four situations that look alike from outside: published but not yet signing (Phase 1), signing (Phase 2), no longer signing but still verifiable (Phase 3 pending), and removed. `COMPROMISED` is a separate state rather than a variant of retired, so an [Audit](../../part-2-domain-model/11-audit-log/README.md) query can identify every Token whose `kid` was later found compromised — the set an incident must assume was forgeable.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Private key custody | Key file / secret manager into memory / KMS or HSM, non-exportable | KMS/HSM for every unbounded-blast-radius key. An exfiltrated key is a permanent, silent, unrevocable minting capability; a KMS-held key is bounded by access and fully logged. |
| Signing algorithm | `HS256` shared secret / `ES256`/`RS256` | Asymmetric whenever more than one party verifies. A shared secret makes every verifier a minter. |
| Algorithm selection at the verifier | Read `alg` from the header / pinned in configuration | Pinned. Reading it enables `alg: none` and RS256→HS256 confusion, both configuration failures rather than cryptographic ones. |
| Key discovery | `jku`/`jwk` header / configured JWKS URI | Configured. A key location supplied by the Token is an instruction to trust the attacker. |
| JWKS caching | Per request / short TTL / 1 hour with unknown-`kid` refresh | 1 hour with a rate-limited, negatively-cached refresh on unknown `kid`. Per-request fetching makes the issuer an availability dependency of all traffic. |
| Rotation model | Cutover at a maintenance window / overlap with `kid` selection | Overlap. A cutover requires coordinating every verifier simultaneously, which is why cutover-based designs never rotate. |
| Phase timings | Fixed intervals / derived from cache TTL and Token lifetime | Derived. Publish→sign must exceed the JWKS TTL; sign→retire must exceed the maximum Token lifetime. |
| Rotation cadence for the issuer key | On compromise only / scheduled, automated | Scheduled and automated at ~90 days. Routine rotation is the rehearsal that makes emergency revocation a parameter change. |
| Key scope | One key for everything / separate per environment, purpose, and audience class | Separate per environment and purpose at minimum. A shared staging/production key means a staging compromise mints production Principals. |
| `kid` naming | Semantic (`prod-2026-signing`) / opaque random | Opaque. Semantic names disclose the key inventory and invite verifiers to match on the name instead of the key set. |
| Emergency mass invalidation | Assume the login path absorbs it / plan headroom explicitly | Plan it. Removing a key logs out everyone at once, into the most expensive path in the system. |
| Symmetric secret rotation | Single secret, swap it / dual-acceptance window | Dual acceptance. A verifier that can hold only one secret makes every rotation an outage, which is why the secret ends up years old. |
| Keys published to external verifiers | Retire on the internal schedule / allow generously for their unknown cache TTL | Allow generously. Once public material crosses an organizational boundary, retirement is bounded by a TTL nobody internal controls. |

## Interview Angle

- The sentence that settles the topic: rotation is forward-looking, so a new signing key changes nothing about already-issued Tokens — which is precisely why short Token lifetimes make rotation cheap and why removing an old key is a *different*, disruptive operation.
- Expect "walk me through rotating your JWT signing key." The complete answer is four phases with derived waits: publish the public key, wait longer than the JWKS cache TTL, switch signing, wait longer than the maximum Token lifetime, remove the old key. Naming *why* each wait exists is the differentiator.
- KMS versus in-memory is best argued on detectability, not on secrecy: an exfiltrated key mints Tokens forever with no trace, while a KMS-held key produces an audit log entry for every signature the attacker requested, which is what scopes the incident.
- Volunteering the unknown-`kid` amplification vector — random `kid` values triggering a JWKS fetch per request unless negatively cached and rate-limited — is a detail that almost nobody raises.
- "What happens if the key leaks?" should lead to two distinct answers: the immediate one (remove from the JWKS, mass invalidation, login-path spike, KMS log review to scope), and the structural one (per-environment and per-purpose keys, 60-second internal lifetimes, KMS custody so exfiltration was not possible in the first place).
- Stating that a rotation never performed is not a control — and that the emergency path is the routine path with the waits set to zero — reframes rotation cadence as incident readiness rather than compliance.
- A weak answer conflates key rotation with revocation. Rotation is forward-looking and invisible; revocation of issued Tokens is [Chapter 5](../05-revocation-and-logout-everywhere/README.md) and is a fan-out problem.

## Key Takeaways

- The internal issuer signing key, the mesh root CA key, and a federated IdP's signing key are the three credentials with unbounded blast radius: each mints trust that everything accepts, and the resulting artifacts are genuinely valid, so no per-request check detects the compromise.
- Rotation effort should be proportional to blast radius, and in most organizations it is inverted — hourly automated SVID rotation alongside an issuer key that has never been rotated because rotating it was never rehearsed.
- Private keys for high-blast-radius purposes belong in a KMS or HSM, non-exportable. The decisive argument is detectability: exfiltration is permanent and silent, while KMS-mediated signing is bounded by access and logged per operation.
- KMS signing throughput is a real ceiling under per-hop Token minting. Mitigate with exchange caching and Token lifetimes sized to a request, not by moving the key into memory.
- `kid` plus a cached JWKS is what makes rotation an overlap rather than a cutover: several keys verify, exactly one signs.
- The two phase waits are derived, not arbitrary — publish→sign exceeds the JWKS cache TTL, sign→retire exceeds the maximum Token lifetime — which is why short Token lifetimes make rotation fast.
- Rotation is forward-looking and invisible. Removing an old public key is the retroactive operation, and it invalidates every Token signed with it at once, producing a simultaneous re-authentication spike against the most expensive path in the system.
- Keys are separated per environment and per purpose at minimum. A shared staging/production signing key means a staging compromise mints production Principals.
- Verifiers pin the algorithm, never read `alg` or a key location from the Token, and negatively cache unknown `kid` values with a rate limit to avoid a trivial amplification vector.
- Symmetric secrets need a dual-acceptance window, and dual-key support is the precondition for rotation ever happening — a credential whose rotation causes an outage will simply not be rotated.
- Once public key material crosses an organizational boundary, retirement is bounded by a cache TTL the organization does not control.
- Next: [Revocation and Logout Everywhere](../05-revocation-and-logout-everywhere/README.md) — invalidating one Principal's access rather than one key's, which is a fan-out problem rather than a cryptographic one.

## Further Reading

- RFC 7517 (JWK) and RFC 7515 (JWS) — the `kid` header and key-set semantics that make overlapping rotation possible.
- RFC 8725 — JWT Best Current Practices: algorithm pinning, `alg: none`, and why `jku`/`jwk` headers are refused.
- NIST SP 800-57 Part 1 — key lifecycle states and cryptoperiod reasoning, which is where "how long may one key sign" gets a defensible answer.
