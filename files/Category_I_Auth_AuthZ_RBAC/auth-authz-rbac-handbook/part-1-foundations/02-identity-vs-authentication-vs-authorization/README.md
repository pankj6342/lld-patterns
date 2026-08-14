# Identity vs Authentication vs Authorization

> Three words routinely used as one, and the bug that results: a system that checks a Token's signature, finds it valid, and lets the request through.

**Depends on:** [Understanding Authentication and Authorization Systems](../01-understanding-authentication-and-authorization-systems/README.md)
**Used by:** every later chapter; [Authorization Models](../04-authorization-models/README.md), [Trust Boundaries](../07-trust-boundaries/README.md), [Part II — Principal](../../part-2-domain-model/02-principal/README.md)

## Core Idea

**Identity** is who someone or something *is*, persistently, independent of any request. **Authentication** is the act of proving, right now, that a party controls a claimed Identity. **Authorization** is the act of deciding whether the resulting Principal may perform one specific action on one specific resource, right now.

They have different lifetimes (permanent, per-session, per-request), different inputs (a registry, a Credential, a Policy), and different failure consequences (impersonation, forgery, privilege escalation). The single most common security defect in application code is treating the successful completion of the second as if it answered the third.

## Concept

### Three questions, three lifetimes

| | Question answered | Input | Output | Lifetime | Failure means |
|---|---|---|---|---|---|
| **Identity** | Who exists, and who is this in the real world? | An identity registry — user directory, workload registry, device inventory | A stable identifier (`sub`, employee ID, SPIFFE ID) | Permanent — outlives every Session, survives password changes and job changes | Two real actors collapse into one identifier, or one actor gets two; attribution and revocation both break |
| **Authentication (AuthN)** | Does this party control the Identity it claims? | A Credential (password, private key, certificate, assertion from a trusted issuer) | A **Principal**: the Identity plus claims resolved now (roles, scopes, tenant, authentication strength, issue time) | Per authentication event; carried forward by a Session or Token until expiry or revocation | Impersonation — an attacker acts as someone else, and Audit records the wrong actor |
| **Authorization (AuthZ)** | May *this* Principal do *this* action on *this* resource? | The Principal's claims + the resource's attributes + a Policy | Permit or Deny, with a reason | Per request, per action — often per resource within one request | Privilege escalation, cross-tenant data exposure, unauthorized state change |

The lifetime column is the operative one. Identity changes on the timescale of employment. Authentication is refreshed on the timescale of a session — minutes to weeks. Authorization must be re-evaluated on the timescale of a single action, because the answer legitimately differs between two requests carried by the *same* Session: `GET /invoices/7` permitted, `POST /invoices/7/refund` denied.

### Identity is not the Principal

This distinction is subtle and it matters throughout the book. An Identity is a real-world referent. A Principal is a runtime construction — the Identity *plus the claims that were true and relevant at Authentication time*.

The same human Identity produces different Principals under different circumstances:

- Priya logs into the internal admin console with password + WebAuthn: her Principal carries `roles: [support_agent, refund_approver]`, `amr: [pwd, webauthn]`, `tenant: acme`.
- Priya logs into the same console with password only, having skipped the security key: same Identity, but her Principal carries `roles: [support_agent]` — `refund_approver` requires strong authentication, so the claim is not issued.
- Priya authorizes a third-party analytics tool via OAuth2: the tool acts with a Principal derived from Priya's Identity but carrying `scope: reports.read` only — deliberately less than Priya can do herself.
- Priya's overnight report job runs under a service account: a *different* Identity entirely, with claims that let it read every tenant's aggregates and write nothing.

One Identity, four Principals, four different effective Privileges. Systems that store roles as a property of the *user record* and load them unconditionally at login cannot express any of the last three cases, which is why [Part II — Principal](../../part-2-domain-model/02-principal/README.md) models the Principal as its own thing rather than as a pointer to a user row.

### The seam: Authentication produces, Authorization consumes

