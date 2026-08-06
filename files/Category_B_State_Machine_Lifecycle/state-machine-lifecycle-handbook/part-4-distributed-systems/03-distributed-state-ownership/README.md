# Distributed State Ownership

> When the authoritative State lives in a process rather than a row, exactly one node may hold it — and the hard part is not electing that node but proving the deposed one has stopped acting.

**Depends on:** [Race Conditions on Concurrent Transitions](../01-race-conditions-on-concurrent-transitions/README.md), [Optimistic Locking with Version Columns](../02-optimistic-locking-with-version-columns/README.md), [Part II — Context](../../part-2-domain-model/02-context/README.md), [Part III — Scaling Stateful Services](../../part-3-architecture/10-scaling-stateful-services/README.md), [Part III — Caching State](../../part-3-architecture/09-caching-state/README.md)
**Used by:** [Idempotent Transition Handling](../04-idempotent-transition-handling/README.md), [Saga as a Distributed State Machine](../06-saga-as-a-distributed-state-machine/README.md), [CAP Theorem and Consistency for Stateful Resources](../07-cap-theorem-and-consistency-for-stateful-resources/README.md), [Clock-Driven Transitions and Drift](../10-clock-driven-transitions-and-drift/README.md)

## Core Idea

The previous two chapters assumed the database row is the authority, which makes ownership a non-question: whoever wins the conditional write owns the Transition. Some Contexts cannot work that way — a traffic intersection coordinator running a sub-second phase machine, an elevator bank dispatcher, a game session, a media playback session — because the State changes faster than it can be durably written, or because Transitions depend on in-memory timing. For those, exactly one node must hold the authoritative State, and the system needs a mechanism to designate that node, to move ownership when it dies, and above all to prevent the previous owner from continuing to fire Actions after it has been replaced.

## Concept

### Two authority models, and how to tell which one applies

| | Database-as-authority | Node-as-authority |
|---|---|---|
| Authoritative State | The `status` column | A field in a process's heap |
| Transition rate | ≤ tens per Context per minute | Hundreds per second, or timing-critical |
| Concurrency control | Conditional write + `version` | Single-writer ownership |
| Any node can serve any Context | Yes — stateless handlers | No — requests must be routed to the owner |
| Cost of node loss | Nothing; next request re-reads | State must be reconstructed or lost |
| Examples | Trip, Order, Withdrawal, Subscription | TrafficIntersection, ElevatorBank, GameSession, MediaSession |

The decision test is not "is this system distributed" but: **can every Transition afford a durable write before its Action fires?** A Trip can — 30 ms of commit latency between `startTrip` and notifying the rider is invisible. A traffic intersection cannot: the `Green → Yellow → Red` phase machine must fire on a hard deadline, and a database round-trip inside that loop introduces both latency and a failure mode (what does the intersection do if the write times out — hold green?). When the answer is no, State lives in memory, and ownership becomes the central problem.

A third, hybrid model dominates real systems and should be the default when node-as-authority is needed: the node holds the fast-moving State in memory and periodically checkpoints a coarse summary to the database. The intersection's in-memory State is `Green, 14.2s elapsed, phase plan #7`; the checkpoint says `status = 'NS_GREEN', phase_plan = 7, checkpointed_at = ...`. The checkpoint is not the authority — it is the seed for reconstruction after failover.

### Why two owners is worse than zero owners

If no node owns an intersection for 400 ms, the lights hold their current phase. Traffic is delayed. If *two* nodes own it, both run phase machines, both command the signal hardware, and the intersection can be driven into a configuration where opposing directions are green simultaneously. Zero owners is a liveness failure; two owners is a safety failure. The entire design must be biased toward the former.

```mermaid
sequenceDiagram
    autonumber
    participant N1 as node-1 (owner)
    participant LK as Lock service (lease)
    participant N2 as node-2
    participant HW as Signal hardware

    N1->>LK: acquire(intersection-14, ttl=10s) → ok, fence=41
    N1->>HW: setPhase(NS_GREEN)
    Note over N1: GC pause / network partition<br/>lasting 12 seconds
    LK-->>LK: lease expires at t+10s
    N2->>LK: acquire(intersection-14, ttl=10s) → ok, fence=42
    N2->>HW: setPhase(EW_GREEN)
    Note over N1: N1 resumes, unaware it lost the lease
    N1->>HW: setPhase(NS_YELLOW)
    Note over HW: Commands from two owners interleaved.<br/>Without fencing, hardware obeys both.
```

