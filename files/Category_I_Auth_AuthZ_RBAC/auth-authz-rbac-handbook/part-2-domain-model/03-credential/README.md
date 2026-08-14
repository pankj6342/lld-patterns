# Credential

> The only thing that ever crosses the boundary. Four questions decide everything about it: what the verifier stores, who is able to verify it, what rotating it costs, and what a compromise cascades into.

**Depends on:** [Principal](../02-principal/README.md), [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md)
**Used by:** [Session](../07-session/README.md), [Token](../08-token/README.md), [Audit Log](../11-audit-log/README.md), [Part IV — Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md), [Part VI — IoT Device Identity](../../part-6-case-studies/11-iot-device-identity-and-provisioning/README.md)
**Trust relationship:** all three — the Credential *type* is what differs between them, and the table below is organized so each row states which relationship it belongs to

## Core Idea

A **Credential** is something a party presents to prove control of an Identity. [Part I, Chapter 3](../../part-1-foundations/03-authentication-models/README.md) classified the mechanisms; this chapter models the Credential as a domain entity — one with an owner, a type, a storage location on each side, an enrolment event, a rotation obligation, and a compromise procedure.

Modelling it as an entity rather than as a column on a user record is what makes three things expressible: an Identity holding several Credentials of different strengths, each independently revocable; rotation as a normal state transition rather than an outage; and a compromise that cascades to every artifact the Credential produced. Systems that store a `password_hash` column and nothing else have modelled one Credential of one type with no lifecycle, and every one of those three capabilities has to be bolted on later.

## Concept

### An Identity holds many Credentials, each independently revocable

The cardinality is `1 : N`, and every real system already needs it: a human with a password, two passkeys, and a TOTP seed; a workload with a current certificate and a next certificate during rotation; an organization with two live API keys because rotation without overlap is an outage.

```mermaid
flowchart LR
    ID["Identity u_5512<br/>(Priya, employee)"]
    ID --> C1["Credential: password<br/>type: PASSWORD<br/>verifier holds: Argon2id digest<br/>strength: weak, phishable"]
    ID --> C2["Credential: passkey (laptop)<br/>type: WEBAUTHN<br/>verifier holds: public key + counter<br/>strength: phishing-resistant"]
    ID --> C3["Credential: passkey (phone)<br/>type: WEBAUTHN<br/>verifier holds: public key + counter<br/>strength: phishing-resistant"]
    ID --> C4["Credential: TOTP<br/>type: TOTP_SEED<br/>verifier holds: the seed itself<br/>strength: symmetric, cloneable"]
    C2 --> AMR["Which Credential was used<br/>determines the Principal's amr,<br/>which determines what Policies permit"]
    C4 --> AMR
```

The last edge is the reason this cardinality is not bookkeeping. The Credential *used* for a given authentication determines the `amr` claim on the resulting [Principal](../02-principal/README.md), which determines whether a step-up-gated Policy permits the action. `amr` is only expressible if the system knows which of an Identity's several Credentials was presented — which requires them to be distinct entities with types, not a set of nullable columns.

The corollary: losing a laptop revokes one Credential, not the Identity. Deleting the TOTP seed leaves the passkeys intact. And an Identity's *strongest available* Credential is meaningless as a security property if a weaker one remains enrolled and accepted — an account with a passkey and a still-valid SMS recovery path is an SMS-strength account, which is the recovery argument from [Part I, Chapter 3](../../part-1-foundations/03-authentication-models/README.md) restated as a domain invariant: **the effective strength of an Identity is the strength of its weakest enabled Credential, including recovery paths.**

### What the verifier actually stores — the axis that decides everything

The question is not "what is the Credential" but "what sits in the store, and what can someone who steals the store do with it." Three answers, and they are not close in consequence.

