# Clock Skew and Token Expiry

> `exp` is evaluated once per verifier, on that verifier's clock. A Token issued sixty seconds ago and rejected as expired, or rejected as not-yet-valid, is not a Token problem — it is a time problem wearing an authentication error code.

**Depends on:** [Token](../../part-2-domain-model/08-token/README.md), [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md), [Session vs Token Architecture](../../part-3-architecture/08-session-vs-token-architecture/README.md), [Token Propagation Across Services](../01-token-propagation-across-services/README.md), [mTLS and Service Identity](../02-mtls-and-service-identity/README.md)
**Used by:** [Consistency of Permission Changes](../09-consistency-of-permission-changes/README.md), [Failure Modes and Fallback](../10-failure-modes-and-fallback/README.md), [Part VI — Mobile App OAuth2/OIDC](../../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md), [Part VI — Third-Party API Integration](../../part-6-case-studies/04-third-party-api-integration/README.md)
**Trust relationship:** all three. Internal verifiers can be kept within milliseconds of each other, an external partner's clock is outside the organization's control, and a mobile device's clock is user-settable — so the same three claims carry three different levels of trustworthiness depending on who is checking them.

## Core Idea

A [Session](../../part-2-domain-model/07-session/README.md) expires once, according to the store's clock. A [Token](../../part-2-domain-model/08-token/README.md) expires **N times, according to N clocks** — the property named in [Token](../../part-2-domain-model/08-token/README.md)'s lifecycle diagram and deferred to here. Stateless verification buys independence from the issuer at verification time, and the bill is that every verifier must independently agree what time it is.

Three claims depend on that agreement, and they fail in opposite directions. A verifier whose clock runs **behind** sees a freshly-issued Token's `iat`/`nbf` as being in the future and rejects it as not yet valid. A verifier whose clock runs **ahead** sees `exp` as already passed and rejects it as expired. Both produce the same symptom — intermittent 401s that succeed on retry — and both are invisible in any single node's logs.

The mitigation is **leeway**: a small tolerance applied when comparing claims to the local clock. The design tension this chapter exists to name is that leeway and short Token lifetimes pull against each other, and at internal Token lifetimes the tension is severe enough that clock synchronization, not leeway, becomes the load-bearing control.

## Concept

### The three claims and the two skew directions

| Claim | Compared against | Verifier clock **behind** the issuer | Verifier clock **ahead** of the issuer |
|---|---|---|---|
| `nbf` (not-before) | `nbf ≤ now` | **Rejected** — "not yet valid," though it has been valid for a minute | Accepted (early, harmlessly) |
| `iat` (issued-at) | freshness policies, `auth_time` checks | Token looks like it came from the future — some libraries reject outright | Token looks older than it is, so a freshness rule ("re-authenticated within 5 minutes") fires early |
| `exp` (expiry) | `now < exp` | Accepted **past** its real expiry — the security-relevant direction | **Rejected** while genuinely valid |

The asymmetry in consequences is what should drive the leeway configuration, and it is usually configured symmetrically by default:

- Leeway on `nbf` and `iat` accepts a Token slightly *before* it was minted. The security cost is essentially nil — the Token is genuinely signed and genuinely intended for this audience, and being generous here has no effect on revocation.
- Leeway on `exp` accepts a Token *after* it should have died. That directly extends the exposure window, which is the number [Part I, Chapter 6](../../part-1-foundations/06-sessions-vs-tokens/README.md) insists is a security parameter. Every second of `exp` leeway is a second added to revocation latency at that verifier.

**Position: be generous on `nbf`/`iat` (up to ~60 seconds) and stingy on `exp` (0–30 seconds), and never treat the two as one configuration value.** Most JWT libraries expose a single `clockSkew` or `leeway` setting applied to all comparisons, which is why the asymmetry has to be a deliberate choice rather than a default.

### The bug, drawn

