# Design Checklist

A consolidated checklist for designing any booking-shaped system. See also [Part VII, Chapter 5](../part-7-interview-guide/05-interview-checklist/README.md) for the interview-specific version this generalizes.

## Classification

- [ ] Resource granularity determined: fungible or identity-specific
- [ ] Time model determined: instant, duration, or recurring
- [ ] Contention level estimated: low, medium, or high
- [ ] Allocation timing decided: immediate or deferred, with justification
- [ ] Cancellation cost model decided: free, penalized, or irreversible

## Domain model

- [ ] Resource, Inventory, Availability, Reservation, and Allocation modeled as distinct entities/concepts — not conflated
- [ ] Aggregate boundaries drawn: what changes atomically together vs. what's referenced by ID
- [ ] State machine defined per entity, with guarded (or State-pattern) transitions
- [ ] Event coupling table defined: which event triggers which cross-entity reaction, and confirmed idempotent
- [ ] Pricing/promotion logic kept out of the Reservation aggregate itself

## Architecture

- [ ] Domain layer has zero framework/persistence dependency (hexagonal ports/adapters, or at minimum layered discipline)
- [ ] Bounded contexts identified before any monolith-vs-microservices decision
- [ ] If services are split, confirmed no shared-database anti-pattern between them
- [ ] Search/read path and write/commit path deliberately given different consistency treatment
- [ ] Background jobs identified for every time-triggered lifecycle transition (hold expiry, reminders, reconciliation)

## Distributed systems

- [ ] Double-booking race condition explicitly named, with an atomic fix (guarded UPDATE or DB constraint)
- [ ] Locking strategy chosen with a stated criterion (contention level), not a default
- [ ] Every retryable operation has an idempotency mechanism
- [ ] Multi-step workflows across aggregates have an explicit saga/compensation design
- [ ] Consistency model stated per component, not for the system as a whole

## API

- [ ] Idempotency-Key required on all mutating endpoints
- [ ] Status codes distinguish conflict (409), business rule violation (422), and malformed request (400)
- [ ] Pagination is cursor-based for frequently-mutating lists

## Operational

- [ ] Metrics/alerting exist for drift, DLQ volume, and background job failures
- [ ] Explicit scope boundary stated: what this design does not yet handle

Full reasoning for every item above lives in [Part I](../part-1-foundations/01-understanding-reservation-systems/README.md) through [Part IV](../part-4-distributed-systems/01-concurrency-and-double-booking/README.md).
