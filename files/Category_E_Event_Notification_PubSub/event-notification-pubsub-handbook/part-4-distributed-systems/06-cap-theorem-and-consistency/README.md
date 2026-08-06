# CAP Theorem and Consistency

> Under a partition, does the notification system refuse to accept Events or accept them and reconcile later? For almost every notification system the answer is the second one.

**Depends on:** [Saga and Outbox](../05-saga-and-outbox-for-reliable-publishing/README.md), [Delivery Guarantees Deep Dive](../01-delivery-guarantees-deep-dive/README.md), [Ordering Guarantees](../04-ordering-guarantees/README.md), [Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md)
**Used by:** [Failure Recovery and Idempotency](../07-failure-recovery-and-idempotency/README.md), [Backpressure and Load Shedding](../09-backpressure-and-load-shedding/README.md), [Distributed Event Bus](../../part-6-case-studies/07-distributed-event-bus/README.md)

## Core Idea

CAP is a statement about one narrow situation: a network partition between replicas of the same data. The choice is whether a request that cannot reach a quorum fails (CP) or succeeds locally and reconciles later (AP). Event and notification systems are overwhelmingly AP for the ingestion path — refusing to accept an Event because a replica is unreachable throws away a fact that already happened — but they are selectively CP for a small number of internal decisions where a duplicate is more expensive than a delay.

## Concept

### What CAP actually says

Consistency here means *linearizability*: every read sees the most recent write, as if there were one copy. Availability means every request to a non-failed node gets a non-error response. Partition tolerance means the system keeps working when messages between nodes are dropped.

Partitions are not optional — they happen, so P is a given rather than a choice. CAP therefore reduces to: **when partitioned, sacrifice C or A.** During normal operation the theorem says nothing, which is why PACELC is the more useful formulation: *if Partitioned, choose A or C; Else, choose Latency or Consistency.* The "else" branch is where most real systems spend their lives, and it is where the interesting notification-system decisions live: every synchronous consistency check adds latency to every publish, partition or not.

```mermaid
flowchart TD
    P{Network partition?} -->|yes| PC{Sacrifice C or A?}
    PC -->|C| AP["AP: accept the Event locally,<br/>reconcile after healing"]
    PC -->|A| CP["CP: reject the publish<br/>until quorum returns"]
    P -->|no| EL{Latency or Consistency?}
    EL -->|L| L["Local ack, async replication<br/>(acks=1, Redis)"]
    EL -->|C| C["Quorum ack<br/>(acks=all, min.insync=2)"]
```

### Why the ingestion path must be AP

An Event is a record of something that already occurred. "Order was paid" is true regardless of whether the event store's replica in another availability zone is reachable. Rejecting the publish does not undo the payment; it destroys the only record that a Notification is owed. The consequence of a lost Event is a permanently un-notified user with no trace — the H1 hazard from [Chapter 1](../01-delivery-guarantees-deep-dive/README.md), reached by a different route.

So the ingestion path accepts writes under partition. In practice this is exactly what the [transactional outbox](../05-saga-and-outbox-for-reliable-publishing/README.md) implements: the local database accepts the Event even when the broker is unreachable, and the relay reconciles when connectivity returns. The outbox is an AP design decision expressed as a table.

### Where notification systems are legitimately CP

Three decisions genuinely warrant CP treatment, and all three share the property that the cost of a stale read is a *duplicate Notification to a real person*, which is expensive and irreversible:

| Decision | Why CP | Consequence of AP |
|---|---|---|
| Deduplication check | Two partitions both conclude "not seen" and both send | Duplicate SMS, charged twice, user annoyed |
| Per-Recipient rate limit / quota | Both partitions grant the last remaining send | Over-notification; the exact thing [rate limiting](../../part-3-architecture/08-rate-limiting-and-throttling/README.md) exists to prevent |
| Unsubscribe / consent | A stale read sends to someone who opted out | Regulatory violation (CAN-SPAM, TCPA, GDPR) — not merely annoying |

The correct architecture is therefore *mixed*, not uniform: an AP ingestion path with a small CP core. The CP core is small on purpose, because its availability is worse and its latency is higher.

```mermaid
flowchart LR
    subgraph AP["AP — accept and reconcile"]
        I[Event ingestion] --> OB[(Outbox)]
        OB --> BR[(Broker log)]
        BR --> W[Delivery workers]
    end
    subgraph CP["CP — refuse rather than guess"]
        DD[(Dedup store)]
        QU[(Quota / rate limit)]
        CN[(Consent / unsubscribe)]
    end
    W -->|strongly consistent read| DD
    W -->|atomic decrement| QU
    W -->|must-be-current read| CN
```

Consent deserves special emphasis because the failure is asymmetric. If the consent store is unreachable, the safe behavior is to **defer the Notification**, not to send it. Fail-closed for consent, fail-open for almost everything else. A Notification delayed by two minutes is a non-event; a marketing SMS to an unsubscribed number is a legal problem.

### Consistency models, ranked by what a notification system needs

