# Generic Resource Booking Systems Handbook

## Why this handbook exists

Movie tickets, hotel rooms, flights, restaurant tables, hospital appointments, parking spots, EC2 capacity reservations, meeting rooms, rental cars, and library books look like unrelated products. Engineers usually design each one from scratch, re-deriving the same mistakes: double bookings under concurrency, availability computed the slow way, pricing logic tangled into reservation logic, cancellations that leak inventory.

They are not unrelated. Every one of them is a specific configuration of the same underlying chain:

```
Resource → Inventory → Availability → Reservation → Allocation → Pricing → Payment → Ticket → Fulfillment
```

This handbook teaches that chain once, in depth, and then shows it reconfigured across fourteen real systems. Learn the abstraction and every "new" booking system you're asked to design — in an interview or in production — becomes an exercise in configuration, not invention.

## Who this is for

Senior and staff engineers, architects, and backend/distributed-systems engineers who need to design booking-shaped systems, and engineers preparing for LLD/system-design interviews where reservation systems are a favorite topic (movie booking, parking lots, hotel systems, ride-hailing, IRCTC-style ticketing are asked constantly). Familiarity with basic OOP, REST, SQL, and general distributed systems vocabulary (replication, consistency) is assumed.

## How to read this

The book is written to be read in order, at least once. Part I builds the vocabulary; every later part uses it without re-explaining it. If you already know the vocabulary and want a specific answer, jump directly — [SUMMARY.md](SUMMARY.md) is the full index, and every chapter lists its **Depends on** prerequisites at the top so you can backfill gaps.

- **First read (learn the model):** Part I → II → III → IV → V in order.
- **Interview prep (apply the model fast):** Part I, skim Part II, then go straight to Part VI (case studies) and Part VII (interview guide).
- **Reference lookup:** use [SUMMARY.md](SUMMARY.md) or the [Appendix](appendix/) glossary/checklists directly.

Chapters are dense by design — see [BOOK_STYLE_GUIDE.md](BOOK_STYLE_GUIDE.md) for the format. They are meant to be read in one sitting each, not skimmed for keywords.

## Repository structure

```
resource-booking-handbook/
├── README.md                     ← this file
├── SUMMARY.md                    ← full table of contents
├── ARCHITECTURE.md               ← concept dependency graph for the whole book
├── BOOK_STYLE_GUIDE.md           ← terminology, naming, diagram, and writing conventions
├── part-1-foundations/           ← vocabulary: resource, inventory, availability, reservation, allocation
├── part-2-domain-model/          ← entities, aggregates, relationships, state machines
├── part-3-architecture/          ← layering, DDD, microservices, event-driven, CQRS, scheduling, APIs
├── part-4-distributed-systems/   ← concurrency, locking, Kafka/Redis, event sourcing, saga, CAP, idempotency
├── part-5-design-patterns/       ← Strategy, State, Factory, Observer, Command, Specification, Repository...
├── part-6-case-studies/          ← 14 fully worked systems (movie, flight, hotel, parking, hospital, cloud VM...)
├── part-7-interview-guide/       ← decision tree, common mistakes, follow-ups, checklist
├── diagrams/                     ← shared/reusable diagram sources
├── code/                         ← shared reference implementation (generic booking engine)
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
| VI | Case Studies | 14 |
| VII | Interview Guide | 6 |

Start here: [Part I, Chapter 1 — Understanding Reservation Systems](part-1-foundations/01-understanding-reservation-systems/README.md).