```mermaid
sequenceDiagram
    autonumber
    participant CL as Client
    participant LB as Load balancer (round-robin)
    participant A as Node A — issuer<br/>clock: 14:22:00.000 (correct, NTP-synced)
    participant B as Node B — verifier<br/>clock: 14:21:15.000 (45 s BEHIND)
    participant C as Node C — verifier<br/>clock: 14:22:00.100 (correct)

    Note over A: mint Token: iat 14:22:00, nbf 14:22:00, exp 14:23:00 (60 s lifetime)
    A-->>CL: access Token
    Note over CL,LB: ── 🌐 the client immediately uses it ──
    CL->>LB: request + Bearer token
    LB->>B: routed to Node B

    rect rgb(255, 235, 235)
        Note over B: nbf 14:22:00 vs local now 14:21:15<br/>→ nbf is 45 s in the FUTURE → not yet valid
        B--xCL: 401 invalid_token (reason: token_not_yet_valid)
        Note over B: With ZERO leeway this is a hard failure on a<br/>Token that is objectively valid. The client did<br/>nothing wrong and the issuer did nothing wrong.
    end

    Note over CL,LB: the client retries — nothing about the Token changed
    CL->>LB: same request, same Bearer token
    LB->>C: routed to Node C this time
    C-->>CL: 200 — Node C's clock is correct
    Note over CL: 🚨 THE SYMPTOM: "intermittent 401s, works on retry."<br/>Round-robin routing makes the failure rate equal to the<br/>fraction of nodes that are skewed. One bad node in twenty<br/>= a 5% unexplained auth error rate.

    rect rgb(235, 245, 235)
        Note over B: ── with 60 s leeway on nbf/iat ──
        CL->>B: same request
        Note over B: nbf 14:22:00 vs (local now 14:21:15 + 60 s leeway = 14:22:15)<br/>→ within tolerance → ACCEPTED
        B-->>CL: 200
        Note over B: The leeway window absorbed the skew.<br/>It did NOT fix the skew, and Node B is still broken —<br/>its exp comparisons are also 45 s off, in the direction<br/>that extends Token life.
    end
```

Two things this diagram is drawn to make unmissable. **Leeway hides the failure rather than fixing it** — Node B is still wrong, and its `exp` evaluations are wrong in the direction that keeps dead Tokens alive. And **round-robin routing turns a single broken node into a fractional, statistical, extremely confusing error rate**, which is why this class of bug is usually diagnosed late and usually blamed on the client first.

### Leeway versus lifetime — the tension

The tolerance must be small relative to the Token's lifetime, or `exp` stops meaning anything.

```mermaid
flowchart TB
    subgraph EXT["External access Token — lifetime 15 minutes (900 s)"]
        E1["exp leeway 30 s = 3.3% extension<br/>✅ Negligible against a 15-minute window.<br/>Revocation latency 900 s → 930 s."]
    end
    subgraph INT["Internal audience-scoped Token — lifetime 60 s (ch.1)"]
        I1["exp leeway 30 s = 50% extension<br/>⚠️ A Token designed to die in a minute now lives 90 s.<br/>The whole point of a 60-second lifetime was a tight bound."]
        I2["exp leeway 60 s = 100% extension<br/>❌ exp is decorative. Two Tokens' worth of validity."]
    end
    subgraph RES["The resolution — and it is NOT 'lengthen the internal lifetime'"]
        R1["① Internal verifiers get near-zero exp leeway (0-5 s),<br/>because internal clocks CAN be tightly synchronized —<br/>single-digit milliseconds in a datacenter."]
        R2["② Keep generous nbf/iat leeway even internally.<br/>It costs nothing and absorbs the common<br/>issue-then-immediately-verify race."]
        R3["③ Treat skew as a monitored fault, not a tolerated condition.<br/>The internal path's correctness depends on clocks being<br/>right, so clock health is an authentication dependency."]
        R1 --> R2 --> R3
    end
    RULE["The rule: exp leeway ≤ 10% of the shortest Token lifetime<br/>any verifier will see. If that is impossible because clocks cannot be<br/>trusted, the honest response is a longer lifetime with a<br/>privilege-version check (ch.5) — not a large leeway that silently<br/>doubles every Token's life."]
    RES --> RULE
```