| Verifier-side artifact | Credential types | If the store leaks, the attacker… | Verifiable by | Relationship |
|---|---|---|---|---|
| **A one-way derivation** — cannot reproduce the secret without work | Password (Argon2id/bcrypt/scrypt digest), hashed API key, hashed refresh Token | …must crack it offline, per record, at a cost set by the hashing parameters. Weak passwords fall; strong ones may not | Only the store holder | UI-to-service; service-to-external-service (keys) |
| **The secret itself** — symmetric | TOTP seed, HMAC shared secret, symmetric JWT signing key (`HS256`), API key stored in plaintext | …authenticates immediately as every affected Identity, and can also **forge** new proofs. No cracking needed | Anyone holding the shared secret — who can therefore forge | UI-to-service (TOTP); service-to-external-service (HMAC) |
| **A public key** — asymmetric | WebAuthn credential, X.509 certificate, `RS256`/`ES256` verification key | …gains nothing. The public key is not secret and cannot produce a valid proof | Anyone holding the public key — who cannot forge | UI-to-service (passkeys); service-to-service (mTLS) |

This table is the domain model's single most consequential distinction, and it has a name worth using precisely: **a symmetric Credential makes the verifier set and the forger set identical.** A party that can check a TOTP code can generate one. A party that can verify an HMAC signature can sign a new request. A party that can validate an `HS256` JWT can mint one for any subject, including an administrator.

Two design rules follow directly, and both are architectural rather than cryptographic:

**Symmetric verification cannot be distributed.** Giving nineteen services the shared secret so each can verify locally has given nineteen services the ability to forge. This is why internal Token signing is asymmetric — the issuer holds the private key in a KMS, and every verifier holds only the public key ([Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md)). An architecture that "scales JWT verification" by distributing an `HS256` secret has distributed the minting capability, and the algorithm-confusion attack in [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) exists precisely because a verifier that accepts either mode can be pushed into the symmetric one.

**Asymmetric Credentials are the only ones where the verifier is not also a liability.** A relying party holding ten million WebAuthn public keys has a database worth nothing to an attacker. A relying party holding ten million TOTP seeds has a database worth as much as the accounts themselves. That difference — not the strength of the authentication ceremony — is why the asymmetric row is the direction the industry has moved.

### Credential is not Token, and the boundary is the verification event

Both are artifacts presented on a request; the domain distinction is which side of Authentication they sit on. A **Credential** is *verified*, once, and its verification produces an authenticated Principal. A [Token](../08-token/README.md) is *issued*, as a consequence, and stands in for that verification on subsequent requests.

The distinction survives the awkward cases, which is the test of a definition:

- An **API key** is a Credential. It is verified on every request, and no Session or Token is issued — the relationship is stateless by construction, so the Credential is re-presented indefinitely. This is exactly why a leaked key is unbounded: there is no issued artifact whose expiry limits it.
- A **refresh Token** is an issued artifact that behaves like a Credential: it is presented to the issuer, verified against server state, and exchanged for something else. Modelling it as a Credential (hashed at rest, single-use, rotatable, revocable) rather than as a Token is what produces the correct handling — reuse detection, family revocation — described in [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md).
- A **client secret** in an OAuth2 client-credentials flow is a Credential; the access Token it yields is a Token. Conflating them produces the common bug of caching nothing and re-authenticating on every call, or of treating the access Token as long-lived because the secret is.

### Rotation is a lifecycle state, not a maintenance task

Every Credential type has a rotation story, and the ones that get rotated in practice are the ones where rotation does not require a synchronized cutover. That is a *modelling* property: rotation is only operationally possible if the domain permits two Credentials of the same type to be simultaneously valid for one Identity.

```mermaid
flowchart LR
    E["Enrolled<br/>created, not yet used;<br/>proof-of-possession verified<br/>at enrolment"] --> A["Active<br/>accepted by verifiers;<br/>last_used_at advancing"]
    A --> RO["Rotating<br/>successor Enrolled and Active;<br/>BOTH accepted —<br/>this overlap is what makes<br/>rotation not an outage"]
    RO --> RE["Retired<br/>no longer accepted;<br/>metadata retained for audit"]
    A --> RE
    A --> CO["Compromised<br/>immediately not accepted,<br/>plus cascade to every<br/>artifact it produced"]
    RO --> CO
    E --> EX["Expired<br/>never activated<br/>within enrolment window"]
    A --> EX2["Expired<br/>natural end of validity<br/>(certificates, time-boxed keys)"]
```

