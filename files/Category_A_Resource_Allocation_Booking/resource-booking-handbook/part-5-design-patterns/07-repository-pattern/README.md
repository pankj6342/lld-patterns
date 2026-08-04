# Repository Pattern

> Formal treatment of the `ReservationRepository` interface used, unnamed as a pattern, since Part III, Chapter 1.

**Depends on:** [Part III — Layered Architecture](../../part-3-architecture/01-layered-architecture/README.md), [Part III — Hexagonal Architecture and DDD](../../part-3-architecture/02-hexagonal-architecture-and-ddd/README.md)
**Used by:** all case studies

## Core Idea

Repository presents a collection-like interface (`findById`, `save`, `findByCustomerId`) over an aggregate's persistence, hiding the actual storage mechanism (SQL, a specific ORM, a document store) behind a domain-owned interface. This is not a new idea introduced here — it's the formal name for the pattern that made Part III, Chapter 1's domain-must-not-depend-on-persistence rule implementable in the first place.

## Concept

### Why "collection-like," specifically

A repository's interface should read like an in-memory collection, not like a database access layer — `find`, `save`, `remove`, not `executeQuery`, `mapRow`, `getConnection`. This framing matters because it's what lets domain and application code (Part III, Chapter 1) reason about persistence in domain terms ("find the reservation for this customer") rather than storage terms ("run this SQL"), keeping the abstraction genuinely useful rather than a thin, leaky wrapper around SQL strings.

```java
public interface ReservationRepository {
    Optional<Reservation> findById(ReservationId id);
    List<Reservation> findByCustomerId(CustomerId customerId, Pageable page);
    void save(Reservation reservation);
    void delete(ReservationId id);   // logical delete in practice — Part II's soft-delete discipline
}
```

### One repository per aggregate root, not per table

Because [Part II, Chapter 1](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) established that `ReservationItem` is owned by the `Reservation` aggregate, there is no separate `ReservationItemRepository` — items are loaded and saved as part of loading/saving their owning `Reservation`. A repository exists per aggregate root, matching the transactional consistency boundary exactly; this is what prevents callers from loading and saving a `ReservationItem` independently of its parent, which would violate the aggregate's own consistency invariants.

### Query methods vs. specifications

Simple lookups (`findById`, `findByCustomerId`) are fine as named methods. Once query criteria start combining dynamically (Chapter 6's Specification pattern, applied to a query rather than an in-memory filter), a repository method accepting a `Specification<Reservation>` avoids an explosion of narrowly-named query methods (`findByCustomerIdAndStatusAndDateRange`, `findByCustomerIdAndStatus`, ad infinitum):

```java
public interface ReservationRepository {
    List<Reservation> findMatching(Specification<Reservation> spec, Pageable page);
}
```

In practice, ORM-backed implementations (Spring Data JPA Specifications, for instance) translate the specification into an actual SQL `WHERE` clause — the domain-level composability from Chapter 6 and the persistence-level query-building concern meet cleanly at this interface boundary.

### The implementation lives in infrastructure

```java
@Repository
public class JpaReservationRepository implements ReservationRepository {
    private final EntityManager em;

    public Optional<Reservation> findById(ReservationId id) {
        return Optional.ofNullable(em.find(ReservationJpaEntity.class, id.value()))
                        .map(ReservationJpaEntity::toDomain);
    }
    public void save(Reservation reservation) {
        em.merge(ReservationJpaEntity.fromDomain(reservation));
    }
}
```

Note the mapping between a domain `Reservation` and a `ReservationJpaEntity` — keeping these separate (rather than annotating the domain class directly with JPA annotations) is what actually delivers on [Part III, Chapter 1](../../part-3-architecture/01-layered-architecture/README.md)'s promise that domain objects have zero framework dependency. This costs a mapping layer; for simple aggregates, some teams accept coupling the domain class directly to JPA annotations as a pragmatic tradeoff — a real, defensible choice, but one that should be made consciously, not by default.

## Where NOT to use Repository

For a genuinely simple CRUD entity with no aggregate complexity, no domain logic worth protecting from persistence concerns, and no plausible need to swap storage technology, using a framework's built-in repository/DAO directly (e.g., Spring Data JPA's generated repository interface) without an additional domain-level abstraction is a reasonable simplification — introducing a full hand-rolled Repository abstraction purely for ceremony, with a 1:1 pass-through implementation, adds a layer with no real payoff.

## Tradeoffs

| | Direct ORM/DAO usage in domain/application code | Repository abstraction |
|---|---|---|
| Simplicity | Higher for simple CRUD | Extra interface + mapping layer |
| Testability | Requires a real or heavily mocked ORM/DB in tests | Trivial to fake for unit tests |
| Swappable storage | Difficult | Straightforward — only the implementation changes |
| Recommendation | Acceptable for simple, low-risk entities | Default for aggregate roots with real domain logic (Reservation, Allocation, Payment) |

## Interview Angle

- "Where does your data access code live?" — the strong answer names the repository interface as domain-owned, implementation as infrastructure-owned, directly connecting to the hexagonal architecture discussion from Part III, Chapter 2.
- A good, specific detail to raise: repository interfaces exist per aggregate root, not per table — this correctly signals understanding of aggregate boundaries from Part II, not just persistence mechanics.

## Key Takeaways

- Repository presents a collection-like, domain-owned interface over persistence, with the actual storage mechanism implemented in infrastructure — this is what makes the domain-must-not-depend-on-persistence rule enforceable, not just aspirational.
- One repository per aggregate root, matching the transactional consistency boundary — not one per table.
- For dynamically combined query criteria, accepting a Specification object avoids an explosion of narrowly-named query methods.
- Skip a hand-rolled Repository abstraction for simple, low-risk CRUD entities where a framework's generated repository is sufficient.
- Next: [Builder Pattern](../08-builder-pattern/README.md) covers constructing complex objects like a multi-item Reservation cleanly.
