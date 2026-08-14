# Authentication Models

> Every Credential answers four questions: what is presented, how is it verified, who is *able* to verify it, and what an attacker gets when it leaks. The fourth answer is the design decision.

**Depends on:** [Identity vs Authentication vs Authorization](../02-identity-vs-authentication-vs-authorization/README.md)
**Used by:** [Trust Boundaries](../07-trust-boundaries/README.md), [Threat Model](../08-threat-model-for-authn-and-authz/README.md), [Part II — Credential](../../part-2-domain-model/03-credential/README.md), [Part III — OAuth2/OIDC Flows](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)
**Trust relationship:** all three — the mechanism survey below is organized so that each entry states which relationship it belongs to

## Core Idea

Authentication mechanisms look like a long unordered list — passwords, TOTP, passkeys, magic links, SAML, OIDC, mTLS, API keys, HMAC signatures. They collapse into a short classification once the right axes are used: **is the secret reusable or single-use**, **is it symmetric or asymmetric**, **is it bound to the channel or replayable off it**, and **how many parties must hold it to make verification work**.

That last axis is the one with architectural consequences. A Credential verifiable only by its issuer forces every verification through a central service. A Credential verifiable by anyone holding a public key can be verified at every edge node, in every sidecar, offline. A Credential verifiable by a shared secret can also be *forged* by every party that can verify it — which is why HMAC and API keys behave so differently from certificates despite both being "just a secret."

## Concept

### The four classifying questions

Applied to any mechanism:

1. **What is presented?** A reusable secret, a one-time value, a signature over the request, a proof of possession of a private key, or an assertion signed by a third party.
2. **How is it verified?** Comparison against a stored derivation (password hash), recomputation (HMAC, TOTP), signature verification against a public key (WebAuthn, JWT, X.509), or a lookup in the issuer's own store (API key, opaque token).
3. **Who is able to verify it?** Only the issuer; anyone holding a shared secret (who can therefore also forge); or anyone holding a public key (who cannot forge). This determines whether verification is centralized, distributable, or fully offline.
4. **What happens when it leaks?** The attacker can replay it indefinitely; replay it for a bounded window; replay it only against one specific request; or nothing, because the secret never left the authenticator.

```mermaid
flowchart TD
    Q1{"Does the secret itself<br/>cross the network?"}
    Q1 -->|Yes, reusable| R1["Password, API key,<br/>bearer token, magic link<br/>→ leak = full replay"]
    Q1 -->|Yes, single-use| R2["TOTP code, SMS OTP,<br/>authorization code<br/>→ leak = one-shot, short window"]
    Q1 -->|"No — proof of possession"| Q2{"Is the proof bound to<br/>the request or channel?"}
    Q2 -->|"Bound to request"| R3["HMAC request signature<br/>→ leak of signature = nothing;<br/>leak of key = full forge"]
    Q2 -->|"Bound to channel + origin"| R4["mTLS client cert, WebAuthn<br/>→ private key never transmitted;<br/>phishing-resistant"]
```

The left branch is where nearly all real-world compromise happens, because a reusable secret that crosses the network exists in at least four places at once: the user's or client's memory/storage, the transport, the server's request logs if anyone was careless, and the verifier's store. The right branch is where the industry has been moving for two decades.

### Password-based

**Trust relationship:** UI-to-service.

What is presented: a reusable secret chosen by a human. How verified: the server computes a memory-hard derivation (Argon2id, scrypt, or bcrypt) over the presented value plus a per-record salt and compares against the stored digest in constant time. Who can verify: only the party holding the digest. On leak: complete, indefinite account takeover until the password is changed — and, because humans reuse passwords, takeover of the same person's accounts elsewhere.

Passwords remain the default because they require no enrollment infrastructure, no device, and no recovery path beyond email. Their structural weaknesses are not fixable by policy:

- **Reuse across sites** makes one site's breach every other site's problem, which is exactly the credential-stuffing attack in [Threat Model](../08-threat-model-for-authn-and-authz/README.md).
- **Phishable by construction.** A human cannot distinguish the real login page from a pixel-identical one, and a reusable secret typed into the wrong page is immediately usable by the attacker.
- **Server-side verification means server-side storage**, and a database that holds verifiable material for every Identity is a permanent, high-value target. Memory-hard hashing raises the cost of offline cracking; it does not eliminate it.

