# Glossary

The authoritative, complete glossary for this handbook. This supersedes and extends [Part I, Chapter 9's](../part-1-foundations/09-glossary-and-decision-framework/README.md) glossary with terms introduced across the whole book.

## Core domain terms

| Term | Definition |
|---|---|
| **Resource** | The real-world thing being booked — a seat, room, VM, doctor's time. Stable identity, not time-varying. |
| **Inventory** | The trackable count or calendar representing how much of a Resource exists and is committed, over time. |
| **Availability** | A computed, time-scoped answer: Inventory capacity minus committed claims. Never independently stored as source of truth. |
| **Reservation** | A customer's confirmed intent against a resource category, for a time window. May or may not be bound to a specific unit yet. |
| **Allocation** | The binding of a Reservation to one specific, identifiable resource unit. |
| **Hold** | A time-boxed, provisional Reservation that reduces Availability without being a confirmed booking. |
| **Ticket** | The artifact issued to the customer confirming a completed, paid Reservation. |
| **Invoice** | The financial record of what is owed/paid for a Reservation. |
| **Fulfillment** | The customer's actual consumption of the allocated resource. |
| **Cancellation** | Reversal of a Reservation/Allocation, releasing Inventory back to Availability. |
| **Promotion** | A rule that reduces price when applied to a Reservation/Invoice; never itself represents bookable inventory. |
| **Addon** | A separate purchasable item attached to a Reservation, potentially with its own inventory. |

## Classification framework terms

| Term | Definition |
|---|---|
| **Granularity** | Whether a resource is fungible (any unit satisfies) or identity-specific (customer cares which exact unit). |
| **Time model** | Instant, duration, or recurring — how consumption relates to time. |
| **Contention** | Low, medium, or high — how often multiple parties compete for the same unit simultaneously. |
| **Allocation timing** | Immediate (bound at reservation time) or deferred (bound later, e.g. at fulfillment). |
| **Cancellation cost** | Free, penalized, or irreversible. |

## Architecture terms

| Term | Definition |
|---|---|
| **Bounded context** | A DDD concept: a module/service boundary that owns exclusive write access to its own data. |
| **Aggregate root** | The single entity through which all external access to an aggregate's internals must flow. |
| **Port** | A domain-owned interface (hexagonal architecture) that adapters implement or call. |
| **Adapter** | An infrastructure-owned implementation of a port (REST controller, DB repository, gateway client). |
| **CQRS** | Command Query Responsibility Segregation — separating the write model from the read model. |
| **Read model / projection** | A denormalized, query-optimized view derived from write-side state or events. |

## Distributed systems terms

| Term | Definition |
|---|---|
| **Optimistic locking** | Detecting write conflicts at commit time via a version check, rather than blocking upfront. |
| **Pessimistic locking** | Acquiring an exclusive lock before proceeding, forcing competitors to wait. |
| **Exclusion constraint** | A PostgreSQL constraint (`EXCLUDE USING gist`) preventing overlapping ranges for the same key — the primary double-booking defense for identity-specific resources. |
| **Saga** | A sequence of local transactions across aggregates/services, coordinated with explicit compensating actions on failure. |
| **Outbox pattern** | Writing an event to a DB table in the same transaction as an aggregate update, relayed asynchronously to a message bus. |
| **Idempotency key** | A caller-supplied identifier used to detect and safely handle duplicate requests. |
| **CAP theorem** | Under a network partition, a distributed system must choose between consistency and availability. |
| **PACELC** | An extension of CAP: even without a partition (Else), systems trade Latency for Consistency. |
| **Read-your-own-writes** | A consistency guarantee ensuring a user sees the effect of their own write immediately, even under otherwise eventual consistency. |
| **Circuit breaker** | A mechanism that fails fast against a struggling dependency after a failure-rate threshold, instead of continuing to retry. |
| **Dead letter queue (DLQ)** | The explicit destination for messages that exhaust retry attempts, requiring investigation. |
| **Backpressure** | Deliberately rejecting or shedding load when incoming volume exceeds processing capacity. |

## Design pattern terms

| Term | Definition |
|---|---|
| **Strategy** | An interchangeable algorithm behind a common interface, selected at runtime. |
| **State pattern** | Representing an object's state as an object itself, delegating state-specific behavior to it. |
| **Factory** | Centralizing the decision of which concrete class to instantiate based on runtime input. |
| **Observer / Domain Event** | A subject recording that something happened, without holding direct references to consumers. |
| **Command** | Encapsulating a request as an object, enabling queueing, retry, and composition. |
| **Specification** | A composable predicate object (`isSatisfiedBy`), combinable via and/or/not. |
| **Repository** | A collection-like, domain-owned interface over persistence. |
| **Builder** | Step-by-step assembly of a complex object, validated at a single `build()` checkpoint. |
| **Decorator** | Wrapping an object behind the same interface to add behavior without modifying it. |
| **Template Method** | Fixing an algorithm's sequence in a base class, deferring specific steps to subclasses. |

## Cross-reference

For the full reasoning behind any term, follow the links in [Part I, Chapter 9](../part-1-foundations/09-glossary-and-decision-framework/README.md) or use the term's originating chapter, listed in [SUMMARY.md](../SUMMARY.md).