The rule at the bottom is the chapter's most useful single output, because it inverts the usual instinct. Faced with skew-induced 401s, the reflex is to raise the leeway. That is correct for `nbf`/`iat` and wrong for `exp`: raising `exp` leeway to cover an unknown amount of skew silently converts a chosen revocation bound into an unknown one. **Fix the clocks, or lengthen the lifetime deliberately and add a version check — do not paper over skew with `exp` tolerance.**

### Realistic skew, by where the clock is

| Clock | Realistic skew | Trustworthy for validation? |
|---|---|---|
| Datacenter host with NTP/chrony against a local stratum-2 source | single-digit milliseconds | Yes |
| Cloud VM with the provider's time service | < 1 ms to a few ms | Yes |
| A container whose host's NTP daemon died | grows without bound — seconds per day | It was trustworthy yesterday. This is the failure |
| VM resumed from suspend, or a heavily-oversubscribed host | seconds to minutes, appearing suddenly | No, and the transition is abrupt |
| An external partner's servers | unknown, typically < a few seconds | Assume seconds. This is why cross-organization leeway is larger |
| **A mobile device or browser** | **minutes to years — user-settable** | **No. Never.** |

The last row has a concrete design consequence that is routinely got wrong: **a client must not decide whether its own Token is valid by comparing `exp` to the device clock.** A phone whose clock is a day fast concludes every Token is expired and refreshes in a loop; a phone a day slow never refreshes and every request 401s.

The fix is that OAuth2 returns `expires_in` — a **duration** — alongside the Token, and the client schedules its refresh from a *monotonic* timer started at receipt, at 70–80% of that duration plus jitter ([Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md)). The client treats `exp` as advisory and the server's 401 as authoritative. This is the same distinction as the next section's, arriving from the client side.

### Durations use a monotonic clock, deadlines use the wall clock

A related bug that shares the same root and is even harder to reproduce: **wall-clock time can jump.** An NTP step correction, a VM resume, or a manual adjustment moves it forwards or backwards discontinuously.

| Computed from the wall clock | What a backwards jump does |
|---|---|
| Cache TTL as `expires_at = now() + 30s`, compared to `now()` | A backwards jump extends the entry's life by the size of the jump. A resolved-Grant cache entry outlives its stated staleness budget — the security parameter from [Chapter 6](../06-distributed-authorization-caching/README.md) |
| A rate-limit or lockout window | Resets or extends unpredictably, which is exploitable |
| A step-up freshness check (`auth_time` within 5 minutes) | Passes or fails wrongly, so a sensitive action is approved on stale authentication |
| A certificate renewal timer ([Chapter 2](../02-mtls-and-service-identity/README.md)) | Renewal is skipped and the credential expires — the whole node goes dark |

The rule: **any interval measured locally uses a monotonic clock** (`System.nanoTime`, `CLOCK_MONOTONIC`), which cannot go backwards and is unaffected by NTP steps. **Only comparisons against externally-supplied absolute timestamps** — `exp`, `nbf`, `notAfter`, a webhook's timestamp — use the wall clock, because those values are wall-clock values by definition and there is nothing else to compare them to.

That division also explains why NTP should be configured to **slew** rather than **step** on production hosts wherever the offset is small enough to allow it: a slew keeps the wall clock monotonic in practice, while a step is precisely the discontinuity that breaks every wall-clock-derived deadline at once.

### Everything else that depends on the clock

Token `exp` is the famous case. It is not the only one, and a design that only synchronizes clocks "for JWTs" has covered a fraction of the surface:

- **Certificate `notBefore`/`notAfter`** — verified on the verifying node's clock, exactly like `exp`. A node skewed forward rejects certificates issued a minute ago, which manifests as transport-level connection failures with nothing in the application logs ([Chapter 2](../02-mtls-and-service-identity/README.md)).
- **TOTP codes** — 30-second windows, with the standard ±1 window tolerance. A skewed *server* rejects every user's correct code, which looks like a mass credential failure.
- **HMAC webhook timestamp freshness** — the replay window from [Part III, Chapter 4](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md). Too tight and a legitimate provider's requests are rejected across an organizational boundary where the skew is unknown; too loose and the replay window is wide. Minutes, not seconds, is the defensible range here precisely because the far side's clock is not controllable.
- **`auth_time` and step-up freshness** — "re-authenticated within the last 5 minutes" is a wall-clock comparison between two nodes' notions of time.
- **Audit ordering** — two events on two nodes cannot be ordered by their wall-clock timestamps to sub-skew precision. An [Audit](../../part-2-domain-model/11-audit-log/README.md) trail that needs causal order needs a sequence number or a correlation identifier, not a timestamp comparison. Reconstructing an incident timeline from timestamps across skewed hosts produces a story in the wrong order.
- **Session idle and absolute timeouts** — the one place with *no* skew problem, because a Session is evaluated against a single store's clock. Worth naming as the contrast: this is another property [Sessions vs Tokens](../../part-1-foundations/06-sessions-vs-tokens/README.md) trades away when moving to stateless verification.

### Measuring skew for free

Every verifier already has both numbers it needs: the Token's `iat` and its own clock. Computing `local_now − iat` on every verification yields a distribution whose shape is a direct measurement of skew plus network latency, at zero additional cost.

What to do with it:

- **Emit it as a histogram per node**, and alert when the P50 exceeds a threshold (a second, say) — because a P50 offset is skew, whereas a P99 tail is latency.
- **Alert on negative values specifically.** `local_now − iat < 0` means this verifier's clock is behind the issuer's, which is the direction that causes the not-yet-valid rejections and, worse, accepts expired Tokens.
- **Alert on the NTP daemon itself**, on every host. Its absence is the root cause of nearly every case, and it is a cheap check that fires days before the skew is large enough to reject anything.
- **Count rejections by reason code.** `token_not_yet_valid` should be approximately zero in a healthy fleet. A non-zero rate is a clock alarm, and it is only visible if the rejection reason is distinct rather than a generic 401.

That last point is a small design requirement with a large diagnostic payoff: **`token_expired` and `token_not_yet_valid` are different reason codes**, because the first is routine and the second is always a fault.

## Architecture / Flow

### Where clock agreement is required, and how much

```mermaid
flowchart TB
    subgraph EXTC["🌐 UNTRUSTED CLOCKS — user-settable, unknowable"]
        C1["Browser / mobile device<br/>skew: minutes to years<br/>→ NEVER validates exp for security.<br/>Schedules refresh from expires_in on a<br/>MONOTONIC timer. The server's 401 is authoritative."]
    end
    subgraph EXTP["🏦 THIRD-PARTY INFRASTRUCTURE — clocks we do not operate"]
        C2["Partner API servers · webhook senders<br/>skew: assume seconds<br/>→ webhook timestamp windows in MINUTES<br/>→ generous nbf/iat leeway on their Tokens"]
    end
    subgraph INTC["🏢 INTERNAL NETWORK — clocks we operate and must keep right"]
        C3["Issuer / STS — stamps iat, nbf, exp"]
        C4["Edge gateway — verifies with modest leeway"]
        C5["Service verifiers ×200 — verify 60 s Tokens<br/>→ exp leeway 0-5 s, nbf/iat leeway 60 s"]
        C6["Mesh sidecars — verify certificate<br/>notBefore/notAfter (ch.2)"]
        C7["Cache TTLs, renewal timers, rate-limit windows<br/>→ MONOTONIC clock, never wall clock"]
        NTP["NTP / chrony against a local stratum-2 source,<br/>SLEW rather than STEP, monitored per host.<br/>Target: single-digit milliseconds fleet-wide."]
        NTP -.->|"the dependency that makes<br/>tight leeway possible"| C3
        NTP -.-> C4
        NTP -.-> C5
        NTP -.-> C6
    end
    C1 -->|"Bearer token — client's clock irrelevant to the verifier"| C4
    C2 -->|"signature + timestamp — their clock matters here"| C4
    C4 -->|"exchanged Token, 60 s"| C5
    C5 --> C6
    NOTE["The gradient is the design: leeway is inversely proportional to<br/>control over the clock. Internally, near-zero exp leeway is<br/>achievable and correct because the clocks are ours.<br/>Across an organizational boundary it is not, so the windows widen —<br/>and the compensating control there is replay detection<br/>(nonce, jti, idempotency key), not a wider time window."]
    EXTP -.-> NOTE
```