This is split brain, and the diagram shows why the naive fix — "check whether I still hold the lease before acting" — does not work. `N1` can check, be told yes, then pause for 12 seconds between the check and the command. There is no way to make check-then-act atomic across a network. The only sound answers make the *receiver* reject stale commands.

### Fencing tokens: the only correct defence

A fencing token is a monotonically increasing number issued with each successful ownership acquisition. Every command carries its token. The resource being commanded — the hardware controller, the database, the downstream service — remembers the highest token it has seen and rejects anything lower.

```mermaid
sequenceDiagram
    autonumber
    participant N1 as node-1 (deposed)
    participant N2 as node-2 (owner)
    participant HW as Signal controller<br/>(remembers maxFence)

    N2->>HW: setPhase(EW_GREEN, fence=42)
    HW-->>N2: accepted (maxFence 41 → 42)
    N1->>HW: setPhase(NS_YELLOW, fence=41)
    HW-->>N1: REJECTED — 41 < 42
    Note over N1: N1 learns it was deposed<br/>and stops its phase machine.
```

The token makes the deposed owner's staleness detectable *at the point of effect*, not at the point of decision. This is the same principle as the `version` column in [the previous chapter](../02-optimistic-locking-with-version-columns/README.md) — and in fact, when the effect lands in the database, the version column *is* the fencing token: `UPDATE ... WHERE version = :expected` rejects a deposed owner's write for free. The distinctive difficulty of node-as-authority is that the effects often land somewhere with no version column at all, which means the fencing check must be built into that receiver deliberately.

If a receiver genuinely cannot be made fence-aware — legacy hardware, a third-party API — then split brain cannot be prevented, only made rare. The honest engineering response is to make the lease TTL long relative to the worst plausible pause (so a paused owner dies of its own accord before being replaced), make the owner's own watchdog kill the process on lease loss, and accept that the safety property is probabilistic. That should be documented as a known risk, not glossed over.

### Assigning ownership: three mechanisms

**Consistent hashing.** Ownership is a pure function of the Context id and the current membership list: `owner = ring.lookup(contextId)`. No coordination is required to compute it, and any node can route a request to the right owner. On membership change, only the Contexts whose hash slots moved need to be handed off — with virtual nodes, roughly `1/N` of them.

Consistent hashing's weakness is that membership itself must be agreed. During a partition, two halves may compute different rings and both conclude they own a Context. Consistent hashing distributes ownership; it does not make it exclusive. It must be paired with a lease or a fencing token to be safe.

```mermaid
flowchart LR
    R["Request:<br/>intersection-14 tick"] --> H["hash(intersection-14)<br/>→ ring position"]
    H --> M["Membership view<br/>from coordination service"]
    M --> O{"Am I the owner?"}
    O -->|yes| L["Verify lease held,<br/>then apply Transition"]
    O -->|no| F["Forward to owner node"]
```

**Per-Context leases.** Each node races to acquire a short-TTL lease on a specific Context and renews it while it holds ownership. Ownership is fine-grained, failover is fast (one TTL), and load balances naturally because nodes acquire whatever is free. The cost is one lease per Context — fine for thousands of intersections, unworkable for tens of millions of Trips, which is another reminder that node-as-authority is for coarse-grained, long-lived Contexts.

A lease in PostgreSQL, needing no extra infrastructure:

```sql
-- Acquire or steal an expired lease, and mint a fencing token in one statement.
UPDATE context_ownership
   SET owner_node   = :nodeId,
       lease_expires_at = now() + interval '10 seconds',
       fence_token  = fence_token + 1,
       acquired_at  = now()
 WHERE context_id = :contextId
   AND (owner_node = :nodeId OR lease_expires_at < now())
RETURNING fence_token;
```

Zero rows means another node holds a live lease. One row returns the token this node must carry on every command. Renewal is the same statement with the same node id, which is why the `OR owner_node = :nodeId` clause exists.