Complexity rules and forced rotation have poor evidence behind them and push users toward predictable mutations. The defensible policy set is: a long minimum length, a check against known-breached password corpora, rate limiting and lockout on the verification endpoint, and a second factor for anything that matters. Password *rotation* on a schedule is not on that list.

### MFA and 2FA

A second factor changes the arithmetic: an attacker must now compromise two independent things. The factors are not equivalent, and treating "we have MFA" as a single binary is one of the more expensive simplifications in security engineering.

**TOTP (RFC 6238).** A shared seed is provisioned once (QR code), and both sides derive a 6-digit code from `HMAC(seed, current_30s_window)`. Verified by recomputation; verifiable only by the party holding the seed. On leak of a *code*: a window of at most 30–90 seconds with skew tolerance, single-use if the server records used codes. On leak of the *seed*: a permanent second factor bypass, silently, because the seed is symmetric and cloneable. TOTP is phishable — a code typed into a proxy phishing page is relayed within its window — but it is immune to SIM-based attacks and works offline.

**WebAuthn / passkeys (FIDO2).** The authenticator generates a key pair per relying-party origin, keeps the private key in hardware or an OS keystore, and signs a server-supplied challenge. The server verifies with the public key it registered. Who can verify: anyone with the public key; forgeable by nobody. On leak: there is nothing to leak in transit — the signature is single-use over a random challenge, and the private key never crosses the network.

The property that makes WebAuthn categorically different is **origin binding**: the signature covers the origin the browser actually connected to. A phishing site at `acmе.com` (Cyrillic е) cannot obtain a signature valid for `acme.com`, no matter how convincing the page or how cooperative the user. This is not an incremental improvement over TOTP; it removes the entire phishing class, which is why passkeys are the correct default for new UI-to-service systems and why every remaining factor's role becomes account recovery rather than primary authentication.

**SMS OTP.** A code is sent to a phone number and typed back. It deserves an honest accounting because it remains the most widely deployed second factor and is the weakest one in common use:

- **SIM swap.** The Credential is effectively "control of a phone number," and phone numbers are reassigned by carrier support staff, who are subject to social engineering and bribery. The Identity's second factor is therefore administered by an organization with no relationship to the relying party and no accountability to it.
- **SS7 and network interception.** The signalling protocols used to route SMS between carriers were designed without authentication between operators. Interception at that layer is documented and does not require access to the victim's device.
- **Phishable and relayable.** Like TOTP, a code typed into a proxy page is relayed instantly. Worse, users are conditioned by legitimate systems to read codes out of notifications and type them anywhere they are asked.
- **No origin binding, no channel binding.** The code proves possession of a phone number at a moment in time and nothing about *where* it is being submitted.
- **Delivery is not a controlled dependency.** Latency, international routing failures, and per-message cost create pressure to weaken policy (longer validity windows, "resend" flows that mint parallel valid codes).

The defensible position: SMS OTP is meaningfully better than a password alone — it defeats pure credential stuffing, which is the highest-volume attack — and is unacceptable as the strongest factor protecting high-value operations or as the account-recovery path for accounts otherwise protected by passkeys, because recovery becomes the weakest link and the whole chain is only as strong as it. NIST SP 800-63B has restricted phone-based out-of-band authenticators for exactly these reasons.

**Push-approval.** A notification to an enrolled app that the user approves. Better than SMS (no carrier dependency, cryptographically bound to an enrolled device) but vulnerable to **MFA fatigue**: an attacker with the password sends approval requests repeatedly until the user taps accept. Number matching — the user must type a code shown by the relying party into the app — restores the missing binding and largely closes this.

### Passwordless and magic links

**Trust relationship:** UI-to-service.

A single-use, time-bounded link or code is emailed to the address on record; following it authenticates. What is presented: a high-entropy one-time token in a URL. Verified by lookup against server-held state and immediate consumption. On leak: whoever reads the email authenticates — the Credential *is* email account control.

