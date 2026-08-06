# CAP Theorem and Consistency for Stateful Resources

> Which reads in a state machine must be linearizable, which may be stale, and what a Context is supposed to do when it cannot reach its own authority.

**Depends on:** [Distributed State Ownership](../03-distributed-state-ownership/README.md), [Event Sourcing for State History](../05-event-sourcing-for-state-history/README.md), [Saga as a Distributed State Machine](../06-saga-as-a-distributed-state-machine/README.md), [Part I — Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md), [Part II — Guard](../../part-2-domain-model/05-guard/README.md), [Part III — Caching State](../../part-3-architecture/09-caching-state/README.md)
**Used by:** [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md), [Out-of-Order and Duplicate Event Handling](../09-out-of-order-and-duplicate-event-handling/README.md), [Part III — Scaling Stateful Services](../../part-3-architecture/10-scaling-stateful-services/README.md)

## Core Idea

A state machine does not need one consistency model; it needs two, cleanly separated. The read-modify-write that evaluates a [Guard](../../part-2-domain-model/05-guard/README.md) and claims the next State must be linearizable, because a Guard evaluated against a stale copy is not a Guard — it is a guess. Every other read of the Context — the customer's status page, the ops dashboard, the analytics warehouse, the search index — can be arbitrarily stale as long as it never goes *backwards*. Getting this split right is worth more than any amount of arguing about the letters in CAP.

## Concept

### What CAP actually constrains, and what it does not

CAP's real statement is narrow: a single replicated register cannot simultaneously guarantee linearizable reads and remain available to clients on both sides of a network partition. That is it. It says nothing about latency, nothing about multi-object transactions, nothing about the eight different things practitioners call "eventual consistency," and it is not a menu from which an architect picks two letters at design review.

Two corrections matter for state machines specifically.

**Partitions are rare; latency is constant.** The useful reformulation is PACELC: *if* Partitioned, choose Availability or Consistency; **E**lse, in normal operation, choose Latency or Consistency. A Context-owning service in one region that serves Guard evaluations for clients in three continents pays the consistency tax on every single Transition, partition or not. That cost is real and continuous, whereas the partition behavior is exercised a few minutes per quarter. Most consistency decisions in practice are latency decisions wearing a CAP costume.

**A state machine is not a register.** A register's write is unconditional: `set(x, 5)` succeeds regardless of the prior value. A Transition is conditional on the prior value — that is the entire content of [Chapter 1](../01-race-conditions-on-concurrent-transitions/README.md). Conditional writes cannot be made available under partition by any conflict-resolution trick that discards one side, because both sides evaluated a Guard against a State that the other side had already invalidated. This is why "just use last-writer-wins" is catastrophic here and merely lossy elsewhere: LWW on a `status` column silently resurrects a cancelled trip.

### The consistency boundary is the Guard

There is a single, precise rule that resolves nearly every consistency question in this book:

> Any data a Guard reads must be read from the authority for that data, inside the same concurrency-controlled scope as the claim that follows it.

Everything else is a projection. Draw the boundary and the architecture falls out:

```mermaid
flowchart TD
    subgraph AUTH["Linearizable zone — the authority"]
        A1["Context row: status + version"]
        A2["Transition Log append"]
        A3["Guard reads over own aggregate"]
        A4["Dedup claim"]
    end
    subgraph EVENTUAL["Eventual zone — projections of Status"]
        E1["Customer-facing status page"]
        E2["Ops dashboard / stuck-Context queries"]
        E3["Search index, warehouse, ML features"]
        E4["Read replicas, caches, mobile local store"]
    end
    AUTH -->|"replication / log tail"| EVENTUAL
    EVENTUAL -.->|"NEVER feeds a Guard"| AUTH
```

The dotted edge is the one that causes production incidents. A Guard that reads the driver's availability from a 200 ms-stale replica will assign two trips to one driver. A Guard that reads the account balance from a cache will authorize an overdraft. The stale value is not "close enough" — the Guard's whole purpose is to be the last word before an irreversible [Action](../../part-2-domain-model/07-action/README.md) fires.

The corollary is liberating: because the linearizable zone is small — one row, one append, sometimes one dedup insert — a single-primary relational database handles it comfortably at very high throughput, and no consensus protocol needs to be written. The scaling story is in the eventual zone, which shards and replicates freely.

### Guards that span aggregates cross the boundary

