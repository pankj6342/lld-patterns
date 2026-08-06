# Generic State-Machine & Lifecycle Systems Handbook

## Why this handbook exists

A vending machine, a traffic light, an ATM, a ride-hailing trip, an e-commerce order, a document approval workflow, an elevator, a media player session, a billing subscription, and a TCP connection look like unrelated products. Engineers usually design each one from scratch, re-deriving the same mistakes: a `status` field checked with a sprawling `if/else` ladder, a transition applied without checking whether it was legal from the current state, a side effect fired twice because a retry replayed the same event, a crash mid-transition that leaves the object stuck between two states forever.

They are not unrelated. Every one of them is a specific configuration of the same underlying chain:

```
State → Transition → Guard → Trigger/Event → Action/Side Effect → Invalid Transition Handling → Persistence & Recovery
```

This handbook teaches that chain once, in depth, and then shows it reconfigured across twelve real systems. Learn the abstraction and every "new" stateful or lifecycle-driven system you're asked to design — in an interview or in production — becomes an exercise in configuration, not invention.

## Who this is for

Senior and staff engineers, architects, and backend/distributed-systems engineers who need to design systems whose core complexity is behavior conditioned on current state, and engineers preparing for LLD/system-design interviews where these systems are a favorite topic (design a vending machine, design a traffic light controller, design an ATM, design an order/trip state machine are asked constantly). Familiarity with basic OOP, REST, SQL, and general distributed systems vocabulary (replication, consistency, optimistic locking) is assumed.

## How to read this

The book is written to be read in order, at least once. Part I builds the vocabulary; every later part uses it without re-explaining it. If you already know the vocabulary and want a specific answer, jump directly — [SUMMARY.md](SUMMARY.md) is the full index, and every chapter lists its **Depends on** prerequisites at the top so you can backfill gaps.

- **First read (learn the model):** Part I → II → III → IV → V in order.
- **Interview prep (apply the model fast):** Part I, skim Part II, then go straight to Part VI (case studies) and Part VII (interview guide).
- **Reference lookup:** use [SUMMARY.md](SUMMARY.md) or the [Appendix](appendix/) glossary/checklists directly.

Chapters are dense by design — see [BOOK_STYLE_GUIDE.md](BOOK_STYLE_GUIDE.md) for the format. They are meant to be read in one sitting each, not skimmed for keywords.

## Repository structure

```
state-machine-lifecycle-handbook/
├── README.md                     ← this file
├── SUMMARY.md                    ← full table of contents
├── ARCHITECTURE.md               ← concept dependency graph for the whole book
├── BOOK_STYLE_GUIDE.md           ← terminology, naming, diagram, and writing conventions
├── part-1-foundations/           ← vocabulary: state, transition, guard, trigger/event, action
├── part-2-domain-model/          ← entities, aggregates, relationships, state machines
├── part-3-architecture/          ← layering, State pattern vs transition table, concurrency, persistence
├── part-4-distributed-systems/   ← race conditions, optimistic locking, event sourcing, sagas, recovery
├── part-5-design-patterns/       ← State, Strategy, Template Method, Observer, Memento, Command...
├── part-6-case-studies/          ← 12 fully worked systems (vending machine, ATM, trip, order, elevator...)
├── part-7-interview-guide/       ← decision tree, common mistakes, follow-ups, checklist
├── diagrams/                     ← shared/reusable diagram sources
├── code/                         ← shared reference implementation (generic state machine engine)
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

Start here: [Part I, Chapter 1 — Understanding State-Machine Systems](part-1-foundations/01-understanding-state-machine-systems/README.md).
