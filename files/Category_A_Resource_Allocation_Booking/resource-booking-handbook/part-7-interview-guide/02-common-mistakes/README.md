# Common Mistakes

> Every "Common Mistakes" and "Where NOT to use" section from Parts II-V, compiled into one scannable list.

**Depends on:** Parts II-V in full

## Domain modeling mistakes (Part II)

| Mistake | Why it's wrong | Chapter |
|---|---|---|
| Embedding pricing logic directly in Reservation | Couples pricing changes to reservation-service deploys | [Reservation](../../part-2-domain-model/02-reservation/README.md) |
| Allowing status to move backward (e.g. CONFIRMED → HELD) | Lifecycle is forward-only; violations break audit/state guarantees | [Reservation](../../part-2-domain-model/02-reservation/README.md) |
| Storing the allocated unit directly on Reservation | Forecloses deferred allocation, breaks reassignment | [Reservation](../../part-2-domain-model/02-reservation/README.md), [Allocation](../../part-2-domain-model/04-allocation/README.md) |
| Referencing live pricing table instead of snapshotting price at booking time | Historical reservations silently change price when catalog updates | [Reservation Item](../../part-2-domain-model/03-reservation-item/README.md) |
| Mutating ReservationItem quantity in place | Loses audit trail; prefer remove-and-add | [Reservation Item](../../part-2-domain-model/03-reservation-item/README.md) |
| Relying solely on application-level check-then-act for allocation | Vulnerable to races; no DB backstop | [Allocation](../../part-2-domain-model/04-allocation/README.md) |
| Building a calendar Inventory table for a unit-ledger domain | Redundant, driftable copy of derivable data | [Inventory](../../part-2-domain-model/05-inventory/README.md) |
| Forgetting the release path symmetric to the commit path | Cancelled reservations permanently leak capacity | [Inventory](../../part-2-domain-model/05-inventory/README.md) |
| Storing an `is_booked` boolean on Resource | Incoherent once the resource has any time dimension | [Resource](../../part-2-domain-model/06-resource/README.md) |
| Hard-deleting resources | Breaks historical Allocation/Reservation referential integrity | [Resource](../../part-2-domain-model/06-resource/README.md) |
| Persisting AvailabilityView as if it were authoritative | Reintroduces the dual-write drift problem | [Availability Entity](../../part-2-domain-model/07-availability-entity/README.md) |
| Using cached availability inside the commit-path transaction | Directly reintroduces overselling | [Availability Entity](../../part-2-domain-model/07-availability-entity/README.md) |
| Using the raw Reservation ID as the customer-facing confirmation code | Leaks internal identifiers, can't be rotated independently | [Ticket](../../part-2-domain-model/08-ticket/README.md) |
| Treating Payment as a single mutable boolean instead of a sequence of attempts | Can't represent retries, partial payments, refunds | [Payment](../../part-2-domain-model/11-payment/README.md) |
| Skipping idempotency keys on payment operations | Direct cause of duplicate charges under retry | [Payment](../../part-2-domain-model/11-payment/README.md) |
| Applying a promotion's discount without revalidating eligibility at application time | Staleness/race between display and checkout | [Promotion and Addon](../../part-2-domain-model/10-promotion-and-addon/README.md) |

## Architecture mistakes (Part III)

| Mistake | Why it's wrong | Chapter |
|---|---|---|
| Putting availability checks in the controller/presentation layer | Not reusable by batch jobs or other entry points | [Layered Architecture](../../part-3-architecture/01-layered-architecture/README.md) |
| Calling a payment SDK directly from domain logic | Untestable without a live gateway; can't swap providers | [Hexagonal Architecture and DDD](../../part-3-architecture/02-hexagonal-architecture-and-ddd/README.md) |
| Choosing microservices before drawing bounded contexts | Wrong boundaries are worse than a well-modularized monolith | [Monolith vs Microservices](../../part-3-architecture/03-monolith-vs-microservices/README.md) |
| Two "services" both writing to the same table | Not actually separate services — shared-database anti-pattern | [Monolith vs Microservices](../../part-3-architecture/03-monolith-vs-microservices/README.md) |
| Skipping the Idempotency-Key header on mutating endpoints | Checkout retries double-book/double-charge | [API Design](../../part-3-architecture/06-api-design/README.md) |
| Using offset-based pagination on frequently-mutating reservation lists | Skips or duplicates rows under concurrent writes | [API Design](../../part-3-architecture/06-api-design/README.md) |
| Failing a booking because the confirmation email failed to send | Notifications must never be in the critical path | [Notifications](../../part-3-architecture/08-notifications/README.md) |
| Reflexively applying CQRS/event sourcing without a real read/write asymmetry | Added complexity with no payoff | [Event-Driven Architecture and CQRS](../../part-3-architecture/04-event-driven-architecture-and-cqrs/README.md) |

