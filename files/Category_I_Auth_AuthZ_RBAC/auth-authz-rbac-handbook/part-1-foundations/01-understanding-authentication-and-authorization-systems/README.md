# Understanding Authentication and Authorization Systems

> What makes "who is this and what may they do" a distinct engineering discipline rather than a library call — and why a browser login, a service mesh handshake, and an API key sent to a payment processor are one problem wearing three costumes.

**Depends on:** none (starting point)
**Used by:** every later chapter; the causal chain introduced here structures the entire book

## Core Idea

A system needs authentication and authorization machinery the moment two facts are simultaneously true: **requests arrive from parties the system cannot inspect directly**, and **not every party may do everything**. Neither fact alone is enough. A single-tenant batch job reading from a local file needs neither; a public read-only mirror needs the first without the second.

When both hold, the system is forced to construct a chain of inference: from a real-world actor it cannot see, to a Credential it can check, to a decision it can enforce, to a record it can later defend. That chain — not any particular protocol — is the subject of this book. OAuth2, SAML, mTLS, session cookies, and HMAC request signing are all *configurations* of the same chain, differing in which of three trust relationships they were designed for and what happens when their secret leaks.

## Concept

### The problem is inference across a boundary

Every authorization decision is made on incomplete information. The system does not observe "Priya, an employee of the finance team, is requesting a refund." It observes an HTTP request carrying bytes. Everything else — that these bytes belong to Priya, that Priya is still employed, that finance may issue refunds up to ₹50,000 — is inferred from those bytes plus state the system already holds.

That inference crosses a **Trust Boundary**: a line across which a claim about identity or permission is no longer taken at face value and must be re-verified. The engineering discipline of this book is almost entirely about that line — where it sits, what form a claim takes as it crosses, who verifies it on the far side, and how much damage a forged or stolen claim can do.

```mermaid
flowchart LR
    subgraph OUT["Outside the boundary — not observable, not trustable"]
        A["Real-world actor<br/>(human, workload, device)"]
    end
    subgraph IN["Inside the boundary — the system's own state"]
        B["Bytes on a request<br/>(cookie, header, certificate)"]
        C["Verified Principal<br/>+ claims"]
        D["Permit / Deny<br/>on this action"]
    end
    A -->|"presents a Credential<br/>(the only thing that crosses)"| B
    B -->|Authentication verifies| C
    C -->|Authorization evaluates| D
```

The two arrows inside the boundary are different operations with different inputs, different failure modes, and different owners. Collapsing them is the defect this book names most often, and [Identity vs Authentication vs Authorization](../02-identity-vs-authentication-vs-authorization/README.md) is devoted to keeping them apart.

### Why this is a discipline and not a library call

Every mainstream framework ships an authentication module, and every such module solves the easy half: verifying a password hash, validating a JWT signature, terminating a TLS connection with a client certificate. What no library can decide is the part that actually causes incidents:

- **Where the Enforcement Point belongs.** A permission check at the edge gateway is uniform and cheap but cannot see resource ownership ("is *this* invoice in *this* tenant?"). A check inside business logic sees everything but must be repeated at every call site, and the nineteenth call site is the one that forgets. Both are defensible; neither is free. Part III, Chapter 9 argues the placement.
- **What a Principal is allowed to carry across a boundary.** Forwarding an end user's Session cookie from an internal service to a third-party API is a design error, not a configuration error — a library will happily do it.
- **What happens when a Credential leaks.** A leaked password affects one Identity. A leaked internal signing key affects every Identity the issuer can mint. A leaked over-scoped API key affects everything the third party permitted. These are three different blast radii, and the design decision that bounds them was made long before the leak.
- **What "revoked" means in a distributed system.** A Session is revoked by deleting one row. A stateless Token is not revocable at all without reintroducing the lookup that made it stateless in the first place. [Sessions vs Tokens](../06-sessions-vs-tokens/README.md) sets this up; Part IV, Chapter 5 works the distributed case.
- **What must be provable afterwards.** "Who refunded this transaction, under what authority, at what time" is an Audit question, and Audit that was not designed in cannot be reconstructed from application logs.

Each of these is a topology and trust question spanning process and organizational boundaries. That is what makes the subject HLD rather than a matter of picking a hashing algorithm.

### The causal chain

The whole book hangs off one chain, given in [ARCHITECTURE.md](../../ARCHITECTURE.md):

```mermaid
flowchart TD
    A["Identity<br/>the persistent real-world referent"] --> B["Credential<br/>proof of control over that Identity"]
    B --> C["Authentication<br/>verifying the Credential"]
    C --> D["Session / Token<br/>a stand-in for repeated proof"]
    D --> E["Principal<br/>runtime identity + claims"]
    E --> F["Authorization Decision<br/>permit/deny this action on this resource"]
    F --> G["Enforcement<br/>the decision actually applied, somewhere specific"]
    G --> H["Privilege Boundary<br/>what a single compromise can reach"]
    H --> I["Audit<br/>durable record of the above"]
```

