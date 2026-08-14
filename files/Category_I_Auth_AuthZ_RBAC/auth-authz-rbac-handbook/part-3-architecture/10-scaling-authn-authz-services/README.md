# Scaling AuthN/AuthZ Services

> Authorization runs on every request in the system, which makes its P99 a floor under every other component's latency. Authentication runs once per session and is deliberately slow. Two opposite performance profiles in one subsystem.

**Depends on:** [Layered AuthN/AuthZ Architecture](../01-layered-authn-authz-architecture/README.md), [Session vs Token Architecture](../08-session-vs-token-architecture/README.md), [Authorization Middleware and Enforcement Points](../09-authorization-middleware-and-enforcement-points/README.md), [Policy](../../part-2-domain-model/06-policy/README.md), [Role](../../part-2-domain-model/04-role/README.md)
**Used by:** [Part IV — Distributed Authorization Caching](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [Part IV — Consistency of Permission Changes](../../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [Part IV — Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [Part VI — Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md)
**Trust relationship:** all three. Every request in the system carries an authorization decision regardless of whether it came from a browser, a peer workload, or an external client — and the internal service-to-service fan-out means one user action can produce a dozen decisions, which is where the load actually comes from.

## Core Idea

Authentication and authorization have **opposite** performance profiles, and treating them as one capacity problem produces a system that is wrong in both directions.

Authentication is rare and expensive on purpose: an Argon2 verification is deliberately slow, a Session store read is a network hop, a code exchange is a cross-organization round trip. It happens once per session, so its cost is amortized over thousands of requests.

Authorization is constant and must be nearly free: it happens on every request, at every [Enforcement Point](../09-authorization-middleware-and-enforcement-points/README.md), and a request that fans out to eight internal services produces a dozen or more decisions. Its **P99 is a floor under the latency of every endpoint in the system**, and its availability is an upper bound on the system's availability, because a decision that cannot be computed [fails closed](../../part-2-domain-model/06-policy/README.md).

## Concept

### The read-heavy shape

Authorization traffic decomposes into two datasets with wildly different ratios:

| Dataset | Read rate | Write rate | Ratio | Consequence |
|---|---|---|---|---|
| Catalog — Roles, Permissions, Policy bundles | Every decision | Weekly to quarterly, by a human through a change process | ~10⁷ : 1 | Aggressively cacheable. Should never be read from a database on the request path |
| Instance — Grants | Every Principal construction, and every decision that re-resolves | Hourly in a large organization | ~10⁴ : 1 | Cacheable with a short TTL. The revocation-latency budget *is* that TTL |
| Session state | Every request (Session architecture) | Every login, plus a conditional touch | ~10² : 1 | The one genuinely hot store, and the reason [Chapter 8](../08-session-vs-token-architecture/README.md) argues for moving it off the hot path |
| Audit | Rarely — investigations and reviews | Every decision | 1 : 10⁶ | Write-optimized, append-only, buffered — except privilege changes, which are transactional |

The pattern worth stating: **the data authorization needs is almost immutable, and the data it produces is almost never read.** That is an unusually favourable shape, and a design that reads the Role catalog from a relational database on every request has thrown it away. The correct default is that a decision touches nothing but process memory.

### The latency budget, quantified

A single authorization check's cost, by implementation:

| Implementation | Typical P50 | Typical P99 | Notes |
|---|---|---|---|
| Role-set membership against claims already on the Principal | < 1 µs | < 10 µs | No I/O. This is what makes RBAC cheap ([Authorization Models](../../part-1-foundations/04-authorization-models/README.md)) |
| In-process Policy evaluation against a cached catalog | 10–100 µs | ~1 ms | Includes predicate evaluation and permission expansion |
| Signature verification of an incoming Token | 10–100 µs | ~1 ms | `ES256` is faster to verify than `RS256` at equivalent strength |
| One attribute fetch from a Policy Information Point | 1–5 ms | 20–100 ms | **Each attribute is a network dependency.** This dominates when present |
| A network call to a central PDP, same zone | 1–3 ms | 10–50 ms | Plus the PDP's own work, plus connection-pool queueing under load |
| A network call to a central PDP, cross-zone | 3–10 ms | 50–200 ms | Rarely defensible on a hot path |
| A relationship-graph check with cold caches | 5–20 ms | 100–500 ms | Traversal depth dependent — the ReBAC cost from [Authorization Models](../../part-1-foundations/04-authorization-models/README.md) |

Now multiply by the number of decisions in one user action. A request that traverses a gateway and three services, with a capability check and a resource check at each, is eight decisions. At an in-process 100 µs each that is 0.8 ms — invisible. At a central-PDP 20 ms P99 each it is 160 ms of P99 added to a single user action, before any business logic runs.

**Two structural conclusions follow.** Authorization decisions belong **in-process** on the hot path, evaluated against a locally cached catalog and a distributed Policy bundle. And a central authorization service is right only where the rule needs data that only it holds — a relationship graph, a cross-service attribute — and even then it is fronted by a local cache with a stated staleness budget.

### Why the P99 matters more than almost anything else

Three reasons this specific component's tail latency is disproportionately important:

**It is on every path, so its tail is not amortized.** A slow report endpoint affects users who ask for reports. A slow authorization check affects every user on every click. And because a single user action produces multiple decisions, the tails *compose*: with eight independent decisions per action, the probability that at least one lands in its P99 is roughly 1 − 0.99⁸ ≈ 8%. **The P99 of the check becomes closer to the P92 of the request.** That arithmetic is why a "only 1% of checks are slow" argument is wrong at the level it is usually made.

**It fails closed, so slow becomes unavailable.** A timeout on a decision resolves to [Indeterminate](../../part-2-domain-model/06-policy/README.md), which resolves to deny. A component whose degradation mode is "deny every request in the system" is not a latency problem, it is an availability problem wearing latency clothing.

**It is in the connection-pool path.** A central PDP call consumes a connection and a thread or task slot for its duration. Under load, queueing on that pool amplifies the tail non-linearly, and the amplification lands on every endpoint simultaneously — which is exactly the correlated-failure shape that makes incidents wide rather than narrow.

The operational rules that follow: **authorization latency gets its own SLO** (P99 under 1 ms in-process, or under 10 ms with a cached remote PDP), it is measured **separately from the endpoints it protects**, and every remote decision call has an aggressive timeout with an explicitly-designed fallback rather than a default one. What the fallback may legitimately be is [Part IV, Chapter 10](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md) — and the answer is different for a read endpoint than for a refund endpoint.

### Caching, at architectural level

Four cacheable things, four different TTL rationales. The deep treatment — invalidation, coherence across nodes, negative caching, and what happens during a partition — is [Part IV, Chapter 6](../../part-4-distributed-systems/06-distributed-authorization-caching/README.md); what follows is the architectural placement.

```mermaid
flowchart TB
    subgraph NODE["Inside one service process — everything here is a local memory read"]
        C1["① Policy bundle<br/>versioned, distributed, atomically activated<br/>TTL: none — replaced by version, not expiry<br/>Staleness budget: bundle distribution interval<br/>Invalidation: a new version is pushed"]
        C2["② Role → Permission catalog<br/>the expansion every RBAC decision needs<br/>TTL: 1–5 minutes<br/>Staleness budget: how long a Role composition<br/>change may take to apply<br/>Invalidation: TTL, plus a broadcast on edit"]
        C3["③ JWKS public keys<br/>TTL: 1 hour, refreshed on unknown kid<br/>Staleness budget: key rotation overlap<br/>Invalidation: kid miss triggers a refetch"]
        C4["④ Resolved Grants per Principal<br/>the riskiest cache — this is PRIVILEGE<br/>TTL: 30-60 seconds, or none at all<br/>Staleness budget: THE REVOCATION LATENCY<br/>Invalidation: privilege-version counter"]
        C5["⑤ Decision results<br/>❌ generally do NOT cache<br/>keyed by (principal, action, resource) the hit rate<br/>is poor, and a cached PERMIT for one resource<br/>reused for another is not a cache, it is a bug"]
    end
    SRC1[("Policy repository /<br/>bundle distribution")] --> C1
    SRC2[("Role catalog store")] --> C2
    SRC3[("Issuer JWKS endpoint")] --> C3
    SRC4[("Grant store")] --> C4
```

Two rules that the diagram encodes and that are worth stating as positions:

**A permission cache's TTL is a revocation-latency decision, not a performance decision.** Caching resolved Grants for 60 seconds means a revoked Role remains effective for up to 60 seconds at every node holding that entry. That number belongs in the design next to the access-Token lifetime, chosen from blast radius, and it is the reason privileged Principals get either a much shorter TTL or a privilege-version check instead of a TTL.

**Decision caching is almost always wrong.** Caching that Priya holds `refund_approver` is bounded, deliberate staleness. Caching that Priya was permitted to refund invoice 7 and reusing it for invoice 9 is the defect [Part I, Chapter 2](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md) names. The narrow legitimate case is a per-request memo — the same decision asked twice within one request — where the resource is identical and the window is microseconds.

**Cache the negative results too, briefly.** A Principal that does not exist, a Role that was deleted, a `kid` not in the JWKS — each of these otherwise produces an uncached lookup per request, which is a trivially available amplification attack against the store behind it.

### Scaling the components, one at a time

| Component | Scaling profile | The actual constraint | Answer |
|---|---|---|---|
| Stateless Token verification | **Trivial** — embarrassingly parallel, no shared state | CPU, and it is a rounding error | Add nodes. Nothing to coordinate |
| Policy evaluation in-process | Trivial, same reason | Attribute fetches, if any | Add nodes. Push attributes into the decision request rather than fetching in the rule |
| Session store | **Hard** — one shared stateful dependency | Connection count, hot keys, replication throughput, cross-region coordination | Conditional touch to cut writes, replicas for reads, and structurally: move it off the hot path ([Chapter 8](../08-session-vs-token-architecture/README.md)) |
| Grant store | Moderate — read-heavy, small dataset | Read amplification if uncached | Cache with a TTL that is the revocation budget. Read replicas. It is small enough to fit in memory |
| Token issuance / login path | Moderate — expensive per operation | CPU for Argon2, KMS signing throughput and rate limits | Autoscale on this path independently. Cache the signing key handle, not the key. Watch KMS quotas — they are a real, surprising ceiling |
| JWKS endpoint | Trivial | Nothing — it is cached for an hour by every verifier | Static hosting or a CDN. It must not be a per-request dependency |
| Central PDP, if present | Moderate, and it is a correlated failure domain | It is on every request path in the system | Local cache in front, aggressive timeout, designed fallback, and never cross-zone |
| Audit ingestion | Write-heavy | Sustained write throughput during incidents, which is exactly when volume spikes | Buffer and batch, append-only store, back-pressure that never blocks the request path — except for privilege changes, which are transactional |

Three of these deserve emphasis because they are the ones that surprise teams.

**KMS signing throughput is a real ceiling.** Minting internal Tokens per hop, per request, means signing operations proportional to internal fan-out, and managed KMS services have request-per-second quotas. The mitigations are caching the key *handle* while keeping the private key non-exportable, signing with a local key material derived and cached under strict conditions where the provider supports it, and — most effectively — reducing minting frequency by giving internal Tokens a lifetime long enough to be reused across several hops within one request.

**Audit write volume during an incident is the load you cannot shed.** Volume spikes precisely when the records matter most, so the pipeline must buffer durably rather than drop. Dropping Audit under load is the "audit gaps" failure from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md), and it is self-inflicted.

**The login path autoscales on a different signal than the API.** Traffic to `/login` spikes on a business-hours boundary or after a mass session expiry, not with general API traffic, and Argon2's deliberate cost means a modest request rate consumes substantial CPU. Scaling it with the same policy as stateless API nodes produces either waste or a login outage at 09:00.

### The thundering-herd shapes

Three synchronization failures specific to this subsystem, all with the same fix:

**Synchronized token expiry.** A fleet of clients issued Tokens at the same moment (after a deploy, or after a mass revocation) all refresh at the same moment. The fix is jitter on the refresh trigger — refresh at 70–80% of lifetime plus a random offset — not a shorter lifetime.

**Synchronized cache expiry.** Every node's Role-catalog cache expires at the same second because they all started together, producing a simultaneous stampede against the catalog store. The fix is per-node TTL jitter plus single-flight (one in-flight refresh per key per node, with others waiting on it rather than issuing their own).

**Mass session invalidation.** A signing-key rotation, or a session-store failover without persistence, logs out everyone at once, and every user re-authenticates within a minute — hitting the most expensive path in the system simultaneously. The fix is overlapping key validity so rotation is never a cutover, persistence on the session store, and enough login-path headroom to absorb the case that remains.

### Multi-region and the fan-out multiplier

Two amplifiers that turn a comfortable design into an uncomfortable one.

**Fan-out.** One user action becomes N internal calls, each with its own decisions and possibly its own Token minting. The arithmetic that matters: decisions per user action, not decisions per request. A design that is fine at 1× is not necessarily fine at 12×, and reducing internal fan-out is often a better lever than optimizing the check.

**Region locality.** Every dependency of a decision must be in-region, or the decision pays a cross-region round trip. That applies to the PDP, the Grant cache, the attribute sources, and the Session store — which is the coordination problem from [Chapter 8](../08-session-vs-token-architecture/README.md) restated as a latency problem. The one dependency that may legitimately live in a single region is the *issuer*, because its availability limits new logins rather than existing traffic.

## Architecture / Flow

### What is on the hot path and what is not

```mermaid
flowchart TB
    subgraph HOT["🔥 HOT PATH — executes on every request. Everything here is process-local."]
        H1["Verify the Token signature<br/>cached JWKS by kid · ~50 µs"]
        H2["Reconstruct the Principal<br/>from claims · no I/O"]
        H3["Expand Roles → Permissions<br/>cached catalog · ~20 µs"]
        H4["Evaluate the Policy bundle<br/>in-process, versioned · ~50 µs"]
        H5["Resource-level decision<br/>with attributes the handler already loaded · ~20 µs"]
        H1 --> H2 --> H3 --> H4 --> H5
    end
    subgraph WARM["🌡️ WARM PATH — per session or per few minutes, not per request"]
        W1["Credential verification (Argon2, WebAuthn)<br/>deliberately slow · 50-200 ms"]
        W2["Session creation / Grant resolution<br/>one store read"]
        W3["Token minting, KMS-signed<br/>watch the provider's RPS quota"]
        W4["Refresh exchange —<br/>where revocation is enforced and<br/>claims are RE-RESOLVED"]
    end
    subgraph COLD["🧊 COLD PATH — background, never in a request's critical path"]
        C1["Policy bundle distribution<br/>versioned, atomically activated"]
        C2["Role catalog cache refresh<br/>TTL + jitter + single-flight"]
        C3["JWKS refresh · hourly, or on an unknown kid"]
        C4["Revocation / privilege-version propagation"]
        C5["Audit ingestion<br/>buffered, batched, back-pressured —<br/>never blocking a request"]
    end
    COLD -.->|"populates the caches the hot path reads"| HOT
    WARM -.->|"produces the carriers the hot path verifies"| HOT
    BAD["❌ Anti-patterns — each one moves work from COLD to HOT:<br/>· reading the Role catalog from the database per request<br/>· fetching JWKS per request instead of caching by kid<br/>· a cross-zone PDP call per decision<br/>· an attribute fetch inside a Policy rule instead of<br/>  resolving it in the caller<br/>· a synchronous Audit write before responding"]
```

The organizing principle: **every item in COLD that leaks into HOT multiplies by total request volume.** A single database read for the Role catalog is 0.5 ms — and at 50,000 requests per second across a fleet it is 25,000 catalog reads per second against a table that changes weekly. Each anti-pattern in the last box is that same mistake with a different dependency.

### One decision, three implementations, drawn against the clock

```mermaid
sequenceDiagram
    autonumber
    participant H as Handler
    participant L as In-process PDP<br/>(cached catalog + bundle)
    participant RC as Local decision-input cache
    participant CP as Central PDP service
    participant PIP as Attribute source (PIP)

    Note over H,L: ── implementation A: fully in-process — the default for hot paths ──
    H->>L: decide(principal, invoice:refund, resource, attributes)
    Note over L: expand roles from the cached catalog,<br/>evaluate the cached Policy bundle version
    L-->>H: Permit + reason · ~90 µs, P99 < 1 ms, zero network
    Note over H: adds nothing measurable to the endpoint's latency

    Note over H,CP: ── implementation B: central PDP, cache in front — for rules needing shared data ──
    H->>RC: cached inputs for this Principal?
    alt cache hit
        RC-->>H: inputs · ~10 µs
        H->>L: evaluate locally
        L-->>H: Permit · sub-millisecond
    else cache miss
        H->>CP: decide(...) with an aggressive timeout (e.g. 50 ms)
        CP-->>H: Permit + reason · 2-5 ms typical, 10-50 ms P99
        H->>RC: store with a TTL that IS the revocation budget
    end
    Note over H,CP: cache hit ratio is the whole design. At 99% hits the<br/>blended P99 is fine — at 80% the tail is user-visible on every endpoint.

    Note over H,PIP: ── implementation C: attribute fetch inside the decision — avoid on hot paths ──
    H->>CP: decide(...)
    CP->>PIP: fetch principal.refund_limit
    alt PIP responds
        PIP-->>CP: 50000 · 1-5 ms, P99 up to 100 ms
        CP-->>H: Permit
    else PIP times out
        PIP--xCP: timeout
        CP-->>H: Indeterminate (reason: attribute_unavailable)
        Note over H: fail closed → 403, AND raise an error signal.<br/>A denial flood during a dependency outage must not<br/>look like a policy change, or it is diagnosed hours late.
    end
    Note over H,PIP: every attribute a rule reads is a runtime dependency<br/>and a way for the decision to become Indeterminate.
```

The comparison is the chapter's practical guidance. A is the default. B is acceptable with a high cache hit ratio and an explicit staleness budget. C is where authorization latency and availability problems come from, and the mitigation is architectural rather than operational: resolve attributes in the *caller*, pass them into the decision request, and cache them there — which is also what keeps the Policy deterministic and replayable ([Policy](../../part-2-domain-model/06-policy/README.md)).

### Capacity worked through, with numbers

```mermaid
flowchart LR
    A["100,000 requests/sec<br/>at the edge"] --> B["× 4 average internal fan-out<br/>= 400,000 internal calls/sec"]
    B --> C["× 2 decisions per call<br/>(capability + resource)<br/>= 800,000 decisions/sec"]
    C --> D1["In-process at 90 µs:<br/>= 72 CPU-seconds/sec<br/>≈ 72 cores across the fleet.<br/>A rounding error against<br/>application work."]
    C --> D2["Central PDP at 2 ms:<br/>= 1,600 concurrent in-flight calls<br/>sustained, plus 800k RPS<br/>of PDP capacity, plus a correlated<br/>failure domain covering every endpoint."]
    A --> E["Authentication:<br/>~1 login per user per 8 hours.<br/>At 500,000 daily actives<br/>≈ 17 logins/sec average,<br/>with a 09:00 spike of maybe 500/sec.<br/>Four orders of magnitude<br/>below the decision rate."]
    E --> F["Argon2 at 100 ms:<br/>a 500/sec spike = 50 cores<br/>on the login path alone.<br/>Autoscale it SEPARATELY —<br/>its signal is not API traffic."]
```

Two things this arithmetic settles. First, the fan-out multiplier is where the load actually is: the edge rate is not the decision rate, and reasoning from the edge rate under-counts by roughly an order of magnitude. Second, the in-process versus central-PDP gap is not a 2× difference in cost — it is the difference between a rounding error and a new tier with its own capacity model, its own failure domain, and its own place in every endpoint's latency budget.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| PDP placement | In-process with distributed Policy bundles / central authorization service | In-process for hot paths. A central PDP is a correlated failure domain on every request path and adds its P99 to every endpoint. Use it only for rules needing data only it holds, always behind a local cache. |
| Attribute resolution | Rules fetch what they need / the caller resolves and passes attributes in | Passed in. It keeps rules deterministic and replayable, makes the dependency count visible, and puts caching and timeouts in one place instead of inside the decision engine. |
| Role catalog on the request path | Read from the store / cached in process with a short TTL | Cached. The catalog changes weekly and is read on every decision — the most favourable cache ratio in the system, and reading it per request is a self-inflicted load multiplier. |
| Permission/Grant cache TTL | Tune for hit rate / set from the revocation budget | From the revocation budget. The TTL *is* the revocation latency, so it is chosen from blast radius, and privileged Principals get a privilege-version check instead of a longer TTL. |
| Decision result caching | Cache to save evaluation cost / do not | Do not, beyond a per-request memo. A cached permit for one resource reused for another is not a cache, and per-`(principal, action, resource)` hit rates are poor anyway. |
| Negative caching | Skip it / cache negatives briefly | Cache them. Missing Principals, deleted Roles, and unknown `kid`s otherwise produce an uncached lookup per request, which is a trivial amplification vector. |
| Authorization SLO | Roll it into endpoint SLOs / give it its own | Its own, measured separately: P99 under 1 ms in-process or under 10 ms with a cached remote PDP. Otherwise its tail hides inside every endpoint's and is never owned. |
| Remote decision timeouts | Framework default / aggressive with a designed fallback | Aggressive, with a fallback designed per endpoint class. A component whose degradation is "deny everything" is an availability problem, and the default timeout is always too long. |
| Login path scaling | Same policy as API nodes / independent | Independent. Argon2's deliberate cost plus spiky login traffic means shared scaling policy yields either waste or a 09:00 login outage. |
| Internal Token minting frequency | Re-mint per hop always / re-mint per hop, with lifetime long enough to reuse within one request | Re-mint per callee for audience narrowing, but size the lifetime so one request does not sign a dozen times — KMS request quotas are a real ceiling. |
| JWKS fetching | Per request or short TTL / cached for an hour, refreshed on unknown `kid` | Cached for an hour with a `kid`-miss refetch. A per-request JWKS fetch makes the issuer an availability dependency of all traffic — the exact coupling stateless verification exists to remove. |
| Audit under load | Shed to protect the request path / buffer durably | Buffer durably, back-pressure without blocking the request path, and keep privilege-change writes transactional. Volume spikes when the records matter most, so dropping is self-inflicted blindness. |
| Refresh and cache expiry timing | Exact intervals / jitter plus single-flight | Jitter plus single-flight everywhere. Synchronized expiry is how a well-sized system produces a thundering herd against its own most expensive path. |

## Interview Angle

- The framing that scores immediately: authentication and authorization have opposite performance profiles — rare and deliberately expensive versus constant and nearly free — so they get separate capacity models, separate SLOs, and separate scaling policies.
- The tail-composition arithmetic is the strongest single point available here. With eight decisions per user action, a 1%-slow check makes roughly 8% of user actions slow, so the check's P99 is closer to the request's P92. Most candidates never make this argument.
- Expect "would you use a central authorization service?" The answer is in-process for hot paths with distributed versioned Policy bundles, central only for rules needing data only it holds, always behind a local cache — plus the observation that a central PDP is a correlated failure domain covering every endpoint.
- Volunteering that a permission cache's TTL is a revocation-latency decision rather than a performance tuning knob connects caching to blast radius, and it is the sentence that shows caching was reasoned about rather than added.
- Fan-out is the multiplier interviewers watch for. Reasoning from edge request rate under-counts decisions by roughly an order of magnitude, and stating "decisions per user action, not per request" is the correction.
- Naming the fail-closed consequence — a slow decision engine degrades into denying every request in the system, so slowness is an availability problem — shows the operational consequence is understood.
- KMS signing quotas, Argon2 CPU on the login path, and Audit write volume spiking during incidents are three concrete ceilings that read as production experience rather than theory.
- A weak answer optimizes the wrong thing: caching decision results (which is a correctness bug in the general case) instead of caching the near-immutable catalog the decision reads.

## Key Takeaways

- Authentication is rare and deliberately expensive; authorization is constant and must be nearly free. One subsystem, two opposite capacity problems, and they need separate SLOs and separate scaling policies.
- Authorization's data shape is unusually favourable: the Catalog it reads changes weekly, the Grants it reads change hourly, and the Audit it writes is almost never read. The correct default is a decision that touches nothing but process memory.
- The P99 of a check is a floor under every endpoint, and tails compose: with eight decisions per user action, a 1%-slow check makes about 8% of actions slow. Reasoning from a single check's average is how this gets under-estimated.
- Because a decision that cannot be computed fails closed, a slow authorization component degrades into an unavailable system. Slowness here is an availability problem, not a latency problem.
- Decisions belong in-process, evaluated against a cached catalog and a versioned Policy bundle. A central PDP is justified only where the rule needs data only it holds, and then only behind a local cache with an aggressive timeout and a designed fallback.
- Every attribute a rule reads is a runtime dependency and a route to Indeterminate. Resolve attributes in the caller and pass them into the decision request.
- A permission cache's TTL is the revocation latency, chosen from blast radius. Privileged Principals get a privilege-version check rather than a longer TTL. Decision results are not cached beyond a per-request memo.
- Stateless verification and in-process evaluation scale trivially. The Session store is the hard component, which is the capacity argument for moving it off the hot path.
- Three real ceilings surprise teams: KMS signing quotas under internal fan-out, Argon2 CPU on a spiky login path, and Audit write volume peaking exactly when the records matter most.
- Jitter plus single-flight everywhere — on refresh triggers and cache expiry — because synchronized expiry turns a well-sized system into a thundering herd against its own most expensive path.
- Part III is complete. [Part IV](../../part-4-distributed-systems/01-token-propagation-across-services/README.md) takes these architectures and breaks them: propagation across many hops, revocation that must reach every node, caches that disagree, clocks that drift, and permission changes that must converge.