This is a deliberate delegation of authentication to the email provider, and it is sometimes the right call: the email provider likely enforces stronger authentication than the application would, and the application stores no verifiable secret at all. The costs are real: links leak through forwarded mail, shared inboxes, corporate mail scanners that pre-fetch URLs (consuming the token before the user clicks), and browser history. Mitigations are narrow expiry (minutes), strict single use, binding the link to the browser session that requested it, and never using a magic link as a step-up factor for a privileged action — the whole point of step-up is a *second* independent factor, and email is often the same channel used for password reset.

### Federated and delegated

**Trust relationship:** UI-to-service, with a third party inside the Authentication step.

Rather than verifying a Credential itself, the application trusts an assertion from an identity provider that did. Two dominant protocols:

- **OIDC** (OpenID Connect, an identity layer over OAuth2): the IdP returns an ID Token — a JWT with `iss`, `sub`, `aud`, `exp`, `nonce` — signed with the IdP's private key, verifiable by anyone with the IdP's published JWKS. Modern default for both consumer social login and enterprise SSO.
- **SAML 2.0**: an XML assertion, signed via XML-DSig, delivered by browser POST. Entrenched in enterprise SSO. Its complexity — canonicalization, signature-wrapping attacks, assertion-vs-response signing ambiguity — has produced a long history of implementation vulnerabilities that OIDC's narrower surface largely avoids.

What matters at this level of the book: the application's Credential store disappears, and its Trust Boundary moves. It no longer verifies a password; it verifies a *signature from a specific issuer for a specific audience*. Which means `iss` and `aud` validation stop being hygiene and become the entire security of the mechanism: an assertion accepted without checking which IdP minted it, and for whom, lets any IdP the application trusts for any tenant authenticate as anyone. Full protocol treatment, including PKCE, the authorization-code flow, and why the implicit flow is deprecated, is [Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md).

### mTLS and certificate-based

**Trust relationship:** service-to-service (internal), primarily; also device identity for IoT.

Both peers present X.509 certificates during the TLS handshake and each verifies the other's chain against a trusted CA. What is presented: a certificate (public, not secret) plus a signature over handshake material proving possession of the corresponding private key. Verified by: chain validation to a trusted root, plus name checks (SAN, or a SPIFFE URI identifying the workload) against a policy of allowed callers. Who can verify: anyone holding the CA's root — every sidecar, every service, offline. On leak of the certificate: nothing, it is public. On leak of the private key: impersonation of that workload until the certificate expires or is revoked, which is why mesh certificates are issued with lifetimes measured in hours and rotated automatically.

The properties that make this the right default for internal service identity: the Credential is **not a bearer secret** (possession of the transmitted bytes grants nothing), authentication is **mutual** (the caller verifies the callee too, defeating man-in-the-middle and rogue-endpoint attacks that network-position trust cannot), and the identity is **bound to the workload** rather than to a long-lived string a human copied into a config file. Deep treatment: [Part IV, Chapter 2](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md).

The cost is a real PKI: issuance, distribution, rotation, revocation, and CA custody. This is why mTLS is deployed via infrastructure (service mesh sidecars, SPIFFE/SPIRE) rather than per-application code — the mechanism is sound and the operational burden is what defeats hand-rolled attempts.

### API keys

**Trust relationship:** service-to-external-service (and the inverse, when the organization *is* the external service — see [Case Study 9](../../part-6-case-studies/09-public-api-platform-with-api-keys/README.md)).

A long random string issued by the verifier, presented on every request in a header. Verified by lookup against the issuer's store (of a hash of the key, if the issuer is careful). Who can verify: only the issuer. On leak: full replay of everything the key is scoped for, indefinitely, until someone notices and rotates.

API keys survive because they cost nothing to adopt: no handshake, no clock synchronization, no key exchange, no library. Their weaknesses are all consequences of being a long-lived reusable bearer secret:

