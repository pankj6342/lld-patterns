# Inventory Models

> Once a Resource is defined, how is its capacity actually tracked over time so an "is it available" question can be answered?

**Depends on:** [Resource Models](../04-resource-models/README.md)
**Used by:** [Availability](../06-availability/README.md), [Part II Chapter 5 (Inventory entity)](../../part-2-domain-model/05-inventory/README.md), [Part IV Chapter 7 (Inventory Synchronization)](../../part-4-distributed-systems/07-inventory-synchronization/README.md)

## Core Idea

Inventory is the trackable representation of how much of a Resource exists and how much is already committed, at a given time or over a given interval. Resource answers "what is it"; Inventory answers "how much of it is there, and how much is left." Three inventory models cover essentially every real system: counter-based, calendar/interval-based, and unit-ledger-based.

## Concept

### Model 1 — Counter-based inventory

A single integer (or a small number of integers) representing total capacity and consumed capacity, with no time dimension beyond "right now." This fits resources consumed instantly and not tied to a specific future interval — think of a walk-in queue capacity, or total concurrent API rate-limit slots.

```
available = total_capacity - committed_count
```

This is the simplest model and the one most often *wrongly* applied to systems that actually need a calendar (see below). If a resource is booked for a specific future date/time range, a bare counter cannot express "available on Tuesday but not Wednesday" — it collapses all time into one number.

### Model 2 — Calendar / interval-based inventory

Capacity tracked per time bucket (day, hour, or arbitrary interval), because the resource's availability genuinely varies over time — hotel rooms, rental cars, meeting rooms, flight seats per route-date. This is the dominant model for duration-based systems (Chapter 3's time-model axis).

```mermaid
flowchart LR
    subgraph Room 214 Calendar
        D1["Jun 1: 0 free (booked)"]
        D2["Jun 2: 0 free (booked)"]
        D3["Jun 3: 1 free"]
        D4["Jun 4: 1 free"]
    end
```

Two common implementations:

- **Per-bucket counters**: a row per (resource, date) with a remaining-capacity integer, decremented on reservation. Efficient to query, but requires care when a reservation spans multiple buckets (a 3-night stay touches 3 rows, and all 3 must update atomically).
- **Interval/range tables**: store reservations as `[start, end)` ranges and compute availability by checking for overlaps at query time using range types (PostgreSQL `tstzrange` with a `GiST` index). More flexible for arbitrary-length bookings, but overlap queries are more expensive than a counter lookup.

### Model 3 — Unit-ledger inventory

For identity-specific resources, inventory isn't a count at all — it's the current state of each individual unit, tracked as a ledger of state transitions (free → held → allocated → free). This is effectively the state machine from Chapter 2 applied per unit. A seat map is a unit ledger: each seat has its own row with its own current status per showtime.

```mermaid
flowchart TD
    U1[Seat 4B: FREE] -->|hold| U2[Seat 4B: HELD]
    U2 -->|allocate| U3[Seat 4B: ALLOCATED]
    U2 -->|hold expires| U1
    U3 -->|cancel| U1
```

### Choosing a model

The choice follows directly from the Chapter 4 granularity axis and Chapter 3 time-model axis:

| Granularity | Time model | Inventory model |
|---|---|---|
| Fungible | Instant | Counter-based |
| Fungible | Duration/recurring | Calendar/interval-based, per category |
| Identity-specific | Instant or duration | Unit-ledger-based |

Real systems often combine models: an airline tracks calendar-based counters per fare class for search/pricing speed, but falls back to a unit ledger (specific seat assignment) at check-in.

### Overselling — intentional inventory inflation

Airlines and hotels deliberately allow committed reservations to exceed physical capacity (overbooking), betting on statistical no-show rates. This means "inventory available" is sometimes not `capacity - committed` but `capacity * overbooking_factor - committed`, with a downstream compensation process (bumping, involuntary rebooking) for the rare case the bet fails. This is a pricing/risk decision layered on top of the inventory model, not a different inventory model.

## Model / Design

```java
public sealed interface InventoryRecord permits CounterInventory, CalendarInventory, UnitLedgerInventory {}

public record CounterInventory(
    ResourceCategoryId categoryId,
    int totalCapacity,
    int committedCount
) implements InventoryRecord {
    public int available() { return totalCapacity - committedCount; }
}

public record CalendarInventory(
    ResourceCategoryId categoryId,
    LocalDate bucketDate,
    int totalCapacity,
    int committedCount
) implements InventoryRecord {
    public int available() { return totalCapacity - committedCount; }
}

public record UnitLedgerInventory(
    ResourceId unitId,
    UnitStatus status  // FREE, HELD, ALLOCATED
) implements InventoryRecord {}
```

## Database

Calendar-based inventory (the most common non-trivial case), using a per-bucket counter table:

```sql
CREATE TABLE inventory_calendar (
    id                UUID PRIMARY KEY,
    resource_category_id UUID NOT NULL REFERENCES resources(id),
    bucket_date       DATE NOT NULL,
    total_capacity    INT NOT NULL,
    committed_count   INT NOT NULL DEFAULT 0,
    version           INT NOT NULL DEFAULT 0,   -- optimistic locking, see Part IV Ch. 2
    UNIQUE (resource_category_id, bucket_date)
);

CREATE INDEX idx_inventory_calendar_lookup
    ON inventory_calendar(resource_category_id, bucket_date);

-- Atomic decrement guarded against overselling
UPDATE inventory_calendar
SET committed_count = committed_count + 1, version = version + 1
WHERE resource_category_id = :categoryId
  AND bucket_date = :date
  AND committed_count < total_capacity;
-- application checks affected row count == 1; 0 rows means sold out
```

The `committed_count < total_capacity` guard in the `WHERE` clause is what makes this update safe under concurrency without a separate read-then-write step — this pattern is expanded fully in [Part IV, Chapter 1-2](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md).

## Tradeoffs

| Model | Strength | Weakness |
|---|---|---|
| Counter-based | Simplest, cheapest to query | No time dimension |
| Calendar (per-bucket) | Fast lookups, easy to reason about | Multi-day spans touch multiple rows; bucket granularity is a modeling compromise |
| Calendar (range/overlap) | Handles arbitrary-length intervals cleanly | Overlap queries are costlier; needs range-type DB support |
| Unit-ledger | Precise, supports identity-specific selection | Doesn't scale to huge fungible pools (thousands of identical VM instances) |

## Interview Angle

- "How would you track available hotel rooms?" is really asking whether you reach for calendar-based inventory instead of a single counter. A single counter cannot answer "available June 1-3" correctly once bookings have different date ranges.
- Follow-up probe: "what happens when a booking spans multiple days?" — the correct answer references atomically updating multiple bucket rows (or using a transaction spanning the range), not sequential unguarded updates.
- Mentioning overbooking as an intentional inventory strategy for airlines/hotels is a strong signal of real-world exposure, not just textbook modeling.

## Key Takeaways

- Inventory tracks *how much* capacity exists and is committed; three shapes cover nearly all systems: counter, calendar/interval, unit-ledger.
- The choice of inventory model is a direct function of the granularity and time-model classification axes from Chapter 3.
- Calendar-based inventory needs atomic, guarded updates per time bucket to avoid overselling under concurrency — the `WHERE committed_count < total_capacity` pattern is the minimal correct version.
- Overbooking is a deliberate pricing/risk layer on top of an inventory model, not a fourth inventory model.
- Next: [Availability](../06-availability/README.md) covers how inventory is turned into the actual answer shown to a searching customer.
