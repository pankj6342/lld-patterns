# Bank-Grade MFA and Step-Up Auth

> Authentication strength as an authorization input: the same Session may read a balance and must not move £8,000 — and the signature that authorizes the transfer must be over *that* transfer, not over a login.

**Depends on:** [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md), [Threat Model for AuthN and AuthZ](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), [Session](../../part-2-domain-model/07-session/README.md), [Policy](../../part-2-domain-model/06-policy/README.md), [Authorization Middleware and Enforcement Points](../../part-3-architecture/09-authorization-middleware-and-enforcement-points/README.md), [Specification Pattern for Policy Rules](../../part-5-design-patterns/08-specification-pattern-for-policy-rules/README.md)
**Used by:** [Generic Authorization Engine](../12-generic-authorization-engine/README.md)
**Trust relationship:** UI-to-service, high-assurance. A human at a browser or mobile app the organization does not control, where the value of individual actions varies by four orders of magnitude within a single Session.

## Core Idea

Most systems treat Authentication as a gate: pass it once, and every action inside the Session is equally authorized. That model is wrong wherever action values differ, and banking is the extreme case — the same Session that displays a balance can, under that model, empty the account.

The correction is to make **assurance a claim on the Principal** and an **input to the Authorization Decision**. The Principal carries which factors were used (`amr`), what assurance level they achieved (`acr`), and when (`auth_time`); the Policy for a high-value transfer requires a specific level, a recent timestamp, and — the part almost everyone omits — a signature over *this transaction's details*. Anything less is authenticated, but not authenticated *for this*.

This is [Part I, Chapter 5](../../part-1-foundations/05-privilege-and-least-privilege/README.md)'s just-in-time elevation applied per action rather than per role, and it is the only mechanism that bounds the blast radius of a stolen Session cookie to the low-value part of the surface.

## Concept

### The system

A retail bank's customer channels: a mobile app (the primary channel, ~85% of traffic) and a web application. One backend, one authorization model, deliberately — a separate "mobile API" is how a step-up requirement ends up enforced on one channel and not the other.

Actions, tiered by what a mistake or a compromise costs:

| Tier | Actions | Required assurance | Freshness | Transaction binding |
|---|---|---|---|---|
| **0 — read** | Balances, transaction history, statements | `acr: L1` — any completed login | Session validity | — |
| **1 — low-value movement** | Transfer to an existing trusted payee, under £250/day cumulative | `acr: L1` | Session validity | — |
| **2 — high-value movement** | Any transfer over £250, or to a payee added under 24h ago | `acr: L2` — possession + inherence | ≤ 3 min | **Required** — amount + payee signed |
| **3 — capability change** | Add payee, raise transfer limit, change phone/email, enrol a new device | `acr: L2` | ≤ 3 min | Required — the new value signed |
| **4 — recovery** | Reset credentials with no device available | `acr: L3` — out-of-band identity proofing | Per event | Manual review |

Tier 3 is above tier 2 in importance even though no money moves in it, and that inversion is the most commonly missed part of this design. Adding a payee is the *precondition* for fraud; if it requires less assurance than the transfer does, the attacker adds a payee cheaply and then sends £250 twenty times, or waits out the 24-hour rule. Fraud follows the path of least assurance, so tiering must consider the whole attack chain rather than each action in isolation.

### Assurance as claims, consumed by Policy

The Principal after login carries:

```
Principal {
  sub: "cust-88213",  roles: ["retail_customer"],
  amr: ["pwd", "otp"],           // factors actually used, per RFC 8176
  acr: "L1",                     // resolved assurance level
  auth_time: 1755000120,         // when the last human-interactive proof happened
  elevations: []                 // consumed, per-action grants — see below
}
```

Three properties make this workable rather than decorative:

**`amr` and `acr` are set by the Authentication layer and are never client-supplied.** They are the output of a verification the server performed. An app that sends `acr: L2` because it ran a local biometric check has asserted a claim, and [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md) puts that on the untrusted side — the point argued at length in [Mobile App OAuth2/OIDC](../02-mobile-app-oauth2-oidc/README.md).