- They end up in source control, CI configuration, container images, Terraform state, and error reports. Secret-scanning services exist because this is the normal case, not the exceptional one.
- They are typically over-scoped, because the issuer's granularity is coarse and the integrating engineer takes the key that works. See over-scoped API keys in [Threat Model](../08-threat-model-for-authn-and-authz/README.md).
- Rotation requires coordinated deployment, so it is deferred, so keys are years old.
- The key identifies the *organization*, not the end user whose action triggered the call — so the external party's Audit trail cannot attribute anything, and neither can the organization's, unless it correlates independently.

Non-negotiables when a key is the only option: store the key in a secret manager, never in config; store only a hash of it on the verifier side; scope it to the narrowest permission set the provider offers; support two live keys simultaneously so rotation is not an outage; and constrain it further by source IP or mTLS where the provider allows.

### HMAC-signed requests

**Trust relationship:** service-to-external-service, in both directions (outbound API calls; inbound webhooks).

Instead of sending the secret, the caller computes `HMAC-SHA256(shared_secret, canonical_request)` — method, path, timestamp, nonce, body digest — and sends the resulting signature. The verifier recomputes it with the same secret. Who can verify: anyone holding the shared secret, who can therefore also forge; verification is symmetric, so this is not a non-repudiation mechanism. On leak of a *signature*: nothing, it is valid only for that exact request. On leak of the *secret*: full forgery.

This is strictly better than a bearer API key on two axes and worse on one. Better: the reusable secret never crosses the network, so it cannot be captured from transport, logs, or a proxy; and because the signature covers a timestamp and body digest, replay is bounded (reject anything outside a few minutes of skew, reject repeated nonces) and tampering is detected. Worse: canonicalization is fiddly and every mismatch between signer and verifier — header ordering, trailing slashes, unencoded characters, empty-body handling — becomes an integration failure. AWS SigV4 is the reference example of doing this thoroughly, and its complexity is a fair measure of the real cost.

Signed webhooks are the same mechanism inbound: the provider signs its callback so the receiver can verify the request genuinely came from the provider rather than from anyone who guessed the callback URL. An unverified webhook endpoint is an unauthenticated write path into the system, which is worth stating plainly because it is a common omission.

### Comparison

| Mechanism | What is presented | How verified | Who *can* verify | On leak of the transmitted artifact | On leak of the underlying secret | Phishing-resistant | Primary trust relationship |
|---|---|---|---|---|---|---|---|
| Password | Reusable human secret | Argon2/bcrypt digest comparison | Only the digest holder | Full account takeover, indefinite | Same | No | UI-to-service |
| TOTP | 6-digit derived code | Recompute HMAC over time window | Only the seed holder | ≤ ~90s, single-use if tracked | Permanent silent 2FA bypass | No | UI-to-service |
| SMS OTP | 6-digit code via carrier | Lookup of issued code | Only the issuer | Short window, but relayable | N/A (no persistent secret; the "secret" is the phone number) | No | UI-to-service |
| Push + number matching | Approval bound to enrolled device | Device key signature | Only the issuer | Nothing reusable | Device key compromise = bypass | Partially | UI-to-service |
| WebAuthn / passkey | Signature over server challenge + origin | Verify with registered public key | Anyone with the public key | Nothing — single-use, origin-bound | Private key is non-exportable in hardware | **Yes** | UI-to-service |
| Magic link | Single-use high-entropy URL token | Lookup + immediate consumption | Only the issuer | Whoever reads the mailbox authenticates | Email account compromise = full access | No | UI-to-service |
| OIDC ID Token | JWT signed by the IdP | Verify signature via JWKS, check `iss`/`aud`/`exp`/`nonce` | Anyone with the IdP's public key | Replay until `exp`, and against the stated `aud` only | IdP signing key compromise = mint any Identity | Inherits the IdP's factor | UI-to-service |
| SAML assertion | Signed XML assertion | XML-DSig verification, check issuer/audience/conditions | Anyone with the IdP's certificate | Replay until the condition window closes | Same as OIDC | Inherits the IdP's factor | UI-to-service |
| mTLS client cert | Certificate + handshake signature | Chain validation to CA + SAN/SPIFFE policy | Anyone with the CA root — offline, at every hop | Nothing — the cert is public | Workload impersonation until expiry/revocation | N/A (no human) | Service-to-service |
| API key | Reusable random string | Lookup against issuer store | **Only the issuer** | Full replay of the key's scope, indefinitely | Same | N/A | Service-to-external-service |
| HMAC signature | Signature over canonical request | Recompute with shared secret | Anyone with the shared secret — who can also forge | Nothing beyond replaying that one request within the skew window | Full forgery of any request | N/A | Service-to-external-service |