- **Linearizable** — required only for the CP core above. Achieved with a single-leader database and quorum reads, or with a consensus store (etcd, ZooKeeper, DynamoDB with strongly consistent reads).
- **Read-your-writes** — required for the *user-facing* API. A Recipient who toggles "no SMS" and reloads the preferences page must see the toggle off, or they will file a bug. This is far weaker than linearizability and is usually achieved by pinning the session's reads to the leader for a short window.
- **Monotonic reads** — required for in-app notification feeds. A feed that shows 5 unread, then 3 unread, then 5 again looks broken. Achieved by pinning a session to one replica.
- **Eventual** — sufficient for analytics, delivery-metric dashboards, and cross-region Event replication.

Naming *which* of these a given endpoint needs is the actual design work. "Eventually consistent" as a blanket answer for a notification platform is wrong specifically at the preference-toggle endpoint, and that is the one users notice.

### Replication topology and its consistency consequences

For a multi-region notification platform, three topologies with materially different behavior:

| Topology | Consistency | Partition behavior | Fit |
|---|---|---|---|
| Single-region leader, read replicas | Linearizable at leader, eventual at replicas | Writes unavailable if leader's region is down | Default; simplest and adequate for most platforms |
| Leader per region, async cross-region replication | Eventual across regions | Both regions accept Events; duplicates possible for the same Recipient | High availability, requires global dedup and conflict handling |
| Consensus-replicated (Raft) across regions | Linearizable | Minority region rejects writes | Only for the CP core; cross-region consensus adds 50–150 ms per write |

The second row is where duplicate Notifications come from in real multi-region systems: two regions each hold a dedup store, and a Recipient's Event reaches both. The mitigation is to make the *Recipient* region-affine — all Events for a Recipient route to that Recipient's home region — which turns a global consistency problem into a local one. This is the same key-affinity idea as [per-key Ordering](../04-ordering-guarantees/README.md), applied to placement rather than sequencing.

### The convergence question

An AP system must define how divergent replicas converge. For a notification platform the reconciliation rules are pleasantly simple, because most state is either append-only or last-write-wins:

- **Events** — immutable and uniquely identified, so merging two replicas is a set union. No conflict is possible; the eventId is the resolution.
- **Delivery Attempts** — append-only per attempt; union again.
- **Preferences** — last-write-wins by version (see the `applyIfNewer` query in [Chapter 4](../04-ordering-guarantees/README.md)), with the caveat that LWW loses a concurrent update. For consent specifically, prefer *most restrictive wins* over LWW: if one replica says opted-out and another says opted-in, the opted-out value survives. This is a domain rule that overrides the generic mechanism, and it is the right kind of exception to make.
- **Counters** (send quota consumed) — genuinely conflicting; either serialize them in the CP core or model them as a commutative structure (per-region sub-budgets that never need to agree).

Per-region sub-budgets are worth highlighting as a technique: instead of one global "10 SMS per day per Recipient" counter requiring consensus, allocate each region a share. The global limit becomes approximate (a Recipient might receive 12 during a partition), which for a rate limit is an entirely acceptable relaxation. Converting a hard global invariant into a partitioned approximate one is often how a CP requirement is legitimately removed rather than satisfied.

## Model / Design

```mermaid
flowchart TD
    Q1{Does a stale read cause<br/>a duplicate or a wrong-recipient send?} -->|no| AP1[AP: eventual consistency.<br/>Accept, reconcile, dedupe]
    Q1 -->|yes| Q2{Is the harm regulatory<br/>or merely annoying?}
    Q2 -->|regulatory: consent, unsubscribe| FC[CP + fail closed:<br/>defer the Notification if unreachable]
    Q2 -->|annoying: quota, dedup| Q3{Can the invariant be<br/>partitioned into per-region shares?}
    Q3 -->|yes| PART[Partitioned approximate limit.<br/>Stays AP]
    Q3 -->|no| CP1[CP core: linearizable store,<br/>small scope, accept latency]
```

The decision is recorded per data store, not per system, and belongs in the design document as an explicit table:

| Store | Model | Partition behavior |
|---|---|---|
| `outbox` | Local ACID, AP globally | Accept writes; relay when healed |
| Broker log | Quorum-durable (`acks=all`) | Publish blocked if `min.insync.replicas` unmet — deliberately CP at the durability boundary |
| `processed_events` (dedup) | Linearizable within region, region-affine Recipients | Reject ambiguous processing rather than risk duplicate |
| `preferences` | Read-your-writes for the owner's session | Serve stale to others |
| `consent` | Linearizable, fail closed | Defer Notification |
| `delivery_attempts` | Eventual, append-only | Converges by union |
| Metrics/analytics | Eventual | No action |

The broker row is worth dwelling on: `acks=all` with `min.insync.replicas=2` chooses **CP at the publish boundary** — the publish fails when replicas are unavailable. That is why the outbox sits in front of it. The outbox is what makes a CP broker safe to depend on from an AP ingestion path: the Event is already durable locally, so a blocked publish is a delay rather than a loss. This layering — AP acceptance in front of CP durability — is the single most important structural idea in this chapter.

## Code

Fail-closed consent, expressed so the failure mode is impossible to get wrong by accident:

```java
package com.handbook.events.consent;

public sealed interface ConsentDecision {
    record Allowed() implements ConsentDecision {}
    record Denied(String reason) implements ConsentDecision {}
    record Unknown() implements ConsentDecision {}   // store unreachable
}

@Service
public class ConsentGate {

    private final ConsentStore store;   // linearizable reads only

    public ConsentDecision evaluate(RecipientId recipient, Channel channel) {
        try {
            return store.isOptedIn(recipient, channel)
                    ? new ConsentDecision.Allowed()
                    : new ConsentDecision.Denied("opted_out");
        } catch (ConsentStoreUnavailableException e) {
            return new ConsentDecision.Unknown();
        }
    }
}
```

The sealed interface forces the caller to handle `Unknown` explicitly — a boolean-returning API would collapse "unreachable" into `false` or `true`, and whichever default is chosen would eventually be chosen wrongly:

```java
switch (consentGate.evaluate(recipient, channel)) {
    case ConsentDecision.Allowed a -> dispatch(notification);
    case ConsentDecision.Denied d  -> suppress(notification, d.reason());
    case ConsentDecision.Unknown u -> requeueWithBackoff(notification);   // fail closed
}
```

`requeueWithBackoff` rather than `drop` is what makes fail-closed acceptable to the business: the Notification is delayed, not lost, and the [retry machinery](../08-retries-backoff-and-dead-letter-queues/README.md) already exists.

## Database

Partitioned quota — the AP alternative to a consensus-backed counter:

```sql
CREATE TABLE recipient_quota_shard (
    recipient_id UUID        NOT NULL,
    region       VARCHAR(16) NOT NULL,
    window_start DATE        NOT NULL,
    channel      VARCHAR(16) NOT NULL,
    granted      INT         NOT NULL,   -- this region's share of the global limit
    consumed     INT         NOT NULL DEFAULT 0,
    PRIMARY KEY (recipient_id, region, window_start, channel)
);
```

```sql
-- atomic, purely local: no cross-region coordination on the hot path
UPDATE recipient_quota_shard
   SET consumed = consumed + 1
 WHERE recipient_id = :recipientId AND region = :region
   AND window_start = CURRENT_DATE AND channel = :channel
   AND consumed < granted
RETURNING consumed;
```

Zero rows returned means the local share is exhausted. The global limit is then respected only approximately — the sum of shards is the true limit, but a partition may leave one region's share unused while another is exhausted. For notification volume caps that is the correct trade; for a financial limit it would not be.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Ingestion under partition | Reject publish (CP) | Accept locally, relay later (AP) | AP. An Event describes a fact that already happened; refusing it destroys the record. |
| Consent check when store is down | Send anyway | Defer the Notification | Defer. Fail closed for consent, fail open for nearly everything else. |
| Global send quota | Consensus counter | Per-region shares | Per-region shares; approximate limits are acceptable for volume caps. |
| Broker durability | `acks=1` (AP/latency) | `acks=all` (CP/consistency) | `acks=all` behind an outbox — the outbox absorbs the unavailability. |
| Multi-region writes | Leader per region | Region-affine Recipients, single leader per Recipient | Region affinity; it converts a global consistency problem into a local one. |
| Preference reads | Eventual everywhere | Read-your-writes for the owner | Read-your-writes for the owner's session; stale for everyone else is fine. |
| Conflict resolution for consent | Last-write-wins | Most-restrictive-wins | Most restrictive. LWW on consent eventually re-subscribes someone who opted out. |

## Interview Angle

- The wrong move is reciting "pick two." Reframe immediately as PACELC and state that the interesting decision is per-data-store, not per-system.
- The expected shape of a strong answer: AP ingestion, CP for dedup/quota/consent, and an explanation of *why* an Event must be accepted under partition.
- Fail-closed consent versus fail-open delivery is a distinguishing point. Very few candidates volunteer that the correct default differs by data type.
- Expect "how do you enforce a global rate limit across regions?" The senior answer is that you usually don't — you partition the budget and accept an approximate limit.
- Naming the layering — AP acceptance (outbox) in front of CP durability (`acks=all`) — demonstrates that CAP has been connected to concrete configuration rather than left abstract.

## Key Takeaways

- CAP only constrains behavior during a partition; PACELC's latency-versus-consistency branch governs normal operation and matters more day to day.
- The Event ingestion path is AP because an Event records a fact that already happened; the outbox is that decision made concrete.
- A small CP core is still required for Deduplication, quota, and consent — the cases where a stale read produces a duplicate or unlawful Notification.
- Fail closed for consent (defer the Notification), fail open for nearly everything else.
- Many apparent CP requirements dissolve by partitioning the invariant: per-region quota shares give an approximate global limit with no coordination.
- Consent conflicts resolve most-restrictive-wins, not last-write-wins; Events and Delivery Attempts converge trivially because they are immutable and append-only.

## Further Reading

- Daniel Abadi, "Consistency Tradeoffs in Modern Distributed Database System Design" — the PACELC paper.
- Martin Kleppmann, "Please stop calling databases CP or AP" — on why the theorem is narrower than its popular usage.
- Peter Bailis et al., "Highly Available Transactions" — which useful guarantees survive without linearizability.
