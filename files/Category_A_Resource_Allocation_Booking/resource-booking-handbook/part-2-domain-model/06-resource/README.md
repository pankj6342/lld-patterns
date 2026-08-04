# Resource

> Entity-level design for the stable, physical/logical thing being booked — the hierarchy, attributes, and lifecycle independent of any reservation.

**Depends on:** [Part I — Resource Models](../../part-1-foundations/04-resource-models/README.md), [Inventory](../05-inventory/README.md)
**Used by:** [Allocation](../04-allocation/README.md), [Availability Entity](../07-availability-entity/README.md)

## Core Idea

Resource is the entity for the physical or logical unit itself — its identity, attributes, and place in a hierarchy — independent of whether it's currently reserved. Its lifecycle (created, active, under maintenance, decommissioned) is entirely separate from a Reservation's lifecycle; a Resource can exist for years across thousands of reservations.

## Responsibilities

Resource owns: identity, descriptive attributes, hierarchy position (parent/child, e.g. screen-within-venue), and its own operational status (active/maintenance/retired). It does not own current booking status — that's derived by querying Allocation for a given time window, never stored directly on Resource, because a Resource's "booked" status is inherently time-dependent (booked Tuesday, free Wednesday) and storing a single boolean would be incoherent for anything but instant-only, non-recurring use.

## Fields

| Field | Type | Notes |
|---|---|---|
| `id` | `ResourceId` | |
| `parentId` | `ResourceId`, nullable | Hierarchy (Part I Ch. 4) |
| `kind` | `IDENTITY_SPECIFIC` \| `FUNGIBLE_CATEGORY` | |
| `label` | `String` | "Seat 4B", "King Room" |
| `attributes` | `Map<String,String>` (JSONB) | Domain-specific: view, floor, GPU type |
| `operationalStatus` | `ACTIVE` \| `MAINTENANCE` \| `RETIRED` | Independent of booking status |

## Relationships

```mermaid
erDiagram
    RESOURCE ||--o{ RESOURCE : "parent/child hierarchy"
    RESOURCE ||--o{ ALLOCATION : "bound by (time-scoped)"
    RESOURCE ||--o{ INVENTORY_BUCKET : "fungible categories tracked via"
```

## Model / Design

```java
public class Resource {
    private final ResourceId id;
    private final ResourceId parentId;
    private final ResourceKind kind;
    private String label;
    private Map<String, String> attributes;
    private OperationalStatus operationalStatus;

    public boolean isBookable() {
        return operationalStatus == OperationalStatus.ACTIVE;
    }

    public void beginMaintenance(String reason) {
        this.operationalStatus = OperationalStatus.MAINTENANCE;
        // domain event: ResourceUnderMaintenance — triggers reallocation
        // workflow for any existing future allocations bound to this unit
    }
}
```

`beginMaintenance` is worth dwelling on: taking a unit offline mid-lifecycle (a hotel room needs repair, a meeting room is decommissioned) is a real operational event that must trigger compensating action for existing future Allocations against that unit — this is precisely why deferred allocation (Part I, Chapter 7) is valuable: reassignment logic already exists for the deferred case and can be reused here.

## Database

```sql
CREATE TABLE resources (
    id                  UUID PRIMARY KEY,
    parent_id           UUID REFERENCES resources(id),
    kind                VARCHAR(32) NOT NULL,
    label               VARCHAR(255) NOT NULL,
    attributes          JSONB NOT NULL DEFAULT '{}',
    operational_status  VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at          TIMESTAMPTZ
);

CREATE INDEX idx_resources_parent ON resources(parent_id);
CREATE INDEX idx_resources_bookable ON resources(operational_status)
    WHERE deleted_at IS NULL AND operational_status = 'ACTIVE';
```

This repeats and refines the schema first sketched in Part I, Chapter 4 — the addition here is `operational_status` with a partial index, since "find all bookable resources in category X" is a hot query path for any allocation attempt.

## Common Mistakes

- **Storing a `is_booked` boolean on Resource** — incoherent once the resource has any time dimension at all (a seat is booked for the 7pm showtime, not permanently).
- **Hard-deleting resources** — breaks historical Allocation/Reservation records that reference them; always soft-delete (`deleted_at`) and exclude from active queries via partial indexes.
- **Flattening hierarchy into one table without `parent_id`** — makes venue-wide operations (e.g., "close screen 3 for maintenance, affecting all its seats") require ad hoc joins instead of a simple hierarchy traversal.

## Tradeoffs

| Decision | Store attributes as JSONB | Store attributes as normalized columns |
|---|---|---|
| Flexibility | High — no migration needed for new attribute types per domain | Low — schema change per new attribute |
| Query performance on attributes | Slower for frequent filtering/joins | Fast, indexable |
| Recommendation | Use for long-tail, rarely-filtered attributes | Promote frequently-filtered attributes (capacity, category) to real columns |

## Interview Angle

- "How do you take a room out of service for maintenance without breaking existing bookings?" tests exactly this chapter — the correct answer separates Resource's operational status from Allocation, and describes a reallocation/notification workflow, not a hard delete or a silent failure.
- Mentioning soft-delete and the reasoning (referential integrity with historical Allocation records) is a good default answer whenever schema design comes up in this domain.

## Key Takeaways

- Resource holds stable identity, attributes, and hierarchy; it never stores a live booking-status flag because bookedness is time-scoped, not a property of the resource itself.
- Operational status (active/maintenance/retired) is independent from and orthogonal to reservation/allocation status.
- Taking a resource offline mid-lifecycle should trigger a reallocation workflow for existing future allocations, reusing deferred-allocation machinery.
- Always soft-delete resources; hard deletes break historical referential integrity.
- Next: [Availability Entity](../07-availability-entity/README.md) shows how Resource + Inventory + Allocation combine into the queryable availability answer.