**Leader election over a partition.** One node leads a whole shard of Contexts. This is what Kafka consumer-group assignment, ZooKeeper/etcd leader election, and Kubernetes lease-based leader election provide. Coarser than per-Context leases, cheaper to coordinate, but failover moves an entire shard's worth of State at once — a thundering reconstruction.

| Mechanism | Coordination needed | Failover granularity | Failover time | Exclusivity guarantee |
|---|---|---|---|---|
| Consistent hashing alone | Membership agreement | Hash slots | Membership detection | **None** — must be paired |
| Per-Context lease | A CP store or a DB row | One Context | ~1 TTL | Lease + fencing token |
| Shard leader election | Consensus (Raft/ZAB) | Whole shard | Election time | Strong, with fencing (epoch) |
| Partition assignment (Kafka) | Group coordinator | Partition | Rebalance duration | Strong, with generation id |

The generation id in a Kafka rebalance and the epoch in a Raft election are fencing tokens. Every well-designed ownership system has one, whatever it is called.

### Ownership is itself a state machine

Ownership has States, Triggers, Guards, and Actions, so it should be modelled with the same discipline as the domain Context — which is the point at which Part IV stops introducing new machinery and starts reusing the book's own vocabulary reflexively.

```mermaid
stateDiagram-v2
    [*] --> Unowned : nodeStarted
    Unowned --> Acquiring : attemptAcquire [lease free or expired]
    Acquiring --> Owned : acquireSucceeded [fence token received]
    Acquiring --> Unowned : acquireFailed [another node holds live lease]
    Owned --> Owned : renewLease [now < leaseExpiry - safetyMargin]
    Owned --> Draining : releaseRequested [graceful shutdown or rebalance]
    Owned --> Fenced : renewFailed [lease lost or token rejected]
    Draining --> Unowned : checkpointFlushed
    Fenced --> Unowned : localStateDiscarded
    note right of Fenced
        Terminal for this node's ownership
        episode. Entering Fenced MUST stop
        all timers and Actions before any
        other node's commands take effect.
    end note
```

The `Fenced` State is the one most implementations omit, and its absence is what turns a lease expiry into split brain. A node that discovers it lost its lease must not attempt re-acquisition from `Owned`; it must first enter `Fenced`, halt its phase timers, discard in-memory State it can no longer vouch for, and only then attempt a fresh acquisition with a new token. Treating lease loss as a recoverable hiccup — "renew failed, try again, keep the timers running" — is exactly the bug.

### Reconstructing State after handoff

A new owner starts with nothing. It must rebuild enough State to resume, from three possible sources.

The **checkpoint** in the database gives the coarse Status and the last known plan. It is stale by up to the checkpoint interval, which is why the checkpoint should record what the node was *doing* and when, not merely what Status it was in — `NS_GREEN since 14:02:31.4, plan #7` supports resumption; `NS_GREEN` alone does not.

The **[Transition Log](../../part-2-domain-model/09-transition-log-and-history/README.md)** gives the exact ordered history, at the cost of replay time. This is the [event-sourcing](../05-event-sourcing-for-state-history/README.md) route and is the right one when correctness of the reconstructed State matters more than reconstruction speed.

The **physical world** is often the most reliable source and the most frequently forgotten one. A new intersection coordinator should read the signal controller's actual current aspect rather than trusting a checkpoint, because the hardware is the authority on what drivers can see. The same is true of an elevator's real car position and a media session's actual playback offset reported by the client. When a physical or client-side truth exists, reconstruct from it and treat the checkpoint as a hint.

Safe handoff also requires an explicit rule for what happens *during* the gap. Three defensible policies, and the choice must be deliberate:

| Policy | Behaviour during ownerless window | Suitable for |
|---|---|---|
| Fail-safe | Drop to a known-safe State (all-red flash, elevator doors open at nearest floor) | Safety-critical physical systems |
| Freeze | Hold last commanded output, resume when owner returns | Systems where holding is harmless (media paused) |
| Fail-open | Continue autonomously on a local fallback plan | Systems that must keep running without any coordinator (isolated intersection fallback timing) |

A traffic controller's answer is fail-safe by law. A game session's is freeze. Choosing "freeze" for a system that needed "fail-safe" is a design defect, not a configuration choice.

### The routing problem nobody plans for