## Distributed systems mistakes (Part IV)

| Mistake | Why it's wrong | Chapter |
|---|---|---|
| Trusting a Redis distributed lock as the sole double-booking defense | Lock-expiry-vs-process-pause hazard; DB constraints must remain authoritative | [Redis and Kafka](../../part-4-distributed-systems/03-redis-and-kafka-in-booking-systems/README.md) |
| Assuming Kafka gives exactly-once processing | It's at-least-once; idempotent handlers make the net effect exactly-once | [Redis and Kafka](../../part-4-distributed-systems/03-redis-and-kafka-in-booking-systems/README.md) |
| Restarting a saga from scratch after a crash | Risks double-charging/double-allocating; needs durable saga-state resumption | [Saga and Outbox](../../part-4-distributed-systems/05-saga-and-outbox/README.md), [Failure Recovery](../../part-4-distributed-systems/08-failure-recovery-and-idempotency/README.md) |
| Answering "CP or AP" for the whole system instead of per bounded context | Allocation needs CP, search needs AP — one answer is wrong for the other | [CAP Theorem](../../part-4-distributed-systems/06-cap-theorem-and-consistency/README.md) |
| Trusting client-supplied timestamps for anything authoritative | Clock drift and manipulation risk | [Clock Drift and Time](../../part-4-distributed-systems/10-clock-drift-and-time/README.md) |
| Fixed-delay retry with no jitter | Synchronizes retries into new load spikes | [Retries, DLQ, and Backpressure](../../part-4-distributed-systems/09-retries-dlq-and-backpressure/README.md) |
| Silently dropping messages after retries exhaust | No DLQ/alerting means invisible data loss | [Retries, DLQ, and Backpressure](../../part-4-distributed-systems/09-retries-dlq-and-backpressure/README.md) |

## Pattern misapplication mistakes (Part V)

| Mistake | Why it's wrong | Chapter |
|---|---|---|
| Introducing Strategy for a single, stable implementation | Premature abstraction, no near-term second variant | [Strategy Pattern](../../part-5-design-patterns/01-strategy-pattern/README.md) |
| Adopting full State pattern for 2-3 trivial states | Over-engineering relative to actual complexity | [State Pattern](../../part-5-design-patterns/02-state-pattern/README.md) |
| Reaching for Abstract Factory without a genuine "families must vary together" need | Unnecessary ceremony | [Factory Pattern](../../part-5-design-patterns/03-factory-pattern/README.md) |
| Using event-based decoupling for a stable 1:1 relationship | Unneeded indirection; a direct call is simpler | [Observer and Domain Events](../../part-5-design-patterns/04-observer-and-domain-events/README.md) |
| Wrapping every simple method call in a Command object | Ceremony without payoff for non-retried, non-queued operations | [Command Pattern](../../part-5-design-patterns/05-command-pattern/README.md) |
| Hand-rolling a Repository abstraction for simple CRUD with no real domain logic | Framework's generated repository suffices | [Repository Pattern](../../part-5-design-patterns/07-repository-pattern/README.md) |

## Key Takeaways

- Nearly every mistake in this list has one root cause: applying a mechanism (locking, event sourcing, a design pattern) either without understanding the specific hazard it introduces, or without the actual complexity that justifies it.
- The inverse mistake — not applying a needed mechanism (skipping idempotency keys, skipping a Hold stage under high contention) — is equally common and equally worth checking for explicitly.
- Next: [Follow-up Questions](../03-follow-up-questions/README.md) covers the probes interviewers use to test whether a design holds up under pressure.
