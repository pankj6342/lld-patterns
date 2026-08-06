# Caching State

> Reads may be cached; decisions may not. Why a stale Status is a harmless display artifact on one path and a double charge on the other.

**Depends on:** [Part II — State](../../part-2-domain-model/03-state/README.md), [Part II — Guard](../../part-2-domain-model/05-guard/README.md), [Part II — Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Part II — Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Layered Architecture for Stateful Systems](../01-layered-architecture-for-stateful-systems/README.md), [State Pattern vs Transition Table vs Framework](../02-state-pattern-vs-transition-table-vs-framework/README.md), [API Design for Stateful Resources](../05-api-design-for-stateful-resources/README.md), [Concurrency Control for Transitions](../06-concurrency-control-for-transitions/README.md), [Persistence Strategies](../07-persistence-strategies/README.md)
**Used by:** [Scaling Stateful Services](../10-scaling-stateful-services/README.md), [Part IV — Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md), [Part IV — CAP Theorem and Consistency for Stateful Resources](../../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)

## Core Idea

A state machine has two completely different read paths that a cache cannot tell apart. One answers *"what should I show the user?"* — and tolerates being a few seconds behind. The other answers *"is this Transition legal right now?"* — and tolerates nothing, because a Guard evaluated against a State the Context has already left authorizes a move that the machine forbids. The entire discipline of caching in a lifecycle system reduces to keeping those two paths physically separate, so that no cached value can ever reach a Guard.

## Concept

### Staleness is not degradation here, it is incorrectness

Caching a product price is a *quality* tradeoff: a stale price is wrong by some amount, and the business decides how much wrongness is acceptable. Caching a current State is a *correctness* tradeoff, because State is not a value being displayed — it is the input to an authorization decision. There is no "slightly stale" version of "this Trip has not been cancelled yet."

The concrete failure mode:

```mermaid
sequenceDiagram
    participant R as Rider app
    participant D as Driver app
    participant S as Service
    participant C as Cache
    participant DB as DB

    R->>S: POST /trips/42/cancel
    S->>DB: UPDATE ... SET status='CANCELLED', version=4 WHERE version=3
    DB-->>S: 1 row
    Note over C: cache still holds status=IN_PROGRESS, version=3

    D->>S: POST /trips/42/complete
    S->>C: read current State (WRONG PATH)
    C-->>S: IN_PROGRESS, version=3
    S->>S: Guard dropoffConfirmed passes against stale State
    S->>DB: append transition_log, charge card
    Note over DB: a cancelled Trip has just been completed and billed
```

The bug is not the cache. The bug is that the transition-evaluation layer from [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md) accepted its input from something other than the authoritative row it is about to conditionally update. Restated as a rule with no exceptions:

> **The State that a Guard evaluates against must come from the same transaction that performs the conditional write.**

This is why the conditional `UPDATE ... WHERE status = ? AND version = ?` of [Chapter 6](../06-concurrency-control-for-transitions/README.md) is not merely *a* concurrency mechanism but the thing that makes caching survivable at all: even if a stale value leaks into the decision path, the write predicate re-checks the truth and fails. A system built on optimistic locking degrades a leaked stale read into a `409`; a system built on read-decide-write with no predicate degrades it into a double charge.

### Cacheability follows from immutability

Ask of every piece of state-machine data: *can this value ever change?* The answers partition neatly, and the partition is the entire caching policy.

| Data | Mutable? | Cache policy |
|---|---|---|
| Machine definition (Transition Table) | rarely, by deploy or config change | Cache aggressively in-process, keyed by definition version |
| Transition Log rows for a Context | never — append-only | Cache the *prefix* forever; only the tail grows |
| Status of a Context in a **Terminal State** | never — no outgoing Transitions | Cache indefinitely; this is free and large |
| Status of a Context in a non-Terminal State | yes, at any moment | Short TTL, display path only, never a Guard input |
| Guard facts from remote services (driver location, account balance) | yes, continuously | Cache only within a request; see below |
| `allowedTransitions` array | derived from a mutable Status | No independent cache; inherits the Status TTL |