Reading the table by column rather than by row is where the architectural conclusions are:

- The **"who can verify"** column splits the world. "Only the issuer" (password, API key, opaque token) forces a network call to the issuer on every verification — which makes the issuer a availability-critical dependency and a scaling problem ([Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md)). "Anyone with a public key" (JWT, X.509, WebAuthn) permits verification at every edge node and every sidecar with no lookup — and, as the price, no natural revocation ([Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)). "Anyone with a shared secret" (HMAC, TOTP) makes verifier and forger the same set, which is acceptable between two parties and unacceptable across many.
- The **"on leak of the transmitted artifact"** column is the single best predictor of incident severity, and it is what separates bearer mechanisms (password, API key, bearer token, magic link) from proof-of-possession mechanisms (WebAuthn, mTLS, HMAC). A bearer secret is compromised by anything that can read a request. A proof of possession is not.
- **Phishing resistance has exactly one "yes."** Every mechanism where a human transcribes a value is phishable, because the human cannot verify the origin. Only origin-bound cryptographic assertions remove the class.

## Architecture / Flow

Two mechanisms drawn to make the bearer/proof-of-possession split concrete. First, a bearer Credential over a UI-to-service boundary — note that the reusable secret itself crosses the public internet:

```mermaid
sequenceDiagram
    autonumber
    participant U as Human (browser)
    participant AS as Auth service
    participant CS as Credential store

    Note over U,AS: ── public internet (TLS) ──
    U->>AS: POST /login {username, password, totp_code}
    Note over U,AS: the reusable secret itself crosses the boundary
    AS->>CS: fetch {argon2_digest, totp_seed, failed_attempt_count}
    CS-->>AS: record
    Note over AS: constant-time digest comparison,<br/>recompute TOTP over current ±1 window,<br/>reject if code already consumed (jti-style replay guard)
    AS-->>U: Set-Cookie: sid=opaque-value#59; HttpOnly#59; Secure#59; SameSite=Lax
    Note over AS,CS: Authentication complete → Principal produced.<br/>Nothing is authorized yet.
```

Second, a proof-of-possession Credential over the same boundary — the secret stays in the authenticator and only a single-use, origin-bound signature crosses:

```mermaid
sequenceDiagram
    autonumber
    participant A as Authenticator (hardware / OS keystore)
    participant U as Browser
    participant RP as Relying party service

    Note over U,RP: ── public internet (TLS) ──
    U->>RP: POST /webauthn/begin {username}
    RP-->>U: challenge (random, single-use) + allowed credential ids + rpId
    Note over U: browser asserts the real origin —<br/>a phishing origin cannot request a valid signature
    U->>A: sign(challenge ‖ origin ‖ rpIdHash ‖ counter)
    A-->>U: signature (private key never leaves the authenticator)
    U->>RP: POST /webauthn/finish {credentialId, clientDataJSON, signature}
    Note over RP: verify signature with the registered public key,<br/>check challenge is the one issued and unused,<br/>check origin and rpIdHash match exactly
    RP-->>U: Set-Cookie: sid=opaque-value#59; HttpOnly#59; Secure#59; SameSite=Lax
```

The difference between the two diagrams is one arrow. In the first, an attacker who can read any hop obtains a reusable Credential. In the second, an attacker who can read every hop obtains a signature over a challenge that will never be accepted again.

## Tradeoffs