```mermaid
flowchart LR
    subgraph AN["Authentication — once per session"]
        C["Credential<br/>presented"] --> V["Verify:<br/>hash / signature /<br/>cert chain / assertion"]
        V --> P["Principal produced<br/>{sub, roles, scopes,<br/>tenant, amr, exp}"]
    end
    subgraph AZ["Authorization — once per action"]
        P --> D["Policy evaluated:<br/>Principal claims ×<br/>resource attributes ×<br/>requested action"]
        D --> R["Permit / Deny"]
    end
    V -.->|"fails → 401 Unauthorized<br/>'we do not know who you are'"| X1["reject"]
    D -.->|"denies → 403 Forbidden<br/>'we know who you are;<br/>you may not do this'"| X2["reject"]
```

The Principal is the interface between the two halves, and it is a genuine interface: everything Authentication learned must be encoded into it, because Authorization sees nothing else. If a Policy needs to know that the user authenticated with a hardware key (for step-up on high-value refunds), the `amr` claim must be on the Principal — Authorization cannot go back and ask how the login happened.

The HTTP status codes make the seam visible, and they are almost universally misused. **401 Unauthorized** means Authentication failed or was absent: the system does not know who is calling, and a different Credential might help. **403 Forbidden** means Authentication succeeded and Authorization denied: the system knows exactly who is calling, and retrying with the same Credential will never help. A service that returns 401 on a permission failure is telling clients to re-authenticate in a loop that cannot succeed; a service that returns 403 on a missing Credential prevents clients from knowing they should log in.

### The classic bug: valid signature treated as permission

The defect appears in review as something that looks defensible:

```
Middleware:
  token = request.header("Authorization").stripPrefix("Bearer ")
  if (jwt.verifySignature(token, publicKey)) {
      proceed to handler          // ← the bug
  } else {
      return 401
  }
```

The signature check establishes something real and something narrow: *this Token was minted by the holder of the signing key and has not been altered since*. That is all. It does not establish any of the following, each of which is a separate check that must be written down somewhere:

| Missing check | What a valid signature does not tell you | Consequence when omitted |
|---|---|---|
| `exp` / `nbf` | Whether the Token is still within its validity window | A Token from six months ago still works; logout and session expiry are fiction |
| `iss` | Which issuer minted it | A Token minted by the *staging* issuer, or by a different tenant's IdP that shares the key material, is accepted in production |
| `aud` | Which service it was intended for | A Token issued for the low-value analytics API is replayed against the payments API — the confused-deputy variant covered in [Threat Model](../08-threat-model-for-authn-and-authz/README.md) |
| Revocation state | Whether the Session behind it was terminated, the user disabled, or the key rotated | A fired employee retains access for the Token's full lifetime |
| **The permission itself** | Whether this Principal may perform *this action* | Any authenticated caller can invoke any endpoint. This is the authorization bypass. |
| **Resource ownership / tenancy** | Whether the *specific resource* belongs to this Principal's tenant or is owned by them | `GET /invoices/9931` returns another customer's invoice — IDOR, the most reported class of API vulnerability |

The last two rows are the ones that make this a category error rather than an incomplete validation list. Rows 1–4 are still Authentication: they are part of correctly verifying the Credential. Rows 5–6 are Authorization, and no amount of improving the Token validation logic will produce them, because they require inputs — the requested action, the resource's owner and tenant — that the Token does not contain and cannot contain.

The corrected shape separates the two explicitly:

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant MW as AuthN middleware
    participant H as Handler / business logic
    participant PDP as Policy Decision Point
    participant DB as Data store

    C->>MW: GET /invoices/9931 + Authorization: Bearer access-token
    Note over MW: Authentication only:<br/>signature, iss, aud, exp/nbf, revocation
    alt Credential invalid
        MW-->>C: 401 Unauthorized
    else Credential valid
        MW->>H: request + Principal {sub, roles, scopes, tenant, amr}
        Note over H: Principal exists. Nothing is permitted yet.
        H->>PDP: may Principal perform invoice:read?
        PDP-->>H: Permit (role support_agent grants invoice:read)
        H->>DB: load invoice 9931
        DB-->>H: invoice {tenant: globex, owner: u_5512}
        H->>PDP: may Principal read THIS invoice?<br/>(tenant match? ownership? )
        PDP-->>H: Deny — principal.tenant=acme ≠ resource.tenant=globex
        H-->>C: 403 Forbidden (audited: deny, reason tenant_mismatch)
    end