The Terminal-State row is the most valuable line in the table and the one most often missed. A Terminal State is by definition immutable ([Part II](../../part-2-domain-model/08-terminal-state/README.md)) — there is no Trigger that can move a `Completed` Trip. In a mature ride-hailing system, well over 99% of Trip rows are Terminal, and essentially all read traffic on them (receipts, support lookups, analytics, tax exports) is on immutable data. That means the correct caching strategy is not "cache Trips with a 5-second TTL" but "cache Terminal Trips forever and non-Terminal Trips barely at all." Same cache, two policies, selected by a property the machine already knows.

```mermaid
stateDiagram-v2
    [*] --> Requested : requestTrip
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    Requested --> Expired : noDriverTimeout [status still Requested]
    DriverAssigned --> InProgress : startTrip [driverNearPickup]
    DriverAssigned --> Cancelled : cancel [feeAcknowledged]
    InProgress --> Completed : completeTrip [dropoffConfirmed]
    InProgress --> Cancelled : supportCancel [supervisorApproval]

    note right of Requested
        Non-Terminal: TTL <= 2s,
        display path only
    end note
    note right of Completed
        Terminal: immutable,
        cache indefinitely
    end note
```

### The machine definition is the cache that actually pays

The highest-value cache in a state-machine system is not the per-Context Status — it is the Transition Table itself. Every single Trigger evaluation reads the whole machine definition, and if that definition lives in a database table ([Chapter 2](../02-state-pattern-vs-transition-table-vs-framework/README.md)), a naive implementation issues a query per Trigger. Loading it once into an immutable in-process map removes that query entirely, with no staleness risk worth discussing — the definition changes on a deploy or an operator action, not on user traffic.

Two rules make it safe. Load the definition **atomically as a versioned whole**, never row by row, so a Trigger is never evaluated against half of the old machine and half of the new one. And record the `definition_version` on every Transition Log row, so history remains interpretable after the machine changes. That second rule is what lets a Context started under machine v3 be audited correctly after v4 ships, and it is developed further in [Scaling Stateful Services](../10-scaling-stateful-services/README.md).

### Guard facts: the only safe cache lifetime is the transaction

Guards frequently need facts the Context does not hold — is the driver within 200 metres, does the account have sufficient balance, is the product in stock. [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md) established that these facts are gathered *before* evaluation and passed in as an immutable `GuardFacts` bundle. Caching them across requests is tempting and wrong for exactly the same reason as caching Status: a Guard that passes on a cached balance authorizes a withdrawal the account cannot fund.

What *is* safe, and worth doing, is memoizing a fact **within** one evaluation. If three Guards on the same Trigger each need the driver's location, fetching it once and reusing it inside the request is not a cache in the dangerous sense — it is a consistent snapshot, and it is strictly better than three fetches that might disagree with each other. The boundary is the transaction: a fact's cache lifetime must not outlive the conditional write that acts on it.