The `Rotating` state is the whole point. Without it, rotation means "invalidate the old and deploy the new in the same instant across every consumer," which cannot be done safely, is therefore deferred, and is why long-lived API keys are years old in practice. With it, rotation is: enrol the successor, deploy consumers onto it, observe that the predecessor's `last_used_at` has stopped advancing, retire the predecessor. Each step is independently reversible.

Rotation cost differs enormously by type, and the cost is what predicts whether it happens:

| Credential type | Rotation mechanism | Realistic cadence | Why |
|---|---|---|---|
| Workload certificate (mTLS) | Automated issuance by the mesh CA; the application never sees it | Hourly | Fully automated, zero human involvement, overlap inherent in certificate validity windows |
| Internal Token signing key | New key published to JWKS alongside the old; issuer switches; old key retired after max Token lifetime | Weekly to monthly | Overlap is native to JWKS — verifiers select by `kid` |
| Password | User-initiated change | Only on suspicion — scheduled rotation is not recommended ([Part I, Chapter 3](../../part-1-foundations/03-authentication-models/README.md)) | Forced rotation drives predictable mutations |
| Passkey | Enrol a second authenticator, then remove the first | On device change | Multi-credential enrolment is the design's normal state |
| External API key | Provider must support two live keys; consumer deploys onto the new one | Quarterly at best, often never | Requires provider support *and* coordinated deployment |
| HMAC shared secret | Verifier accepts both secrets during overlap; caller signs with the new one | Rarely | Symmetric, so overlap means two forging parties for the window |

The row that stands out is the external API key: the only one where rotation depends on a party the organization does not control. If the provider offers a single key slot, rotation *is* an outage, and the honest design response is to treat the key as high-value standing Privilege — narrow scope, secret manager, source restriction, monitoring — rather than to write a rotation policy that will not be followed.

### Compromise is a different transition from rotation

Rotation is planned and overlapping. Compromise is immediate, non-overlapping, and — the part usually missing from the model — **cascading**. A compromised Credential invalidates not only itself but every artifact its verification produced.

```mermaid
flowchart TB
    C["Credential marked Compromised"]
    C --> S1["1. Stop accepting it — immediately,<br/>no overlap, no grace period"]
    S1 --> S2["2. Revoke every Session created by it<br/>(sessions carry the credential id used)"]
    S2 --> S3["3. Revoke every refresh Token in those Sessions,<br/>and denylist derived access Tokens by jti<br/>or bump the privilege version"]
    S3 --> S4["4. Re-evaluate Grants created while it was<br/>in the attacker's hands —<br/>a self-granted Role survives the credential's death"]
    S4 --> S5["5. Audit sweep: every decision made under<br/>Principals derived from it, in the exposure window"]
    S5 --> S6["6. Enrol a replacement through a path that<br/>does not depend on the compromised Credential"]
    S6 --> S7["7. Notify — the Identity's owner, and,<br/>for an organization Credential,<br/>the external party"]
```

Step 4 is the one that is skipped and the one that matters most. An attacker holding a Credential long enough to use `role:assign` has created a second, independent access path — a new [Grant](../10-grant-and-delegation/README.md), a new service account, a new enrolled passkey — that survives the original Credential's revocation entirely. This is the privilege-minting Permission problem from [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md), and the domain model supports it only if Grants and Credential enrolments record *which Credential authenticated the actor who created them*. That single provenance field is what turns an unbounded investigation into a query.

Step 2 depends on a similarly small modelling decision: a Session must record the `credential_id` used to establish it. Without it, "log out every session created with the leaked password, but leave passkey sessions alone" is not a query anyone can write, and the response degrades to terminating every session for the Identity — which is acceptable for one user and unacceptable when a provider-side breach affects a million.