Node-as-authority means an incoming request for `intersection-14` must reach the node owning `intersection-14`. A stateless load balancer will not do that. The three answers: **client-side routing** (the caller consults the ring; used by Cassandra drivers and Kafka producers), **proxy routing** (a thin stateless tier looks up the owner and forwards; simplest to operate), or **request-to-owner handoff** (any node accepts the request and internally forwards it; adds a hop but requires no external routing knowledge).

Whichever is chosen, the forwarded request must carry the routing decision's basis so the receiver can reject a misroute rather than serve it: if node-2 receives a request routed on membership generation 41 while it believes the generation is 42, it should respond with a redirect, not process it. A misroute served silently is a second owner acting.

## Model / Design

```mermaid
classDiagram
    class OwnershipLease {
        +UUID contextId
        +String ownerNodeId
        +long fenceToken
        +Instant leaseExpiresAt
        +Instant acquiredAt
        +boolean heldBy(String nodeId, Instant now)
    }
    class OwnedContext~S~ {
        +UUID contextId
        +S inMemoryStatus
        +long fenceToken
        +Instant statusEnteredAtMonotonic
        +apply(Trigger) TransitionResult
        +checkpoint() Checkpoint
    }
    class Checkpoint {
        +UUID contextId
        +String status
        +int planId
        +Instant statusEnteredAt
        +long fenceToken
        +Instant checkpointedAt
    }
    class OwnershipCoordinator {
        +Optional~OwnershipLease~ acquire(UUID contextId)
        +boolean renew(OwnershipLease lease)
        +void release(OwnershipLease lease)
        +Set~UUID~ assignedTo(String nodeId)
    }
    class FencedCommandSink {
        +void command(long fenceToken, Command c)
    }
    OwnershipCoordinator ..> OwnershipLease : issues
    OwnedContext --> OwnershipLease : guarded by
    OwnedContext ..> Checkpoint : emits periodically
    OwnedContext ..> FencedCommandSink : fires Actions through
```

Every Action fires through `FencedCommandSink`, which takes the token as its first parameter. Making the token a mandatory argument rather than ambient context is a deliberate API choice: it is impossible to write an Action that forgets to fence, because it will not compile.

### Failover timeline

```mermaid
sequenceDiagram
    autonumber
    participant N1 as node-1
    participant DB as context_ownership
    participant N2 as node-2
    participant HW as Signal controller

    N1->>DB: renew(intersection-14) every 3s, ttl 10s
    Note over N1: t=0 process killed
    Note over HW: t=0..10s fail-safe policy engages<br/>controller flashes all-red on<br/>loss of heartbeat
    N2->>DB: acquire(intersection-14) at t=10.4s → fence=42
    N2->>DB: read checkpoint (NS_GREEN since t=-4s, plan 7)
    N2->>HW: read actual aspect → ALL_RED_FLASH
    Note over N2: Reconstruct from hardware truth,<br/>not from the stale checkpoint
    N2->>HW: setPhase(ALL_RED, fence=42) then resume plan 7
```

The important detail is `t=0..10s`: the fail-safe behaviour is implemented in the *controller*, triggered by absence of heartbeat, not by any software decision. Safety during the ownerless window cannot depend on software that may be the thing that died.

## Code

The coordinator interface, then the DB-backed implementation:

```java
package com.handbook.statemachine.ownership;

public interface OwnershipCoordinator {

    /** Attempts to acquire or renew; returns a lease carrying a fresh fencing token. */
    Optional<OwnershipLease> acquire(UUID contextId, Duration ttl);

    /** Extends an existing lease. Returns false if the lease was lost. */
    boolean renew(OwnershipLease lease, Duration ttl);

    /** Cooperative release — makes failover immediate rather than TTL-bound. */
    void release(OwnershipLease lease);
}
```

