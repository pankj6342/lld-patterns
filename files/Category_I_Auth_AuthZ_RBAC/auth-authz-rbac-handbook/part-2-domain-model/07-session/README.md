# Session

> Server-held state with a real lifecycle: issued, active, elevated, expired, revoked. The one Carrier the system still owns after it has been handed out — which is why every transition below is reachable.

**Depends on:** [Credential](../03-credential/README.md), [Principal](../02-principal/README.md), [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md)
**Used by:** [Token](../08-token/README.md), [Audit Log](../11-audit-log/README.md), [Part III — Session vs Token Architecture](../../part-3-architecture/08-session-vs-token-architecture/README.md), [Part IV — Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), [Part VI — Web App Login and Session](../../part-6-case-studies/01-web-app-login-and-session/README.md)
**Trust relationship:** UI-to-service. A Session is only expressible where every verifier can reach the Session store, which is the edge of one organization's network; the internal and external relationships use [Tokens](../08-token/README.md) instead, for the reasons argued in [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md).

## Core Idea

A **Session** is server-held state that lets a [Principal](../02-principal/README.md) be recognized across requests without re-presenting a [Credential](../03-credential/README.md). The client holds only an opaque reference; all meaning lives on the server.

[Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) settled why a Session is chosen over a Token for UI-to-service and what that trade buys. This chapter models the entity: which fields exist and why each one is load-bearing, the two independent expiry clocks, and the lifecycle — which is a genuine state machine, because the server owns the object and can therefore change it.

## Concept

### The field set, and why each field is not optional

Every field below exists because removing it makes a specific real operation impossible. That is the test used throughout, rather than completeness.

| Field | Purpose | What its absence breaks |
|---|---|---|
| `id` | The opaque reference the client returns — high-entropy, meaningless, never derived from anything | Guessable identifiers make session prediction an attack |
| `identity_id` | Which Identity this Session authenticates | — |
| `tenant_id` | Which tenant this Session is acting inside | A human belonging to three tenants would need one Session carrying a set, which converts every tenancy check into one that passes ([Principal](../02-principal/README.md)) |
| `credential_id` | Which of the Identity's [Credentials](../03-credential/README.md) established it | "Terminate every session created with the leaked password, keep the passkey sessions" is not a query anyone can write |
| `auth_methods` (`amr`) | Which factors were used | Step-up-gated Policies cannot be evaluated at the point of action ([Policy](../06-policy/README.md)) |
| `created_at` | Absolute clock origin | Absolute expiry cannot be computed |
| `last_active_at` | Sliding clock origin | Idle timeout cannot be computed |
| `absolute_expiry_at` | Hard end, regardless of activity | A session refreshed forever is a permanent Credential |
| `idle_timeout_seconds` | The sliding window's width, per session class | An admin session and a shopping session get the same window, which is wrong in both directions |
| `device_fingerprint`, `ip` at creation | Anomaly signalling | Impossible-travel and device-change detection have no baseline |
| `revoked_at`, `revoked_reason` | Explicit termination with cause | Cannot distinguish logout from admin termination from credential compromise in Audit |
| `elevation` reference | The active [Grant](../10-grant-and-delegation/README.md) from a step-up, with its own expiry | JIT elevation cannot be attached to a session, so elevation becomes a standing Role |
| `csrf_secret` | Per-session secret for CSRF tokens | Cookie-borne authentication needs CSRF defense ([Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md)) |

Two of these are the ones usually missing. `credential_id` costs nothing and is the difference between a surgical and a blunt response to a credential compromise — the cascade described in [Credential](../03-credential/README.md), step 2. And `revoked_reason` is what lets a support agent distinguish "the user logged out" from "we terminated this because the account was compromised," which is the first question asked when a user complains they were signed out.

What the Session must *not* hold: Credential material, and a frozen copy of the Principal's Roles. Caching resolved roles on the Session row is tempting and reintroduces exactly the staleness a Session was chosen to avoid — the revocation gap from [Part I, Chapter 2](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md). If roles are cached for latency, they are cached with an explicit short TTL and labelled as a cache, not stored as session state.

### Two clocks: sliding and absolute

A Session has two independent expiry mechanisms, and mature systems run both because each fails in a way the other covers.

**Sliding (idle) expiration** ends the Session after a period of inactivity, and each request resets the clock. It matches user expectation — working continuously should not require re-login — and it limits exposure of an abandoned session on a shared machine.

**Absolute expiration** ends the Session a fixed time after creation, regardless of activity. It exists because sliding expiration alone has no ceiling: a stolen session reference that the attacker uses every few minutes never expires. Absolute expiry is what converts "until the attacker stops" into a bounded number.

