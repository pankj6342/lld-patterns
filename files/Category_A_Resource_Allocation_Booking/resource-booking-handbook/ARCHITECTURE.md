# ARCHITECTURE.md — Concept Dependency Graph

This document is the map of the book. It exists so every chapter is written knowing what the reader already knows and what they don't know yet. No chapter should use a concept before it has been defined. No chapter should re-explain a concept already defined earlier — it should link back instead.

## Why this document exists

Most AI-assisted or multi-author technical books drift: terminology shifts between chapters, concepts get re-introduced with slightly different definitions, and later chapters accidentally assume knowledge that was never taught. This file is the single source of truth for **order** and **dependency**. Every chapter, before being written, is checked against this graph.

## The core dependency chain

The entire book hangs off one causal chain. Everything else — case studies, patterns, distributed systems concerns — is an elaboration of one of these links.

```mermaid
flowchart TD
    A[Resource] --> B[Inventory]
    B --> C[Availability]
    C --> D[Reservation]
    D --> E[Allocation]
    E --> F[Pricing]
    F --> G[Payment]
    G --> H[Ticket / Confirmation]
    H --> I[Fulfillment]
    I --> J[Cancellation / Refund / Reallocation]
```

Read this as a sentence: *a Resource is tracked as Inventory, whose free capacity is exposed as Availability, against which a Reservation is made, which at some point causes an Allocation of a specific unit, priced by a Pricing model, paid for via Payment, confirmed by a Ticket, consumed during Fulfillment, and optionally undone via Cancellation.*

Every booking system in existence — a movie seat, a hotel room, a Kubernetes pod, an EC2 reservation, a hospital appointment slot — is a specific configuration of this chain. The book's central claim is that this chain is invariant; only the configuration of each link changes.

## Full book knowledge graph

```mermaid
flowchart TD
    subgraph P1[Part I - Foundations]
        F1[Understanding Reservation Systems]
        F2[Universal Booking Lifecycle]
        F3[Classification Framework]
        F4[Resource Models]
        F5[Inventory Models]
        F6[Availability]
        F7[Reservation vs Allocation]
        F8[Domain Boundaries]
        F9[Glossary and Decision Framework]
        F1 --> F2 --> F3 --> F4 --> F5 --> F6 --> F7 --> F8 --> F9
    end

    subgraph P2[Part II - Domain Model]
        D1[Entities, Aggregates, Relationships]
        D2[Reservation]
        D3[ReservationItem]
        D4[Allocation]
        D5[Inventory Entity]
        D6[Resource Entity]
        D7[Availability Entity]
        D8[Ticket]
        D9[Invoice]
        D10[Promotion and Addon]
        D11[Payment]
        D12[State Machines]
        D1 --> D2 --> D3 --> D4
        D4 --> D5
        D4 --> D6
        D4 --> D7
        D2 --> D8 --> D9
        D9 --> D10
        D9 --> D11
        D2 --> D12
    end

    subgraph P3[Part III - Architecture]
        A1[Layered Architecture]
        A2[Hexagonal and DDD]
        A3[Monolith vs Microservices]
        A4[Event Driven and CQRS]
        A5[Scheduling]
        A6[API Design]
        A7[Search]
        A8[Notifications]
        A9[Caching]
        A10[Background Jobs and Scaling]
        A1 --> A2 --> A3 --> A4
        A4 --> A5
        A4 --> A6
        A6 --> A7
        A4 --> A8
        A7 --> A9 --> A10
    end

    subgraph P4[Part IV - Distributed Systems]
        S1[Concurrency and Double Booking]
        S2[Locking Strategies]
        S3[Redis and Kafka]
        S4[Event Sourcing]
        S5[Saga and Outbox]
        S6[CAP and Consistency]
        S7[Inventory Synchronization]
        S8[Failure Recovery and Idempotency]
        S9[Retries, DLQ, Backpressure]
        S10[Clock Drift and Time]
        S1 --> S2 --> S3
        S3 --> S4 --> S5
        S5 --> S6 --> S7
        S7 --> S8 --> S9 --> S10
    end

    subgraph P5[Part V - Design Patterns]
        PT[Strategy, State, Factory, Observer,
Command, Specification, Repository,
Builder, Decorator, Template Method]
    end

    subgraph P6[Part VI - Case Studies]
        CS[14 fully worked systems]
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
2. Part V (patterns) is deliberately placed after distributed systems, not before, because patterns are tools applied to problems the reader must already recognize. Teaching Strategy before the reader has seen a pricing-model problem produces abstract, forgettable pattern chapters.
3. Part VI (case studies) is the payoff. No new domain concept should be introduced for the first time in a case study — case studies **apply** the Part I–V vocabulary to a specific configuration. If a case study needs a concept not yet covered, that concept is missing from Part I–V and must be added there.
4. Part VII assumes the entire book. It is reference material, not new teaching.

## How each Part maps onto the causal chain

| Part | Primarily elaborates |
|---|---|
| I — Foundations | Resource → Inventory → Availability → Reservation → Allocation (defines the vocabulary) |
| II — Domain Model | Turns the vocabulary into concrete entities and their relationships |
| III — Architecture | How the system is structured to compute Availability and serve Reservation/Allocation at scale |
| IV — Distributed Systems | What breaks when Allocation must be correct under concurrency and failure |
| V — Design Patterns | Reusable code shapes for Pricing, State transitions, and Allocation strategies |
| VI — Case Studies | Every link in the chain instantiated for 14 real domains |
| VII — Interview Guide | Compressed decision procedure for reconstructing this whole graph live, under time pressure |

## Cross-reference discipline

Every chapter links backward to the chapters it depends on (using relative Markdown links) and, where useful, forward to where a concept is elaborated further (e.g., "concurrency control for this field is covered in [Part IV](../part-4-distributed-systems/01-concurrency-and-double-booking/README.md)"). This is enforced by [BOOK_STYLE_GUIDE.md](BOOK_STYLE_GUIDE.md).
