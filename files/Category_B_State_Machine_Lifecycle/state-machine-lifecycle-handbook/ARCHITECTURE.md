# ARCHITECTURE.md — Concept Dependency Graph

This document is the map of the book. It exists so every chapter is written knowing what the reader already knows and what they don't know yet. No chapter should use a concept before it has been defined. No chapter should re-explain a concept already defined earlier — it should link back instead.

## Why this document exists

Most AI-assisted or multi-author technical books drift: terminology shifts between chapters, concepts get re-introduced with slightly different definitions, and later chapters accidentally assume knowledge that was never taught. This file is the single source of truth for **order** and **dependency**. Every chapter, before being written, is checked against this graph.

## The core dependency chain

The entire book hangs off one causal chain. Everything else — case studies, patterns, distributed systems concerns — is an elaboration of one of these links.

```mermaid
flowchart TD
    A[State] --> B[Transition]
    B --> C[Guard]
    C --> D[Trigger / Event]
    D --> E[Action / Side Effect]
    E --> F[Invalid Transition Handling]
    F --> G[Persistence and Recovery]
```

Read this as a sentence: *an object occupies exactly one State at a time, moves between States via a Transition, which is only permitted if its Guard condition holds, which is evaluated in response to a Trigger or Event, which upon success fires an Action or side effect, and upon failure must be rejected through explicit Invalid Transition Handling rather than silently ignored, and across all of this the current State and its history must be Persisted so the system can Recover correctly after a crash, a restart, or a distributed handoff.*

Every state-machine or lifecycle-driven system in existence — a vending machine, a traffic light, an ATM, a ride-hailing trip, an e-commerce order, a document approval workflow, an elevator, a media player session, a billing subscription, a TCP connection, a game character — is a specific configuration of this chain. The book's central claim is that this chain is invariant; only the configuration of each link changes.

This chain is deliberately **independent** of the two sibling handbooks in this series:

- The Resource Booking handbook's chain (`Resource → Inventory → Availability → Reservation → Allocation → Pricing → Payment → Ticket → Fulfillment`) is about mediating access to scarce capacity over time.
- The Event/Notification handbook's chain (`Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency`) is about propagating a fact from a producer to interested parties who don't know each other.

This handbook is about something structurally different: a *single object's own internal behavior* being entirely conditioned on which discrete state it currently occupies. A Reservation has a lifecycle and an Event has a delivery lifecycle, and both of those lifecycles are, in fact, small state machines — this handbook is the one that teaches state machines as a first-class discipline, and the other two books' lifecycle chapters are downstream consumers of the vocabulary defined here, not the reverse. Where a genuine conceptual sibling exists (idempotency, concurrency control, persistence) this handbook still derives its own version from Guard and Action, because "is this transition safe to retry" and "is this delivery safe to retry" are not the same question even though they rhyme.

## Full book knowledge graph

