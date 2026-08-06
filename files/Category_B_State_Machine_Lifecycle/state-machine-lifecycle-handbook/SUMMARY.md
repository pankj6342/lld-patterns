# Summary

* [Introduction](README.md)
* [Architecture & Concept Map](ARCHITECTURE.md)
* [Style Guide](BOOK_STYLE_GUIDE.md)

## Part I — Foundations

* [1. Understanding State-Machine Systems](part-1-foundations/01-understanding-state-machine-systems/README.md)
* [2. Universal Lifecycle Pattern](part-1-foundations/02-universal-lifecycle-pattern/README.md)
* [3. Classification Framework](part-1-foundations/03-classification-framework/README.md)
* [4. State Models](part-1-foundations/04-state-models/README.md)
* [5. Transition Models](part-1-foundations/05-transition-models/README.md)
* [6. Guards and Invariants](part-1-foundations/06-guards-and-invariants/README.md)
* [7. Triggers vs Actions vs Side Effects](part-1-foundations/07-triggers-vs-actions-vs-side-effects/README.md)
* [8. Domain Boundaries](part-1-foundations/08-domain-boundaries/README.md)
* [9. Glossary and Decision Framework](part-1-foundations/09-glossary-and-decision-framework/README.md)

## Part II — Core Domain Model

* [1. Entities, Aggregates, Relationships](part-2-domain-model/01-entities-aggregates-relationships/README.md)
* [2. Context](part-2-domain-model/02-context/README.md)
* [3. State](part-2-domain-model/03-state/README.md)
* [4. Transition](part-2-domain-model/04-transition/README.md)
* [5. Guard](part-2-domain-model/05-guard/README.md)
* [6. Trigger and Event](part-2-domain-model/06-trigger-and-event/README.md)
* [7. Action](part-2-domain-model/07-action/README.md)
* [8. Terminal State](part-2-domain-model/08-terminal-state/README.md)
* [9. Transition Log and History](part-2-domain-model/09-transition-log-and-history/README.md)
* [10. Timeout and Timer-Driven Transitions](part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
* [11. Composite and Hierarchical State](part-2-domain-model/11-composite-and-hierarchical-state/README.md)
* [12. State Machines Consolidated](part-2-domain-model/12-state-machines-consolidated/README.md)

## Part III — Architecture

* [1. Layered Architecture for Stateful Systems](part-3-architecture/01-layered-architecture-for-stateful-systems/README.md)
* [2. State Pattern vs Transition Table vs Framework](part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)
* [3. Explicit vs Implicit Modeling](part-3-architecture/03-explicit-vs-implicit-modeling/README.md)
* [4. Event-Driven State Transitions](part-3-architecture/04-event-driven-state-transitions/README.md)
* [5. API Design for Stateful Resources](part-3-architecture/05-api-design-for-stateful-resources/README.md)
* [6. Concurrency Control for Transitions](part-3-architecture/06-concurrency-control-for-transitions/README.md)
* [7. Persistence Strategies](part-3-architecture/07-persistence-strategies/README.md)
* [8. Timers and Scheduled Transitions](part-3-architecture/08-timers-and-scheduled-transitions/README.md)
* [9. Caching State](part-3-architecture/09-caching-state/README.md)
* [10. Scaling Stateful Services](part-3-architecture/10-scaling-stateful-services/README.md)

## Part IV — Distributed Systems

* [1. Race Conditions on Concurrent Transitions](part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md)
* [2. Optimistic Locking with Version Columns](part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
* [3. Distributed State Ownership](part-4-distributed-systems/03-distributed-state-ownership/README.md)
* [4. Idempotent Transition Handling](part-4-distributed-systems/04-idempotent-transition-handling/README.md)
* [5. Event Sourcing for State History](part-4-distributed-systems/05-event-sourcing-for-state-history/README.md)
* [6. Saga as a Distributed State Machine](part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md)
* [7. CAP Theorem and Consistency for Stateful Resources](part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
* [8. Recovery After Crash Mid-Transition](part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
* [9. Out-of-Order and Duplicate Event Handling](part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md)
* [10. Clock-Driven Transitions and Drift](part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)

## Part V — Design Patterns

* [1. State Pattern](part-5-design-patterns/01-state-pattern/README.md)
* [2. Strategy Pattern](part-5-design-patterns/02-strategy-pattern/README.md)
* [3. Template Method Pattern](part-5-design-patterns/03-template-method-pattern/README.md)
* [4. Observer Pattern](part-5-design-patterns/04-observer-pattern/README.md)
* [5. Memento Pattern](part-5-design-patterns/05-memento-pattern/README.md)
* [6. Command Pattern](part-5-design-patterns/06-command-pattern/README.md)
* [7. Factory Pattern](part-5-design-patterns/07-factory-pattern/README.md)
* [8. Chain of Responsibility](part-5-design-patterns/08-chain-of-responsibility/README.md)
* [9. Visitor Pattern](part-5-design-patterns/09-visitor-pattern/README.md)
* [10. Specification Pattern](part-5-design-patterns/10-specification-pattern/README.md)

## Part VI — Case Studies

* [1. Vending Machine](part-6-case-studies/01-vending-machine/README.md)
* [2. Traffic Light Controller](part-6-case-studies/02-traffic-light-controller/README.md)
* [3. ATM System](part-6-case-studies/03-atm-system/README.md)
* [4. Ride and Trip Status Lifecycle](part-6-case-studies/04-ride-and-trip-status-lifecycle/README.md)
* [5. Order Lifecycle (E-Commerce)](part-6-case-studies/05-order-lifecycle-ecommerce/README.md)
* [6. Document and Approval Workflow](part-6-case-studies/06-document-and-approval-workflow/README.md)
* [7. Elevator Control System](part-6-case-studies/07-elevator-control-system/README.md)
* [8. Media Player Session](part-6-case-studies/08-media-player-session/README.md)
* [9. Subscription and Billing Lifecycle](part-6-case-studies/09-subscription-and-billing-lifecycle/README.md)
* [10. Connection and Session State Machine](part-6-case-studies/10-connection-and-session-state-machine/README.md)
* [11. Game Character State Machine](part-6-case-studies/11-game-character-state-machine/README.md)
* [12. Generic State Machine Engine](part-6-case-studies/12-generic-state-machine-engine/README.md)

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