For genuinely expensive remote facts, the right answer is usually not a longer cache but a **stronger write predicate**: fold the fact into the `UPDATE ... WHERE` clause so the database re-checks it at commit time (the vending machine's stock check in [Chapter 6](../06-concurrency-control-for-transitions/README.md) is exactly this), or hold a reservation on the external resource so the fact cannot change underneath the decision.

### Invalidation, and the race that quietly undoes it

The standard pattern is: commit the Transition, then invalidate the cache entry. Ordering matters — invalidating before commit opens a window where a reader repopulates the cache from the pre-commit row and the entry survives the commit. But even correct ordering has a race:

```mermaid
flowchart TD
    A["T1: reader misses cache, SELECTs row -> version 3"] --> B["T2: transition commits, version 4"]
    B --> C["T2: DELETE cache key"]
    C --> D["T1: PUT cache = version 3"]
    D --> E["Cache now holds version 3 forever<br/>until TTL expires"]
```

Two defenses, applied together:

**Version-guarded writes.** Store `version` inside the cache entry and only overwrite an entry if the incoming version is strictly greater. The cache becomes monotonic in `version`, so a late writer carrying an older version is discarded. In Redis this is a small Lua script or a `WATCH`/`MULTI`; in a local cache it is a `compute` that compares versions.

**A short TTL as a backstop.** Every non-Terminal entry gets a TTL measured in seconds, so any invalidation bug self-heals. Never rely on invalidation alone for mutable state; the number of code paths that mutate a Context always exceeds the number that remember to invalidate.

Terminal entries are exempt from both concerns, because a Terminal State has no successor version to lose a race with. Promoting an entry to "immutable, no TTL" at the moment a Context reaches a Terminal State is the cleanest cache-lifecycle rule in this chapter.

### `version` is the natural ETag

[Chapter 5](../05-api-design-for-stateful-resources/README.md) established `If-Match` and `412` for stale writes. The same column serves HTTP caching for free: emit `ETag: "4"` from `version` on `GET /trips/{id}`, and a conditional `GET` with `If-None-Match: "4"` returns `304 Not Modified` with no body. This is the one form of caching that is unambiguously safe for mutable Contexts, because the *server* still touches the authoritative row — it only avoids serialising a response. Mobile clients polling a Trip every two seconds are the canonical beneficiary: the load moves from response construction to a single indexed row read.

For Terminal Contexts the response can additionally carry `Cache-Control: public, max-age=31536000, immutable`, which pushes receipt reads out to CDNs and client storage entirely. Non-Terminal Contexts get `Cache-Control: private, max-age=0, must-revalidate` — the difference is one branch on `status.isTerminal()`.

### Redis as a cache versus Redis as the state store

A recurring proposal is to keep the current Status in Redis for speed and treat it as authoritative. This is not caching; it is choosing Redis as the database for the machine, and it must be evaluated as such. It fails the requirements of [Chapter 7](../07-persistence-strategies/README.md) on three counts: an evicted or expired key is a Context whose lifecycle silently vanished; the Transition Log and the Status cannot be written atomically together; and asynchronous replication means a failover can resurrect a State the machine had already left, re-permitting a Transition that already fired.

There is one legitimate variant, seen in high-frequency device and session machines: Redis as the authoritative *hot* store with a compare-and-set Lua script playing the role of the conditional `UPDATE`, AOF persistence with `appendfsync everysec`, and an asynchronous write-through of the Transition Log to durable storage. That is a real architecture with a real cost — a bounded window of lost Transitions on failover — and it is only acceptable when a lost Transition is cheap (a media-player scrub position, a game character animation) and never when it moves money or hardware.

## Model / Design

The two paths, drawn as one picture, because the whole chapter is the separation between them:

```mermaid
flowchart TD
    subgraph RP["Read path — cacheable"]
        R1["GET /trips/42"] --> R2{"Cache lookup"}
        R2 -->|"hit, non-Terminal, TTL ok"| R3["Serve projection<br/>ETag from version"]
        R2 -->|"hit, Terminal"| R4["Serve; no TTL, immutable"]
        R2 -->|miss| R5["Read replica or primary"] --> R6["PUT if version greater"] --> R3
    end
    subgraph WP["Decision path — never cached"]
        W1["POST /trips/42/complete"] --> W2["BEGIN"]
        W2 --> W3["SELECT row from PRIMARY<br/>in this transaction"]
        W3 --> W4["Gather GuardFacts fresh<br/>memoized within request only"]
        W4 --> W5["Evaluate Guards"]
        W5 --> W6["UPDATE ... WHERE status=? AND version=?"]
        W6 --> W7["Append transition_log; COMMIT"]
        W7 --> W8["Invalidate cache key<br/>after commit"]
    end
    W8 -.->|"only interaction"| R2
```

The single arrow between the two subgraphs is the point. The decision path *writes to* the cache's invalidation channel and never *reads from* the cache. Enforce this structurally rather than by discipline: the repository method used by the evaluation layer should not be the same method the read path uses, and the cached one should be named so that using it in a Guard looks obviously wrong (`findCachedProjection` versus `lockForTransition`).

### Caching profile per domain

| Context | Read:write ratio | Staleness tolerance on display | What is actually cached |
|---|---|---|---|
| Trip | ~50:1 (both apps poll) | ~2s; riders notice more | Machine definition; Terminal Trips forever; live Trips 1–2s + ETag |
| Order | ~200:1 (order history pages) | ~10s | Terminal Orders forever; the order-history *list* projection |
| Vending Machine | ~1:1 | none — one device, one user | Nothing per-Context; machine definition and price list only |
| Traffic Light | ~1:1 on the controller; high for dashboards | seconds for dashboards, zero for control | Phase plan (definition); never the current phase for control |
| ATM session | ~1:1 during a session | none | Card BIN rules, denomination config; never the session State or balance |

The pattern across the table: **caching pays in proportion to how far read volume exceeds write volume, and Contexts driven by a single physical actor have no such excess.** A vending machine and an ATM session get essentially nothing from a per-Context cache, which is why attempts to add one there produce risk with no benefit. Trips and Orders get a great deal, almost all of it from Terminal immutability rather than from clever handling of live rows.

## Code

Two repository methods, deliberately hard to confuse:

```java
package com.handbook.statemachine.trip;

public interface TripReadRepository {
    /** Display path. May be stale. Never acceptable as Guard input. */
    Optional<TripProjection> findCachedProjection(UUID id);
}

public interface TripWriteRepository {
    /** Decision path. Reads the authoritative row inside the caller's transaction. */
    Optional<Trip> loadForTransition(UUID id);
}
```

The projection cache, with version-guarded writes and Terminal promotion:

```java
@Component
class TripProjectionCache {

    private static final Duration LIVE_TTL = Duration.ofSeconds(2);
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    Optional<TripProjection> get(UUID id) {
        String raw = redis.opsForValue().get(key(id));
        return raw == null ? Optional.empty() : Optional.of(read(raw));
    }

    /**
     * Monotonic in version: a late writer holding an older snapshot cannot
     * overwrite a newer entry. Terminal Contexts are stored without a TTL.
     */
    void put(TripProjection p) {
        Duration ttl = p.status().isTerminal() ? null : LIVE_TTL;
        redis.execute(MONOTONIC_PUT, List.of(key(p.id())),
                write(p), Long.toString(p.version()),
                ttl == null ? "0" : Long.toString(ttl.toSeconds()));
    }

    void invalidate(UUID id) {
        redis.delete(key(id));
    }

    private static final RedisScript<Void> MONOTONIC_PUT = RedisScript.of("""
        local existing = redis.call('GET', KEYS[1])
        if existing then
          local prev = cjson.decode(existing)['version']
          if tonumber(prev) >= tonumber(ARGV[2]) then return end
        end
        if tonumber(ARGV[3]) > 0 then
          redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[3])
        else
          redis.call('SET', KEYS[1], ARGV[1])
        end
        """, Void.class);
}
```

Invalidation is registered as an after-commit hook, not inline, so a rolled-back Transition never evicts a valid entry and a committed one is never followed by a repopulation from the old row:

```java
@Service
class TripService {

    @Transactional
    public TripView apply(UUID id, Trigger trigger) {
        Trip trip = writeRepository.loadForTransition(id)     // authoritative, in-transaction
                .orElseThrow(() -> new ContextNotFoundException(id));

        GuardFacts facts = factGatherer.gatherFor(trip, trigger);   // fresh; memoized per request
        var result = engine.evaluate(trip.snapshot(), trigger, facts);

        if (result instanceof TransitionResult.Rejected r) {
            throw new InvalidTransitionException(r);              // no cache interaction at all
        }
        var permitted = (TransitionResult.Permitted<TripStatus>) result;
        trip.applyTransition(permitted.to(), trigger);            // conditional UPDATE + log append
        outbox.enqueue(trip.id(), permitted.actions(), trigger);

        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
                @Override public void afterCommit() { cache.invalidate(id); }
            });

        return assembler.toView(trip);
    }
}
```

The machine definition cache — loaded as an atomic versioned whole, refreshed on an explicit signal rather than a TTL:

```java
@Component
class TransitionTableCache {

    private final AtomicReference<VersionedTransitionTable> current = new AtomicReference<>();

    @PostConstruct
    void load() {
        current.set(definitionRepository.loadLatestAsImmutableWhole());
    }

    /** Callers get one coherent machine, never a mix of two definition versions. */
    VersionedTransitionTable table() {
        return current.get();
    }

    /** Invoked by an admin endpoint or a config-change event, never by request traffic. */
    void reload() {
        VersionedTransitionTable next = definitionRepository.loadLatestAsImmutableWhole();
        current.set(next);
        log.info("transition table reloaded: version {} -> {}",
                 current.get().definitionVersion(), next.definitionVersion());
    }
}
```

HTTP-level caching, keyed on `version`, branching on Terminality:

```java
@GetMapping("/trips/{id}")
ResponseEntity<TripView> get(@PathVariable UUID id,
                            @RequestHeader(value = "If-None-Match", required = false) String etag) {
    TripProjection p = readService.projection(id);
    String current = "\"" + p.version() + "\"";
    if (current.equals(etag)) {
        return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(current).build();
    }
    CacheControl cc = p.status().isTerminal()
            ? CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable()
            : CacheControl.noCache().cachePrivate();
    return ResponseEntity.ok().eTag(current).cacheControl(cc).body(assembler.toView(p));
}
```

## Database

Before reaching for an external cache, make the authoritative read cheap. A covering index turns `GET /trips/{id}` into an index-only scan, which for many systems removes the need for a distributed cache altogether:

```sql
-- Index-only scan for the display projection: no heap fetch.
CREATE INDEX idx_trips_projection ON trips (id)
    INCLUDE (status, version, status_changed_at, driver_id, fare_cents);
```

A materialized read model is the durable alternative to a volatile cache when the projection is expensive to assemble — for example a support view joining the Context, its newest Transition Log row, and its pending timers:

```sql
CREATE MATERIALIZED VIEW trip_support_view AS
SELECT t.id,
       t.status,
       t.version,
       t.status_changed_at,
       l.trigger      AS last_trigger,
       l.actor        AS last_actor,
       l.sequence_no  AS last_sequence,
       pt.fire_at     AS next_timer_at
  FROM trips t
  LEFT JOIN LATERAL (
      SELECT trigger, actor, sequence_no
        FROM transition_log
       WHERE context_id = t.id
       ORDER BY sequence_no DESC
       LIMIT 1
  ) l ON true
  LEFT JOIN LATERAL (
      SELECT fire_at FROM pending_timer
       WHERE context_id = t.id AND status = 'PENDING'
       ORDER BY fire_at LIMIT 1
  ) pt ON true;

CREATE UNIQUE INDEX idx_trip_support_view_id ON trip_support_view (id);
-- Refreshed on a schedule; CONCURRENTLY so readers are never blocked.
-- REFRESH MATERIALIZED VIEW CONCURRENTLY trip_support_view;
```

This carries the same warning as any cache, and it is worth stating in the schema comment: `trip_support_view` is for humans and dashboards. A Guard reading it would be evaluating against data that is, by construction, as old as the last refresh.

Terminal Contexts, being immutable, are the natural target of physical separation as well as caching — partitioning by Terminality keeps the hot table small and makes the cold partition trivially cacheable:

```sql
-- Hot/cold split expressed as a partial index; the archive path is covered in Chapter 10.
CREATE INDEX idx_trips_live ON trips (status, status_changed_at)
    WHERE status NOT IN ('COMPLETED','CANCELLED','EXPIRED');

-- How much of the table is immutable, and therefore cacheable forever?
SELECT status IN ('COMPLETED','CANCELLED','EXPIRED') AS terminal,
       count(*), round(100.0 * count(*) / sum(count(*)) OVER (), 1) AS pct
  FROM trips
 GROUP BY 1;
```

Run that last query before designing any caching layer. If the answer is "97% Terminal", the cache design is *"cache Terminal rows, leave live rows alone"* and nothing more elaborate is justified.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Cache as Guard input | allowed with short TTL | forbidden unconditionally | Forbidden. A stale Guard authorizes an illegal Transition; TTL only changes how often. |
| Non-Terminal Status caching | TTL of tens of seconds | TTL of 1–2s, or ETag only | ETag + covering index first; a short TTL only if measurement demands it. |
| Terminal Status caching | same TTL as live rows | indefinite, immutable | Indefinite. Terminality *is* immutability, and it covers most rows and most reads. |
| Machine definition caching | query per Trigger | in-process, versioned, atomic reload | In-process. Highest-value cache in the system, with negligible staleness risk. |
| Guard fact caching | cross-request cache | memoize within the transaction only | Within the transaction. Beyond it, strengthen the write predicate instead. |
| Invalidation | invalidate only | invalidate after commit **and** TTL backstop | Both. Some code path will forget to invalidate. |
| Cache write ordering | last write wins | monotonic on `version` | Monotonic. Last-write-wins loses to the slow-reader race and sticks until TTL. |
| Invalidation timing | inside the transaction | after commit | After commit. Pre-commit invalidation lets a reader repopulate the old value. |
| Read replicas for display | serve everything from replica | display from replica, decisions from primary | Split. Replica lag is a correctness bug on the decision path only. |
| Redis as authoritative store | yes, for speed | only for cheap-to-lose lifecycles, with CAS + AOF | Postgres authoritative by default; Redis-authoritative only when a lost Transition is cheap. |
| Derived `allowedTransitions` | cache separately | inherit the Status entry's lifetime | Inherit. A separately cached array can contradict the Status shown beside it. |

## Interview Angle

- "This endpoint is read-heavy — how do you cache it?" is a trap when the resource is a state machine. The expected move is to ask *which path* is being cached before answering, and to state that the decision path is excluded.
- The strongest single sentence available: *only Terminal States are safely cacheable, because only they are immutable.* It shows Terminality being used as an engineering property rather than a diagram convention.
- Ask what breaks if a Guard reads a cached Status. A candidate who says "we might show the wrong thing" has missed it; the answer is an illegal Transition with a committed side effect, and the follow-up is that optimistic locking is what contains the damage.
- Ask about invalidation. "Delete the key on write" is the common answer; the version-guarded write and the slow-reader repopulation race are the senior-level additions, along with "invalidate after commit, never before."
- Proposing Redis as the primary store for the machine invites the durability question. The credible answer names the specific loss — an evicted key is a vanished lifecycle, and Status plus Transition Log cannot be committed atomically — rather than asserting Redis is "not durable."
- Volunteering `ETag` derived from the `version` column connects this chapter to API design and concurrency control with one column, which is exactly the kind of reuse interviewers score highly.

## Key Takeaways

- Separate the display path from the decision path physically; the State a Guard evaluates must come from the same transaction that performs the conditional write.
- Cacheability follows immutability: Terminal Contexts and Transition Log rows can be cached indefinitely, non-Terminal Status barely at all, and in most mature systems Terminal rows are the overwhelming majority of both data and reads.
- The machine definition is the cache worth building first — one atomic, versioned, in-process copy removes a query from every Trigger evaluation with no meaningful staleness risk.
- Guard facts may be memoized inside a request but never across requests; when a fact is expensive, fold it into the write predicate rather than extending its cache lifetime.
- Invalidate after commit, guard cache writes on `version` so they are monotonic, and keep a short TTL as a backstop for the invalidation path that will eventually be forgotten.
- `version` doubles as an `ETag`, giving safe conditional `GET`s for mutable Contexts and `immutable` cache headers for Terminal ones.
- Make the authoritative read cheap — a covering index often eliminates the need for a distributed cache — before accepting the correctness surface a cache introduces.