```mermaid
flowchart TD
    subgraph P1[Part I - Foundations]
        F1[Understanding State-Machine Systems]
        F2[Universal Lifecycle Pattern]
        F3[Classification Framework]
        F4[State Models]
        F5[Transition Models]
        F6[Guards and Invariants]
        F7[Triggers vs Actions vs Side Effects]
        F8[Domain Boundaries]
        F9[Glossary and Decision Framework]
        F1 --> F2 --> F3 --> F4 --> F5 --> F6 --> F7 --> F8 --> F9
    end

    subgraph P2[Part II - Domain Model]
        D1[Entities, Aggregates, Relationships]
        D2[Context]
        D3[State]
        D4[Transition]
        D5[Guard]
        D6[Trigger and Event]
        D7[Action]
        D8[Terminal State]
        D9[Transition Log and History]
        D10[Timeout and Timer-Driven Transitions]
        D11[Composite and Hierarchical State]
        D12[State Machines Consolidated]
        D1 --> D2 --> D3 --> D4
        D4 --> D5
        D4 --> D6
        D4 --> D7
        D3 --> D8
        D4 --> D9
        D6 --> D10
        D3 --> D11
        D11 --> D12
    end

    subgraph P3[Part III - Architecture]
        A1[Layered Architecture for Stateful Systems]
        A2[State Pattern vs Transition Table vs Framework]
        A3[Explicit vs Implicit Modeling]
        A4[Event-Driven State Transitions]
        A5[API Design for Stateful Resources]
        A6[Concurrency Control for Transitions]
        A7[Persistence Strategies]
        A8[Timers and Scheduled Transitions]
        A9[Caching State]
        A10[Scaling Stateful Services]
        A1 --> A2 --> A3 --> A4
        A4 --> A5
        A4 --> A6
        A6 --> A7
        A4 --> A8
        A7 --> A9 --> A10
    end

    subgraph P4[Part IV - Distributed Systems]
        S1[Race Conditions on Concurrent Transitions]
        S2[Optimistic Locking with Version Columns]
        S3[Distributed State Ownership]
        S4[Idempotent Transition Handling]
        S5[Event Sourcing for State History]
        S6[Saga as a Distributed State Machine]
        S7[CAP and Consistency for Stateful Resources]
        S8[Recovery After Crash Mid-Transition]
        S9[Out-of-Order and Duplicate Event Handling]
        S10[Clock-Driven Transitions and Drift]
        S1 --> S2 --> S3
        S3 --> S4 --> S5
        S5 --> S6 --> S7
        S7 --> S8 --> S9 --> S10
    end

    subgraph P5[Part V - Design Patterns]
        PT[State, Strategy, Template Method,
Observer, Memento, Command,
Factory, Chain of Responsibility,
Visitor, Specification]
    end

    subgraph P6[Part VI - Case Studies]
        CS[12 fully worked systems]
    end

    subgraph P7[Part VII - Interview Guide]
        IG[Decision Tree, Mistakes,
Follow-ups, Tradeoffs, Checklist]
    end

    P1 --> P2 --> P3 --> P4
    P2 --> P5
    P3 --> P5
    P4 --> P5
    P5 --> P6
    P4 --> P6
    P6 --> P7
```

## Dependency rules the author must follow

1. A chapter may only use terms defined in Part I onward, in order. If Part III needs a domain term not yet defined, Part II is wrong, not Part III.
2. Part V (patterns) is deliberately placed after distributed systems, not before, because patterns are tools applied to problems the reader must already recognize. Teaching the State pattern before the reader has seen a concurrency or persistence problem produces an abstract, forgettable pattern chapter — the reader needs to have felt the pain of an `if/else` ladder on a status field before the pattern reads as a solution rather than indirection for its own sake.
3. Part VI (case studies) is the payoff. No new domain concept should be introduced for the first time in a case study — case studies **apply** the Part I–V vocabulary to a specific configuration. If a case study needs a concept not yet covered, that concept is missing from Part I–V and must be added there.
4. Part VII assumes the entire book. It is reference material, not new teaching.

## How each Part maps onto the causal chain

| Part | Primarily elaborates |
|---|---|
| I — Foundations | State → Transition → Guard → Trigger/Event (defines the vocabulary) |
| II — Domain Model | Turns the vocabulary into concrete entities and their relationships |
| III — Architecture | How the system is structured to evaluate Guards and fire Actions correctly at scale |
| IV — Distributed Systems | What breaks when a Transition must be correct under concurrency, multiple nodes, and failure |
| V — Design Patterns | Reusable code shapes for representing State, encapsulating Guards, and reacting to Transitions |
| VI — Case Studies | Every link in the chain instantiated for 12 real domains |
| VII — Interview Guide | Compressed decision procedure for reconstructing this whole graph live, under time pressure |

## Cross-reference discipline

Every chapter links backward to the chapters it depends on (using relative Markdown links) and, where useful, forward to where a concept is elaborated further (e.g., "concurrency control for transitions is covered in depth in [Part IV](part-4-distributed-systems/01-race-conditions-on-concurrent-transitions/README.md)"). This is enforced by [BOOK_STYLE_GUIDE.md](BOOK_STYLE_GUIDE.md).
