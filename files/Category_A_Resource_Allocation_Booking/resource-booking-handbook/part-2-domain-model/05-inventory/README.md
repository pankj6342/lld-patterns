# Inventory

> The entity-level design of the three inventory models introduced in Part I, now with full field/schema detail.

**Depends on:** [Part I — Inventory Models](../../part-1-foundations/05-inventory-models/README.md), [Allocation](../04-allocation/README.md)
**Used by:** [Resource](../06-resource/README.md), [Availability Entity](../07-availability-entity/README.md), [Part IV — Inventory Synchronization](../../part-4-distributed-systems/07-inventory-synchronization/README.md)

## Core Idea

Inventory is the entity that owns capacity counts. Where Allocation records a single unit's binding, Inventory answers "how much total capacity exists and how much is committed" at the category or calendar-bucket level. This chapter gives the three models from Part I, Chapter 5 concrete entity and schema shape.

## Responsibilities

Inventory owns total capacity and committed-count bookkeeping. It does not own which specific unit is allocated (Allocation's job) and does not own the derived "is it available" answer for a UI (Availability's job, Chapter 7) — Inventory is the raw source data both of those read from.

## Fields (calendar model — the most common non-trivial case)

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | |
| `resourceCategoryId` | `ResourceCategoryId` | |
| `bucketDate` | `LocalDate` | One row per (category, date) |
| `totalCapacity` | `int` | |
| `committedCount` | `int` | |
| `version` | `int` | Optimistic locking |

## Relationships

```mermaid
erDiagram
    RESOURCE_CATEGORY ||--o{ INVENTORY_BUCKET : "tracked per date"
    INVENTORY_BUCKET ||--o{ ALLOCATION : "capacity consumed by"
```

## Model / Design

```java
public class InventoryBucket {
    private final ResourceCategoryId categoryId;
    private final LocalDate bucketDate;
    private int totalCapacity;
    private int committedCount;
    private int version;

    public boolean tryCommit(int quantity) {
        if (committedCount + quantity > totalCapacity) return false;
        committedCount += quantity;
        version++;
        return true;
    }

    public void release(int quantity) {
        committedCount = Math.max(0, committedCount - quantity);
        version++;
    }

    public int available() { return totalCapacity - committedCount; }
}
```

`tryCommit` is written to fail closed (returns `false`, doesn't throw) — the caller (typically the Hold/Reservation creation path) treats a `false` return as "sold out," not as an error condition. This mirrors the DB-level pattern from Chapter 4's `WHERE committed_count < total_capacity` guard: application logic and schema logic both express the same invariant, redundantly, on purpose.

## Database

```sql
CREATE TABLE inventory_buckets (
    id                    UUID PRIMARY KEY,
    resource_category_id  UUID NOT NULL,
    bucket_date           DATE NOT NULL,
    total_capacity        INT NOT NULL,
    committed_count       INT NOT NULL DEFAULT 0 CHECK (committed_count >= 0),
    version               INT NOT NULL DEFAULT 0,
    UNIQUE (resource_category_id, bucket_date),
    CHECK (committed_count <= total_capacity)
);
```

The `CHECK (committed_count <= total_capacity)` constraint is a second, database-enforced backstop against overselling, independent of whatever the application does — consistent with the defense-in-depth philosophy established in Chapter 4.

For unit-ledger inventory (identity-specific resources), there's no separate Inventory table at all — "inventory" is simply the count of `resources` rows in a given status, computed by querying `Allocation`/`Resource` directly. This is worth stating explicitly: not every inventory model needs its own table.

## Common Mistakes

- **Building a calendar Inventory table for a system that's actually unit-ledger** (identity-specific resources) — creates a redundant, driftable copy of information already derivable from Allocation/Resource state.
- **Updating committed_count without the CHECK constraint or equivalent guard** — the single most common source of real production overselling incidents.
- **Forgetting to release committed_count on cancellation** — Inventory must be symmetric: every commit path needs a corresponding release path, or cancelled reservations permanently "leak" capacity that never comes back.

## Tradeoffs

Covered fully in [Part I, Chapter 5](../../part-1-foundations/05-inventory-models/README.md); this chapter only adds implementation detail. The one new tradeoff worth naming here: whether to enforce the capacity invariant at the database level (`CHECK` constraint), application level, or both. The answer is always both — the application check gives a fast, informative failure; the database check is what actually guarantees correctness when application logic has a bug or a race.

## Interview Angle

- If asked to write the SQL for decrementing inventory, include the `CHECK` constraint or an equivalent `WHERE` guard on the `UPDATE` without being asked — it's a strong, concrete signal that separates candidates who've operated real systems from those who've only studied the theory.
- "What happens to inventory on cancellation?" — the correct, complete answer names the release path explicitly, not just the commit path.

## Key Takeaways

- Inventory owns total/committed capacity counts at the category or calendar-bucket level; it does not own which specific unit is allocated or the final availability answer shown to users.
- `tryCommit`/`release` should be symmetric — every commit path needs a matching release path or capacity leaks permanently.
- Enforce the capacity invariant redundantly: application-level guard for fast, clear failures, and a database `CHECK`/constraint as the real guarantee.
- Identity-specific (unit-ledger) systems often don't need a separate Inventory table at all — it's derivable from Resource/Allocation state.
- Next: [Resource](../06-resource/README.md) covers the entity-level design of the physical/logical thing being tracked.
