# Summary

* [Introduction](README.md)
* [Architecture & Concept Map](ARCHITECTURE.md)
* [Style Guide](BOOK_STYLE_GUIDE.md)

## Part I — Foundations

* [1. Understanding Event-Driven and Notification Systems](part-1-foundations/01-understanding-event-driven-and-notification-systems/README.md)
* [2. Universal Event Lifecycle](part-1-foundations/02-universal-event-lifecycle/README.md)
* [3. Classification Framework](part-1-foundations/03-classification-framework/README.md)
* [4. Event Models](part-1-foundations/04-event-models/README.md)
* [5. Channel Models](part-1-foundations/05-channel-models/README.md)
* [6. Delivery Guarantees](part-1-foundations/06-delivery-guarantees/README.md)
* [7. Message vs Event vs Notification](part-1-foundations/07-message-vs-event-vs-notification/README.md)
* [8. Domain Boundaries](part-1-foundations/08-domain-boundaries/README.md)
* [9. Glossary and Decision Framework](part-1-foundations/09-glossary-and-decision-framework/README.md)

## Part II — Core Domain Model

* [1. Entities, Aggregates, Relationships](part-2-domain-model/01-entities-aggregates-relationships/README.md)
* [2. Event](part-2-domain-model/02-event/README.md)
* [3. Topic and Channel](part-2-domain-model/03-topic-and-channel/README.md)
* [4. Subscription](part-2-domain-model/04-subscription/README.md)
* [5. Publisher](part-2-domain-model/05-publisher/README.md)
* [6. Subscriber and Consumer](part-2-domain-model/06-subscriber-and-consumer/README.md)
* [7. Delivery Attempt](part-2-domain-model/07-delivery-attempt/README.md)
* [8. Notification](part-2-domain-model/08-notification/README.md)
* [9. Template](part-2-domain-model/09-template/README.md)
* [10. Preference](part-2-domain-model/10-preference/README.md)
* [11. Dead Letter](part-2-domain-model/11-dead-letter/README.md)
* [12. State Machines](part-2-domain-model/12-state-machines/README.md)

## Part III — Architecture

* [1. Layered Architecture](part-3-architecture/01-layered-architecture/README.md)
* [2. Broker Architectures](part-3-architecture/02-broker-architectures/README.md)
* [3. Push vs Pull Delivery](part-3-architecture/03-push-vs-pull-delivery/README.md)
* [4. Fan-out Strategies](part-3-architecture/04-fan-out-strategies/README.md)
* [5. Event-Driven Architecture and CQRS](part-3-architecture/05-event-driven-architecture-and-cqrs/README.md)
* [6. Multi-Channel Routing](part-3-architecture/06-multi-channel-routing/README.md)
* [7. API Design](part-3-architecture/07-api-design/README.md)
* [8. Rate Limiting and Throttling](part-3-architecture/08-rate-limiting-and-throttling/README.md)
* [9. Caching](part-3-architecture/09-caching/README.md)
* [10. Background Workers and Scaling](part-3-architecture/10-background-workers-and-scaling/README.md)

## Part IV — Distributed Systems

* [1. Delivery Guarantees Deep Dive](part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md)
* [2. At-Least-Once, Exactly-Once, At-Most-Once](part-4-distributed-systems/02-at-least-once-exactly-once-at-most-once/README.md)
* [3. Kafka, SQS, and Redis Pub-Sub Mechanics](part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md)
* [4. Ordering Guarantees](part-4-distributed-systems/04-ordering-guarantees/README.md)
* [5. Saga and Outbox for Reliable Publishing](part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md)
* [6. CAP Theorem and Consistency](part-4-distributed-systems/06-cap-theorem-and-consistency/README.md)
* [7. Failure Recovery and Idempotency](part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)
* [8. Retries, Backoff, and Dead Letter Queues](part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md)
* [9. Backpressure and Load Shedding](part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
* [10. Clock Drift and Event Ordering](part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md)

## Part V — Design Patterns

* [1. Observer Pattern](part-5-design-patterns/01-observer-pattern/README.md)
* [2. Publish-Subscribe Pattern](part-5-design-patterns/02-publish-subscribe-pattern/README.md)
* [3. Chain of Responsibility](part-5-design-patterns/03-chain-of-responsibility/README.md)
* [4. Strategy Pattern](part-5-design-patterns/04-strategy-pattern/README.md)
* [5. Factory Pattern](part-5-design-patterns/05-factory-pattern/README.md)
* [6. Template Method Pattern](part-5-design-patterns/06-template-method-pattern/README.md)
* [7. Decorator Pattern](part-5-design-patterns/07-decorator-pattern/README.md)
* [8. Command Pattern](part-5-design-patterns/08-command-pattern/README.md)
* [9. Mediator and Event Bus](part-5-design-patterns/09-mediator-and-event-bus/README.md)
* [10. Circuit Breaker Pattern](part-5-design-patterns/10-circuit-breaker-pattern/README.md)

## Part VI — Case Studies

* [1. Logging Framework](part-6-case-studies/01-logging-framework/README.md)
* [2. In-Process Pub-Sub Library](part-6-case-studies/02-in-process-pubsub-library/README.md)
* [3. Webhook Delivery System](part-6-case-studies/03-webhook-delivery-system/README.md)
* [4. Multi-Channel Notification Service](part-6-case-studies/04-multi-channel-notification-service/README.md)
* [5. Waitlist and Back-in-Stock Notifier](part-6-case-studies/05-waitlist-and-back-in-stock-notifier/README.md)
* [6. Real-Time Chat Fan-out](part-6-case-studies/06-real-time-chat-fan-out/README.md)
* [7. Distributed Event Bus](part-6-case-studies/07-distributed-event-bus/README.md)
* [8. Social Feed and Activity Notifications](part-6-case-studies/08-social-feed-and-activity-notifications/README.md)
* [9. CI/CD Pipeline Event Notifications](part-6-case-studies/09-cicd-pipeline-event-notifications/README.md)
* [10. IoT Sensor Event Pipeline](part-6-case-studies/10-iot-sensor-event-pipeline/README.md)
* [11. Stock Price Alert System](part-6-case-studies/11-stock-price-alert-system/README.md)
* [12. Generic Notification Engine](part-6-case-studies/12-generic-notification-engine/README.md)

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
