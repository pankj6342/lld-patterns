# Search

> How availability queries with multiple filters (location, date range, price, attributes) get served fast at scale, without hammering the transactional inventory store.

**Depends on:** [Part I — Availability](../../part-1-foundations/06-availability/README.md), [Part II — Availability Entity](../../part-2-domain-model/07-availability-entity/README.md)
**Used by:** [Caching](../09-caching/README.md)

## Core Idea

Search in a booking system means answering "what's available matching these filters" — a multi-dimensional query (location, date range, price band, attributes like room-view or car-transmission-type) that the transactional Inventory store is poorly shaped to answer efficiently at scale. The standard solution is a denormalized search index, populated from domain events, kept eventually consistent with the transactional core.

## Concept

### Why the transactional store is the wrong query target for search

Inventory/Allocation tables (Part II, Chapters 4-5) are normalized and optimized for correct, safe writes — an `EXCLUDE USING gist` constraint and tight row-level locking are exactly what you want for a write, and exactly what you don't want under a high-concurrency, multi-filter read load. Running "find all hotels in Paris, king room, under $200/night, June 1-3, with a pool" directly against the transactional schema means multiple joins across resources, inventory buckets, and pricing on every request — this is precisely the read-write asymmetry from Part I, Chapter 6, now with the added dimension of multi-attribute filtering.

### Search index as a CQRS read model

```mermaid
flowchart LR
    Write[Reservation/Inventory writes] -->|domain events| Index[Search Index
Elasticsearch / OpenSearch]
    Query[Search request: location, dates, price, attributes] --> Index
    Index --> Results[Ranked, filtered results]
```

This is the same pattern as [Chapter 4's CQRS read model](../04-event-driven-architecture-and-cqrs/README.md), specialized for multi-attribute search: a search engine (Elasticsearch/OpenSearch, or a simpler denormalized read-replica table for smaller systems) is populated asynchronously from domain events (`InventoryChanged`, `ResourceAttributesUpdated`) and answers filtered queries without touching the transactional store at all.

### What goes in the index vs. what stays authoritative

The index stores denormalized, search-optimized data: resource attributes, current approximate availability per date bucket, price ranges. It does **not** become the source of truth for whether a specific unit can actually be booked — that authoritative check (Part I, Chapter 6's "pessimistic commit") always happens against the transactional store at Hold-creation time. A search result showing "available" is an invitation to attempt a booking, not a guarantee — the UI and API contracts should reflect this (e.g., via the `409 Conflict` response from [Chapter 6](../06-api-design/README.md) when the authoritative check disagrees).

### Ranking

Beyond filtering, search usually ranks results — by price, by relevance, by a business-defined priority (promoted listings, higher-margin inventory). Ranking logic belongs in the search layer, not the domain model — it's a presentation/business concern layered on top of raw availability data, and it changes far more often (A/B tests, seasonal promotions) than the underlying availability computation itself.

## Model / Design

```java
public interface SearchIndex {
    List<SearchResult> query(SearchQuery query);
}

public record SearchQuery(
    String location,
    TimeWindow window,
    Money maxPrice,
    Map<String, String> attributeFilters,
    int limit,
    String cursor
) {}

// Event handler keeping the index eventually consistent
public class InventoryChangeIndexer {
    private final SearchIndex index;

    public void onInventoryChanged(InventoryChanged event) {
        index.upsert(SearchDocument.from(event));
    }
}
```

## Database / Index

A minimal Elasticsearch-style document shape for one bookable category-date combination:

```json
{
  "categoryId": "cat-king-room-marriott-paris",
  "location": "Paris",
  "date": "2026-06-01",
  "remainingCapacity": 3,
  "basePrice": 180.00,
  "attributes": { "view": "city", "beds": "king", "hasPool": true }
}
```

For smaller systems, a simpler denormalized PostgreSQL read-replica table with GIN indexes on JSONB attribute columns can serve the same purpose without operating a separate search engine — the CQRS principle applies regardless of which storage technology backs the read side.

## Tradeoffs

| Approach | Denormalized PostgreSQL read table | Dedicated search engine (Elasticsearch/OpenSearch) |
|---|---|---|
| Operational cost | Lower — one less system to run | Higher — separate cluster to operate |
| Query flexibility | Good for straightforward filters | Excellent for full-text, faceted, geo, relevance-ranked search |
| When to choose | Simple attribute filtering, moderate scale | Complex multi-facet search, large catalogs, need for relevance ranking |

## Interview Angle

- "How would you make the hotel search page fast?" is testing whether you reach for a denormalized read model rather than proposing complex joins against the transactional schema directly.
- A strong point to make explicitly: search results are advisory, not authoritative — the real availability check happens at Hold-creation time, and the API must communicate this via the conflict-handling design from Chapter 6.

## Key Takeaways

- Search is a specialized CQRS read model: a denormalized index populated asynchronously from domain events, never queried authoritatively for the commit-time check.
- The transactional Inventory/Allocation schema is deliberately unsuited for multi-filter search load — that's a correct tradeoff, not a gap to fix by adding more indexes to the write-side tables.
- Ranking logic belongs in the search layer, changes far more frequently than availability computation itself, and should be kept separate from domain logic.
- Next: [Notifications](../08-notifications/README.md) covers how customers and operational systems get informed about lifecycle events.