```

Two Authorization calls, not one, and the second happens *after* the resource is loaded. That ordering is unavoidable: a tenancy or ownership check cannot be made before the system knows which tenant owns the resource. It is also why edge-gateway-only enforcement is structurally insufficient — the gateway can answer the first question and never the second. Part III, Chapter 9 develops where each check belongs; Part IV, Chapter 7 covers making the tenancy check impossible to forget rather than merely required.

### Why the conflation happens

It is worth naming the mechanisms, because they are structural rather than careless:

- **Frameworks bundle them.** A single `@Authenticated` or `requireAuth()` decorator gates the endpoint, and the fact that it says nothing about permissions is invisible at the call site. Adding a *second* annotation feels redundant.
- **The first version of every system has one role.** When every authenticated user is a full user, "authenticated" and "authorized" genuinely coincide. The code written under that assumption survives the introduction of the second role.
- **Tokens carry claims, which look like permissions.** A Token containing `roles: [admin]` invites the reading that possessing the Token *is* the permission. It is not: the claim is an input to a decision that still has to be made, and the resource-level half of that decision is not in the Token at all.
- **The failure is silent.** As established in Chapter 1, over-permitting produces HTTP 200 and no alert. There is no feedback loop that surfaces a missing permission check until someone goes looking.

### Authorization is per-action, not per-session

A related error: resolving permissions once at login and treating the result as valid for the session's lifetime. This is not the same bug as above — the permission check exists — but it fails on a different axis.

```mermaid
sequenceDiagram
    autonumber
    participant U as User
    participant S as Service
    participant A as Admin
    participant ST as Permission store

    U->>S: login (password + TOTP)
    S->>ST: resolve roles for Identity
    ST-->>S: [support_agent, refund_approver]
    Note over S: Principal cached in Session for 8 hours
    A->>ST: revoke refund_approver from this Identity<br/>(incident: agent under investigation)
    ST-->>A: revoked
    U->>S: POST /invoices/7/refund with same Session
    Note over S: Session cache still says refund_approver
    S-->>U: 200 refunded — revocation had no effect
```

The gap between "revoked in the store" and "no longer effective on the wire" is the central distributed-systems problem of authorization, and it exists for Sessions (cached Principal), for Tokens (claims frozen at issue time), and for permission caches in every service. It is not solvable by discipline; it is bounded by design decisions — short Token lifetimes, revocation propagation, re-resolving claims on sensitive actions. [Sessions vs Tokens](../06-sessions-vs-tokens/README.md) frames the tradeoff, and Part IV, Chapters 5, 6, and 9 solve it.

The practical rule this chapter fixes: **claims may be cached; decisions are made per action.** Caching that Priya holds `refund_approver` for 60 seconds is a bounded, deliberate staleness. Caching that Priya was permitted to refund invoice 7 and reusing that for invoice 9 is not caching, it is a bug.

## Architecture / Flow

Where each of the three concepts physically lives in a typical system, with boundaries drawn. This is the map that later parts fill in.

```mermaid
flowchart TB
    subgraph PUB["Public internet — untrusted client"]
        BR["Browser / mobile app<br/>holds: Session cookie or access Token"]
    end
    subgraph EDGE["Edge — DMZ"]
        GW["Gateway<br/>Authentication: verify cookie/Token<br/>produces Principal<br/>Authorization: coarse — is this route<br/>allowed for this role at all?"]
    end
    subgraph INT["Internal network"]
        IDP["Identity provider / Auth service<br/>owns: Identity registry, Credential store,<br/>Session store, Token issuance"]
        SVC["Business service<br/>Authorization: fine — permission +<br/>ownership + tenancy on the loaded resource"]
        PDP["Policy Decision Point<br/>evaluates Policy against Principal<br/>+ resource attributes"]
        AUD["Audit store<br/>authn attempts, authz decisions,<br/>privilege changes"]
    end

    BR -->|"Cookie: sid=... | Authorization: Bearer ..."| GW
    GW -->|"resolve Session / validate Token"| IDP
    GW -->|"request + Principal as internally-signed JWT"| SVC
    SVC -->|"Principal + action + resource attributes"| PDP
    PDP -->|Permit / Deny + reason| SVC
    IDP -.->|authentication outcome| AUD
    PDP -.->|decision + reason| AUD
