# Resource Models

> What exactly is "the thing being booked," and why does modeling it correctly matter more than modeling the reservation itself?

**Depends on:** [Classification Framework](../03-classification-framework/README.md)
**Used by:** [Inventory Models](../05-inventory-models/README.md), [Part II Chapter 6 (Resource entity)](../../part-2-domain-model/06-resource/README.md)

## Core Idea

A Resource is the real-world entity capacity is scarce over — a seat, a room, a compute instance, a doctor's time. Modeling it wrong (too specific, too generic, or conflating it with Inventory) cascades into every later chapter: availability queries, allocation logic, and pricing all key off how Resource is defined. Get this right first.

## Concept

### Resource vs Inventory vs Reservation — the distinction that matters most

This is the single most common source of confusion in booking-system design, so it's worth being precise before anything else:

- **Resource** is the *type/identity* of the thing: "Seat 4B in Theater 3," "a mid-size sedan," "a standard hospital exam room."
- **Inventory** is the *trackable count or calendar* of that resource's availability over time (covered in Chapter 5).
- **Reservation** is a customer's claim against that inventory (covered in Chapter 7).

A Resource can exist without ever being reserved. Inventory is what turns a Resource into something that can be queried for availability. Conflating Resource and Inventory is why many schemas end up with availability logic scattered across multiple tables instead of centralized — see [Part II, Chapter 6](../../part-2-domain-model/06-resource/README.md) for the entity-level fix.

### Two resource models

```mermaid
flowchart TD
    subgraph Identity-Specific
        R1[Seat 4B] 
        R2[Room 214]
        R3[Car plate XYZ-123]
    end
    subgraph Fungible / Pooled
        R4[Any standard room]
        R5[Any mid-size sedan]
        R6[Any t3.medium instance]
    end
```

**Identity-specific resources** have a permanent, addressable identity the customer or system cares about individually. Seat maps, specific hotel rooms with different views, specific rental cars by plate. Each unit typically has its own row/entity with distinguishing attributes.

**Fungible (pooled) resources** are interchangeable within a category — the customer wants "a king room" or "a t3.medium instance," not a specific numbered unit. The system tracks a *count* per category rather than individual identities, and the specific unit (if one even needs to be assigned) is picked by the system, often late — at check-in or at scheduling time.

The classification axis from Chapter 3 (granularity) is a direct restatement of this: **is the Resource itself identity-specific, or is only the category identity-specific while units within it are fungible?**

### Composite and hierarchical resources

Real systems often nest resources: a hotel has floors, which have rooms, which have beds (some booking models, like hostels, book at bed granularity). A theater has screens, which have showtimes, which have seats. Flights have aircraft, which have cabins, which have seats. Modeling this as a hierarchy — rather than flattening everything to one table — matters because availability and pricing rules frequently apply at different levels of the hierarchy (a whole-aircraft delay affects all seats; a single seat's recline-defect doesn't).

```mermaid
classDiagram
    class Venue {
        +id
        +name
    }
    class Screen {
        +id
        +venueId
        +capacity
    }
    class Showtime {
        +id
        +screenId
        +startsAt
    }
    class Seat {
        +id
        +screenId
        +row
        +number
    }
    Venue "1" --> "*" Screen
    Screen "1" --> "*" Showtime
    Screen "1" --> "*" Seat
```

Note that `Seat` belongs to the `Screen` (physical), not to the `Showtime` (temporal) — the seat exists whether or not a showtime is scheduled. What varies per showtime is *availability of that seat*, which is an Inventory/Availability concern (Chapters 5-6), not a Resource concern. This separation — physical resource is stable, availability is time-varying — is the most important modeling discipline in this chapter.

## Model / Design

```java
public sealed interface Resource permits IdentitySpecificResource, FungibleResourceCategory {}

public record IdentitySpecificResource(
    ResourceId id,
    String label,          // "Seat 4B", "Room 214"
    Map<String, String> attributes  // view, floor, accessibility, etc.
) implements Resource {}

public record FungibleResourceCategory(
    ResourceCategoryId id,
    String categoryName,   // "King Room", "t3.medium"
    Map<String, String> attributes
) implements Resource {}
```

Using a `sealed interface` makes the granularity axis explicit and exhaustive in code — every consumer (pricing, allocation, search) is forced to handle both cases rather than assuming one.

## Database

```sql
CREATE TABLE resources (
    id              UUID PRIMARY KEY,
    parent_id       UUID REFERENCES resources(id),  -- hierarchy: screen -> seat, venue -> screen
    kind            VARCHAR(32) NOT NULL,             -- 'IDENTITY_SPECIFIC' | 'FUNGIBLE_CATEGORY'
    label           VARCHAR(255) NOT NULL,
    attributes      JSONB NOT NULL DEFAULT '{}',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at      TIMESTAMPTZ                        -- soft delete: resources are referenced by history, never hard-deleted
);

CREATE INDEX idx_resources_parent ON resources(parent_id);
CREATE INDEX idx_resources_kind ON resources(kind) WHERE deleted_at IS NULL;
```

`attributes` is JSONB deliberately — resource attributes (view, floor, legroom, GPU type) vary wildly per domain and forcing them into fixed columns produces either a huge sparse table or constant migrations. Structured, frequently-queried attributes (e.g., capacity for pricing joins) should still be promoted to real columns; JSONB is for the long tail.

## Tradeoffs

| Decision | Identity-specific model | Fungible model |
|---|---|---|
| Storage | One row per physical unit | One row per category + count in Inventory |
| Search/UI | Needs a selection UI (seat map, room picker) | Needs only category + date search |
| Allocation | Customer or system picks exact unit at reservation time | System can defer unit assignment until fulfillment |
| Scales to large N units | Row count grows with physical unit count | Row count stays small; count grows in Inventory table instead |

## Interview Angle

- A frequent trap: modeling every resource as identity-specific "to be safe." This bloats schemas and forces premature unit-assignment for systems (like generic parking, cloud VMs) where the customer never cares which exact unit they got. Ask "does the customer or system need to know which specific unit," before defaulting to identity-specific.
- Expect the interviewer to test the hierarchy: "what if a room has multiple bed configurations" or "what if a seat can be part of two different showtimes." The correct response is to separate the stable Resource (the seat) from the time-varying Availability (per showtime), not to duplicate the seat per showtime.
- Strong signal: explicitly naming "Resource is not Inventory" unprompted.

## Key Takeaways

- Resource is the stable, real-world thing; Inventory is its trackable count/calendar over time; Reservation is a claim against it. Keep these three concepts in separate entities.
- The granularity axis (identity-specific vs fungible) determines whether unit assignment happens at reservation time (customer picks) or is deferred to the system (assigned automatically, possibly late).
- Model resource hierarchies (venue → screen → seat) explicitly; don't flatten physical structure into the availability layer.
- Use structured columns for frequently-queried resource attributes, JSONB for the long tail of domain-specific attributes.
- Next: [Inventory Models](../05-inventory-models/README.md) covers how Resource capacity is tracked and counted over time.