**`auth_time` is separate from session validity.** A twelve-hour Session with an `auth_time` from eleven hours ago is perfectly valid for tier 0 and unacceptable for tier 2. Conflating the two is what makes "you are logged in, so you may transfer" feel correct.

**Elevation is per-action, not per-session.** This is the position that distinguishes a correct implementation. A step-up that sets `acr: L2` on the Session for 15 minutes creates a window in which *any* tier-2 action succeeds, including ones the customer never saw — which is precisely what a session-riding attacker waits for. Instead, a successful step-up produces a **single-use elevation** bound to one action, one set of parameters, and a three-minute expiry, and it is consumed by the execution.

### Transaction binding: what the signature is actually over

This is the part that separates bank-grade from ordinary step-up, and it is the control that regulatory frameworks such as PSD2's dynamic linking requirement exist to mandate.

An ordinary step-up asks "prove you are the customer, again." The customer signs a server-issued random challenge. If the customer's device or channel is compromised — banking malware in the browser, a malicious accessibility service on Android, a man-in-the-middle proxy — the attacker lets the customer complete that ceremony and then alters the transaction the ceremony authorized. The customer approved *an authentication*; the attacker executed *a transfer*.

Transaction binding removes the gap by making the signed material contain the transaction:

```
challenge = SHA-256( transaction_id ‖ amount ‖ currency ‖ payee_account ‖ nonce ‖ server_time )
```

The customer's authenticator signs that. The server recomputes it from the transaction it is about to execute and verifies the signature against it. If the amount or the payee differs by one character, the signature does not verify. And because the confirmation screen displays the same amount and payee that went into the hash, "what you see is what you sign" is a property of the protocol rather than a hope about the client.

```mermaid
flowchart TB
    subgraph BAD["❌ UNBOUND STEP-UP — 'prove it is you again'"]
        B1["Customer initiates: £80 to Alice"]
        B2["Server issues a RANDOM challenge"]
        B3["Customer signs the random challenge<br/>— the signature says nothing about<br/>amount or payee"]
        B4["🔴 Compromised channel rewrites the<br/>pending transaction: £8,000 to Attacker"]
        B5["Server: valid L2 signature ✓ → executes<br/>£8,000 to Attacker.<br/>Audit shows a properly step-up-authorized<br/>transfer, indistinguishable from a legitimate one"]
        B1 --> B2 --> B3 --> B4 --> B5
    end

    subgraph GOOD["✅ TRANSACTION-BOUND STEP-UP"]
        G1["Customer initiates: £80 to Alice"]
        G2["Server creates the transaction intent,<br/>then challenge = H(txn_id ‖ 80 ‖ GBP ‖<br/>alice_acct ‖ nonce ‖ time)"]
        G3["Confirmation screen shows £80 to Alice —<br/>the SAME values that are in the hash"]
        G4["Customer signs that challenge"]
        G5["Attacker rewrites the transaction to<br/>£8,000 to Attacker"]
        G6["Server recomputes the challenge from the<br/>transaction it is about to execute →<br/>H(txn ‖ 8000 ‖ attacker_acct ‖ ...) ≠ signed value<br/>→ signature INVALID → DENY + fraud alert"]
        G1 --> G2 --> G3 --> G4 --> G5 --> G6
    end
```

The mechanism that makes this practical is WebAuthn ([Part I, Chapter 3](../../part-1-foundations/03-authentication-models/README.md)): the challenge is arbitrary server-supplied bytes, so putting a transaction hash there costs nothing. The assertion is additionally origin-bound, which means the same ceremony that binds the transaction also defeats the phishing proxy that would otherwise relay it.

An out-of-band push approval on the mobile app achieves the same property by displaying the amount and payee in the push confirmation and signing them with a device-resident key. What does *not* achieve it: an SMS one-time code, because the code is unrelated to the transaction and the channel is independently attackable through SIM swap and SS7 interception. SMS remains acceptable at tier 1 for customers with no other option, and is unacceptable at tier 2 — a position banks have converged on the hard way.

