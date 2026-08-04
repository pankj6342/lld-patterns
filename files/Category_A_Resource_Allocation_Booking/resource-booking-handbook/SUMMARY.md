# Summary

* [Introduction](README.md)
* [Architecture & Concept Map](ARCHITECTURE.md)
* [Style Guide](BOOK_STYLE_GUIDE.md)

## Part I — Foundations

* [1. Understanding Reservation Systems](part-1-foundations/01-understanding-reservation-systems/README.md)
* [2. Universal Booking Lifecycle](part-1-foundations/02-universal-booking-lifecycle/README.md)
* [3. Classification Framework](part-1-foundations/03-classification-framework/README.md)
* [4. Resource Models](part-1-foundations/04-resource-models/README.md)
* [5. Inventory Models](part-1-foundations/05-inventory-models/README.md)
* [6. Availability](part-1-foundations/06-availability/README.md)
* [7. Reservation vs Allocation](part-1-foundations/07-reservation-vs-allocation/README.md)
* [8. Domain Boundaries](part-1-foundations/08-domain-boundaries/README.md)
* [9. Glossary and Decision Framework](part-1-foundations/09-glossary-and-decision-framework/README.md)

## Part II — Core Domain Model

* [1. Entities, Aggregates, Relationships](part-2-domain-model/01-entities-aggregates-relationships/README.md)
* [2. Reservation](part-2-domain-model/02-reservation/README.md)
* [3. Reservation Item](part-2-domain-model/03-reservation-item/README.md)
* [4. Allocation](part-2-domain-model/04-allocation/README.md)
* [5. Inventory](part-2-domain-model/05-inventory/README.md)
* [6. Resource](part-2-domain-model/06-resource/README.md)
* [7. Availability Entity](part-2-domain-model/07-availability-entity/README.md)
* [8. Ticket](part-2-domain-model/08-ticket/README.md)
* [9. Invoice](part-2-domain-model/09-invoice/README.md)
* [10. Promotion and Addon](part-2-domain-model/10-promotion-and-addon/README.md)
* [11. Payment](part-2-domain-model/11-payment/README.md)
* [12. State Machines](part-2-domain-model/12-state-machines/README.md)

## Part III — Architecture

* [1. Layered Architecture](part-3-architecture/01-layered-architecture/README.md)
* [2. Hexagonal Architecture and DDD](part-3-architecture/02-hexagonal-architecture-and-ddd/README.md)
* [3. Monolith vs Microservices](part-3-architecture/03-monolith-vs-microservices/README.md)
* [4. Event-Driven Architecture and CQRS](part-3-architecture/04-event-driven-architecture-and-cqrs/README.md)
* [5. Scheduling](part-3-architecture/05-scheduling/README.md)
* [6. API Design](part-3-architecture/06-api-design/README.md)
* [7. Search](part-3-architecture/07-search/README.md)
* [8. Notifications](part-3-architecture/08-notifications/README.md)
* [9. Caching](part-3-architecture/09-caching/README.md)
* [10. Background Jobs and Scaling](part-3-architecture/10-background-jobs-and-scaling/README.md)

## Part IV — Distributed Systems

* [1. Concurrency and Double Booking](part-4-distributed-systems/01-concurrency-and-double-booking/README.md)
* [2. Locking Strategies](part-4-distributed-systems/02-locking-strategies/README.md)
* [3. Redis and Kafka in Booking Systems](part-4-distributed-systems/03-redis-and-kafka-in-booking-systems/README.md)
* [4. Event Sourcing](part-4-distributed-systems/04-event-sourcing/README.md)
* [5. Saga and Outbox](part-4-distributed-systems/05-saga-and-outbox/README.md)
* [6. CAP Theorem and Consistency](part-4-distributed-systems/06-cap-theorem-and-consistency/README.md)
* [7. Inventory Synchronization](part-4-distributed-systems/07-inventory-synchronization/README.md)
* [8. Failure Recovery and Idempotency](part-4-distributed-systems/08-failure-recovery-and-idempotency/README.md)
* [9. Retries, DLQ, and Backpressure](part-4-distributed-systems/09-retries-dlq-and-backpressure/README.md)
* [10. Clock Drift and Time](part-4-distributed-systems/10-clock-drift-and-time/README.md)

## Part V — Design Patterns

* [1. Strategy Pattern](part-5-design-patterns/01-strategy-pattern/README.md)
* [2. State Pattern](part-5-design-patterns/02-state-pattern/README.md)
* [3. Factory Pattern](part-5-design-patterns/03-factory-pattern/README.md)
* [4. Observer and Domain Events](part-5-design-patterns/04-observer-and-domain-events/README.md)
* [5. Command Pattern](part-5-design-patterns/05-command-pattern/README.md)
* [6. Specification Pattern](part-5-design-patterns/06-specification-pattern/README.md)
* [7. Repository Pattern](part-5-design-patterns/07-repository-pattern/README.md)
* [8. Builder Pattern](part-5-design-patterns/08-builder-pattern/README.md)
* [9. Decorator Pattern](part-5-design-patterns/09-decorator-pattern/README.md)
* [10. Template Method Pattern](part-5-design-patterns/10-template-method-pattern/README.md)

## Part VI — Case Studies

* [1. Movie Ticket Booking](part-6-case-studies/01-movie-ticket-booking/README.md)
* [2. Flight Booking](part-6-case-studies/02-flight-booking/README.md)
* [3. Hotel Booking](part-6-case-studies/03-hotel-booking/README.md)
* [4. Parking Lot](part-6-case-studies/04-parking-lot/README.md)
* [5. Restaurant Reservations](part-6-case-studies/05-restaurant-reservations/README.md)
* [6. Hospital and Doctor Appointments](part-6-case-studies/06-hospital-and-doctor-appointments/README.md)
* [7. Rental Cars](part-6-case-studies/07-rental-cars/README.md)
* [8. Library Book Lending](part-6-case-studies/08-library-book-lending/README.md)
* [9. Meeting Rooms](part-6-case-studies/09-meeting-rooms/README.md)
* [10. Sports Facilities](part-6-case-studies/10-sports-facilities/README.md)
* [11. Cloud VM Capacity Reservation](part-6-case-studies/11-cloud-vm-capacity-reservation/README.md)
* [12. Warehouse Dock Scheduling](part-6-case-studies/12-warehouse-dock-scheduling/README.md)
* [13. Coworking Space](part-6-case-studies/13-coworking-space/README.md)
* [14. Generic Booking Engine](part-6-case-studies/14-generic-booking-engine/README.md)

## Part VII — Interview Guide

* [1. Decision Tree](part-7-interview-guide/01-decision-tree/README.md)
* [2. Common Mistakes](part-7-interview-guide/02-common-mistakes/README.md)
* [3. Follow-up Questions](part-7-interview-guide/03-follow-up-questions/README.md)
* [4. Optimization and Tradeoffs](part-7-interview-guide/04-optimization-and-tradeoffs/README.md)
* [5. Interview Checklist](part-7-interview-guide/05-interview-checklist/README.md)
* [6. How to Think in the Interview](part-7-interview-guide/06-how-to-think-in-the-interview/README.md)

## Appendix

* [Glossary](appendix/glossary.md)
* [Design Checklist](appendix/design-checklist.md)
* [Database Checklist](appendix/database-checklist.md)
* [API Checklist](appendix/api-checklist.md)
* [Concurrency Checklist](appendix/concurrency-checklist.md)
* [Decision Trees](appendix/decision-trees.md)