```mermaid
flowchart LR
    subgraph S1["Sliding only — no ceiling"]
        A1["created 09:00"] --> A2["active … each request<br/>resets the 30-min idle clock"]
        A2 --> A3["a thief polling every 25 min<br/>holds the session indefinitely"]
    end
    subgraph S2["Absolute only — hostile to users"]
        B1["created 09:00,<br/>hard expiry 17:00"] --> B2["user forcibly re-authenticates<br/>at 17:00 mid-task,<br/>and again the next morning"]
    end
    subgraph S3["Both — the correct pair"]
        C1["created 09:00"] --> C2["idle timeout 30 min<br/>(ends abandoned sessions)"]
        C2 --> C3["absolute expiry 12 h<br/>(bounds a stolen reference)"]
        C3 --> C4["Session ends at whichever<br/>arrives first"]
    end
```

The widths are a security parameter, chosen from blast radius exactly as Token lifetime is in [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md):

| Session class | Idle timeout | Absolute expiry | Reasoning |
|---|---|---|---|
| Consumer shopping | 30–60 min | 30 days, `Remember me` extending it | Low blast radius; friction costs conversions |
| Back-office console | 15–30 min | 8–12 hours | One shift. A session that survives overnight is a session an attacker uses overnight |
| Administrative / privilege-minting | 5–15 min | 1–4 hours, plus step-up per sensitive action | Standing admin access is the largest human blast radius in the system |
| Banking / payments | 5–10 min | 20–30 min | Regulatory expectation, and the action value justifies the friction |

The row worth defending is the administrative one. An 8-hour admin session with `role:assign` in it is 8 hours of standing privilege-minting capability attached to one stolen cookie. The correct design attaches the sensitive capability to a short-lived elevation on the Session rather than to the Session itself, which is the `elevation` field above and the JIT flow from [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md).

### Device fingerprint and IP: signals, not controls

These fields are frequently misunderstood in both directions. Stated precisely:

**As a hard binding, they fail.** Refusing a Session when the IP changes breaks mobile networks (carrier NAT reassignment mid-session), corporate egress pools, VPN toggles, and IPv6 privacy addressing. Refusing on user-agent change breaks browser auto-updates. A system that hard-binds either produces constant spurious logouts, users are trained to accept re-authentication as normal, and phishing gets easier rather than harder.

**As anomaly signals, they are valuable.** An abrupt change of ASN and country between two requests four seconds apart is not a legitimate user. The correct response is not a hard denial but a *graduated* one: require step-up re-authentication for sensitive actions, notify the account owner, and record the anomaly in [Audit](../11-audit-log/README.md) so it is available during an investigation.

The genuine hard binding available for a Session is the cookie's own attributes — `HttpOnly`, `Secure`, `SameSite` — plus rotating the identifier on privilege change. Those are controls. Fingerprints are detection, and conflating detection with control is how a system ends up with neither.

### The identifier and its rotation

The Session identifier is opaque, high-entropy (128 bits or more from a CSPRNG), and carries no information — the property that makes a leaked reference tell an attacker nothing about the user, per [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md).

It must be **rotated on every privilege change**: at login, at step-up, at tenant switch, and on logout. The reason is session fixation ([Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md)): if an attacker can cause the victim's browser to hold a known identifier before login, and the identifier survives login, the attacker now holds a reference to an authenticated Session. Rotation invalidates the pre-login identifier, and the rotation must be atomic — two simultaneously valid identifiers for one Session is the vulnerability, not the fix, which is the aggregate invariant stated in [Chapter 1](../01-entities-aggregates-relationships/README.md).

Rotation is also what makes the state machine below have a `Sliding` self-transition on `Active` but a *new identifier* on the transition into `Elevated`: the privilege level changed, so the reference changes.

### Lifecycle

A Session is a genuine state machine — the clearest instance of one in this book — and this chapter borrows the **State-Machine and Lifecycle handbook**'s vocabulary explicitly rather than re-deriving it, as [ARCHITECTURE.md](../../ARCHITECTURE.md) specifies. In that handbook's terms: each box below is a **State**, each labelled arrow is a **Transition**, the bracketed conditions are **Guards** (a Transition is refused when its Guard is false), the events that fire them are **Triggers**, and the work performed on a Transition is an **Action**. The reason this vocabulary applies here and not to a [Token](../08-token/README.md) is that the server holds the Session object and can therefore *apply* a transition to it.