The gradient in that final note is the practical summary: **the correct leeway is a function of how much control the organization has over the clock in question**, and where control is absent the compensating control is replay detection rather than more tolerance.

### Diagnosing it

```mermaid
flowchart TD
    S["Symptom: intermittent 401s.<br/>Retries usually succeed. No pattern by user or endpoint."]
    S --> Q1{"Rejection reason code<br/>distinguishable?"}
    Q1 -->|"No — generic 401"| FIX0["First fix the reason codes.<br/>token_expired vs token_not_yet_valid vs<br/>signature_invalid vs aud_mismatch are four<br/>different incidents and one of them is a clock."]
    Q1 -->|"token_not_yet_valid"| D1["A verifier's clock is BEHIND the issuer.<br/>Always a fault — this should be zero in a healthy fleet."]
    Q1 -->|"token_expired on FRESH tokens"| D2["A verifier's clock is AHEAD of the issuer."]
    D1 --> L["Group the failures by verifier node/pod.<br/>If they concentrate on a subset — it is skew.<br/>If they are uniform — it is not."]
    D2 --> L
    L --> M["Check the iat-offset histogram per node,<br/>then the NTP daemon on the offending hosts."]
    M --> R1["Immediate: drain the skewed nodes.<br/>Do NOT raise exp leeway as the fix —<br/>that extends every Token's life fleet-wide<br/>to hide one broken host."]
    R1 --> R2["Durable: NTP on every host with monitoring,<br/>slew not step, asymmetric leeway configured<br/>deliberately, and the iat-offset alert wired up<br/>so the next occurrence is found in minutes."]
```

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Leeway configuration | One symmetric value / asymmetric per claim | Asymmetric. Generous on `nbf`/`iat` (~60 s, costs nothing), stingy on `exp` (0–30 s, because every second extends the exposure window). Libraries default to symmetric, so this must be explicit. |
| `exp` leeway relative to lifetime | A fixed number of seconds / ≤ ~10% of the shortest lifetime seen | Proportional. 30 seconds against a 15-minute Token is negligible; against a 60-second internal Token it is a 50% extension of a bound chosen for security. |
| Response to skew-induced 401s | Raise the leeway / fix the clocks | Fix the clocks. Raising `exp` leeway converts a chosen revocation bound into an unknown one, fleet-wide, to hide one broken host. |
| Internal Token lifetime when clocks cannot be trusted | Large leeway / longer lifetime plus a privilege-version check | Longer lifetime with a version check ([Chapter 5](../05-revocation-and-logout-everywhere/README.md)). It is an explicit, stated bound instead of a silent one. |
| Client-side expiry checks | Compare `exp` to the device clock / schedule from `expires_in` on a monotonic timer | Monotonic timer from `expires_in`. Device clocks are user-settable, so `exp` comparisons produce refresh loops or permanent 401s. |
| Durations and deadlines | Wall clock for both / monotonic for intervals, wall clock only for external absolute timestamps | Split them. A wall-clock TTL is extended by any backwards jump, which quietly exceeds a cache's stated staleness budget. |
| NTP correction mode | Step / slew where the offset permits | Slew. A step is exactly the discontinuity that breaks every wall-clock-derived deadline simultaneously. |
| Webhook timestamp window | Seconds / minutes | Minutes, because the sender's clock is not controllable — and the tight control is replay detection via a nonce or event identifier, not a narrow window. |
| Rejection reason codes | Generic 401 / distinct codes per cause | Distinct. `token_not_yet_valid` should be approximately zero, and it is only actionable if it is nameable. |
| Skew monitoring | Rely on infrastructure alerts / compute `now − iat` per verification | Compute it. Both values are already present, a per-node P50 offset is a direct skew measurement, and negative values point at the dangerous direction. |
| Audit ordering across nodes | Sort by timestamp / use sequence numbers and correlation identifiers | Sequence numbers. Timestamps across skewed hosts reconstruct an incident in the wrong order, which is worse than having no order. |