### The decision, and the two places it is enforced

```mermaid
flowchart TD
    A["Request: POST /transfers<br/>{amount: 800000 minor, payee: acct-771}"] --> B["Session resolved → Principal<br/>{acr: L1, auth_time: 11h ago, elevations: []}"]
    B --> C{"Tier of this action,<br/>computed from amount, payee age,<br/>cumulative daily total, risk score"}
    C -->|"tier 0 or 1"| D["Capability check only:<br/>holds transfer:create ✓ → execute"]
    C -->|"tier 2"| E{"Is there an unconsumed elevation<br/>bound to THIS transaction intent?"}
    E -->|no| F["DENY 401 step_up_required<br/>{required_acr: L2, max_age: 180,<br/>binding: txn-9f2, allowed_methods:<br/>[webauthn, app_push]}<br/><br/>⚠️ the transaction intent is created and<br/>PENDING — nothing has moved"]
    E -->|yes| G{"Elevation checks:<br/>· acr ≥ L2<br/>· issued within 180s<br/>· single-use, unconsumed<br/>· bound hash == H(this txn's CURRENT fields)<br/>· same Session, same device"}
    G -->|"any check fails"| H["DENY + fraud signal.<br/>A binding mismatch is not a user error —<br/>it is evidence of tampering"]
    G -->|"all pass"| I["Consume the elevation atomically<br/>(compare-and-set: unconsumed → consumed)"]
    I --> J["Re-evaluate the FULL Policy at execution:<br/>balance, limits, sanctions, payee still valid,<br/>account not frozen since the challenge"]
    J -->|deny| K["DENY — elevation stays consumed.<br/>A new intent needs a new challenge"]
    J -->|permit| L["Execute · Audit {sub, acr, amr, auth_time,<br/>elevation id, txn hash, decision rule}"]
```

Two enforcement moments, and the second is the one that gets dropped: the elevation is verified **at execution**, not at confirmation. In a system where a confirmed transfer is queued for batch settlement, the authorization is re-derived at settlement time from a durable record — the transaction intent plus the consumed elevation's identifier plus the signed hash — and never from a credential carried through the queue. That is [Microservices mTLS + JWT Mesh](../03-microservices-mtls-jwt-mesh/README.md)'s asynchronous rule applied to a money movement: past the synchronous boundary, propagate the authorization record, not the Credential.

### Recovery is the weakest link, and it is where the design usually fails

Every assurance tier above is defeated if a customer who "lost their phone" can restore full capability through an email link. The rule: **recovery must not be a lower-assurance path to a higher-assurance capability.**

What that means concretely:

- Enrolling a new authenticator is a **tier 3** action, requiring existing tier-2 assurance — a second registered device, which is why the bank pushes customers to register two.
- With no registered device at all, recovery moves out of band entirely: identity proofing by video or in branch, a mandatory cooling-off period, and a hard restriction on the newly-recovered Session — no new payees and no transfers above tier 1 for 24 hours.
- Every recovery event notifies every registered channel, and the notification is not suppressible from the app, because suppression is the first thing an account takeover does.

The cooling-off period is unpopular, effective, and non-negotiable in this design. Account-takeover fraud is time-sensitive: the attacker needs to move funds before the customer notices, and a 24-hour window in which nothing can be moved converts a successful takeover into a detected one.

### Risk signals adjust the tier, and never replace the factor

A risk engine scores each request — new device, impossible travel, unusual payee, unusual hour, velocity, device integrity signals. Its output *raises* the required tier: a £100 transfer from an unrecognized device in a new country is evaluated as tier 2 even though the amount says tier 1.

What it must not do is *lower* the requirement. "The device is recognized, so skip the step-up" makes a device fingerprint — client-supplied, replayable, and observable to anyone on the channel — into a substitute for a factor. Device signals are signals, not Credentials ([Part IV, Chapter 3](../../part-4-distributed-systems/03-zero-trust-architecture/README.md)); they may add friction and must never remove it.

## Architecture / Flow

### Components, with boundaries drawn