## Architecture / Flow

### Dual-credential rotation, drawn

The mechanism that makes rotation routine, for the case that needs it most — an outbound Credential to an external service, where the verifier is not ours.

```mermaid
sequenceDiagram
    autonumber
    participant OPS as Operator / automation
    participant SM as Secret manager
    participant PS as Payment service
    participant PP as Payment processor

    Note over PS,PP: ── third-party infrastructure boundary ──
    Note over PS: steady state: signing with key A
    OPS->>PP: request a second key (key B) — provider must support two live slots
    PP-->>OPS: key B issued — A and B both valid at the processor
    OPS->>SM: store key B as the "next" version
    Note over SM: both versions retrievable — no deploy has changed yet
    PS->>SM: fetch current credential (still A)
    PS->>PP: request signed with key A
    OPS->>SM: promote B to current
    Note over PS: next credential refresh picks up B —<br/>no restart, no synchronized cutover
    PS->>SM: fetch current credential (now B)
    PS->>PP: request signed with key B
    Note over OPS,PP: observe key A's last_used_at stops advancing
    OPS->>PP: revoke key A
    Note over OPS: A retired. Metadata kept: created, first_used,<br/>last_used, retired_at, by whom, why
```

Three properties of this flow are the reason it works, and each is absent in the systems where key rotation never happens: the overlap window is explicit and observable, the cutover is a data change rather than a deployment, and the decision to retire the predecessor is evidence-based (`last_used_at` stopped moving) rather than scheduled and hopeful.

The same shape applies inward, with the roles reversed: an organization issuing API keys to its own customers ([Case Study 9](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)) must offer two live key slots for exactly this reason, and a platform that offers one has guaranteed its customers never rotate.

## Data Shape

Metadata about the Credential is durable and queryable; the secret material itself is either a one-way derivation, a public key, or a reference into a KMS or secret manager — never a readable column.

```
credentials
  id              uuid PK
  identity_id     uuid FK        -- an Identity holds many
  type            text           -- PASSWORD | WEBAUTHN | TOTP_SEED | X509 | API_KEY | HMAC_SECRET
  verifier_data   bytea/text     -- digest, public key, or KMS key reference. NEVER a plaintext secret
  status          text           -- ENROLLED | ACTIVE | ROTATING | RETIRED | COMPROMISED | EXPIRED
  label           text           -- "MacBook passkey", "prod-key-B" — humans must recognize it
  enrolled_at     timestamptz
  last_used_at    timestamptz    -- the field that makes evidence-based retirement possible
  expires_at      timestamptz    -- null for passwords, hours for certs
  supersedes_id   uuid FK        -- the predecessor during rotation
  retired_at      timestamptz
  retired_reason  text           -- ROTATED | USER_REMOVED | COMPROMISED | IDENTITY_DISABLED
```

The columns worth defending: `last_used_at` converts credential pruning and rotation completion from a judgement call into a query, and it is the same usage-driven-pruning idea Privilege uses. `supersedes_id` makes the overlap window an explicit, auditable relationship rather than two unrelated rows. `label` is not cosmetic — a user asked to remove a compromised device must be able to tell which entry it is. And `retired_reason` distinguishes routine rotation from compromise in the historical record, which is the difference between a clean audit and a six-month reconstruction.

