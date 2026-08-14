# Trust Boundaries

> Three structurally different relationships, three different answers to "who holds the Credential and what happens when it leaks" — and the defect that follows from assuming there is only one.

**Depends on:** [Authentication Models](../03-authentication-models/README.md), [Privilege and Least Privilege](../05-privilege-and-least-privilege/README.md), [Sessions vs Tokens](../06-sessions-vs-tokens/README.md)
**Used by:** every chapter in Parts III, IV, and VI; [Threat Model](../08-threat-model-for-authn-and-authz/README.md), [Part III — UI-to-Service](../../part-3-architecture/02-ui-to-service-auth-architecture/README.md), [Part III — Service-to-Service](../../part-3-architecture/03-service-to-service-auth-architecture/README.md), [Part III — Service-to-External-Service](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [Part IV — Zero Trust](../../part-4-distributed-systems/03-zero-trust-architecture/README.md)
**Trust relationship:** all three — this chapter defines them

## Core Idea

A **Trust Boundary** is a line across which a claim about identity or permission is no longer taken at face value and must be re-verified. It is not the same thing as a network boundary: two services in the same VPC, on the same subnet, are separated by a Trust Boundary if one must not be able to act as the other.

This book treats three shapes of that boundary as first-class, because the correct mechanism genuinely differs in each and the differences are not cosmetic:

| Relationship | Shorthand | Default mechanism assumed unless stated otherwise |
|---|---|---|
| **UI-to-service** | Human via an untrusted client (browser, mobile app) to a service the organization owns | Session cookie, or OAuth2/OIDC producing a short-lived access Token + refresh Token |
| **Service-to-service (internal)** | One internally-owned workload to another, inside a perimeter the organization controls | mTLS with workload identity, or a short-lived internally-signed JWT, or both |
| **Service-to-external-service** | An internally-owned workload to a service the organization does not operate | API key, OAuth2 client-credentials grant, HMAC-signed requests, signed webhooks |

Unqualified use of the word "authentication" silently means the first row. That default is the origin of a large fraction of production security defects, and this chapter exists so the rest of the book can never make it.

## Concept

### What defines a boundary

A Trust Boundary exists between two parties when the answer to *"if this party asserts an identity, do we believe it without proof?"* is no. Three tests distinguish a real boundary from a mere network hop:

1. **Different compromise domains.** If A being compromised should not imply B being compromised, there is a boundary between them.
2. **Different Credential custody.** If the two sides hold different secrets, verified by different means, a boundary separates them.
3. **Different accountability.** If an action needs to be attributed to A rather than to "something on the network," A must authenticate across the boundary.

The corollary — the load-bearing sentence of this chapter — is that **network position is not a Credential**. "The request arrived on the internal interface" is an assertion made by the network, and as a Credential it fails on every axis established in [Chapter 3](../03-authentication-models/README.md): it cannot be rotated, cannot be revoked, is shared identically by every workload on the network (including anything an attacker gets a foothold on), and cannot be attributed to a specific caller in Audit. A perimeter is a useful defense-in-depth layer and a useless authentication mechanism. That observation, taken seriously and applied uniformly, is what "zero trust" names ([Part IV, Chapter 3](../../part-4-distributed-systems/03-zero-trust-architecture/README.md)).

### The three relationships, developed

#### 1. UI-to-service

**Who holds the Credential:** a human, plus a client the organization does not control — a browser executing whatever scripts a page loads, or a mobile app on a possibly-rooted device, in the hands of a possibly-hostile user.

**How much is that holder trusted:** minimally, and asymmetrically. The human is the Identity being authenticated. The *client* is trusted only to relay a Credential; it is trusted with no secret that must remain secret, and with no claim that is believed on its own. Every value originating from the client — hidden form fields, request bodies, `X-User-Id` headers, price fields, role fields, client-side validation results — is untrusted input. This is why public OAuth2 clients are defined as clients that cannot keep a secret, and why PKCE exists: a mobile app's "client secret" is extractable from the binary, so the protocol was changed rather than pretending otherwise.

**Default mechanism:** a Session referenced by an `HttpOnly`, `Secure`, `SameSite` cookie for server-rendered and BFF-fronted applications; OAuth2/OIDC authorization code with PKCE producing a short-lived access Token plus a rotating refresh Token for mobile and native clients. Human factors matter here and nowhere else: MFA, phishing resistance ([WebAuthn](../03-authentication-models/README.md)), step-up authentication for sensitive actions, account recovery.

**What happens when the Credential leaks:** the attacker acts as one human, with that human's full standing Privilege, until Session revocation or Token expiry. Detection is possible (device fingerprint change, impossible travel, anomalous action mix) and is worth building precisely because this boundary faces the open internet and receives constant attack traffic.

**The defects specific to this boundary:**

- Trusting any client-supplied claim about identity, tenant, role, or price.
- Storing a durable Credential where XSS can read it (`localStorage`), instead of in an `HttpOnly` cookie or behind a BFF.
- Omitting CSRF defense on cookie-borne authentication.
- Failing to rotate the session identifier on login and on privilege change — session fixation.
- Enforcing authorization only in the UI. A hidden button is not an Enforcement Point; the endpoint is.

#### 2. Service-to-service (internal)

**Who holds the Credential:** a workload — a pod, a container, a VM, a Lambda — whose identity is provisioned by infrastructure rather than chosen by a human. In a mesh, the private key and certificate are typically held by a sidecar and rotated hourly without the application knowing.

**How much is that holder trusted:** more than a browser, and far less than the phrase "internal" suggests. The realistic assumption is that *some* internal workload will eventually be compromised — through a dependency vulnerability, a container escape, an SSRF that turns a service into a proxy, or a leaked deployment credential — and that the boundary's job is to ensure the compromise of one workload does not confer the Privilege of all of them. This is the blast-radius reasoning from [Chapter 5](../05-privilege-and-least-privilege/README.md) applied at the topology level.

**Default mechanism:** two layers, addressing two different questions, both required.

- **mTLS with workload identity** answers *which workload is calling* — a short-lived X.509 certificate naming e.g. `spiffe://prod/ns/orders/sa/order-svc`, verified against the mesh CA by the callee, mutually (the caller verifies the callee too, which is what defeats man-in-the-middle and rogue endpoints).
- **A short-lived internally-signed JWT** answers *on whose behalf* — carrying the original end-user Principal so that a service five hops from the edge can still enforce user-level authorization and record a meaningful Audit entry.

Both are needed because they answer different questions, and conflating them produces the two classic mistakes: propagating the user's identity while trusting the calling workload's self-assertion, or authenticating the workload while losing the end user entirely (so every downstream Audit entry reads "order-service" and no action is attributable to a person).

**What happens when the Credential leaks:** if a workload's mTLS private key leaks, the attacker impersonates that one workload until certificate expiry — hours, not months, which is why short-lived automated issuance is the mechanism rather than revocation lists. If the **internal JWT signing key** leaks, the attacker mints a Principal for *any* Identity, including administrators, accepted by every service that trusts that issuer. That is the largest single blast radius in a typical architecture, and it is the reason internal issuer keys belong in a KMS or HSM with rotation, and why `aud` should be narrowed per callee so one stolen Token is not universally accepted.

**The defects specific to this boundary:**

- Trusting network position — the single most common one.
- Accepting an unsigned identity header (`X-User-Id`, `X-Roles`) from a peer. If a peer can set it, an attacker who reaches that peer can set it too.
- Shared service accounts: one credential used by every workload in an environment, so the effective Privilege is the union of all their needs and no compromise is attributable.
- Losing the end-user Principal at the first hop, then re-deriving authorization from the service's own identity — which is exactly the confused deputy in [Threat Model](../08-threat-model-for-authn-and-authz/README.md).
- Assuming that because a call is internal it needs no authorization check, only authentication.

#### 3. Service-to-external-service

**Who holds the Credential:** an internally-owned workload holds a Credential that identifies the **organization** — not any individual user — at a service the organization does not run. Direction matters and is often overlooked: the inbound leg (webhooks, callbacks) is the same relationship reversed, and the external party is then the caller.

**How much is that holder trusted:** the internal holder is trusted with an organization-wide Credential, which makes its custody a top-tier concern. The *external party* is trusted with whatever is sent to it and no more — it is outside the compromise domain, subject to its own breaches, and its own authorization model is opaque and non-negotiable.

**Default mechanism:** OAuth2 client-credentials producing a short-lived access Token where the provider supports it; per-request HMAC signing (AWS SigV4 style) where offered; a long-lived API key only when nothing better exists. Inbound webhooks are authenticated by verifying the provider's signature over the payload plus a timestamp — an unverified webhook endpoint is an unauthenticated write path from the public internet.

**What happens when the Credential leaks:** the attacker acts as the *organization* at the external service, with whatever Privilege that provider attached to the Credential — which the organization does not control and frequently has not enumerated. A payment processor key can move money. A cloud provider key can enumerate and destroy infrastructure. An email provider key can send mail as the organization's domain, which is a phishing capability against its own customers. Rotation requires provider-side action plus coordinated deployment, so mean time to remediation is measured in hours at best.

**The defects specific to this boundary:**

- **Forwarding the end user's Session cookie or internal access Token to a third party.** This is a design error rather than a configuration error: the artifact grants access to the organization's own systems, and it has just been handed to an outside party (and its logs, its error trackers, its subprocessors). Nothing that authenticates *inside* the perimeter ever crosses this boundary.
- Over-scoped keys, because the provider offers coarse granularity and the integrating engineer takes the key that works ([Chapter 5](../05-privilege-and-least-privilege/README.md) blast-radius table).
- Credentials in source control, container images, CI configuration, or Terraform state instead of a secret manager.
- No dual-key support, so rotation is an outage and therefore never performed.
- Trusting the external party's response as authorization input without validating it — a "verified: true" field from a third party is data, not a decision.
- Egress with no allowlist, so a compromised internal service can reach arbitrary external endpoints with the organization's credentials.

### Side-by-side

| | UI-to-service | Service-to-service (internal) | Service-to-external-service |
|---|---|---|---|
| Identity being authenticated | A human | A workload | The organization |
| Credential holder | Untrusted client (browser, mobile app) + human memory/authenticator | Workload runtime, provisioned by infrastructure | Workload runtime, from a secret manager |
| Trust in the holder | Minimal — every client-supplied value is untrusted input | Moderate — assume one workload eventually gets compromised | Moderate internally; the external party is outside the compromise domain |
| Default Credential | Password/passkey → Session cookie, or OIDC → access + refresh Token | Short-lived X.509 workload cert (mTLS) + internally-signed JWT | Client-credentials Token, HMAC signature, or API key |
| Who can verify it | Only the Session store (opaque) or anyone with the IdP's public key (Token) | Anyone with the mesh CA root / internal issuer's public key — offline, per hop | Only the external provider |
| Session or Token | Session at the edge; Token for mobile/SPA | Token, `aud`-scoped per callee | Token or per-request signature; no session concept |
| Typical Credential lifetime | Session hours–weeks; access Token minutes | Certificate ~1 hour; internal JWT seconds–minutes | Client-credentials Token ~1 hour; API keys often years |
| Revocation path | Delete the Session row — immediate | Certificate expiry (short); Token denylist or version claim | Provider-side rotation + redeploy — slow |
| Blast radius on leak | One human's Privilege, until revocation | One workload's Privilege until cert expiry; **entire system** if the issuer signing key leaks | Everything the provider allows the organization, until rotation |
| MFA / step-up applicable | Yes — this is the only relationship with a human to challenge | No — nobody to prompt; strength comes from short-lived keys | No |
| Signature defect | Trusting client-supplied claims | Trusting network position; accepting unsigned identity headers | Forwarding internal Credentials outward; over-scoped keys |
| Audit subject | The human, plus device and factor used | The workload **and** the propagated end-user Principal | The organization, correlated to the internal Principal that triggered it |

The two rows that are most often collapsed in practice are "MFA applicable" and "revocation path." MFA policies written for humans get mechanically applied to service accounts that cannot answer a challenge, producing either an exemption that quietly becomes the norm or an outage. And revocation expectations formed at the UI boundary ("we can log anyone out instantly") get assumed at the external boundary, where rotation is a multi-hour cross-organizational process.

### The invariant: re-verify at every boundary

Authentication is not a single global event. It happens **once per boundary crossed**, and each crossing verifies something different:

```mermaid
flowchart LR
    A["Human"] -->|"proves: I am Priya<br/>via passkey"| B["Edge"]
    B -->|"proves: I am the gateway workload<br/>via mTLS<br/>+ asserts: acting for Priya<br/>via signed JWT"| C["Internal service"]
    C -->|"proves: I am acme corp<br/>via client-credentials Token"| D["External provider"]
```

Each arrow is a distinct Authentication with a distinct Credential, a distinct verifier, and a distinct Principal on the far side. Nothing about the first arrow is evidence for the second. A gateway that authenticated Priya and then asserts "Priya" downstream over an unauthenticated channel has not propagated identity; it has published a claim any party on that channel can also publish.

The mechanical rule this produces, used throughout the rest of the book: **a claim crossing a boundary must be independently verifiable by the receiver.** A signed JWT satisfies this — the receiver checks the signature, `iss`, and `aud` and needs no trust in the transport. A plain `X-User-Id` header does not, at any layer, ever.

## Architecture / Flow

All three boundaries in one realistic system: a browser-based back-office console that reads orders and issues refunds through a payment processor.

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET — fully untrusted"]
        BR["Browser (back-office console)<br/>holds: Session cookie (HttpOnly, Secure, SameSite)<br/>trusted with: nothing"]
    end

    subgraph DMZ["🛡️ EDGE / DMZ — terminates boundary ①"]
        GW["API Gateway<br/>① AuthN: resolve Session cookie → Principal<br/>① AuthZ: coarse route-level role check<br/>strips all inbound X-* identity headers<br/>mints internal JWT (aud = callee, exp = 60s)"]
    end

    subgraph INT["🏢 INTERNAL NETWORK — boundary ② between every pair"]
        AS["Auth Service<br/>owns Identity registry, Credential store,<br/>Session store, internal JWT signing key (in KMS)"]
        OS["Order Service<br/>② verifies caller cert (mTLS) + internal JWT<br/>AuthZ: permission + tenancy + ownership"]
        PS["Payment Service<br/>② verifies caller cert + internal JWT<br/>AuthZ: refund permission, amount limit, amr<br/>holds processor Credential reference only"]
        SM["Secret Manager<br/>issues processor Credential to PS<br/>at runtime; never in image or config"]
        AUD["Audit Store<br/>authn attempts, authz decisions,<br/>privilege changes, external calls"]
    end

    subgraph EXT["🏦 THIRD-PARTY INFRASTRUCTURE — boundary ③, not operated by us"]
        PP["Payment Processor API<br/>verifies our client-credentials Token;<br/>*their* authorization model applies"]
        WH["Processor webhook sender<br/>signs callbacks with a shared secret"]
    end

    BR -->|"① Cookie: sid=opaque + CSRF token<br/>Session, revocable, never forwarded inward"| GW
    GW -->|"resolve sid → Principal"| AS
    GW -->|"② mTLS (gateway workload cert)<br/>+ Authorization: Bearer internal-JWT<br/>{sub: priya, roles, tenant, amr, aud: orders}"| OS
    OS -->|"② mTLS (order-svc cert)<br/>+ internal JWT re-minted with aud: payments"| PS
    PS -->|"fetch processor Credential<br/>(workload-identity authenticated)"| SM
    PS -->|"③ Authorization: Bearer processor-access-token<br/>+ Idempotency-Key<br/>organization-level Credential, narrow scope"| PP
    WH -->|"③ inbound: POST /webhooks/processor<br/>+ Signature: HMAC-SHA256(secret, timestamp‖body)<br/>verified before any processing"| GW
    GW -.->|authn outcomes| AUD
    OS -.->|authz decisions + reasons| AUD
    PS -.->|"external call attributed to<br/>the originating end-user Principal"| AUD
```

The design decisions the diagram encodes, each of which is a rule the rest of the book applies:

**The Session cookie stops at the gateway.** It is opaque — meaningless without the Session store — and forwarding it would give every internal hop a Credential able to act as the user across the whole application surface. The gateway converts it into a narrowly-scoped internal assertion.

**The gateway strips inbound identity headers.** If a client can send `X-User-Id` and the gateway forwards it, the boundary has been bypassed by a header. Stripping is not paranoia; it is the only way to make the internal assertion trustworthy, because downstream services cannot distinguish a header the gateway minted from one it forwarded.

**The internal JWT is re-minted with a new `aud` at each hop.** The Token the order service received (`aud: orders`) is not the Token it sends to payments (`aud: payments`). Forwarding one omni-audience Token means any service holding it can call any other service as the user — the difference between narrow delegation and a universal internal Credential.

**Every internal hop verifies both layers.** The certificate answers "which workload," the JWT answers "on whose behalf." The payment service's refund decision needs both: `orders` is an allowed caller of `POST /charge`, *and* Priya holds `invoice:refund` for this tenant with a sufficient limit and a phishing-resistant `amr`.

**Nothing from boundaries ① or ② crosses boundary ③.** The processor receives an organization-level Credential fetched from the secret manager at runtime, plus an idempotency key. It never sees the Session cookie, the internal JWT, or Priya's identity — and if the processor requires an end-user reference, it gets an opaque customer identifier, not a Credential.

**The inbound webhook is authenticated as a first-class boundary crossing.** Signature verification over timestamp plus body happens before any business processing, and a replayed or stale signature is rejected. Treating a callback URL's obscurity as authentication is a common and serious omission.

**Audit spans all three boundaries and correlates them.** The refund is recorded as: Priya, authenticated with a passkey at 14:02, decided permitted by policy X at 14:07, executed against the processor as charge `ch_882`. Without that correlation, the external call is attributable only to "the payment service," which answers no question anyone will ask afterward.

### Where boundaries get accidentally erased

Four recurring ways a designed boundary stops existing in practice, worth naming because each looks locally reasonable:

| Erasure | How it happens | Effect |
|---|---|---|
| A service that proxies arbitrary URLs | An "import from URL," webhook-tester, or thumbnail feature accepts a caller-supplied destination | The service becomes a hop for the attacker, reaching internal endpoints from inside the perimeter — SSRF, in [Threat Model](../08-threat-model-for-authn-and-authz/README.md) |
| An internal endpoint with no authentication "because it's internal" | Health checks, admin endpoints, metrics, debug consoles, message-queue management UIs | Any foothold — including an SSRF hop — reaches full administrative capability |
| A shared service account across environments | Convenience during setup; never revisited | Staging compromise yields production Privilege; the boundary between environments no longer exists |
| A bypass path around the gateway | Direct pod-to-pod calls, a legacy load balancer, a "temporary" internal route | The Enforcement Point is optional, and every check implemented there is optional too |

The pattern is identical in all four: a boundary is enforced in one place, and a second path exists that does not cross it. Enforcement placed on a path rather than on a resource is enforcement that can be routed around, which is the architectural argument for authenticating and authorizing at the receiving service rather than solely at the edge.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Basis of internal trust | Network perimeter / verified workload identity per call | Verified workload identity. The perimeter is defense in depth, never an authentication mechanism — it is unrotatable, unrevocable, unattributable, and shared by every workload. |
| Where the user Principal is established | Once at the edge, propagated / independently at each service | Once at the edge, propagated as a signed, `aud`-scoped, short-lived assertion that each receiver *verifies*. Re-authenticating the human at every hop is impossible; trusting an unsigned hop is unacceptable. |
| Internal identity propagation format | Unsigned header / signed JWT / mTLS SAN only | Signed JWT for the user Principal, mTLS for the workload. An unsigned header is forgeable by anything that can reach the callee. |
| Token audience scoping | One omni-audience internal Token / re-mint per callee | Re-mint per callee. A universally-accepted internal Token turns any single compromised service into every service. |
| Internal-service authorization | Authenticate only ("it's a trusted service") / authenticate + authorize per call | Both. Workload authentication says who is calling; a policy still decides whether that caller may invoke this operation for this Principal. |
| External Credential lifetime | Long-lived API key / short-lived client-credentials Token | Short-lived Token whenever the provider offers it. Where only a key exists: secret manager, narrow scope, two live keys, source restriction, and a rehearsed rotation. |
| Egress control | Any service may call any external host / allowlisted egress per service | Allowlist. It converts a compromised service from a general-purpose internet client into one with a small, monitorable reach. |
| Inbound webhooks | Trust the URL / verify signature + timestamp + idempotency | Verify. An unverified webhook is an unauthenticated write endpoint exposed to the internet. |
| Client-supplied claims at the UI boundary | Convenient to trust for tenant or role / never trusted | Never trusted, and stripped at the edge so no downstream service can be confused about their provenance. |

## Interview Angle

- The highest-value habit this chapter installs: before answering any authentication design question, state which of the three relationships is in scope. Candidates who answer "design authentication for a microservices platform" purely in terms of login forms and JWTs have answered one third of the question.
- "How do you secure service-to-service calls?" — "they're on a private network / in a VPC" is the wrong answer interviewers are hunting for. The right answer is mTLS with short-lived workload identity for *who is calling*, plus a propagated signed assertion for *on whose behalf*, plus an authorization check on the callee.
- Expect "can you just forward the user's JWT to the third-party API?" The answer is no, with the reason: that Token authenticates inside the perimeter, and handing it to an outside party (and its logs and subprocessors) exports internal access. The external call uses an organization Credential from a secret manager.
- Volunteering that the gateway must *strip* inbound `X-User-*` headers, and re-mint the internal Token with a per-callee `aud`, are two details that reliably distinguish people who have built this from people who have drawn it.
- "What happens if your internal signing key leaks?" is the blast-radius question for this boundary, and the answer — an attacker mints any Principal, including admins, accepted everywhere that trusts the issuer — should lead directly to KMS custody, rotation with overlapping keys, and narrowed audiences.
- Naming SSRF as a *boundary-erasure* mechanism rather than a web vulnerability shows the topology is being reasoned about: it converts an internal service into an attacker's hop, which is why "internal endpoints need no auth" fails.

## Key Takeaways

- A Trust Boundary is where an identity claim stops being believed and must be re-verified. It is not the network boundary: same-subnet services are separated by one whenever compromise of the first should not imply compromise of the second.
- Network position is not a Credential. It cannot be rotated, revoked, or attributed, and every workload on the network holds it identically.
- The three relationships differ in who holds the Credential, how much that holder is trusted, what the default mechanism is, and what leaking costs — and their MFA applicability and revocation speeds are not transferable between them.
- UI-to-service: the human is authenticated, the client is trusted with nothing, and every client-supplied claim is untrusted input. This is the only relationship with a human available to challenge, so it is the only one where MFA and step-up exist.
- Service-to-service needs two layers answering two questions: mTLS workload identity for *who is calling*, a signed short-lived assertion for *on whose behalf*. Neither substitutes for the other, and both are verified by the callee.
- Service-to-external-service uses an organization-level Credential; nothing that authenticates inside the perimeter — Session cookie, internal JWT, workload certificate — ever crosses that boundary outward.
- Authentication happens once per boundary crossed, and every claim crossing a boundary must be independently verifiable by its receiver. A signed, audience-scoped Token qualifies; an `X-User-Id` header never does.
- Boundaries are erased in practice by URL-proxying features (SSRF), unauthenticated "internal" endpoints, shared service accounts across environments, and routes that bypass the gateway. Enforcement placed on a path can be routed around; enforcement at the receiving service cannot.
- Next: [Threat Model for AuthN and AuthZ](../08-threat-model-for-authn-and-authz/README.md) names the specific attacks these boundaries exist to stop.
