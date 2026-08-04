# Inventory Synchronization

> The authoritative Inventory store, the search index, the cache, and often external partner channels all hold a copy of "how much is available." Keeping them aligned without a distributed transaction is this chapter's problem.

**Depends on:** [CAP Theorem and Consistency](../06-cap-theorem-and-consistency/README.md), [Part III — Search](../../part-3-architecture/07-search/README.md), [Part III — Caching](../../part-3-architecture/09-caching/README.md)
**Used by:** [Failure Recovery and Idempotency](../08-failure-recovery-and-idempotency/README.md)

## Core Idea

Every read-optimized copy of availability data (cache, search index, and — in many real systems — external distribution channels like a hotel's presence on multiple booking platforms) is eventually consistent by design (Chapter 6's AP choice for the read side). Synchronization is the ongoing process of propagating writes from the authoritative Inventory store to these copies, detecting drift, and correcting it — a permanent operational concern, not a one-time integration task.

## Concept

### The propagation problem

```mermaid
flowchart LR
    Auth[(Authoritative Inventory - PostgreSQL)] -->|event stream| Cache[Redis Cache]
    Auth -->|event stream| Search[Search Index]
    Auth -->|event stream / batch feed| External[External Channels
e.g. third-party booking platforms]
```

Each downstream copy can fall behind or drift independently: a consumer lag on the event stream, a failed webhook to an external channel, a cache invalidation that silently failed. Multiplied across many downstream systems, "eventually consistent" needs an actual bound and an actual detection/correction mechanism, or "eventually" becomes indefinitely.

### Push vs. pull synchronization

- **Push (event-driven)**: the authoritative store publishes an event on every change; each consumer updates itself. Low latency, but requires every consumer to handle delivery failures, ordering, and idempotency correctly (Chapters 3-4).
- **Pull (polling/batch)**: consumers periodically query the authoritative store for changes since their last sync. Simpler failure model (a missed poll just means slightly more staleness next cycle) but higher latency and periodic load spikes.

Most real systems use push for low-latency internal consumers (cache, search index) and pull/batch for external partners, where webhook reliability can't be assumed and a periodic reconciliation feed is operationally simpler to reason about and debug.

### Overselling from multi-channel inventory — the classic failure

If a hotel's rooms are sold through its own website and three external channel partners, and each channel maintains its own cached copy of remaining rooms, a burst of near-simultaneous bookings across channels can oversell the physical inventory even though each individual channel's cache was "correct" at read time — this is the multi-channel generalization of the double-booking race from Chapter 1, and it's why any multi-channel booking business needs a **single authoritative inventory** that every channel's booking attempt is checked against synchronously (not just asynchronously synced to), even if availability *display* is cached per-channel.

### Reconciliation jobs

Because drift is inevitable (missed events, partial failures, bugs), a periodic reconciliation job — comparing the authoritative store against each downstream copy and correcting discrepancies — is not optional hardening; it's the mechanism that bounds how long "eventually consistent" actually takes in practice, and it's the safety net underneath push-based synchronization.

```sql
-- Reconciliation query: find drift between authoritative inventory and the projected read model
SELECT i.resource_category_id, i.bucket_date, i.committed_count AS authoritative,
       p.committed_count AS projected
FROM inventory_buckets i
JOIN inventory_projection p
  ON i.resource_category_id = p.resource_category_id AND i.bucket_date = p.bucket_date
WHERE i.committed_count != p.committed_count;
```

## Model / Design

```java
public class InventorySyncConsumer {
    public void onInventoryChanged(InventoryChanged event) {
        cache.invalidate(event.categoryId(), event.bucketDate());
        searchIndexer.upsert(event);
        // idempotent: re-processing the same event just re-applies the same state
    }
}

@Scheduled(cron = "0 */15 * * * *")
public class InventoryReconciliationJob {
    public void run() {
        List<DriftRecord> drift = reconciliationRepository.findDrift();
        drift.forEach(d -> {
            searchIndexer.forceRefresh(d.categoryId(), d.bucketDate());
            metrics.recordDrift(d);   // drift volume is itself an important operational signal
        });
    }
}
```

Recording drift volume as a metric (not just silently correcting it) matters operationally: a slow, steady trickle of drift is normal and expected; a sudden spike indicates a real bug (a consumer crashed, an event type stopped being handled) that reconciliation is silently masking rather than surfacing.

## Tradeoffs

| | Push (event-driven) | Pull (batch reconciliation) |
|---|---|---|
| Latency | Low | Higher, bounded by poll interval |
| Failure handling complexity | Higher — needs idempotency, ordering, dead-letter handling | Lower — a missed cycle just retries next time |
| Best fit | Internal consumers (cache, search) | External partners, safety-net reconciliation for any consumer |

## Interview Angle

- "How do you keep the search index in sync with actual inventory?" — the complete answer includes both the push mechanism (event consumer) and the pull safety net (reconciliation job), not just one or the other.
- Multi-channel overselling is a strong, specific scenario to raise proactively for any system with external distribution partners (naturally relevant for hotel/flight case studies in Part VI) — it demonstrates awareness that "eventually consistent, per channel" isn't sufficient on its own without a synchronous authoritative check.

## Key Takeaways

- Every downstream copy of availability data is eventually consistent by design; synchronization is a permanent operational process, not a one-time integration.
- Push (event-driven) synchronization is low-latency but needs idempotency/ordering discipline; pull (batch/reconciliation) is a necessary safety net regardless of how good the push path is.
- Multi-channel inventory (external partners) still requires a single synchronous authoritative check at booking time — caching/display per channel doesn't replace this.
- Track drift volume as a metric; a spike signals a real bug that reconciliation would otherwise silently mask.
- Next: [Failure Recovery and Idempotency](../08-failure-recovery-and-idempotency/README.md) covers the general mechanisms that make retries, replays, and reconciliation safe.