The rule above says "over own aggregate" for a reason. A Guard that needs data owned by *another* service cannot be linearizable without a distributed transaction, and this book does not recommend one. Three honest options exist, in descending order of preference:

| Approach | Mechanism | Cost |
|---|---|---|
| Move the data into the aggregate | Copy the driver's `available` flag into the assignment aggregate; own it there | Duplication, needs a sync path |
| Turn the remote Guard into a remote claim | Call the driver service to *reserve* the driver, which is that service's own linearizable Transition | Extra round trip; failure needs compensation ([Chapter 6](../06-saga-as-a-distributed-state-machine/README.md)) |
| Accept staleness and detect violations after the fact | Assign optimistically, reconcile double-assignments asynchronously | Requires the violation to be recoverable; unacceptable for money or physical dispensing |

The second option is the general answer and it is why sagas exist: a cross-service Guard becomes a sequence of local Transitions, each linearizable within its own authority. The third is legitimate only when the invariant is soft. Deciding which invariants are hard is a business conversation, not an engineering one; the engineering obligation is to force that conversation instead of picking silently.

### What the Context should do during a partition

When a node cannot reach the authority for a Context, it has exactly three postures, and the right one is domain-specific. This is the most useful form of the CAP question in a design interview: *what does your machine do when it cannot confirm its own State?*

```mermaid
stateDiagram-v2
    [*] --> Reachable : startup [authority responded]

    Reachable --> Refusing : authorityUnreachable [posture = CP]
    Refusing --> Reachable : authorityRestored

    Reachable --> DegradedLocal : authorityUnreachable [posture = AP, bounded risk]
    DegradedLocal --> Reconciling : authorityRestored
    Reconciling --> Reachable : localTransitionsMerged
    Reconciling --> ManualReview : mergeConflictUnresolvable

    Reachable --> Failsafe : authorityUnreachable [posture = safety-critical]
    Failsafe --> Reachable : authorityRestored [operator ack]

    ManualReview --> [*]
```

**Refuse (CP).** The Transition is rejected with a retryable error and the caller sees unavailability. This is correct whenever the Action is irreversible and the invariant is hard: a trip cannot be completed and a fare cannot be captured while the authority is unreachable. Refusal is not failure — it is the system correctly declining to guess. The important design work is making refusal *distinguishable* from an [Invalid Transition](../../part-1-foundations/06-guards-and-invariants/README.md): one is `503`/retry, the other is `409`/never retry, and conflating them makes clients do the wrong thing.

**Degrade locally with bounded risk (AP).** Accept Transitions against the local copy, cap the exposure, reconcile on reconnect. Banks have done this for decades: an offline ATM enters *stand-in* mode with a hard per-card limit — a few hundred units, a small number of withdrawals — because the maximum loss is bounded and known, and refusing all cash during a network blip has its own cost. The design requirements are strict: a bounded loss envelope, a durable local Transition Log to replay upward, and a reconciliation path that can produce a debt when the local decision turns out to have been wrong. A vending machine is the same shape with a smaller envelope: it dispenses from local inventory and syncs sales later, because the physical stock *is* the authority for stock.

**Fail safe (safety-critical).** A traffic intersection that loses its coordinator must not keep running its last known phase plan indefinitely, and must not stop at whatever phase it was in. It drops to flashing red — a State that is degraded, obviously abnormal to humans, and safe under all traffic conditions. Failsafe is neither C nor A; it is a third answer that exists only for machines with physical consequences, and it is the reason [Terminal State](../../part-2-domain-model/08-terminal-state/README.md) is not the only special State worth naming.

| Domain | Posture when authority unreachable | Why |
|---|---|---|
| Trip completion, fare capture | Refuse | Irreversible money movement; hard invariant |
| ATM withdrawal | Degrade with stand-in limits | Bounded loss is cheaper than total outage |
| Vending dispense | Degrade — local stock is authoritative | The physical world already holds the truth |
| Traffic intersection phase | Failsafe (flashing red) | Safety dominates both consistency and availability |
| Document approval workflow | Refuse | Approvals are audited; a guessed approval is a compliance event |
| Media playback session | Degrade freely | Nothing irreversible; worst case is a resume position off by seconds |

### Read-your-own-writes and monotonic reads

The eventual zone has two anomalies that users notice immediately, and both have cheap fixes.