Read as a sentence: *an actor has an **Identity**; it proves control of that Identity by presenting a **Credential**; **Authentication** verifies the Credential; a **Session** or **Token** is issued so the Credential need not be presented again on every request; at request time the system materializes a **Principal** carrying claims; each requested action produces an **Authorization Decision** against those claims; the decision is **Enforced** at a specific place in the request path; the reachable damage is bounded by a **Privilege Boundary**; and every step is **Audited**.*

Three properties of the chain matter more than its contents:

**It is ordered, and the order is load-bearing.** Authorization consumes a Principal. A Principal is an output of Authentication. Therefore any system that evaluates permissions before establishing identity has either skipped a link or hidden one. When a design appears to skip a link, the link is usually implicit and unexamined — e.g. "requests from inside the VPC are trusted" is a real Authentication step whose Credential is *network position*, which is a terrible Credential because it cannot be revoked, rotated, or attributed.

**Each link fails differently.** A weak Credential yields account takeover. A weak Authentication step yields forgery. A long-lived Token yields a stale Principal — permissions revoked in the database but still asserted on the wire. A misplaced Enforcement Point yields an authorization bypass on the one path that skipped the middleware. A wide Privilege Boundary turns any of the above into a company-wide incident. Missing Audit means none of it can be reconstructed. Part I, Chapter 8 maps concrete attacks onto specific links.

**Only the configuration varies across systems.** The chain itself does not change between a login form and a mesh handshake. What changes is: what the Identity refers to (person vs workload), what the Credential is (password vs private key), who is able to verify it (only the issuer vs anyone holding a public key), whether a Session or a Token carries it forward, and which of the three trust relationships the whole thing sits inside.

### One chain, four domains

The comparison below is the whole premise of the book in one table. The nouns are unrelated; the structure is identical.

| | **Identity** | **Credential presented** | **Authentication mechanism** | **Session or Token** | **Authorization mechanism** | **Trust relationship** |
|---|---|---|---|---|---|---|
| **Web app login** | A human user account | Password + TOTP code | Password hash comparison (Argon2/bcrypt) + TOTP verification against a shared seed | Server-side Session, referenced by an opaque `HttpOnly` cookie | RBAC: roles on the account, checked per request in middleware and business logic | UI-to-service |
| **Mobile app via OAuth2/OIDC** | The same human account, at an identity provider | Authorization code + PKCE verifier (the password never reaches the app) | The app exchanges the code at the IdP's token endpoint; the API verifies the resulting JWT's signature, `iss`, `aud`, `exp` | Short-lived access Token + long-lived refresh Token | Scopes on the access Token, narrowed further by RBAC on the underlying account | UI-to-service |
| **Service mesh call** | A workload identity (e.g. `payments-api` in namespace `prod`) | An X.509 client certificate with a short lifetime, held by a sidecar | mTLS handshake: both peers verify each other's certificate against the mesh CA | The mutually-authenticated TLS connection itself; often plus a propagated JWT carrying the original end-user Principal | Service-level policy ("`orders` may call `POST /charge` on `payments`") plus end-user-level checks downstream | Service-to-service (internal) |
| **Call to a payment processor** | The *organization's* account at the processor | An API key, or an OAuth2 client-credentials access token, or an HMAC signature over the request body | The processor looks the key up in its own store, or verifies the HMAC with the shared secret it issued | Usually none — the Credential is presented on every call — or a short-lived client-credentials Token | Permissions the processor attached to that key (its scopes, its allowed endpoints, its rate limits) | Service-to-external-service |

Four observations from the table, each of which becomes a chapter later:

1. **The end-user's password appears exactly once**, in row one. Every other row has deliberately removed it from the path — via delegation (OAuth2), via workload identity (mTLS), or because there is no human at all. Reducing how many parties ever see a reusable human Credential is a recurring design goal, treated in [Authentication Models](../03-authentication-models/README.md).
2. **"Who can verify this Credential" differs structurally.** A password hash is verifiable only by the party holding the hash. An HMAC signature is verifiable only by a party holding the same shared secret — which means the verifier could also forge it. A JWT signed with an asymmetric key, or an X.509 certificate, is verifiable by anyone holding a public key and forgeable by nobody but the issuer. This single axis determines whether verification can be pushed to the edge, distributed to every service, or must remain centralized.
3. **Session and Token are not stylistic alternatives.** Row one can revoke access instantly by deleting a row, and pays a lookup on every request. Row two can verify with no lookup at all, and cannot un-issue a Token that has already been minted. The tradeoff is revocation against scalability, and it is decided per trust relationship, not once per company.
4. **Row four's Authorization is enforced by someone else.** The organization does not decide what its own API key may do at the processor; the processor does. All the organization controls is which key it requests, how narrowly scoped it is, and where it is stored — which is exactly why over-scoped API keys are a distinct threat in Chapter 8.

