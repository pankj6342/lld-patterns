# ARCHITECTURE.md — Concept Dependency Graph

This document is the map of the book. It exists so every chapter is written knowing what the reader already knows and what they don't know yet. No chapter should use a concept before it has been defined. No chapter should re-explain a concept already defined earlier — it should link back instead.

## Why this document exists

Most AI-assisted or multi-author technical books drift: terminology shifts between chapters, concepts get re-introduced with slightly different definitions, and later chapters accidentally assume knowledge that was never taught. This file is the single source of truth for **order** and **dependency**. Every chapter, before being written, is checked against this graph.

## The core dependency chain

The entire book hangs off one causal chain. Everything else — case studies, patterns, distributed systems concerns — is an elaboration of one of these links.

```mermaid
flowchart TD
    A[Event] --> B[Topic / Channel]
    B --> C[Subscription]
    C --> D[Delivery]
    D --> E[Acknowledgment]
    E --> F[Retry / Dead Letter Queue]
    F --> G[Ordering / Idempotency]
```

Read this as a sentence: *an Event is published onto a Topic or Channel, against which a Subscriber holds a Subscription, which causes a Delivery attempt, which the subscriber Acknowledges or fails to acknowledge, which on failure triggers a Retry policy that eventually routes to a Dead Letter Queue, and across all of this the system must guarantee Ordering and Idempotency so that retries and redeliveries do not corrupt subscriber state.*

Every event-driven or notification system in existence — a `Logger` writing lines to a file, an in-process pub-sub bus, a webhook fired to a third party, an SMS sent through a carrier gateway, a Kafka topic feeding a fraud-detection pipeline — is a specific configuration of this chain. The book's central claim is that this chain is invariant; only the configuration of each link changes.

This chain is deliberately **independent** of the Resource Booking handbook's chain (`Resource → Inventory → Availability → Reservation → Allocation → Pricing → Payment → Ticket → Fulfillment`). The two domains share vocabulary at the edges — a Reservation system emits domain Events, and a Notification system might notify a user that a Reservation changed state — but this handbook derives its own concepts from first principles rather than importing Part IV of the booking handbook. Where a genuine conceptual sibling exists (e.g., idempotency, retries, DLQ appear in both books) this handbook still defines its own version, because the failure semantics of "redelivering an event" and "double-allocating a seat" are not the same problem.

## Full book knowledge graph

```mermaid
flowchart TD
    subgraph P1[Part I - Foundations]
        F1[Understanding Event-Driven and Notification Systems]
        F2[Universal Event Lifecycle]
        F3[Classification Framework]
        F4[Event Models]
        F5[Channel Models]
        F6[Delivery Guarantees]
        F7[Message vs Event vs Notification]
        F8[Domain Boundaries]
        F9[Glossary and Decision Framework]
        F1 --> F2 --> F3 --> F4 --> F5 --> F6 --> F7 --> F8 --> F9
    end

    subgraph P2[Part II - Domain Model]
        D1[Entities, Aggregates, Relationships]
        D2[Event]
        D3[Topic and Channel]
        D4[Subscription]
        D5[Publisher]
        D6[Subscriber and Consumer]
        D7[Delivery Attempt]
        D8[Notification]
        D9[Template]
        D10[Preference]
        D11[Dead Letter]
        D12[State Machines]
        D1 --> D2 --> D3 --> D4
        D4 --> D5
        D4 --> D6
        D4 --> D7
        D7 --> D8 --> D9
        D8 --> D10
        D7 --> D11
        D2 --> D12
    end

    subgraph P3[Part III - Architecture]
        A1[Layered Architecture]
        A2[Broker Architectures]
        A3[Push vs Pull Delivery]
        A4[Fan-out Strategies]
        A5[Event-Driven Architecture and CQRS]
        A6[Multi-Channel Routing]
        A7[API Design]
        A8[Rate Limiting and Throttling]
        A9[Caching]
        A10[Background Workers and Scaling]
        A1 --> A2 --> A3 --> A4
        A4 --> A5
        A5 --> A6 --> A7
        A6 --> A8
        A7 --> A9 --> A10
    end

    subgraph P4[Part IV - Distributed Systems]
        S1[Delivery Guarantees Deep Dive]
        S2[At-Least-Once, Exactly-Once, At-Most-Once]
        S3[Kafka, SQS, Redis Pub-Sub Mechanics]
        S4[Ordering Guarantees]
        S5[Saga and Outbox for Publishing]
        S6[CAP and Consistency]
        S7[Failure Recovery and Idempotency]
        S8[Retries, Backoff, DLQ]
        S9[Backpressure and Load Shedding]
        S10[Clock Drift and Event Ordering]
        S1 --> S2 --> S3
        S3 --> S4 --> S5
        S5 --> S6 --> S7
        S7 --> S8 --> S9 --> S10
    end

    subgraph P5[Part V - Design Patterns]
        PT[Observer, Pub-Sub, Chain of Responsibility,
Strategy, Factory, Template Method,
Decorator, Command, Mediator, Circuit Breaker]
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
2. Part V (patterns) is deliberately placed after distributed systems, not before, because patterns are tools applied to problems the reader must already recognize. Teaching Observer before the reader has seen a fan-out or delivery-guarantee problem produces abstract, forgettable pattern chapters.
3. Part VI (case studies) is the payoff. No new domain concept should be introduced for the first time in a case study — case studies **apply** the Part I–V vocabulary to a specific configuration. If a case study needs a concept not yet covered, that concept is missing from Part I–V and must be added there.
4. Part VII assumes the entire book. It is reference material, not new teaching.

## How each Part maps onto the causal chain

| Part | Primarily elaborates |
|---|---|
| I — Foundations | Event → Topic/Channel → Subscription → Delivery (defines the vocabulary) |
| II — Domain Model | Turns the vocabulary into concrete entities and their relationships |
| III — Architecture | How the system is structured to route, fan out, and deliver at scale |
| IV — Distributed Systems | What breaks when Delivery must be correct under concurrency, failure, and multiple nodes |
| V — Design Patterns | Reusable code shapes for filtering, routing, retrying, and formatting events |
| VI — Case Studies | Every link in the chain instantiated for 12 real domains |
| VII — Interview Guide | Compressed decision procedure for reconstructing this whole graph live, under time pressure |

## Cross-reference discipline

Every chapter links backward to the chapters it depends on (using relative Markdown links) and, where useful, forward to where a concept is elaborated further (e.g., "delivery guarantees for this field are covered in depth in [Part IV](part-4-distributed-systems/01-delivery-guarantees-deep-dive/README.md)"). This is enforced by [BOOK_STYLE_GUIDE.md](BOOK_STYLE_GUIDE.md).