## Interview Angle

- The framing that earns credit: a Session expires once on one clock, a Token expires N times on N clocks, so clock synchronization is a correctness dependency of stateless verification rather than an operational nicety.
- Naming both skew directions with their distinct symptoms — behind ⇒ `token_not_yet_valid` on fresh Tokens *and* silently accepting expired ones, ahead ⇒ `token_expired` on valid ones — shows the mechanism is understood rather than memorized.
- The asymmetric-leeway argument is the highest-signal point available: leeway on `nbf`/`iat` costs nothing, leeway on `exp` directly extends the exposure window, and most libraries expose one setting for both.
- Expect "how much leeway would you allow?" The strong answer is proportional rather than absolute — no more than about a tenth of the shortest Token lifetime any verifier sees — plus the observation that a 60-second internal Token cannot tolerate 30 seconds of `exp` leeway without making `exp` decorative.
- Volunteering that a client must not validate `exp` against the device clock, and should instead schedule refresh from `expires_in` on a monotonic timer, is a detail that separates people who have shipped a mobile client.
- The monotonic-versus-wall-clock split is worth raising unprompted: cache TTLs, renewal timers, and rate-limit windows are intervals and must not be derived from a clock that can jump backwards.
- "Intermittent 401s that succeed on retry, concentrated on a subset of pods" is the diagnostic signature, and mentioning that round-robin routing turns one bad node into a fractional error rate explains why it gets blamed on the client first.
- A weak answer raises the leeway to make the errors stop. That hides a broken host by extending every Token's life across the fleet, and the skewed node is still accepting expired Tokens in the other direction.

## Key Takeaways

- `exp`, `nbf`, and `iat` are evaluated per verifier on that verifier's clock, so N verifiers means N independent judgements about whether a Token is currently valid.
- A clock behind the issuer rejects fresh Tokens as not-yet-valid and accepts expired ones. A clock ahead rejects valid Tokens as expired. Both surface as intermittent 401s that succeed on retry.
- Leeway is configured asymmetrically: generous on `nbf`/`iat` because it costs nothing, minimal on `exp` because every second of tolerance is a second added to the exposure window at that verifier.
- `exp` leeway must be proportional to the shortest Token lifetime in play — roughly a tenth of it. Thirty seconds of tolerance on a 60-second internal Token makes `exp` decorative.
- Raising leeway is not the fix for skew. Fix the clocks, or lengthen the lifetime deliberately and add a privilege-version check, so the revocation bound stays a chosen number.
- Client-side clocks are user-settable and never used to decide validity. Clients schedule refresh from `expires_in` on a monotonic timer and treat the server's 401 as authoritative.
- Intervals — cache TTLs, renewal timers, rate-limit windows — use a monotonic clock. Only comparisons against externally supplied absolute timestamps use the wall clock, and NTP should slew rather than step so the wall clock stays practically monotonic.
- The dependency is wider than JWTs: certificate `notBefore`/`notAfter`, TOTP windows, webhook timestamp freshness, `auth_time` step-up checks, and cross-node Audit ordering all rest on the same agreement.
- Correct leeway is inversely proportional to control over the clock. Across an organizational boundary the window widens, and the compensating control there is replay detection rather than more tolerance.
- Every verifier can measure skew for free as `local_now − iat`. A per-node P50 offset is skew, negative values point at the dangerous direction, and `token_not_yet_valid` as a distinct reason code should be approximately zero in a healthy fleet.
- Next: [Consistency of Permission Changes](../09-consistency-of-permission-changes/README.md) — from "when is this Token still valid" to "when does this permission change take effect everywhere," which is the same question about a different piece of state.

## Further Reading

- RFC 7519 §4.1.4–4.1.6 — `exp`, `nbf`, and `iat`, including the explicit allowance for "some small leeway, usually no more than a few minutes, to account for clock skew."
- RFC 8725 — JWT Best Current Practices, on validating time-based claims rather than trusting them.
- RFC 6238 (TOTP) — the time-step window and the tolerance recommendation, which is the same problem with a 30-second granularity.
