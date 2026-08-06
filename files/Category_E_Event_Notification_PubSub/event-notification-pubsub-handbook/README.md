# Generic Event, Notification & Pub-Sub Systems Handbook

## Why this handbook exists

A logging framework, an in-process pub-sub library, a webhook delivery system, a multi-channel notification service, a back-in-stock waitlist notifier, a Kafka-backed event bus, and a stock-price alerting pipeline look like unrelated products. Engineers usually design each one from scratch, re-deriving the same mistakes: notifications lost when a subscriber is briefly down, duplicate SMS sent on retry, events processed out of order, a slow subscriber stalling every other subscriber on the same topic.

They are not unrelated. Every one of them is a specific configuration of the same underlying chain:

```
Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency
```

This handbook teaches that chain once, in depth, and then shows it reconfigured across twelve real systems. Learn the abstraction and every "new" event-driven or notification system you're asked to design — in an interview or in production — becomes an exercise in configuration, not invention.

## Who this is for

Senior and staff engineers, architects, and backend/distributed-systems engineers who need to design event-driven, messaging, or notification-shaped systems, and engineers preparing for LLD/system-design interviews where these systems are a favorite topic (design a notification service, design a pub-sub system, design a logging framework, design a rate-limited alerting pipeline are asked constantly). Familiarity with basic OOP, REST, SQL, and general distributed systems vocabulary (replication, consistency, message queues) is assumed.

## How to read this

The book is written to be read in order, at least once. Part I builds the vocabulary; every later part uses it without re-explaining it. If you already know the vocabulary and want a specific answer, jump directly — [SUMMARY.md](SUMMARY.md) is the full index, and every chapter lists its **Depends on** prerequisites at the top so you can backfill gaps.

- **First read (learn the model):** Part I → II → III → IV → V in order.
- **Interview prep (apply the model fast):** Part I, skim Part II, then go straight to Part VI (case studies) and Part VII (interview guide).
- **Reference lookup:** use [SUMMARY.md](SUMMARY.md) or the [Appendix](appendix/) glossary/checklists directly.

Chapters are dense by design — see [BOOK_STYLE_GUIDE.md](BOOK_STYLE_GUIDE.md) for the format. They are meant to be read in one sitting each, not skimmed for keywords.

## Repository structure

```
event-notification-pubsub-handbook/
├── README.md                     ← this file
├── SUMMARY.md                    ← full table of contents
├── ARCHITECTURE.md               ← concept dependency graph for the whole book
├── BOOK_STYLE_GUIDE.md           ← terminology, naming, diagram, and writing conventions
├── part-1-foundations/           ← vocabulary: event, topic/channel, subscription, delivery
├── part-2-domain-model/          ← entities, aggregates, relationships, state machines
├── part-3-architecture/          ← layering, broker models, fan-out, event-driven, CQRS, routing, APIs
├── part-4-distributed-systems/   ← delivery guarantees, ordering, Kafka/SQS/Redis, saga/outbox, idempotency, DLQ
├── part-5-design-patterns/       ← Observer, Pub-Sub, Chain of Responsibility, Strategy, Factory, Circuit Breaker...
├── part-6-case-studies/          ← 12 fully worked systems (logging, pub-sub, webhooks, notifications, event bus...)
├── part-7-interview-guide/       ← decision tree, common mistakes, follow-ups, checklist
├── diagrams/                     ← shared/reusable diagram sources
├── code/                         ← shared reference implementation (generic notification engine)
└── appendix/                     ← glossary, design/DB/API/concurrency checklists, decision trees
```

Each chapter lives in its own numbered folder as a single `README.md`, so the repository renders cleanly as a GitBook.

## Roadmap

| Part | Theme | Chapters |
|---|---|---|
| I | Foundations | 9 |
| II | Core Domain Model | 12 |
| III | Architecture | 10 |
| IV | Distributed Systems | 10 |
| V | Design Patterns | 10 |
| VI | Case Studies | 12 |
| VII | Interview Guide | 6 |

Start here: [Part I, Chapter 1 — Understanding Event-Driven and Notification Systems](part-1-foundations/01-understanding-event-driven-and-notification-systems/README.md).