```mermaid
stateDiagram-v2
    [*] --> Issued : Authentication succeeds<br/>[Guard: Credential ACTIVE, Identity enabled]<br/>Action: create row, mint new sid, rotate old
    Issued --> Active : first authenticated request<br/>Action: set last_active_at
    Active --> Active : request arrives<br/>[Guard: now < last_active_at + idle_timeout<br/>AND now < absolute_expiry_at]<br/>Action: slide last_active_at
    Active --> Elevated : step-up succeeds<br/>[Guard: phishing-resistant factor,<br/>approver present if required]<br/>Action: attach elevation Grant,<br/>ROTATE sid, upgrade amr
    Elevated --> Active : elevation expires<br/>Action: detach Grant, downgrade amr,<br/>ROTATE sid
    Active --> Expired : idle timeout reached<br/>OR absolute_expiry_at reached
    Elevated --> Expired : same clocks apply —<br/>elevation does not extend them
    Active --> Revoked : logout · admin termination ·<br/>password change · Credential compromised ·<br/>Identity disabled
    Elevated --> Revoked : same triggers
    Issued --> Revoked : Credential compromise discovered<br/>before first use
    Expired --> [*] : reference now resolves to nothing → 401
    Revoked --> [*] : reference now resolves to nothing → 401
```

Four properties of this machine carry the design:

**`Revoked` is reachable, and that is the entire reason a Session is chosen for UI-to-service.** One write, and the next request gets a 401 — globally, with no propagation problem. The contrast with [Token](../08-token/README.md)'s machine, which has no such transition, is the tradeoff from [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) rendered as two diagrams.

**Every Transition into a different privilege level rotates the identifier.** `Active → Elevated` and `Elevated → Active` both do, and so does the initial `→ Issued`. The Guard-plus-Action pairing makes this checkable rather than remembered.

**`Expired` and `Revoked` are distinct terminal States, not one.** They produce the same 401 to the client and completely different Audit records, and the distinction matters during an investigation: a session that expired is uninteresting, a session that was revoked with reason `credential_compromised` is the start of a timeline.

**Elevation does not extend either clock.** `Elevated → Expired` exists deliberately. A step-up that reset the absolute expiry would let a user hold a session indefinitely by re-elevating, which converts JIT elevation back into standing privilege.

### A Session and the Tokens derived from it

At the edge, a Session is exchanged for short-lived internal [Tokens](../08-token/README.md) — one per callee audience — because an opaque reference is meaningless to a service that cannot reach the store. The domain consequence is that each minted Token records the Session that authorized it, and that back-reference is what makes the revocation cascade expressible:

```mermaid
flowchart LR
    S["Session sid=8f3a<br/>Revoked at 14:22"] -->|"authorized"| T1["internal JWT<br/>aud: invoices, exp 14:22:40"]
    S -->|"authorized"| T2["internal JWT<br/>aud: payments, exp 14:22:55"]
    S -->|"authorized"| T3["refresh Token (opaque, stateful)<br/>→ revoked with the Session"]
    T1 --> W["Residual window:<br/>in-flight Tokens stay valid until exp.<br/>Bounded by the 60-second internal lifetime —<br/>which is WHY internal audiences get 60 seconds"]
    T2 --> W
```

Revoking the Session immediately stops new Token issuance and immediately revokes the stateful refresh Token. It does not retract the internal Tokens already in flight, and that residual window is precisely why internal Token lifetimes are measured in seconds rather than minutes. This is the domain-model justification for a number that otherwise looks arbitrary. Making the window smaller than seconds requires per-request revocation checks, which is [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)'s subject.

### Concurrent sessions

One Identity holds many Sessions — laptop, phone, tablet, a second browser. Three decisions follow, and each has a defensible answer:

**Is there a cap?** Yes, and it should be generous (5–10) rather than tight. A cap exists to bound abuse (credential stuffing that succeeds creates thousands of sessions) and to make the "your active sessions" screen finite. Evicting the oldest on overflow is correct; refusing the new login is not, because it lets an attacker lock a user out by exhausting their slots.

**Is "log out everywhere" available?** It must be, and for a Session-based design it is one statement — `UPDATE sessions SET revoked_at = now(), revoked_reason = 'user_logout_all' WHERE identity_id = ?`. It is also the mandatory response to a password change or a credential compromise, and it is the operation that makes a Session-based design defensible in a way a stateless Token design is not.

**Does a session list belong in the UI?** Yes. Showing device, location, and last-active time per session, with individual termination, is one of the few genuinely effective user-facing security controls, because the user is the only party who knows that the Chrome session in another country is not theirs.

## Architecture / Flow