### The three trust relationships, briefly

The table's rightmost column names the second organizing axis of the book. Three relationships, three different answers to "who holds the Credential and how much do we trust that holder":

| Relationship | Shorthand | Default mechanism assumed unless stated otherwise |
|---|---|---|
| **UI-to-service** | Human via an untrusted client (browser, mobile app) to a service the organization owns | Session cookie, or OAuth2/OIDC producing a short-lived access Token + refresh Token |
| **Service-to-service (internal)** | One internally-owned workload to another, inside a perimeter the organization controls | mTLS with workload identity, or a short-lived internally-signed JWT, or both |
| **Service-to-external-service** | An internally-owned workload to a service the organization does not operate | API key, OAuth2 client-credentials grant, HMAC-signed requests, signed webhooks |

Full treatment is [Trust Boundaries](../07-trust-boundaries/README.md), which is the pivotal chapter of Part I. What matters here is the discipline it imposes: from Chapter 7 onward, every architecture discussion in this book names which relationship it is describing. A chapter — or a design review, or an interview answer — that says "authentication" without naming the relationship has silently defaulted to "a human at a browser," and that default is the origin of a large fraction of real production defects: session cookies forwarded to third parties, internal calls trusted because of network position, human MFA policies mechanically applied to service accounts that cannot type a code.

### The two failure modes that motivate everything else

Authentication and authorization systems fail in exactly two directions, and they are not symmetric.

**Denying a legitimate request** is a visible, self-reporting failure. Users complain, error rates spike, on-call is paged. It is expensive but bounded, and it is discovered in minutes.

**Permitting an illegitimate request** is silent. Nothing errors, no alert fires, the request returns HTTP 200. It is discovered by an external researcher, a regulator, or an attacker's use of the access — typically months later. The asymmetry has a direct design consequence: **when the system cannot decide, it must deny.** A Policy Decision Point that cannot be reached, a Token whose signing key cannot be fetched, a permission cache that has gone stale — every one of these resolves to deny, and the resulting availability problem is accepted as the cheaper failure. Part IV, Chapter 10 works through the cases where that rule is genuinely painful and what to do instead of quietly failing open.

## Architecture / Flow

The same chain, instantiated once for a UI-to-service login and once for an internal service-to-service call, with the boundaries drawn. The point of putting them side by side is that the *steps* are the same and only the *artifacts* differ.

```mermaid
sequenceDiagram
    autonumber
    participant U as Human (browser)
    participant E as Edge gateway
    participant AS as Auth service
    participant OS as Order service

    Note over U,E: ── public internet ──
    U->>E: POST /login {username, password, totp_code}
    E->>AS: POST /authenticate {username, password, totp_code}
    Note over AS: Authentication:<br/>verify Argon2 hash + TOTP window
    AS-->>E: Session created (opaque id), Principal resolved
    E-->>U: Set-Cookie: sid=opaque-value#59; HttpOnly#59; Secure#59; SameSite=Lax

    Note over U,E: ── later request, same public internet ──
    U->>E: GET /orders/9f2 with Cookie: sid=opaque-value
    E->>AS: Resolve sid → Principal {sub, roles, tenant}
    AS-->>E: Principal (or 401 if Session expired/revoked)
    Note over E,OS: ── internal network begins here ──
    E->>OS: GET /orders/9f2 + Principal propagated as internally-signed JWT
    Note over OS: Authorization: does this Principal hold<br/>order:read AND own tenant of order 9f2?
    OS-->>E: 200 order payload (or 403)
    E-->>U: 200
```

Two details in that diagram are the entire reason it is drawn with boundaries. First, the cookie stops at the edge — it never crosses into the internal network, because an opaque Session reference is meaningless to a service that cannot reach the Session store, and forwarding it would spread the Session's blast radius across every internal hop. Second, the Authorization step at the order service consults *both* a role claim and the resource's tenant, because a role check alone cannot answer "is this the requester's order" — the distinction between permission and ownership that [Authorization Models](../04-authorization-models/README.md) develops.

The internal leg of the same request, drawn as its own diagram because it is a different trust relationship:

```mermaid
sequenceDiagram
    autonumber
    participant OS as Order service
    participant PS as Payment service
    participant PP as Payment processor

    Note over OS,PS: ── internal network / service mesh ──
    OS->>PS: mTLS ClientHello + client cert (SPIFFE ID: spiffe://prod/ns/orders/sa/order-svc)
    PS-->>OS: ServerHello + server cert — both verified against mesh CA
    Note over PS: Authentication of the *workload*:<br/>cert chain valid, SAN matches allowed caller
    OS->>PS: POST /charge + Authorization: Bearer internal-JWT (carries end-user Principal)
    Note over PS: Authorization, two questions:<br/>1. may `orders` call POST /charge?<br/>2. may this end-user Principal charge this account?
    Note over PS,PP: ── third-party infrastructure ──
    PS->>PP: POST /v1/charges + Authorization: Bearer processor-api-key
    PP-->>PS: 201 charge created
    PS-->>OS: 200 {charge_id}
```

Notice what does *not* cross the last boundary: the end user's Principal, the internal JWT, and the mesh certificate are all meaningless to the processor and are not sent. What crosses is a Credential that belongs to the *organization*, not to the user — and whose permissions were decided by the processor. Three boundaries, three Credential types, three verifiers, one chain.

## Tradeoffs

The decisions introduced here and settled later, with the position this book takes:

| Decision | Options | Position |
|---|---|---|
| Where the Authorization Decision is enforced | Edge gateway only / per-service middleware / in business logic / all three | All three, layered: coarse denial at the edge, capability checks in middleware, ownership and tenancy checks in business logic where the resource is actually visible. Edge-only enforcement cannot see resource ownership and is therefore never sufficient alone. |
| What carries the Principal after login | Server-held Session + opaque cookie / self-contained signed Token | Session for UI-to-service (revocation matters more than a lookup), Token for service-to-service and for API clients (verifiability without a lookup matters more than instant revocation). Argued in [Sessions vs Tokens](../06-sessions-vs-tokens/README.md). |
| Basis of trust for internal calls | Network position ("it came from the VPC") / verified workload identity | Verified workload identity, always. Network position is an unrevocable, unattributable Credential shared by everything on the network, including anything an attacker gets a foothold on. |
| Credential shown to external services | Long-lived API key / short-lived client-credentials Token / per-request HMAC signature | Prefer short-lived tokens or per-request signatures. A long-lived key is acceptable only when the external party offers nothing better, and then only narrowly scoped and rotatable. |
| Behavior when the decision cannot be computed | Fail open (permit) / fail closed (deny) | Fail closed. A permitted illegitimate request is silent and unbounded; a denied legitimate request is loud and bounded. |

## Interview Angle

- The strongest opening move in "design a login system" is not naming a token format. It is asking **which of the three trust relationships is in scope**, and then walking the chain: Identity, Credential, Authentication, Session/Token, Principal, Authorization, Enforcement Point, Audit. Candidates who start with "I'd use JWTs" have answered link four and skipped the rest.
- Interviewers probe the Authentication/Authorization seam deliberately. "The JWT signature is valid — now what?" is a trap; the correct answer names the Principal produced by verification and then a *separate* permission evaluation against it. "Then the request is allowed" is the classic wrong answer, and Chapter 2 exists because it is so common.
- Volunteering blast radius unprompted is a senior signal: "if this key leaks, the attacker can do X to Y accounts for Z minutes, because the key is scoped to A and expires after B." Candidates who cannot answer it have designed authentication without designing privilege.
- Expect the trust relationship to be switched mid-interview: "same system, but now it's an internal service calling this API instead of a browser." A design coupled to cookies and login forms collapses; a design expressed as the chain reconfigures.
- Naming the fail-closed rule, and the one place it hurts (a PDP outage denying all traffic), shows operational experience rather than diagram experience.

## Key Takeaways

- Authentication and authorization machinery is required exactly when requests come from parties the system cannot inspect *and* not every party may do everything.
- Every such system is the same ordered chain: Identity → Credential → Authentication → Session/Token → Principal → Authorization Decision → Enforcement → Privilege Boundary → Audit. Only the configuration of each link varies.
- The chain's order is load-bearing: Authorization consumes a Principal that Authentication produced. A design that appears to skip a link has an implicit one — and "trusted because it came from our network" is the most dangerous implicit Credential there is.
- Three structurally different trust relationships — UI-to-service, service-to-service, service-to-external-service — get equal weight in this book, because who holds the Credential and what happens when it leaks differ in each. Any unqualified use of "authentication" has silently assumed a human at a browser.
- "Who is able to verify this Credential" — only the issuer, anyone with a shared secret, or anyone with a public key — determines whether verification can be distributed or must stay centralized.
- Permitting an illegitimate request is silent and unbounded; denying a legitimate one is loud and bounded. Therefore: fail closed.
- Next: [Identity vs Authentication vs Authorization](../02-identity-vs-authentication-vs-authorization/README.md) splits the two operations that everything else depends on keeping apart.