```java
@Repository
@RequiredArgsConstructor
class SqlOwnershipCoordinator implements OwnershipCoordinator {

    private final JdbcTemplate jdbc;
    private final String nodeId;

    private static final String ACQUIRE = """
            INSERT INTO context_ownership (context_id, owner_node, fence_token, lease_expires_at, acquired_at)
            VALUES (?, ?, 1, now() + (? || ' milliseconds')::interval, now())
            ON CONFLICT (context_id) DO UPDATE
               SET owner_node       = EXCLUDED.owner_node,
                   fence_token      = context_ownership.fence_token + 1,
                   lease_expires_at = EXCLUDED.lease_expires_at,
                   acquired_at      = now()
             WHERE context_ownership.owner_node = EXCLUDED.owner_node
                OR context_ownership.lease_expires_at < now()
            RETURNING fence_token, lease_expires_at
            """;

    @Override
    public Optional<OwnershipLease> acquire(UUID contextId, Duration ttl) {
        try {
            return jdbc.query(ACQUIRE,
                    ps -> {
                        ps.setObject(1, contextId);
                        ps.setString(2, nodeId);
                        ps.setLong(3, ttl.toMillis());
                    },
                    rs -> rs.next()
                            ? Optional.of(new OwnershipLease(contextId, nodeId,
                                    rs.getLong("fence_token"),
                                    rs.getTimestamp("lease_expires_at").toInstant()))
                            : Optional.empty());
        } catch (DataIntegrityViolationException e) {
            return Optional.empty();   // another node holds a live lease
        }
    }
    // renew() reuses ACQUIRE; the WHERE clause admits the same node.
    // ...
}
```

The owned Context, with the `Fenced` State made explicit. Note the use of `System.nanoTime()` for elapsed-time decisions and the wall clock only for scheduling and logging — the reasoning is in [Clock-Driven Transitions and Drift](../10-clock-driven-transitions-and-drift/README.md):

```java
package com.handbook.statemachine.ownership;

public sealed interface OwnershipState {
    record Unowned() implements OwnershipState {}
    record Acquiring(Instant startedAt) implements OwnershipState {}
    record Owned(OwnershipLease lease, long acquiredNanos) implements OwnershipState {}
    record Draining(OwnershipLease lease) implements OwnershipState {}
    record Fenced(long lastKnownToken, String reason) implements OwnershipState {}
}
```

```java
@Component
@RequiredArgsConstructor
public class IntersectionOwner {

    private static final Duration TTL = Duration.ofSeconds(10);
    private static final Duration RENEW_EVERY = Duration.ofSeconds(3);

    private final OwnershipCoordinator coordinator;
    private final FencedSignalController controller;
    private final CheckpointRepository checkpoints;
    private final Map<UUID, OwnershipState> owned = new ConcurrentHashMap<>();

    @Scheduled(fixedDelay = 3_000)
    void maintainLeases() {
        owned.replaceAll((contextId, state) -> switch (state) {
            case OwnershipState.Owned o -> coordinator.renew(o.lease(), TTL)
                    ? o
                    : fence(contextId, o, "lease renewal failed");
            case OwnershipState.Unowned u -> coordinator.acquire(contextId, TTL)
                    .<OwnershipState>map(l -> adopt(contextId, l))
                    .orElse(u);
            case OwnershipState.Acquiring a -> a;
            case OwnershipState.Draining d -> d;
            case OwnershipState.Fenced f -> new OwnershipState.Unowned();
        });
    }

    /**
     * Entering Fenced must stop every timer and Action BEFORE returning.
     * A node that keeps ticking after losing its lease is the split-brain bug.
     */
    private OwnershipState fence(UUID contextId, OwnershipState.Owned o, String reason) {
        controller.stopPhaseTimer(contextId);     // synchronous, no further commands
        checkpoints.markUncertain(contextId, o.lease().fenceToken());
        return new OwnershipState.Fenced(o.lease().fenceToken(), reason);
    }

    private OwnershipState adopt(UUID contextId, OwnershipLease lease) {
        // Reconstruct from hardware truth first, checkpoint second.
        SignalAspect actual = controller.readAspect(contextId);
        Checkpoint hint = checkpoints.find(contextId).orElse(Checkpoint.empty(contextId));
        controller.resume(contextId, lease.fenceToken(), actual, hint.planId());
        return new OwnershipState.Owned(lease, System.nanoTime());
    }
}
```

The fencing sink, where a stale token is rejected rather than obeyed:

```java
@Component
public class FencedSignalController {

    private final Map<UUID, Long> highestSeenToken = new ConcurrentHashMap<>();
    private final SignalHardware hardware;

    public void setPhase(UUID intersectionId, long fenceToken, SignalPhase phase) {
        long seen = highestSeenToken.merge(intersectionId, fenceToken, Math::max);
        if (fenceToken < seen) {
            throw new FencedOutException(intersectionId, fenceToken, seen);
        }
        hardware.command(intersectionId, phase);
    }
    // ...
}
```