Creation with rotation, the sliding-write problem, and revocation — the three operations where a naive implementation goes wrong.

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser
    participant GW as Edge gateway
    participant AS as Auth service
    participant SS as Session store (Redis + durable backup)
    participant AUD as Audit store

    Note over BR,GW: ── public internet ──
    BR->>GW: POST /login (passkey assertion) + pre-login Cookie: sid=old
    GW->>AS: authenticate
    Note over AS: Credential verified → Principal exists.<br/>Nothing is authorized yet.
    AS->>SS: DELETE old sid, INSERT new sid<br/>(one transaction — two valid sids is session fixation)
    SS-->>AS: created { sid: new, credential_id, amr: [webauthn],<br/>idle 30m, absolute 12h, csrf_secret }
    AS->>AUD: authn success (identity, credential used, device, ip)
    AS-->>BR: Set-Cookie: sid=new#59; HttpOnly#59; Secure#59; SameSite=Lax<br/>+ CSRF token in a readable cookie or body

    Note over BR,SS: ── steady state: the sliding-write problem ──
    BR->>GW: GET /invoices (Cookie: sid=new)
    GW->>SS: read sid
    SS-->>GW: session row
    Note over GW,SS: naive: write last_active_at on EVERY request →<br/>one write per request per user, hot-key contention.<br/>fix: write only when the slide would move it by >60s
    GW->>SS: conditional touch (skipped for most requests)

    Note over BR,SS: ── revocation ──
    BR->>GW: POST /logout
    GW->>SS: revoked_at = now(), reason = user_logout,<br/>revoke refresh Tokens in this Session
    GW->>AUD: session revoked (reason, actor)
    GW-->>BR: Set-Cookie: sid=#59; Max-Age=0
    Note over GW: next request with the old sid resolves to nothing → 401.<br/>Internal Tokens already minted remain valid ≤ 60s.
```

The middle block is the operational detail that decides whether a Session store survives production. Sliding expiration implies a write on every request, which turns a read-mostly store into a write-heavy one and creates a per-user hot key. The fix is to make the touch conditional: only persist `last_active_at` when it would advance by more than a coarse granularity (30–60 seconds). The cost is that idle timeout is accurate to within that granularity, which nobody notices, and the benefit is roughly an order of magnitude fewer writes.

The second operational detail is store durability. A Session store on a cache with no persistence means a cache restart logs out every user simultaneously — recoverable, loud, and a bad afternoon. A Session store on a primary database means every request pays a database read. The standard answer is a fast in-memory store with persistence enabled and replication, accepting that Session loss is a degradation (mass re-login) rather than data loss, and sizing the blast radius accordingly. It is also the availability coupling named in [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md): the Session store down means all authenticated traffic fails, which is the price paid for immediate revocation.

## Data Shape

```
sessions
  id                   text PK      -- opaque, ≥128 bits CSPRNG; rotated on privilege change
  identity_id          uuid FK
  tenant_id            uuid         -- singular
  credential_id        uuid FK      -- which Credential established it; enables surgical revocation
  auth_methods         text[]       -- amr: ['pwd','webauthn']
  created_at           timestamptz
  last_active_at       timestamptz  -- written conditionally, not on every request
  absolute_expiry_at   timestamptz
  idle_timeout_seconds int          -- per session class, not global
  device_fingerprint   text         -- signal, not a control
  created_ip           inet
  elevation_grant_id   uuid NULL    -- active step-up, with its own shorter expiry
  csrf_secret          text
  revoked_at           timestamptz NULL
  revoked_reason       text NULL    -- USER_LOGOUT | LOGOUT_ALL | ADMIN_TERMINATED |
                                    -- PASSWORD_CHANGED | CREDENTIAL_COMPROMISED | IDENTITY_DISABLED