```mermaid
flowchart TB
    subgraph PUB["🌐 PUBLIC INTERNET — untrusted clients"]
        MOB["Mobile app<br/>· device-bound WebAuthn key in the secure enclave<br/>· push approval channel<br/>· holds a Token, asserts NO assurance claim"]
        WEB["Web app<br/>· platform or roaming authenticator<br/>· HttpOnly session cookie"]
        AUTHR["Roaming authenticator<br/>(security key) — the tier-3 enrolment path"]
    end

    subgraph EDGE["🛡️ EDGE"]
        GW["API Gateway<br/>· one API for both channels — no 'mobile API'<br/>· resolves Session/Token → Principal with acr, amr, auth_time<br/>· strips every client-supplied assurance claim<br/>· rate limits step-up attempts per Session and per account"]
    end

    subgraph INT["🏢 INTERNAL NETWORK"]
        AS["AuthN service<br/>· WebAuthn registration + assertion<br/>· push-approval issuance<br/>· sets amr / acr / auth_time — the ONLY writer of these"]
        EL[("Elevation store<br/>elevation_id, session_id, acr, bound_hash,<br/>issued_at, expires_at (180s), consumed_at<br/>— single-use, compare-and-set")]
        RISK["Risk engine<br/>device, geo, velocity, payee novelty, integrity signals<br/>→ raises the required tier, never lowers it"]
        PDP["PDP<br/>tier rules as composable specifications<br/>(Part V ch.8)"]
        PAY["payment-service<br/>· creates the transaction intent<br/>· verifies the elevation AT EXECUTION<br/>· re-evaluates limits and sanctions"]
        LEDG["core-ledger<br/>the only mover of money"]
        NOTIF["notification-service<br/>every tier-2+ event to every registered channel,<br/>non-suppressible"]
        AUD[("Audit store<br/>acr, amr, auth_time, elevation id,<br/>bound txn hash, deciding rule")]
    end

    MOB -->|"① Bearer Token"| GW
    WEB -->|"① HttpOnly session cookie + CSRF"| GW
    AUTHR -.->|"signs a server challenge"| WEB
    GW -->|"② mTLS + internal JWT {sub, acr, amr, auth_time}"| PAY
    GW --> AS
    PAY --> PDP
    PDP --> RISK
    PDP --> EL
    AS --> EL
    PAY --> EL
    PAY --> LEDG
    PAY --> NOTIF
    AS -.-> AUD
    PAY -.-> AUD
    PDP -.-> AUD
    NOTIF -.->|"push + email + SMS"| MOB
```

Three decisions:

**One API for both channels.** A separate mobile backend is how a step-up requirement gets enforced on the web and forgotten on mobile — or, more often, how mobile ends up with a "trusted device" shortcut that becomes the cheapest attack path. Enforcement lives in the shared services, and the channel is a claim on the Principal, not a branch in the architecture.

**The elevation store is a distinct, single-use, compare-and-set store.** Not a flag on the Session, because a flag is not single-use and not bound to parameters. `consumed_at` set by an atomic compare-and-set is what makes concurrent replay of one elevation impossible.

**The AuthN service is the only writer of `amr`, `acr`, and `auth_time`.** No other component sets them, and the gateway strips any inbound value. This is the mechanical enforcement of "assurance is a server-verified output."