Retention is the one non-obvious rule: rows are retired, never deleted. A deleted Credential row orphans every Audit record and every Grant that referenced it, and the provenance question from step 4 of the compromise cascade — *which Credential authenticated the actor who created this Grant* — becomes unanswerable.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Credential storage model | Columns on the Identity record / a `credentials` table with a type | Separate entity. Columns cannot express multiple passkeys, a rotation overlap, per-Credential revocation, or `amr` — and every one of those is required eventually. |
| Symmetric vs asymmetric for anything verified in more than one place | Shared secret (simple, no key distribution) / asymmetric with published public keys | Asymmetric. Distributing a symmetric secret to N verifiers creates N forgers. This is the reason internal Token signing uses `RS256`/`ES256` and not `HS256`. |
| Verifier-side password storage | Fast hash with salt / memory-hard KDF (Argon2id) with tuned parameters | Memory-hard. The parameters are the only thing standing between a store leak and immediate mass takeover, and they should be reviewed as hardware improves. |
| API key at rest on the verifier | Plaintext (allows display and support lookups) / hashed | Hashed, with a short display prefix stored separately. A plaintext key store is a store of live Credentials for every customer; the support-lookup convenience is not worth it. |
| Rotation overlap | Single active Credential / two simultaneously valid | Two. Without overlap, rotation is a synchronized cutover, therefore deferred, therefore never done. Overlap is the difference between a policy and a practice. |
| Compromise response scope | Revoke the Credential / revoke plus cascade to Sessions, Tokens, and Grants created under it | Cascade. A Credential revocation that leaves a self-granted Role in place has not ended the access, and this is the standard post-compromise persistence mechanism. |
| Retiring unused Credentials | Manual review / driven by `last_used_at` | Data-driven. Unused Credentials are pure standing risk, and a query is more reliable than a quarterly meeting. |
| Recovery path strength | Email or SMS reset for convenience / a Credential at least as strong as the primary | At least as strong. The effective strength of an Identity is its weakest enabled Credential, and recovery paths are Credentials. |

## Interview Angle

- "Who is able to verify this Credential?" is the question this chapter installs, and the three-way answer — only the store holder, anyone with the shared secret (who can therefore forge), anyone with the public key (who cannot) — should immediately produce the architectural conclusion about whether verification can be distributed.
- Asked how to store passwords, a complete answer is Argon2id with tuned parameters, a per-record salt, constant-time comparison, and — the part usually missed — that the digest is *one* Credential among several and the account's real strength is set by its weakest enabled one, recovery included.
- "How do you rotate an API key without downtime?" tests whether rotation has been modelled at all. The answer requires two simultaneously valid Credentials, a cutover that is a data change rather than a deploy, and retirement driven by observing `last_used_at`.
- The high-signal follow-up is the cascade: "the password leaked and you rotated it — are you done?" No. Sessions established with it, refresh Tokens inside them, and any Grants or Credential enrolments the attacker created must all be handled, and the last of those survives the rotation entirely.
- Naming `HS256`-shared-secret distribution as an architectural error — because it hands minting capability to every verifier — is a stronger answer than reciting the `alg: none` attack, and it explains why the attack matters.
- A weak answer treats a refresh Token as "just another token." It behaves as a Credential: hashed at rest, single-use, revocable, with reuse detection as a theft signal.

## Key Takeaways

- A Credential is a first-class entity with an owner, a type, a status, and a rotation relationship — not a column on the Identity record. The `1 : N` cardinality is what makes `amr`, per-device revocation, and rotation overlap expressible.
- What the *verifier* stores decides the consequence of a store breach: a one-way derivation forces offline cracking, a symmetric secret grants immediate authentication *and* forgery, a public key grants nothing.
- Symmetric Credentials make the verifier set and the forger set identical, so symmetric verification cannot be safely distributed. This is the reason internal Token signing is asymmetric.
- An Identity's effective strength is the strength of its weakest enabled Credential, including every recovery path. A passkey account with SMS recovery is an SMS-strength account.
- Rotation requires two simultaneously valid Credentials. Without that overlap it is a synchronized cutover, which is why single-slot API keys are never rotated in practice.
- Compromise is not rotation: it is immediate, non-overlapping, and cascades to Sessions, refresh Tokens, derived access Tokens, and — critically — any Grants or Credential enrolments the attacker created, which survive the original Credential's revocation.
- Credential rows are retired, never deleted: they are the provenance anchor for Audit records and for the "which Credential authenticated the actor who created this Grant" question.
- Next: [Role](../04-role/README.md) — the first Catalog entity, and the reason privilege can be granted and revoked in bulk.