```

One paragraph on why this shape and not another: the two timestamp pairs exist because the two expiry clocks are independent and both are needed; `credential_id` and `revoked_reason` exist because the questions asked during an incident are "which credential established this" and "why did this end"; and `elevation_grant_id` is a reference rather than an embedded role list so that the elevation's own expiry and approver live on the [Grant](../10-grant-and-delegation/README.md) where they belong. Roles are deliberately absent — they are resolved from Grants when the [Principal](../02-principal/README.md) is materialized, because caching them here reintroduces the staleness a Session exists to avoid. Rows are retained after revocation for the audit retention period, not deleted, so that "which sessions existed during the incident window" remains answerable.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Expiry model | Sliding only / absolute only / both | Both. Sliding alone has no ceiling, so a reference used every few minutes never expires; absolute alone forces re-authentication mid-task. |
| Idle-timeout write | Touch on every request / conditional touch at coarse granularity | Conditional. Per-request writes create a per-user hot key and convert a read-mostly store into a write-heavy one, for accuracy nobody perceives. |
| Session store | Primary database / in-memory cache without persistence / in-memory with persistence and replication | In-memory with persistence. The database read per request is real latency; a non-persistent cache turns a restart into a global logout. |
| Device/IP change | Hard-bind and refuse / signal and require step-up | Signal. Hard binding breaks carrier NAT, VPNs, and IPv6 privacy addressing, trains users to accept re-authentication, and therefore makes phishing easier. |
| Roles on the session row | Cache for latency / resolve per request from Grants | Resolve, or cache with an explicit short TTL labelled as a cache. Storing them as session state reintroduces the revocation gap a Session was chosen to close. |
| Identifier rotation | Rotate at login only / at every privilege change | Every privilege change — login, step-up, tenant switch, logout — atomically. Two valid identifiers for one Session is session fixation. |
| Concurrent session cap | None / tight (1–2) / generous with oldest-eviction | Generous with eviction. A tight cap lets an attacker lock a user out by exhausting slots, and refusing the newest login is the wrong direction. |
| Admin sessions | Same lifetimes as user sessions / short lifetimes plus per-action step-up | Short plus step-up, with the sensitive capability attached to an elevation Grant rather than to the Session. An 8-hour admin session is 8 hours of standing privilege-minting capability on one cookie. |
| Session row retention | Delete on revoke / retain for the audit window | Retain. "Which sessions existed during the incident window, and why did each end" is a question deletion makes unanswerable. |

## Interview Angle

- "How long should a session last?" has no single answer, and the expected response is two numbers — idle timeout and absolute expiry — plus the reasoning that sliding alone has no ceiling. Candidates who give one number have modelled one clock.
- The operational detail that signals production experience is the sliding-write problem: naive per-request `last_active_at` updates make the Session store write-heavy with a per-user hot key, and the fix is a conditional touch at coarse granularity.
- Expect "how do you log the user out of everything?" For a Session design this is one statement, and saying so — then contrasting it with the Token case where nothing happens server-side — demonstrates that the [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) tradeoff is understood rather than memorized.
- Session fixation is a reliable probe. The answer is atomic identifier rotation on every privilege change, and the reason: an identifier that survives login is a reference the attacker planted and now holds.
- Volunteering that device fingerprint and IP are anomaly *signals* rather than bindings, with the concrete reason (carrier NAT, VPN toggles, IPv6 privacy addressing), avoids the common wrong answer of hard-binding and the resulting spurious-logout treadmill.
- The high-signal addition almost nobody makes: `credential_id` on the session row, so a compromised password can be responded to by terminating only the sessions it established, leaving passkey sessions alive. It costs one column and turns a blunt response into a surgical one.
- Naming the residual window — revoking the Session does not retract internal Tokens already minted, which is why internal audiences get 60-second lifetimes — connects Session to Token correctly and pre-empts the "so revocation is instant?" trap.

## Key Takeaways

- A Session is a server-owned, mutable aggregate. Because the server holds the object, `Revoked` is a reachable State — which is the whole reason Sessions are chosen for UI-to-service.
- Its lifecycle is a genuine state machine, and this book uses the State-Machine handbook's vocabulary directly: States (Issued, Active, Elevated, Expired, Revoked), Transitions, and Guards that refuse a Transition when their condition is false.
- Two independent clocks are required. Sliding expiration ends abandoned sessions; absolute expiration bounds a stolen reference. Elevation extends neither, or JIT elevation degrades into standing privilege.
- Every field is justified by an operation it enables. `credential_id` enables surgical revocation after a credential compromise; `revoked_reason` distinguishes logout from termination in Audit; `elevation_grant_id` keeps the step-up's expiry and approver on the Grant.
- Roles are not stored on the Session. Caching them there reintroduces the revocation staleness that choosing a Session was meant to avoid.
- The identifier is opaque, high-entropy, and rotated atomically on every privilege change. Two simultaneously valid identifiers for one Session is session fixation.
- Device fingerprint and IP are anomaly signals, not controls. Hard binding breaks legitimate network behaviour and trains users to accept re-authentication.
- Sliding expiration implies a write per request unless the touch is made conditional at coarse granularity — the difference between a read-mostly store and a hot-key write problem.
- Revoking a Session stops new issuance and kills its refresh Token immediately, but does not retract internal Tokens already in flight. That residual window is why internal Token lifetimes are seconds.
- Next: [Token](../08-token/README.md) — the same Carrier role, with a lifecycle missing exactly one transition.