**Read-your-own-writes.** A rider taps *Cancel*, the Transition commits on the primary, the app immediately re-fetches from a replica that is 80 ms behind, and the screen says the trip is still `IN_PROGRESS`. The user taps Cancel again. Now the system has a duplicate Trigger to deal with — a self-inflicted instance of [Chapter 4](../04-idempotent-transition-handling/README.md)'s problem.

The fix is to return the `version` in the Transition response and let the client pass it back as a minimum-freshness requirement. A read that cannot be satisfied at that version from a replica routes to the primary. This is cheap because it applies only to the one client that just wrote, not to global traffic.

**Monotonic reads.** A support agent refreshes and sees `COMPLETED`, refreshes again against a different replica and sees `IN_PROGRESS`. Status appearing to move backwards destroys trust faster than staleness does. Two defences: pin a session to one replica for its duration, and — more robustly — make every projection write monotonic in the source `version`, so a projection can never be overwritten by an older observation.

```mermaid
sequenceDiagram
    autonumber
    participant C as Rider app
    participant P as Primary (authority)
    participant R1 as Replica A (lag 40ms)
    participant R2 as Replica B (lag 900ms)

    C->>P: POST /trips/42/cancel
    P-->>C: 200 {status: CANCELLED, version: 5}
    C->>R2: GET /trips/42  (no freshness hint)
    R2-->>C: {status: IN_PROGRESS, version: 4}
    Note over C,R2: User sees the cancel "failed" and taps again
    C->>P: POST /trips/42/cancel (same idempotency key)
    P-->>C: 200 replayed {status: CANCELLED, version: 5}
    C->>R1: GET /trips/42?minVersion=5
    R1-->>C: 409 stale → router retargets
    C->>P: GET /trips/42?minVersion=5
    P-->>C: {status: CANCELLED, version: 5}
```

Note that idempotency is what makes the second tap harmless. Consistency anomalies and duplicate Triggers are not independent problems: weak read consistency *generates* duplicate Triggers, so a system without dedup cannot afford stale reads on its own status endpoints.

### Why State machines are usually not CRDTs

A recurring proposal is to make the Context conflict-free so both sides of a partition can accept Transitions and merge afterwards. This works only when the State space forms a lattice under a commutative, associative, idempotent join — and almost no business lifecycle does.

It works for monotonic progress with no branches: a document that only ever moves `DRAFT → SUBMITTED → APPROVED` can merge by taking the maximum rank, because rank only increases and there is no way back. It breaks the moment two Terminal States compete: `COMPLETED` and `CANCELLED` have no meaningful join. Choosing either one is a business decision, and encoding "cancel wins" as a lattice join means every future reader must know that rule, forever, including the ledger.

The practical takeaway is not "never merge" but "merge only where the State space is provably monotonic, and route everything else through a single authority." A merge rule that requires a human to explain which Terminal State won is a merge rule that should have been a refusal.

## Model / Design

The design artifact worth producing for any stateful service is a two-column consistency contract, written before the first replica is added:

```mermaid
flowchart LR
    subgraph W["Write path — strong"]
        W1["Trigger arrives"] --> W2["Read Context FROM PRIMARY"]
        W2 --> W3["Evaluate Guard over own aggregate"]
        W3 --> W4["UPDATE ... WHERE version = ? AND status = ?"]
        W4 --> W5["Append Transition Log + outbox"]
    end
    subgraph R["Read path — eventual, monotonic"]
        R1["GET /contexts/{id}"] --> R2{"minVersion hint?"}
        R2 -->|yes, replica behind| R3["route to primary"]
        R2 -->|no| R4["serve from replica"]
        R5["Log tail"] --> R6["projection UPDATE ... WHERE source_version < :v"]
    end
    W5 -->|"replication"| R4
    W5 -->|"log tail"| R5
```

Every row of the service's read surface is then classified explicitly: `GET /trips/{id}/status` is eventual-monotonic; `GET /trips/{id}?forGuard=true` does not exist, because Guards do not read over HTTP.

## Code

Freshness-aware routing, expressed as an explicit requirement rather than a hidden datasource default:

```java
package com.handbook.statemachine.consistency;

/** How fresh a read must be. Every read API takes one of these — no defaults. */
public sealed interface ReadConsistency {
    record Eventual() implements ReadConsistency {}
    record AtLeastVersion(long version) implements ReadConsistency {}
    record Linearizable() implements ReadConsistency {}
}

@Service
@RequiredArgsConstructor
public class TripStatusReader {

    private final TripRepository primary;
    private final TripReplicaRepository replica;

    public TripView read(UUID tripId, ReadConsistency consistency) {
        return switch (consistency) {
            // Projections, dashboards, list views: replica is fine.
            case ReadConsistency.Eventual ignored ->
                    replica.findView(tripId).orElseGet(() -> primaryView(tripId));

            // Read-your-own-writes: try the replica, fall back when it is behind.
            case ReadConsistency.AtLeastVersion(long required) ->
                    replica.findView(tripId)
                            .filter(v -> v.version() >= required)
                            .orElseGet(() -> primaryView(tripId));

            // Guard evaluation and money-adjacent reads: authority only.
            case ReadConsistency.Linearizable ignored -> primaryView(tripId);
        };
    }

    private TripView primaryView(UUID tripId) {
        return primary.findView(tripId)
                .orElseThrow(() -> new ContextNotFoundException(tripId));
    }
}
```

The switch is exhaustive over a sealed interface, so adding a fourth consistency level forces every call site to be revisited — which is exactly the review that should happen.

The refusal posture, distinguishing unavailability from illegality so clients retry the right things:

```java
@Service
@RequiredArgsConstructor
public class PartitionAwareTransitionService {

    private final TripTransitionService delegate;

    public TransitionResult apply(UUID tripId, Trigger trigger) {
        try {
            return delegate.apply(tripId, trigger);
        } catch (CannotGetJdbcConnectionException | QueryTimeoutException e) {
            // Authority unreachable. The Guard was never evaluated, so nothing is known.
            throw new AuthorityUnavailableException(tripId, trigger.type(), e);   // → 503, Retry-After
        }
        // InvalidTransitionException / GuardFailedException propagate → 409, never retry.
    }
}
```

Monotonic projection writes, the one-line defence against Status appearing to move backwards:

```java
@Modifying
@Query(value = """
       INSERT INTO trip_status_projection (trip_id, status, source_version, updated_at)
       VALUES (:tripId, :status, :version, now())
       ON CONFLICT (trip_id) DO UPDATE
          SET status = excluded.status,
              source_version = excluded.source_version,
              updated_at = excluded.updated_at
        WHERE trip_status_projection.source_version < excluded.source_version
       """, nativeQuery = true)
int upsertMonotonic(@Param("tripId") UUID tripId,
                    @Param("status") String status,
                    @Param("version") long version);
```

A returned row count of zero means an older observation was correctly discarded. That is a metric, not an error — and a sustained nonzero rate is the signal that the projection feed is delivering out of order, which [Chapter 9](../09-out-of-order-and-duplicate-event-handling/README.md) takes up directly.

## Database

PostgreSQL's knobs map onto the two zones cleanly.

```sql
-- Projection table for the eventual zone. source_version is what makes it monotonic.
CREATE TABLE trip_status_projection (
    trip_id        UUID PRIMARY KEY,
    status         VARCHAR(32) NOT NULL,
    source_version BIGINT      NOT NULL,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT projection_version_non_negative CHECK (source_version >= 0)
);

CREATE INDEX idx_projection_status ON trip_status_projection (status, updated_at DESC);
```

Durability for the authority. The default `synchronous_commit = on` flushes WAL locally but does not wait for a standby; a primary failure can therefore lose recently committed Transitions even though clients were told they succeeded. For a Context whose Actions move money, that is not acceptable:

```sql
-- Per-transaction, so only the linearizable zone pays the latency.
SET LOCAL synchronous_commit = 'remote_apply';
UPDATE trips SET status = 'COMPLETED', version = version + 1
 WHERE id = $1 AND status = 'IN_PROGRESS' AND version = $2;
```

`remote_apply` means the commit is not acknowledged until a synchronous standby has *applied* it, so a read-your-own-writes read against that standby cannot go backwards, and failover cannot lose the Transition. It costs a round trip. Applying it per-transaction rather than cluster-wide is the point: a projection refresh does not need it.

Measuring lag, so the freshness router has real data rather than a guessed constant:

```sql
-- On the replica: how far behind is apply?
SELECT now() - pg_last_xact_replay_timestamp() AS apply_lag;

-- On the primary: per-standby byte lag, for alerting.
SELECT application_name,
       pg_wal_lsn_diff(sent_lsn, replay_lsn) AS replay_lag_bytes
  FROM pg_stat_replication;
```