| Choice | Cheaper / easier | Stronger | Position |
|---|---|---|---|
| Primary UI-to-service factor | Password + TOTP | Passkey (WebAuthn), password as fallback | Passkey-first for new systems. It is the only option that removes phishing rather than raising its cost, and enrollment friction is now lower than a TOTP QR code on most platforms. |
| Second factor when passkeys are impossible | SMS OTP | TOTP or push with number matching | TOTP over SMS, always. SMS's Credential is a phone number administered by a third party with no accountability to the relying party. |
| Account recovery | Email or SMS reset | Second passkey, or identity-proofed manual process | Recovery is the real strength of the account. Protecting a passkey account with SMS recovery yields an SMS-strength account. |
| Own Credential store vs federate | Own passwords — no external dependency | OIDC/SAML to an IdP | Federate for workforce access without exception; the IdP enforces MFA, lifecycle, and deprovisioning centrally. For consumer products, own the Credential but make it a passkey. |
| Internal service identity | Shared secret or network position | mTLS with short-lived workload certs | mTLS via mesh infrastructure. Network position is not a Credential: it cannot be rotated, revoked, or attributed, and every compromised pod inherits it. |
| Outbound calls to external services | Long-lived API key | Client-credentials Token, or HMAC-signed requests | Take whatever the provider's strongest option is. When only a key is offered: secret manager, narrow scope, two live keys for rotation, source restriction. |
| Inbound webhooks | Trust the URL's obscurity | Verify the provider's HMAC signature and timestamp | Always verify. An unverified webhook is an unauthenticated write endpoint on the public internet. |

## Interview Angle

- Asked to "add MFA," a weak answer names SMS. A strong answer distinguishes factor strength, names SIM swap and SS7 explicitly, and reaches for TOTP or WebAuthn — then adds that the *recovery* path determines the account's real strength.
- "Why is WebAuthn better than TOTP if both are cryptographic?" The answer is origin binding: the signature covers the origin the browser actually reached, so a relayed or proxied phishing flow cannot produce a valid one. Candidates who answer "it's stronger crypto" have missed the mechanism.
- The question that separates levels: "who is able to verify this Credential?" Being able to say *only the issuer* / *anyone with a shared secret, who can therefore forge* / *anyone with a public key, who cannot* — and then deriving whether verification can be pushed to the edge — is the reasoning this chapter exists to install.
- For service-to-service, "we use an internal shared secret in a header" invites the follow-up "what happens when one service's config leaks, and how do you rotate?" mTLS with short-lived workload certs answers both.
- Naming the difference between leaking a signature (worthless) and leaking a signing secret (total forgery) demonstrates that HMAC's value has been understood rather than memorized.

## Key Takeaways

- Classify any Credential by four questions: what is presented, how it is verified, who is *able* to verify it, and what leaking it costs. The third and fourth drive architecture.
- Bearer Credentials (password, API key, bearer token, magic link) are compromised by anything that can read a request. Proof-of-possession Credentials (WebAuthn, mTLS, HMAC) are not, because the secret never crosses the network.
- Only origin-bound cryptographic assertions are phishing-resistant. Every mechanism that asks a human to transcribe a value — including TOTP and push-without-number-matching — remains phishable.
- SMS OTP beats a lone password and should not be the strongest factor on anything valuable: its Credential is a phone number administered by a carrier, exposed to SIM swap and SS7 interception, with no origin binding.
- Federation replaces a Credential store with a signature check, which makes `iss` and `aud` validation the entire security of the mechanism rather than a detail.
- mTLS with short-lived workload certificates is the correct default for internal service identity; network position is not a Credential because it cannot be rotated, revoked, or attributed.
- When an API key is the only option, its risk is managed by scope, storage, dual-key rotation, and source restriction — not by keeping it secret, which is a property no long-lived key retains.
- Next: [Authorization Models](../04-authorization-models/README.md) turns to the other half of the chain — what a verified Principal is permitted to do.

## Further Reading

- RFC 6238 — TOTP: Time-Based One-Time Password Algorithm.
- RFC 7519 — JSON Web Token; RFC 8725 — JWT Best Current Practices.
- W3C Web Authentication (WebAuthn) Level 2, and FIDO2 CTAP2.
- NIST SP 800-63B — Digital Identity Guidelines, Authentication and Lifecycle Management (authenticator assurance levels; restrictions on out-of-band SMS).
- RFC 8446 (TLS 1.3) §4.4.2 for client certificate authentication; SPIFFE specification for workload identity naming.
