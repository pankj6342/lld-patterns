# Distributed Authorization Caching

> Every request needs a decision, so the inputs to that decision are cached in every process — which means a permission change has to reach every process, and the design question is whether it is pushed, expired, or made unreachable by a version bump.

**Depends on:** [Scaling AuthN/AuthZ Services](../../part-3-architecture/10-scaling-authn-authz-services/README.md), [Policy](../../part-2-domain-model/06-policy/README.md), [Grant and Delegation](../../part-2-domain-model/10-grant-and-delegation/README.md), [Revocation and Logout Everywhere](../05-revocation-and-logout-everywhere/README.md), [Role](../../part-2-domain-model/04-role/README.md)
**Used by:** [Multi-Tenant Isolation](../07-multi-tenant-isolation/README.md), [Consistency of Permission Changes](../09-consistency-of-permission-changes/README.md), [Failure Modes and Fallback](../10-failure-modes-and-fallback/README.md), [Part V — PEP/PDP/PIP/PAP Pattern](../../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [Part VI — Generic Authorization Engine](../../part-6-case-studies/12-generic-authorization-engine/README.md)
**Trust relationship:** all three. Every request carries an authorization decision regardless of whether the caller is a browser, a peer workload, or an external client, and internal fan-out means one user action produces a dozen decisions — so the cache is read on every hop of every relationship.

## Core Idea

[Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md) established the shape: authorization runs on every request, its data is nearly immutable, and a decision should touch nothing but process memory. This chapter is what that costs once "process memory" means **two hundred processes across three regions, each holding its own copy of the truth.**

The cached thing is not the decision. It is the decision's *inputs* — the [Policy](../../part-2-domain-model/06-policy/README.md) bundle, the Role→Permission catalog, and the resolved [Grants](../../part-2-domain-model/10-grant-and-delegation/README.md) for a Principal — and each has a different volatility, a different blast radius when stale, and therefore a different invalidation strategy. The one thing that is genuinely dangerous to cache is the resource-level decision itself.

There are exactly three ways to stop a cache from serving a stale permission: **wait for it to expire** (TTL), **tell it to drop the entry** (push invalidation), or **change the key so the old entry can never be found again** (versioned keys). This book's position is that versioned keys are the best default because they need no delivery guarantee, TTL is the floor that must be retained regardless, and push invalidation is the fast path whose failure mode is the propagation-delay window from [Chapter 5](../05-revocation-and-logout-everywhere/README.md).

## Concept

### What is cached, and what each staleness window means

| Cached item | Volatility | Cache scope | Staleness budget | What staleness actually causes |
|---|---|---|---|---|
| **Policy bundle** — the rules | Weekly, by a human through a change process | Process-local, versioned | Bundle distribution interval | Two processes evaluate *different rule sets* for the same request. This is why bundles are versioned and activated atomically, never merged |
| **Role → Permission catalog** | Weekly | Process-local | 1–5 minutes | A newly added Permission on an existing Role is not honoured yet. Low risk — it under-permits |
| **Resolved Grants per Principal** | Hourly in a large organization | Process-local and/or shared | **30–60 s, and this IS the revocation latency** | A revoked Role remains effective. The one cache with real security consequence |
| **JWKS public keys** | Per rotation | Process-local | 1 hour, plus refresh on unknown `kid` | A Token signed with a new key is rejected until refresh ([Chapter 4](../04-key-management-and-rotation/README.md)) |
| **Attribute values from a PIP** (`refund_limit`, device posture) | Varies | Process-local or shared | Stated explicitly per attribute | The rule evaluates on old data. Under-caching makes the decision Indeterminate instead ([Policy](../../part-2-domain-model/06-policy/README.md)) |
| **Negative results** — unknown Principal, deleted Role, unknown `kid` | — | Process-local | Seconds | Not caching them is a trivially available amplification vector against the store behind |
| **Relationship-graph reachability** (ReBAC) | With every relationship write | Shared, if at all | Seconds, and invalidated by relationship writes | A removed team membership still grants access. Graph caches must be invalidated by *write path*, not by TTL alone |
| **Resource-level decisions** — permit for a specific resource | — | **Do not cache** | — | A cached permit for invoice 7 reused for invoice 9 is not a cache, it is the [IDOR](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md) defect with a hit-rate metric |

The row that carries the chapter is the third: **a resolved-Grant cache's TTL is a security parameter, not a performance one.** Caching Grants for 60 seconds means a revoked Role remains effective for up to 60 seconds at every process holding that entry. That number belongs in the design next to the access-Token lifetime, chosen from blast radius.

The last row is the boundary that must not be crossed under performance pressure. Caching *what the Principal holds* is bounded, deliberate staleness. Caching *what the Principal was allowed to do to a particular resource* is a correctness bug the moment the resource's attributes change or the key is imprecise — and the per-`(principal, action, resource)` hit rate is poor anyway, so the trade is bad on both sides. The single legitimate exception is a **per-request memo**: the same decision asked twice inside one request, where the resource is identical and the window is microseconds.

### Topology — where the copies live

```mermaid
flowchart TB
    subgraph PROC["🏢 One service process — L1, and the only tier on the hot path"]
        L1A["Policy bundle (versioned)"]
        L1B["Role → Permission catalog · TTL 5 min + jitter"]
        L1C["Resolved Grants for recently-seen Principals · TTL 30-60 s"]
        L1D["JWKS by kid · TTL 1 h"]
        L1E["Negative results · TTL 5-10 s"]
    end
    subgraph L2["🏢 Shared distributed cache (L2) — one per region"]
        S1[("Resolved Grants, keyed by<br/>(tenant, subject, pv)<br/>TTL 5 min")]
        S2[("PIP attribute values")]
    end
    subgraph SRC["🏢 Authorities"]
        G[("Grant store — the truth")]
        C[("Role catalog store")]
        P[("Policy repository / bundle distribution")]
    end
    L1C -->|"L1 miss — same region, 0.3-1 ms"| S1
    S1 -->|"L2 miss — read replica"| G
    L1B -->|"miss, single-flight"| C
    L1A -->|"pushed, not pulled"| P
    NOTE1["⚠️ The coherence problem, stated exactly:<br/>200 processes × their own L1 = 200 copies.<br/>Invalidating L2 does NOT invalidate any L1.<br/>A design that deletes the shared key and calls it done<br/>has invalidated the tier that was not authoritative for the<br/>hot path — and left 200 stale copies serving traffic."]
    subgraph REG["🌍 Other regions"]
        R2["Their own L1 set and their own L2.<br/>Cross-region invalidation is a<br/>SEPARATE fan-out with its own delay."]
    end
    PROC -.-> NOTE1
    L2 -.-> REG
```

Three decisions this topology encodes.

**L1 is process-local and mandatory.** A decision that crosses the network to reach its inputs has given back the property that makes authorization cheap. The hot path reads memory.

**L2 is optional and its real value is stampede absorption, not latency.** Two hundred processes with cold L1 caches after a deploy would otherwise hit the Grant store simultaneously. An L2 in front converts that into one read per key per region. If the deployment is small enough that this does not matter, L2 is a component to not run.

**The staleness bound is L1's TTL, not L2's.** This is the arithmetic that gets stated backwards: with L1 at 30 seconds and L2 at 5 minutes, an entry can be at most 30 seconds old *from L1's perspective* — but L1 refills from L2, so a value can be up to L1 TTL + L2 TTL old in the worst case. Two-tier caches **compose their staleness**, and the honest number is the sum. The fix is that L2 is invalidated or versioned, so an L1 refill never fetches a stale value.

### The three invalidation strategies

```mermaid
flowchart TB
    subgraph TTL["① SHORT TTL — expiry only"]
        T1["Write happens. Nothing is told anything.<br/>Every cache converges within its TTL."]
        T2["✅ No coordination, no delivery guarantee,<br/>works during a partition, cannot fail silently<br/>❌ Staleness is always the full TTL, even for an urgent<br/>revocation. Lowering it fleet-wide to fix one urgent case<br/>multiplies read load on everything."]
        T1 --> T2
    end
    subgraph PUSH["② PUSH INVALIDATION — tell every process to drop the key"]
        P1["Write happens → event → every INSTANCE drops the entry<br/>(the per-instance subscription rule from ch.5)"]
        P2["✅ Converges in milliseconds to seconds<br/>❌ Needs a delivery mechanism, per-instance fan-out,<br/>and acknowledgment to know it worked. A missed message<br/>leaves ONE process stale, indefinitely, silently —<br/>the propagation-delay window."]
        P1 --> P2
    end
    subgraph VER["③ VERSIONED KEYS — make the old entry unreachable"]
        V1["Cache key = grants:acme:u_5512:pv8<br/>Write bumps privilege_version 8 → 9.<br/>Readers now compute key ...:pv9 → MISS → fresh read.<br/>The pv8 entry is never looked up again and expires on its own."]
        V2["✅ No delete, no message, no delivery guarantee,<br/>no per-instance fan-out. Correct across regions and<br/>across a partition by construction. Self-healing.<br/>❌ Requires the reader to know the current version:<br/>either a small keyed read, or pv carried in the Token."]
        V1 --> V2
    end
    POS["Position: versioned keys as the default, TTL retained as the floor,<br/>push invalidation added as the fast path for security-critical changes.<br/>All three, because ② fails silently and ① is too slow alone."]
    VER --> POS
```

Versioned keys deserve the emphasis because they change the *nature* of the problem. TTL and push invalidation both try to make a stale entry go away. A versioned key never makes the stale entry go away — it makes it **unaddressable**, which means correctness no longer depends on any message arriving anywhere. That is the same trick as the monotonic-version ordering rule in [Chapter 5](../05-revocation-and-logout-everywhere/README.md), applied to cache keys instead of to event payloads, and it has the same payoff: no coordination required.

The cost is honest and small: the reader must know the current version. Two ways, both already in the design:

- **`pv` is a claim on the Token** ([Token](../../part-2-domain-model/08-token/README.md)). Zero extra reads — the version arrives with the request. The catch is that a Token minted before the bump carries the *old* version, so the reader computes the old key and gets a hit. That is exactly the right behaviour for a *cache* and exactly the wrong behaviour for revocation, which is why the verifier separately compares the Token's `pv` against the current counter and rejects if it is behind.
- **A small keyed read of the current version.** One tiny, highly-cacheable, replicable lookup — orders of magnitude cheaper than a Session read, and it is the same read the privilege-version revocation check already performs.

### The invalidation path is a write-path obligation

The component that changes a Grant owns making that change visible. Stated as a rule: **a Grant write is not complete until the invalidation has been emitted**, and the emission uses the outbox pattern so it cannot be lost between the commit and the publish ([Chapter 5](../05-revocation-and-logout-everywhere/README.md)).

Two ordering errors are worth naming because both produce permanent, hard-to-diagnose staleness:

| Error | What happens | Why it is hard to find |
|---|---|---|
| Invalidate before commit | The subscriber drops the entry, immediately re-reads, and caches the **pre-change** value — which then lives for a full TTL, or forever if it was version-keyed on the old version | The invalidation was delivered and acknowledged. Every metric says it worked |
| Bump the version before writing the Grant | Readers compute the new key, miss, and populate it with the old Grant set | Same: the version is current, the cache is "fresh," and the content is wrong |

Both are fixed by the same discipline: **commit the authoritative write first, then bump the version, then emit.** Under that order, the worst case is a reader that serves the old value for a moment longer, which is bounded staleness rather than cached-wrong-forever.

### Cache keys are an authorization surface

A cache key that omits a dimension the decision depends on is a cross-contamination bug wearing a performance costume. The key for resolved Grants must include, at minimum:

```
grants:{tenant}:{subject}:{pv}
```

Each component prevents a specific failure. **Tenant** prevents serving one tenant's resolved privilege to another in a shared multi-tenant process — the failure [Chapter 7](../07-multi-tenant-isolation/README.md) treats as an authorization bug rather than a data bug. **Subject** is obvious and is still the field that gets omitted in a "per-connection" cache that assumes one user per connection until connection pooling proves otherwise. **`pv`** is what makes the entry self-invalidating.

Two further rules. Keys are **derived by one function in one place**, never string-concatenated at nineteen call sites, because the nineteenth omits the tenant. And a cached entry **carries its own key components in its value** so a mismatch is detectable: reading `grants:acme:u_5512:pv8` and finding a value stamped `tenant: globex` should be a hard error and an alert, not a silently-served response. That check is cheap and it converts a class of catastrophic bug into a loud one.

### Stampedes, and the negative cache

Three synchronization failures, all with the same two fixes — **jitter** and **single-flight** ([Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md)):

**Synchronized TTL expiry.** Two hundred processes started by the same deploy expire the same catalog entry in the same second. Per-node TTL jitter of ±20% removes it.

**Cold-start after a deploy or a scale-out.** Every new process has an empty L1 and fills it from the same source concurrently. Single-flight (one in-flight fetch per key per process, others awaiting it) plus L2 in front of the authority handles it.

**Invalidation stampede.** A push invalidation for a *popular* key — a Role held by every employee — drops the entry in two hundred processes simultaneously, and all two hundred immediately re-read. This one is specific to push invalidation and is another reason versioned keys are preferable: a version bump spreads the refill naturally across whenever each process next needs the key, rather than all at once.

And the negative cache, which is not optional: a Principal that does not exist, a Role that was deleted, a `kid` not in the JWKS. Each of these otherwise produces an uncached lookup *per request*, which is a trivially available amplification attack against the store behind the cache. Negative entries get short TTLs (5–10 seconds) so a newly-created Principal is not denied for a minute.

## Architecture / Flow

### The PDP, its caches, and the invalidation path

```mermaid
flowchart TB
    subgraph EDGE["🛡️ EDGE"]
        GW["Gateway — PEP<br/>coarse decision from claims already on the Token"]
    end
    subgraph SVC["🏢 SERVICE PROCESS — the hot path lives entirely inside this box"]
        PEP["Enforcement Points<br/>middleware · business logic · serialization"]
        PDP["In-process PDP<br/>(the component decomposition —<br/>PEP/PDP/PIP/PAP — is Part V ch.2)"]
        L1["L1 caches<br/>· Policy bundle, versioned<br/>· Role→Permission catalog, TTL 5 min + jitter<br/>· Resolved Grants, key grants:{tenant}:{sub}:{pv}, TTL 30 s<br/>· JWKS by kid, TTL 1 h<br/>· Negative entries, TTL 5-10 s"]
        SUB["Revocation / invalidation subscriber<br/>ONE PER INSTANCE (ch.5)<br/>· applies pv floors<br/>· drops affected entries<br/>· ACKs after applying"]
        PEP --> PDP --> L1
        SUB --> L1
    end
    subgraph REGION["🏢 REGIONAL SHARED TIER"]
        L2[("L2 cache — stampede absorption<br/>keyed identically to L1, versioned")]
        PVC[("Privilege-version counters<br/>tiny keyed reads, replicated")]
    end
    subgraph WRITE["🏢 THE WRITE SIDE — small, transactional, rare"]
        GWS["Grant-write service<br/>the ONLY writer of privilege"]
        GDB[("Grant store — the authority")]
        OBX[("Outbox — so the event cannot be<br/>lost between commit and publish")]
        AUDT[("Audit — same transaction as the<br/>privilege change (Part II ch.11)")]
        TOP["Invalidation topic"]
    end
    subgraph PAP["Policy authoring"]
        PAPB["Bundle build + shadow evaluation<br/>→ versioned bundle, atomically activated"]
    end

    GW --> PDP
    L1 -->|"miss — same region"| L2
    L2 -->|"miss — read replica"| GDB
    L1 -.->|"current version, or pv from the Token"| PVC

    GWS -->|"① commit Grant change + Audit"| GDB
    GWS --> AUDT
    GWS -->|"② bump privilege_version"| PVC
    GWS -->|"③ enqueue in the outbox"| OBX
    OBX -->|"④ publish after commit"| TOP
    TOP -->|"fan-out to EVERY instance"| SUB
    TOP -->|"drop / version the shared entry"| L2
    PAPB -.->|"pushed bundle, not polled"| L1

    NOTE["Read the numbering: commit → bump → emit.<br/>Emitting first, or bumping first, causes a subscriber to<br/>re-read and cache the PRE-CHANGE value — which then looks<br/>fresh by every metric and is wrong for a full TTL."]
    WRITE -.-> NOTE
```

Four properties to read off this diagram:

**The hot path never leaves the process.** Everything below `SVC` is a fallback for a miss, and the miss rate is the design's real performance parameter. At a 99% L1 hit rate the blended latency is fine; at 80% the tail is user-visible on every endpoint, which is the arithmetic from [Part III, Chapter 10](../../part-3-architecture/10-scaling-authn-authz-services/README.md).

**There is exactly one writer of privilege.** The Grant-write service owns the commit, the version bump, the outbox, and the Audit record. Multiple writers means multiple invalidation paths and a version counter with a race in it.

**The subscriber is per instance and acknowledges after applying.** Same rule as [Chapter 5](../05-revocation-and-logout-everywhere/README.md), for the same reason: these are process-local caches, and a consumer group would leave every other replica stale.

**Both a push path and a version path exist.** The topic makes urgent changes fast; the version counter makes correctness independent of the topic working. The next chapter's "fast path versus normal path" distinction is exactly this pair, formalized.

### One Grant change, three cache behaviours

```mermaid
sequenceDiagram
    autonumber
    participant ADM as Admin console
    participant GWS as Grant-write service
    participant GDB as Grant store
    participant PVC as Privilege-version counter
    participant TOP as Invalidation topic
    participant S1 as Service instance 1<br/>(version-keyed cache)
    participant S2 as Service instance 2<br/>(TTL-only cache)
    participant S3 as Service instance 3<br/>(push-invalidated, message lost)

    Note over ADM,GWS: ── 🏢 INTERNAL — revoke refund_approver from u_5512 ──
    ADM->>GWS: revoke Grant g_9f2
    GWS->>GDB: commit revoked_at + Audit record (one transaction)
    GDB-->>GWS: committed at 14:22:03.000
    GWS->>PVC: privilege_version 8 → 9
    GWS->>TOP: publish (via outbox) GrantChanged {sub: u_5512, pv: 9}

    Note over S1: VERSIONED KEYS — correct without any message arriving
    S1->>PVC: current version for u_5512 (tiny keyed read, cached briefly)
    PVC-->>S1: 9
    S1->>S1: key grants:acme:u_5512:pv9 → MISS
    S1->>GDB: read current Grants
    Note over S1: converged. The pv8 entry still exists and is<br/>never addressed again — it expires unnoticed.

    Note over S2: TTL ONLY — correct, but only after the full TTL
    S2->>S2: key grants:acme:u_5512 → HIT (stale, pv 8 content)
    Note over S2: serves the revoked Role for up to 30 s.<br/>Bounded, predictable, and too slow for a compromised admin.

    Note over S3: PUSH INVALIDATION — fast when it works, silent when it does not
    TOP--xS3: delivery lost (restarting instance, no durable position)
    S3->>S3: key grants:acme:u_5512 → HIT (stale)
    Note over S3: 🚨 If push were the ONLY mechanism, this instance is<br/>stale indefinitely and nothing reports it.<br/>The TTL floor is what saves it at 30 s.<br/>The version check would have saved it on the next request.

    Note over S1,S3: Conclusion: layer them. Version keys for correctness without<br/>coordination, TTL as the floor, push for speed.
```

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| What to cache | Decision results / decision inputs | Inputs — Policy bundle, Role catalog, resolved Grants, keys, attributes. A cached resource-level permit reused for another resource is the IDOR defect with a hit-rate metric. |
| Resolved-Grant TTL | Tune for hit rate / derive from the revocation budget | Derive it. The TTL *is* the revocation latency, so it is chosen from blast radius, and privileged Principals get a version check instead of a longer TTL. |
| Cache tiers | L1 only / L2 only / both | L1 always, L2 when fleet size makes cold-start stampedes real. L2's value is stampede absorption, not latency. |
| Two-tier staleness accounting | Take the shorter TTL / recognize that they compose | They compose — worst case is L1 TTL + L2 TTL — unless L2 is versioned or invalidated too. |
| Invalidation strategy | TTL / push / versioned keys | Versioned keys as the default, TTL retained as the floor, push added as the fast path. Push alone fails silently for one process, indefinitely. |
| Write ordering | Emit then commit / bump then write / commit, bump, emit | Commit, bump, emit — with an outbox. The other orders cause a subscriber to cache the pre-change value, which looks fresh by every metric. |
| Number of privilege writers | Any service may write Grants / one Grant-write service | One. Multiple writers means multiple invalidation paths and a racy version counter. |
| Subscription granularity | Per service / per instance | Per instance. These are process-local caches. |
| Cache key composition | Subject only / `{tenant}:{subject}:{pv}`, derived by one function | The full key, from one function, with the components stamped into the value so a mismatch is a loud error rather than a cross-tenant response. |
| Negative caching | Skip it / short TTL | Short TTL, 5–10 s. Otherwise a missing Principal or unknown `kid` is an uncached lookup per request and a free amplification vector. |
| Expiry timing | Exact TTLs / jitter plus single-flight | Jitter plus single-flight everywhere. Synchronized expiry turns a well-sized fleet into a stampede against its own authority. |
| Attribute (PIP) caching | Fetch per decision / cache with a stated budget | Cache, with the staleness budget written down per attribute. Every uncached attribute is a route to Indeterminate ([Policy](../../part-2-domain-model/06-policy/README.md)). |
| Graph / ReBAC results | TTL only / invalidate from the relationship write path | Invalidate from the write path. A removed membership that lingers for a TTL is a live access path, and relationship writes are the only reliable trigger. |
| Cross-region coherence | One global cache / per-region caches with independent invalidation | Per-region, each with its own fan-out. A cross-region cache read on the hot path is the coordination cost stateless verification exists to avoid. |

## Interview Angle

- The framing that scores: the cache holds decision *inputs*, not decisions, and the resolved-Grant cache's TTL is a security parameter because it *is* the revocation latency.
- Expect "how do you invalidate an authorization cache?" Three mechanisms, and the strong answer names versioned keys as the default — a version bump makes the stale entry unaddressable, so correctness requires no message to arrive anywhere, which is what makes it correct across regions and across a partition.
- The coherence point separates people who have run this: invalidating the shared cache does nothing to two hundred process-local caches, and a consumer-group subscription tells one replica out of twenty.
- Volunteering the ordering rule — commit, then bump the version, then emit — plus why the other orders cause a subscriber to cache the pre-change value while every metric reports success, is a high-signal detail.
- Two-tier staleness composing (L1 TTL + L2 TTL) is a small arithmetic point that most candidates get backwards by quoting the shorter number.
- Cache keys as an authorization surface is worth raising unprompted: omit the tenant and the cache serves one tenant's privilege to another, which is an authorization bug rather than a caching bug.
- A weak answer caches decision results to save evaluation cost. It is a correctness bug in the general case, and the hit rate on `(principal, action, resource)` is poor, so the trade loses on both sides.

## Key Takeaways

- Authorization caches hold the decision's inputs — Policy bundle, Role catalog, resolved Grants, keys, attributes — and never the resource-level decision, whose reuse across resources is the IDOR defect.
- The resolved-Grant cache's TTL is the revocation latency, chosen from blast radius rather than tuned for hit rate.
- L1 is process-local and mandatory, because a decision that crosses the network for its inputs has lost the property that makes it cheap. L2 exists to absorb cold-start stampedes, not to reduce latency.
- Two-tier caches compose their staleness: worst case is L1 TTL plus L2 TTL, unless L2 is itself versioned or invalidated.
- Three invalidation strategies exist — expire it, tell it, or make it unaddressable — and versioned keys are the best default because correctness stops depending on any message being delivered anywhere.
- Push invalidation is the fast path and fails silently for a single restarting or partitioned process. The TTL floor is what bounds that failure, so it is kept even after push is deployed.
- The write ordering is commit, bump the version, then emit via an outbox. Emitting or bumping first makes a subscriber cache the pre-change value, which then looks fresh by every available metric.
- Exactly one service writes privilege, so there is one invalidation path and one non-racy version counter.
- Cache keys are an authorization surface: `{tenant}:{subject}:{pv}`, derived by a single function, with the components stamped into the value so a mismatch is a loud error instead of a cross-tenant response.
- Negative results are cached briefly, or a missing Principal and an unknown `kid` each become an uncached lookup per request and a free amplification vector.
- Jitter and single-flight everywhere, and note that push invalidation of a popular key produces its own stampede — another reason a version bump, which spreads refills naturally, is preferable.
- Next: [Multi-Tenant Isolation](../07-multi-tenant-isolation/README.md) — the dimension whose omission from a cache key, a query predicate, or a propagated claim is the same bug three times.