`merge` with `Math::max` performs the compare-and-record atomically, which matters: a check followed by a separate record has the same read-modify-write hole this book's [first chapter](../01-race-conditions-on-concurrent-transitions/README.md) is about, applied to the fencing check itself.

## Database

```sql
CREATE TABLE context_ownership (
    context_id        UUID PRIMARY KEY,
    context_type      VARCHAR(64) NOT NULL,
    owner_node        VARCHAR(128) NOT NULL,
    fence_token       BIGINT      NOT NULL DEFAULT 1,
    lease_expires_at  TIMESTAMPTZ NOT NULL,
    acquired_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ownership_fence_positive CHECK (fence_token > 0)
);

-- Reclaim scan: which Contexts have no live owner?
CREATE INDEX idx_ownership_expiry ON context_ownership (lease_expires_at)
    WHERE lease_expires_at IS NOT NULL;

CREATE TABLE ownership_checkpoint (
    context_id            UUID PRIMARY KEY REFERENCES context_ownership(context_id),
    status                VARCHAR(32) NOT NULL,
    plan_id               INT,
    status_entered_at     TIMESTAMPTZ NOT NULL,
    fence_token           BIGINT      NOT NULL,
    uncertain             BOOLEAN     NOT NULL DEFAULT false,
    state_data            JSONB       NOT NULL DEFAULT '{}'::jsonb,
    checkpointed_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Audit trail of ownership episodes — indispensable when investigating a split brain.
CREATE TABLE ownership_history (
    id            BIGSERIAL PRIMARY KEY,
    context_id    UUID        NOT NULL,
    owner_node    VARCHAR(128) NOT NULL,
    fence_token   BIGINT      NOT NULL,
    acquired_at   TIMESTAMPTZ NOT NULL,
    released_at   TIMESTAMPTZ,
    release_reason VARCHAR(32),      -- GRACEFUL | LEASE_LOST | FENCED_OUT | NODE_GONE
    CONSTRAINT ownership_history_unique UNIQUE (context_id, fence_token)
);
```

The `uncertain` flag on the checkpoint is the persisted trace of the `Fenced` State: it tells the next owner "the previous owner lost its lease with in-flight work, do not trust my `status`, reconstruct from the physical world or the Transition Log."

Two operational queries. Ownerless Contexts that need reclaiming:

```sql
SELECT context_id, context_type, owner_node, lease_expires_at
  FROM context_ownership
 WHERE lease_expires_at < now() - interval '5 seconds'
 ORDER BY lease_expires_at
   FOR UPDATE SKIP LOCKED
 LIMIT 100;
```

And the smoking gun for a suspected split brain — overlapping ownership episodes for one Context:

```sql
SELECT a.context_id, a.owner_node AS node_a, b.owner_node AS node_b,
       a.fence_token AS token_a, b.fence_token AS token_b,
       tstzrange(a.acquired_at, coalesce(a.released_at, 'infinity'))
         * tstzrange(b.acquired_at, coalesce(b.released_at, 'infinity')) AS overlap
  FROM ownership_history a
  JOIN ownership_history b
    ON a.context_id = b.context_id
   AND a.fence_token < b.fence_token
 WHERE tstzrange(a.acquired_at, coalesce(a.released_at, 'infinity'))
    && tstzrange(b.acquired_at, coalesce(b.released_at, 'infinity'));
```

Overlaps will appear even in a healthy system — a deposed node's episode legitimately overlaps its successor's until the deposed node notices. What matters is whether any *commands* landed during the overlap with the lower token, which is what `FencedOutException` counts should tell you. A fencing-rejection metric that is always zero during failovers means the fencing check is not actually wired in.

## Tradeoffs