Route reads to a replica only while `apply_lag` is under the service's stated budget, and fail the whole replica out of rotation past it. A replica that is 40 seconds behind is not a slightly stale replica; it is a different database.

## Tradeoffs

| Decision | Choose this | When | Cost of getting it wrong |
|---|---|---|---|
| Guard reads from replica | Never | — | Double-assignment, overdraft, double-dispense |
| Guard reads from primary | Always | — | Primary becomes the throughput ceiling; usually fine |
| `synchronous_commit=on` | Non-financial Contexts | Losing seconds of Transitions on failover is survivable | Silent loss of acknowledged Transitions |
| `synchronous_commit=remote_apply` | Money, physical dispensing, audited approvals | Correctness dominates | ~1 extra RTT per Transition; standby outage stalls writes |
| CP posture on partition | Irreversible Actions | Refusal is cheaper than a wrong decision | Availability complaints, which are the correct complaint |
| AP posture with limits | Bounded, reconcilable loss | Offline operation has real business value | Requires local log + reconciliation + loss budget |
| Failsafe posture | Physical safety machines | A wrong phase can hurt someone | Nothing else is defensible |
| LWW merge of `status` | Never | — | Resurrected Terminal States, corrupt ledgers |
| Monotonic-rank merge | Provably monotonic State spaces only | No competing Terminal States exist | Invisible, undocumented business rules |
| Session-pinned reads | UIs that poll a Status | Cheap monotonicity | Uneven replica load |

## Interview Angle

- The strong signal is scoping consistency rather than declaring it. "The whole service is strongly consistent" and "we use eventual consistency" are both weak answers. "The Guard-and-claim path is linearizable against the primary; the status endpoint is eventual with a version hint for read-your-own-writes" is the answer.
- Expect "what happens during a network partition?" The trap is answering with a letter. Answer with a behavior: refuse, degrade with a bounded envelope, or fail safe — and justify it from the reversibility of the Action.
- Expect "can you serve the status page from a replica?" Yes, and volunteer the two anomalies (read-your-own-writes, monotonic reads) plus their fixes before being asked. Mentioning that stale reads cause duplicate Triggers connects two chapters and reads as experience.
- A common wrong answer is proposing quorum reads or Raft for the Context. The Guard-and-claim working set is one row; a single-primary database already gives linearizability for it. Reaching for consensus signals unfamiliarity with how small the strong-consistency requirement actually is.
- If asked about multi-region active-active for the same Context, the correct answer is that a Context has one authoritative home region ([Chapter 3](../03-distributed-state-ownership/README.md)) and other regions read projections. Active-active writes to one lifecycle require merging competing Terminal States, which is a business decision no framework can make.

## Key Takeaways

- Split the service into a small linearizable zone (Context row, Guard reads, claim, Transition Log append, dedup) and a large eventual zone (everything that merely displays or analyzes Status). The boundary is the Guard.
- A Guard reading a stale replica is not a Guard. If a Guard needs another service's data, either move that data into the aggregate or convert the check into a remote claim — never read it eventually.
- CAP's practical form is PACELC: partitions are rare, latency is permanent. Most consistency decisions are really latency decisions.
- Partition posture is domain-derived: refuse when Actions are irreversible, degrade within a bounded loss envelope when offline value is real, fail safe when physics is involved. Distinguish `503` unavailability from `409` illegality in the API.
- Weak read consistency manufactures duplicate Triggers. Return `version` from Transitions, accept it as a freshness hint, and make projection writes monotonic in `source_version`.
- State machines are rarely CRDTs, because competing Terminal States have no natural join. Merge only provably monotonic State spaces.
- Next: [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md) takes the linearizable zone as given and asks what happens when the process dies halfway through it.

## Further Reading

- Martin Kleppmann, *Designing Data-Intensive Applications*, Chapters 5 and 9 — replication anomalies and the precise definition of linearizability; the "CAP is widely misunderstood" argument in Chapter 9 is the one this chapter follows.
- Daniel Abadi, "Consistency Tradeoffs in Modern Distributed Database System Design" (2012) — the PACELC formulation.
- Peter Bailis et al., "Highly Available Transactions: Virtues and Limitations" (VLDB 2014) — which invariants genuinely require coordination and which do not.
- Pat Helland, "Life Beyond Distributed Transactions" (2007) — the origin of treating each aggregate as its own consistency authority and everything between them as messaging.