```

Three ownership facts the diagram fixes:

- **Identity lives in exactly one place.** The identity registry is the authority on which Identities exist. Business services never mint Identities; they receive Principals. A service that can create a user account out of a request has moved the identity boundary into itself.
- **Authentication happens at one boundary per hop, not once globally.** The gateway authenticates the human's Credential; the internal call is authenticated *again*, by workload identity, when it crosses into the internal network. Chapter 7 explains why re-verification at each boundary is the definition of a Trust Boundary rather than paranoia.
- **Authorization happens twice, at different granularities, and the fine-grained half cannot move to the edge.** The gateway sees the route and the Principal. Only the service sees the resource.

## Tradeoffs

| Decision | Options | Consequence | Position |
|---|---|---|---|
| Where the Principal is constructed | At the gateway once, forwarded downstream / independently at each service | Gateway construction is one place to get right and one place to compromise; per-service construction is duplicated work and duplicated bugs | Construct at the gateway, forward as a short-lived internally-signed JWT, and have each service *verify* that JWT rather than trust the hop. Never accept an unsigned identity header from a peer. |
| Claim freshness | Claims embedded at Authentication time / re-resolved per request | Embedded claims are fast and stale; re-resolution is fresh and adds a dependency on the permission store in every request path | Embed, with short lifetimes, plus forced re-resolution on high-value actions (step-up). Accept bounded staleness explicitly rather than pretending it is absent. |
| Enforcement granularity | Route-level only / route + resource-level | Route-level alone cannot express ownership or tenancy, and yields IDOR | Both. Route-level at the edge for cheap early denial, resource-level in the service where the resource is loaded. |
| Status code on permission failure | 401 / 403 / 404 | 401 sends clients into a re-auth loop that cannot succeed; 404 hides resource existence but also hides genuine bugs | 403 by default. 404 only when the existence of the resource is itself confidential (e.g. private repositories), and then consistently, not case-by-case. |
| Modelling roles | Attribute of the user record / claims on a per-authentication Principal | User-record roles cannot express scoped delegation, step-up-conditional roles, or impersonation | Principal-scoped claims. The user record holds Grants; the Principal holds what was actually issued for *this* authentication. |

## Interview Angle

- "The JWT is valid, so we let the request through" is the answer interviewers are fishing for. The correct response names the Principal as the *output* of validation and then a separate Policy evaluation as the next step — and mentions that the resource-level check comes after the resource is loaded.
- Asked to enumerate what to validate on a Token, a complete answer covers signature, `iss`, `aud`, `exp`/`nbf`, and revocation state — and then explicitly says that all five are Authentication, and Authorization has not started yet.
- 401 vs 403 is a fast proxy for whether a candidate distinguishes the two operations. Getting it right, and explaining *why* (retrying with the same Credential can never fix a 403), is worth more than it looks.
- A strong candidate volunteers that one human Identity yields different Principals — admin session vs support session vs OAuth-delegated third party — and that this is why roles cannot live on the user record alone.
- Expect "we cache permissions at login for performance — what breaks?" The answer is revocation latency, and the mitigation is bounded staleness (short TTL) plus re-resolution on sensitive actions, not "we'd invalidate the cache," which just relocates the problem to Part IV.

## Key Takeaways

- Identity is permanent and lives in a registry; Authentication is per-session and consumes a Credential; Authorization is per-action and consumes a Policy. Different lifetimes, different inputs, different failure modes.
- The Principal is the interface between Authentication and Authorization. Anything a Policy needs to know about *how* authentication happened must be encoded as a claim, because Authorization cannot look back.
- A valid signature proves only "minted by the key holder, unaltered." It does not prove currency (`exp`), origin (`iss`), intended recipient (`aud`), non-revocation, permission, or ownership.
- The permission check and the ownership/tenancy check are two distinct Authorization calls, and the second necessarily happens after the resource is loaded — which is why edge-only enforcement is never sufficient.
- 401 means "we do not know who you are"; 403 means "we know, and you may not." Conflating them is a visible symptom of conflating the two operations.
- Claims may be cached with bounded staleness; decisions are made per action. Resolving permissions once per Session and reusing them is a revocation defect, not an optimization.
- Next: [Authentication Models](../03-authentication-models/README.md) classifies the Credential types that feed the left half of this diagram.