### A high-value transfer, end to end

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer (mobile app)
    participant GW as Gateway
    participant PAY as payment-service
    participant PDP as PDP
    participant RISK as Risk engine
    participant AS as AuthN service
    participant EL as Elevation store
    participant LEDG as core-ledger
    participant AUD as Audit store

    Note over C,GW: ══ boundary ① ══ Session is 11h old, acr L1, auth_time this morning
    C->>GW: POST /transfers {amount: 800000, currency: GBP, payee: acct-771}
    GW->>PAY: ══ boundary ② ══ mTLS + JWT {sub: cust-88213, acr: L1,<br/>amr [pwd, otp], auth_time: 07:12}
    PAY->>PAY: create transaction INTENT txn-9f2, status pending<br/>— nothing moves until authorized
    PAY->>PDP: decide {principal, transfer:execute, txn-9f2}
    PDP->>RISK: score {device known ✓, geo consistent ✓,<br/>payee added 40 days ago ✓, amount 4× the 90-day median ⚠️}
    RISK-->>PDP: tier 2 (amount), no escalation beyond it
    PDP->>EL: any unconsumed elevation bound to txn-9f2?
    EL-->>PDP: none
    PDP-->>PAY: DENY {reason: step_up_required, required_acr: L2,<br/>max_age: 180, binding: txn-9f2, methods [webauthn, app_push]}
    PAY->>AUD: authz.deny {sub, transfer:execute, txn-9f2,<br/>reason: insufficient_acr, held: L1, required: L2}
    PAY-->>GW: 401 step_up_required + binding reference
    GW-->>C: 401 with the challenge parameters

    Note over C,AS: ── the step-up ceremony, transaction-bound ──
    C->>AS: POST /step-up/challenge {txn: txn-9f2}
    AS->>PAY: read txn-9f2's CURRENT authoritative fields
    PAY-->>AS: {amount: 800000, currency: GBP, payee: acct-771}
    AS->>AS: challenge = SHA-256(txn-9f2 ‖ 800000 ‖ GBP ‖ acct-771 ‖ nonce ‖ ts)
    AS-->>C: WebAuthn request {challenge, rpId, allowCredentials, userVerification: required}
    Note over C: the confirmation screen displays £8,000.00 to acct-771 —<br/>the same values that are inside the challenge hash
    C->>C: secure enclave signs after biometric user verification<br/>(here the biometric is INSIDE the ceremony, so it is<br/>server-verifiable — unlike a local keychain unlock)
    C->>AS: POST /step-up/verify {credentialId, authenticatorData,<br/>clientDataJSON, signature}
    AS->>AS: verify signature against the registered public key ·<br/>origin + rpIdHash exact · UV flag set ·<br/>clientDataJSON.challenge == the challenge WE issued
    AS->>EL: INSERT elevation {id: el-77, session, acr: L2,<br/>bound_hash: <challenge>, expires_at: +180s, consumed: false}
    AS->>AUD: authn.step_up_success {sub, amr [webauthn], acr L2,<br/>bound to txn-9f2, elevation el-77}
    AS-->>C: 200 {elevation: el-77}

    Note over C,PAY: ── retry, now with the elevation ──
    C->>GW: POST /transfers/txn-9f2/execute {elevation: el-77}
    GW->>PAY: ══ boundary ② ══ mTLS + JWT (acr still L1 on the Session —<br/>the SESSION was not upgraded, deliberately)
    PAY->>EL: compare-and-set el-77: unconsumed → consumed
    EL-->>PAY: acquired {acr L2, bound_hash, issued 42s ago}
    PAY->>PAY: recompute H(txn-9f2's CURRENT fields) and compare<br/>to bound_hash → MATCH ✓ (nothing was altered after signing)
    PAY->>PDP: decide {principal + elevation el-77, transfer:execute, txn-9f2}
    PDP-->>PAY: permit {rule: tier2_bound_elevation}
    PAY->>PAY: re-evaluate at execution: balance ✓ · daily limit ✓ ·<br/>sanctions screen ✓ · payee still active ✓ · account not frozen ✓
    PAY->>LEDG: debit + credit (idempotent on txn-9f2)
    LEDG-->>PAY: settled
    PAY->>AUD: transfer.executed {sub, txn-9f2, amount, payee,<br/>acr L2, amr [webauthn], auth_time, elevation el-77,<br/>bound hash, rule: tier2_bound_elevation}
    PAY-->>C: 200
    Note over PAY: notification to every registered channel — non-suppressible.<br/>The Session's acr is STILL L1: the next high-value transfer<br/>requires its own challenge, bound to its own transaction
```

The last note is the design's core claim rendered as behaviour. The customer authenticated strongly, a single transfer executed, and the Session gained nothing. An attacker riding that Session ten seconds later is back to tier 1.

## Code

The tier check as it is usually written, and as it must be.

```java
// ❌ WRONG — the four defects that make step-up decorative.
if (session.isAuthenticated() && amount > THRESHOLD) {
    if (!session.getAttribute("mfa_done").equals(true))      // 1. session-wide flag
        return stepUpRequired();                             // 2. not bound to the transaction
    // 3. no freshness check — "mfa_done" was set at login this morning
    // 4. not single-use — every subsequent transfer reuses it
    transferService.execute(amount, payee);
}

// ✅ RIGHT — assurance, freshness, single-use, and transaction binding,
// all four verified at the moment of execution.
Elevation el = elevations.consume(request.elevationId())          // atomic CAS, single-use
        .orElseThrow(() -> new StepUpRequiredException(L2, Duration.ofMinutes(3), txn.id()));
require(el.acr().atLeast(L2),                        "insufficient_acr");
require(el.age().compareTo(Duration.ofMinutes(3)) < 0, "stale_elevation");
require(el.sessionId().equals(principal.sessionId()), "elevation_session_mismatch");
require(el.boundHash().equals(bindingHash(txn)),     "transaction_binding_mismatch"); // ← the one
// bindingHash recomputed from the transaction's CURRENT authoritative fields.
// A mismatch is tampering evidence, not a validation error: alert, do not retry.
decision = pdp.decide(principal.withElevation(el), "transfer:execute", txn);
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| All actions in a Session equally authorized | Authentication modelled as a gate | A stolen session cookie empties the account. This is the mistake the whole chapter exists to name |
| Step-up sets a session-wide `acr` for 15 minutes | It feels like the natural upgrade | A 15-minute window in which any high-value action succeeds, including ones the customer never saw |
| Elevation not single-use | A flag is simpler than a consumable record | One ceremony authorizes an unbounded number of transfers |
| Challenge not bound to the transaction | "Prove it is you" is the intuitive framing | A compromised channel swaps amount and payee after approval, and the Audit trail shows a properly authorized transfer |
| Binding computed from the request body rather than stored state | The values are right there | The attacker controls the request body, so the hash matches their own tampering |
| Elevation verified at confirmation, not at execution | The confirm step feels like the decision | A queued transfer executes later with no live authorization. The authorization record must travel, not the credential |
| Adding a payee requires less assurance than transferring | Only transfers move money | Fraud takes the cheaper path: add a payee, then send small amounts repeatedly |
| SMS OTP at tier 2 | Every customer has a phone | SIM swap and SS7 interception are routine, and the code is unrelated to the transaction |
| Client asserts that biometrics succeeded | The device did check | A client-supplied claim. Only a server-challenged ceremony produces a verifiable `amr` |
| Recognized device removes the step-up | It reduces friction measurably | A device fingerprint becomes a factor substitute. Risk signals may add friction, never remove it |
| Recovery restores full capability immediately | Locked-out customers are expensive | Recovery becomes the cheapest path to tier-3 capability, and every tier above it is void |
| Notifications suppressible in app settings | Users complain about noise | The first action of an account takeover is silencing the alarm |
| Separate mobile and web enforcement paths | Different teams, different stacks | The requirement is enforced on one channel. Attackers find the other in an afternoon |
| No rate limit on step-up attempts | The factor is strong | Push-notification fatigue attacks and OTP brute force both live here |
| `auth_time` conflated with session validity | Both are timestamps on the Session | An eleven-hour-old proof authorizes a same-second money movement |
| Binding mismatch treated as a retryable error | It looks like a validation failure | The single highest-signal fraud event in the system is discarded as user error |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Assurance representation | Boolean `mfa_done` / `amr` + `acr` + `auth_time` claims | Claims. A boolean cannot express which factor, how strong, or how recently |
| Elevation granularity | Session-wide upgrade / per-action single-use elevation | Per-action, single-use, 180 seconds. A session-wide upgrade is a window an attacker waits for |
| Transaction binding | Random challenge / hash of the transaction's authoritative fields | Bound. Without it, a compromised channel converts a legitimate approval into an arbitrary transfer |
| Binding source | Request body / stored transaction state | Stored state. Binding to attacker-controlled input authenticates the attack |
| Tier-2 factor | SMS OTP / app push with details shown / WebAuthn | WebAuthn first, app push second, SMS never at tier 2. Origin binding also defeats the phishing proxy |
| Where assurance is decided | Client asserts / server sets from a verified ceremony | Server only, with inbound claims stripped at the edge |
| Risk engine role | Can lower and raise the requirement / raises only | Raises only. Device recognition is a signal, not a factor |
| Verification point | At confirmation / at execution / both | At execution, from durable state. Confirmation-time-only breaks for anything queued |
| Payee addition tier | Below transfers / equal to high-value transfers | Equal or above. Preconditions to fraud need the assurance of the fraud itself |
| Recovery path | Email link / out-of-band proofing + cooling-off + capability restriction | The latter. Recovery must not be a cheaper route to expensive capability |
| Cooling-off after recovery | None / 24 hours limited capability | 24 hours. It converts most successful takeovers into detected ones |
| Notification policy | User-configurable / mandatory for tier 2+ | Mandatory and non-suppressible. Suppression is an attacker's first move |
| Channel architecture | Separate mobile API / one API, channel as a claim | One API. Divergent enforcement is the reliable outcome of divergent backends |
| Step-up on failure | Retry freely / rate-limited per Session and per account | Rate-limited, and a binding mismatch escalates rather than retries |

## Interview Angle

- "The user is already logged in — why ask again?" is the question this chapter answers, and the answer is that Authentication produced a Principal with a *strength* and a *time*, and a high-value action's Policy requires more of both. Framing assurance as an authorization input rather than as extra login is the senior move.
- Transaction binding is the highest-value thing to volunteer. Most candidates describe step-up as re-authentication; describing the signed material as containing the amount and payee, and naming the channel-tampering attack it prevents, is a different level of answer.
- Expect "how long does the step-up last?" A session-wide 15-minute upgrade is the common answer and the wrong one. Single-use, bound, three minutes, consumed atomically at execution.
- "Is Face ID enough for a £8,000 transfer?" is a trap with two correct halves: a local unlock is not server-verifiable, but the same biometric *inside* a WebAuthn user-verification ceremony is — because the signature is over a server-chosen challenge.
- "Where does this design break?" Recovery. A candidate who names account recovery as the weakest link, and proposes cooling-off plus capability restriction rather than a stronger email link, has thought about the whole chain.
- Naming payee-addition as needing tier-2 assurance shows the attack chain is being modelled rather than the individual action.

## Key Takeaways

- Authentication strength is an input to Authorization. The Principal carries `amr`, `acr`, and `auth_time`, and each action's Policy states the level and freshness it requires.
- Actions are tiered by what a compromise costs, across the whole attack chain. Adding a payee needs the assurance of the transfer it enables, or fraud simply takes the cheaper step first.
- Elevation is per-action, single-use, short-lived, bound to one transaction, and consumed atomically at execution. A session-wide assurance upgrade is a window an attacker waits out.
- Transaction binding is the difference between bank-grade and ordinary step-up: the signed challenge is a hash of the transaction's authoritative amount and payee, so a channel that alters them invalidates the signature. What the customer sees is what they sign.
- The binding hash is computed from stored state, never from the request body. A binding mismatch is tampering evidence and escalates rather than retries.
- Assurance claims are written only by the Authentication layer and stripped if they arrive from a client. A local biometric unlock proves nothing to the server; the same biometric inside a server-challenged ceremony does.
- Risk signals raise the required tier and never lower it. A recognized device is not a factor.
- Verification happens at execution, and anything queued carries the authorization record — intent, consumed elevation, signed hash — not a credential.
- Recovery is the weakest link. Enrolling a new authenticator is a high-tier action, no-device recovery goes out of band with a cooling-off period and restricted capability, and notifications are non-suppressible.
- Next: [IoT Device Identity and Provisioning](../11-iot-device-identity-and-provisioning/README.md) — no human at all, no factor to challenge, and assurance replaced entirely by per-device keys and short certificate lifetimes.