| Decision | Options | Position |
|---|---|---|
| Authority location | DB row vs owning node | DB row unless Transitions are sub-second or timing-critical; node-as-authority is a last resort with real operational cost |
| Ownership assignment | Consistent hashing / per-Context lease / shard leader | Per-Context lease for hundreds-to-thousands of coarse Contexts; shard leadership above that; hashing only as a routing aid |
| Exclusivity guarantee | Lease alone vs lease + fencing token | Always fencing tokens. A lease without fencing is a probabilistic guarantee described as a strong one |
| Coordination store | Postgres row vs etcd/ZooKeeper vs Redis | Postgres when it is already in the stack and leases are coarse; etcd/ZooKeeper for genuine consensus needs; Redis only with fencing, never Redlock alone |
| Lease TTL | Short (2s) vs long (30s) | Long enough to exceed worst-case GC pause and network blip; short enough that the fail-safe window is tolerable. 10s with 3s renewal is a reasonable default |
| Ownerless-window policy | Fail-safe / freeze / fail-open | Fail-safe for physical safety systems, implemented in the receiver on heartbeat loss, not in the software that may have died |
| Reconstruction source | Checkpoint / Transition Log / physical truth | Physical or client truth first when it exists; Transition Log when exactness matters; checkpoint as a hint only |
| Routing | Client-side / proxy / internal forward | Proxy tier for operational simplicity; always carry the membership generation so misroutes are rejected |

Two positions stated bluntly. **A lease without a fencing token is not mutual exclusion**, and describing it as such in a design review is the most common serious error in this area — Redlock-style designs are the usual vehicle. And **node-as-authority should be justified, not assumed**: a great many systems adopt in-memory ownership for Contexts that transition a few times an hour, paying for routing, leases, failover, checkpointing, and split-brain risk to avoid a 20 ms write.

## Interview Angle

- "Two nodes both think they own the intersection — what happens?" The answer must reach fencing tokens. Candidates who say "we check the lease before acting" have not internalised that check-then-act is not atomic across a network, and a GC pause between them is all it takes.
- Ask why zero owners is preferable to two. A candidate who articulates the liveness-versus-safety asymmetry, and then names a concrete fail-safe behaviour, is thinking like someone who has shipped a control system.
- The strongest signal is spontaneously questioning whether in-memory ownership is needed at all. "How often does this Context transition?" is the right first question, and for most business lifecycles the answer removes the entire chapter's machinery.
- Watch for Redlock cited as a solution to distributed mutual exclusion without mentioning fencing. It is a well-known and well-documented gap, and knowing it distinguishes reading from experience.
- A good follow-up to pose: "the new owner starts with an empty heap — what does it know?" Candidates who reach for the physical/client truth rather than only the checkpoint show they have done a real failover.

## Key Takeaways

- Database-as-authority makes ownership a non-question; node-as-authority is required only when Transitions cannot afford a durable write before their Action, and it should be justified explicitly.
- Zero owners is a liveness failure; two owners is a safety failure. Design biased toward the former, and define the ownerless-window behaviour (fail-safe, freeze, or fail-open) deliberately.
- A lease alone cannot prevent split brain, because check-then-act is not atomic across a network. Fencing tokens are the only sound defence, and they work by making the *receiver* reject stale commands.
- The `version` column is the fencing token when effects land in the database. The hard cases are effects landing on hardware or third-party APIs that must be taught to remember the highest token seen.
- Ownership itself is a state machine, and it must include an explicit `Fenced` State that halts timers and Actions before any re-acquisition attempt.
- Reconstruct a handed-off Context from physical or client truth where it exists, from the Transition Log where exactness matters, and from the checkpoint only as a hint — recording an `uncertain` flag when the previous owner was fenced mid-work.
- Next: [Idempotent Transition Handling](../04-idempotent-transition-handling/README.md) makes a re-delivered Trigger safe regardless of which node processes it.

## Further Reading

- Martin Kleppmann, "How to do distributed locking" (2016) — the definitive treatment of why leases need fencing tokens, written as a critique of Redlock.
- Diego Ongaro and John Ousterhout, "In Search of an Understandable Consensus Algorithm" (Raft) — terms are fencing tokens; §5.4 on election restrictions is the safety argument in miniature.
- David Karger et al., "Consistent Hashing and Random Trees" (1997) — the original ownership-assignment mechanism, and clear about what it does and does not guarantee.
- Kubernetes `coordination.k8s.io/v1` Lease API and the `leaderelection` client — a production reference for lease renewal, and explicit in its documentation that it does not guarantee only one leader without fencing.
