# BOOK_STYLE_GUIDE.md

This file is binding for every chapter. Its purpose is to make ~59 chapters read as if written by one engineer in one sitting, not assembled from independent fragments.

## 1. Format philosophy

This is a **learning-notes handbook**, not narrative prose. Optimize for a reader who wants to *understand and reuse* an idea in under 10 minutes, not be told the same thing three times in three styles. Concretely:

- Say things once. If a concept was explained in an earlier chapter, link to it — do not re-explain.
- Prefer short paragraphs (2-5 sentences) that carry one idea each, over long expository paragraphs.
- Use structure (headers, tables, short lists) freely where it improves scanability, but every list item should carry real content, not restate the header.
- Skip throat-clearing ("In this chapter, we will explore...", "It is important to understand that..."). Start with the idea.
- No motivational filler, no "as we will see", no repeated restatement of what was "just said above."
- A chapter should feel complete but should not pad length for the sake of a page-count target.

## 2. Chapter template

Every chapter's `README.md` follows this structure. Sections may be omitted if genuinely not applicable (e.g., a Foundations chapter may have no Code section), but the order is fixed.

```markdown
# Chapter Title

> One-line framing: the question this chapter answers.

**Depends on:** links to prerequisite chapters
**Used by:** links to chapters that build on this one (optional)

## Core Idea
2-4 sentences. Why this concept exists and what problem it solves. This replaces
"Introduction" and "Learning Objectives" as prose — the point is delivered immediately.

## Concept
The main teaching content. WHY before HOW. Use diagrams inline where they clarify
faster than text. Break into subheadings as needed.

## Model / Design
Concrete model: entities, states, algorithm, or architecture being discussed.

## Code (where applicable)
Minimal, illustrative Java/Spring snippets — not full boilerplate. Show the shape
of the idea, not a complete production module.

## Database (where applicable)
DDL / indexes / queries relevant to the concept, kept minimal.

## Tradeoffs
Table or short list of options and consequences. No hedging — take a position.

## Interview Angle
2-5 sharp points: what an interviewer is really probing for, common wrong answers.

## Key Takeaways
3-6 bullet points. Genuinely compress the chapter, not a listing of section titles.

## Further Reading (optional)
Only if there's a real external reference worth naming.
```

Do not include "Exercises" sections — this is a reference handbook, not a workbook. Do not include filler "Summary" prose sections that restate "Key Takeaways" in paragraph form.

## 3. Terminology (canonical, non-negotiable)

| Term | Definition | Do not confuse with |
|---|---|---|
| **Event** | A fact that something happened, produced once, immutable after creation | Notification |
| **Message** | The envelope (headers + payload) that carries an Event or a command across a Channel | Event |
| **Notification** | A user-facing artifact derived from one or more Events, rendered through a Template for a specific Channel | Event |
| **Topic** | A named, logical stream that Events are published to, decoupled from any specific subscriber | Channel |
| **Channel** | The delivery medium a Notification travels through (Email, SMS, Push, Webhook, In-App) | Topic |
| **Publisher** | The party that produces an Event and writes it to a Topic, with no knowledge of who consumes it | Sender |
| **Subscriber** / **Consumer** | The party that registers a Subscription against a Topic and receives Deliveries | Recipient |
| **Recipient** | The end user or system that a Notification is ultimately delivered to on a Channel | Subscriber |
| **Subscription** | The durable registration of a Subscriber's interest in a Topic, optionally filtered | Delivery |
| **Delivery** (or **Delivery Attempt**) | One concrete attempt to hand an Event or Notification to a Subscriber/Recipient over a Channel | Acknowledgment |
| **Acknowledgment** (**ack**) | The Subscriber's signal that a Delivery was received and processed successfully | Delivery |
| **Dead Letter Queue** (**DLQ**) | A holding area for Events/Messages that exhausted their retry budget without a successful Acknowledgment | Retry Queue |
| **Idempotency** | The property that processing the same Event/Message more than once produces the same effect as processing it once | Deduplication |
| **Deduplication** | The mechanism (e.g., an idempotency key) used to detect and discard redundant Deliveries before they are processed | Idempotency |
| **Ordering** | A guarantee about the sequence in which Events within some scope (e.g., a partition key) are delivered | Delivery Guarantee |
| **Delivery Guarantee** | The contract a system makes about how many times a Message may be delivered: at-most-once, at-least-once, exactly-once | Ordering |
| **Fan-out** | Delivering a single Event to many Subscribers | Broadcast |
| **Backpressure** | A signal or mechanism that slows a Publisher when Subscribers cannot keep up with Delivery rate | Rate Limiting |

Always use these exact terms. Never substitute "message" for "event" when the emphasis is on "a fact that happened" rather than "the envelope carrying it" — the distinction matters in Part IV when discussing exactly-once semantics. Colloquial use in chapter titles/case studies is fine (e.g., "Notification Service" as a domain name), but the technical nouns inside a chapter are always Event/Message/Notification as defined above.

## 4. Naming conventions (code & schema)

- Entities: singular PascalCase — `Event`, `Subscription`, `DeliveryAttempt`, `Notification`.
- Services: `<Entity>Service` for orchestration, `<Entity>Repository` for persistence.
- Strategy interfaces: `<Concern>Strategy` or `<Concern>Sender` — e.g. `ChannelSender`, `RetryStrategy`, `RoutingStrategy`.
- DB tables: plural snake_case — `events`, `subscriptions`, `delivery_attempts`, `notifications`.
- DB primary keys: `id` (UUID). Foreign keys: `<entity>_id`.
- Enum-like state columns: `status` (never `state` in DB, to avoid clash with state-machine terminology used in prose).
- Java package root for all code samples: `com.handbook.events.<module>`.

## 5. Java / Spring conventions

- Java 21, Spring Boot 3.x idioms (constructor injection, records for DTOs/value objects, sealed interfaces where they clarify a closed state set).
- Show interfaces before implementations.
- Favor small, focused snippets (10-30 lines) over full files. Elide unrelated boilerplate with `// ...`.
- Exceptions: a shared hierarchy rooted at `EventException`, with subtypes like `DeliveryFailedException`, `DuplicateEventException`, `SubscriptionNotFoundException`.

## 6. Diagram conventions

- Default to Mermaid; use PlantUML only for diagrams Mermaid cannot express well (e.g., complex deployment diagrams).
- One diagram should communicate one idea. Do not cram lifecycle + architecture + sequence into a single diagram.
- State machines: `stateDiagram-v2`. Flows/pipelines: `flowchart TD`. Timing/interaction: `sequenceDiagram`. Data model: `erDiagram` or `classDiagram`.
- Label edges when the label adds information (state transitions, event names); omit labels on purely structural edges.

## 7. Markdown & cross-referencing rules

- One `README.md` per chapter folder; the folder name is the chapter slug.
- All cross-references use relative links: `[Delivery Guarantees](../06-delivery-guarantees/README.md)`.
- Every chapter opens with **Depends on** links (backward references) directly under the title line.
- Do not duplicate content across chapters — link instead. If two chapters seem to need the same explanation, one of them owns it and the other links to it.
- Headings: sentence case (`## Retry strategies`, not `## Retry Strategies`) — exception: the chapter H1 title and this style guide's own headers, which use title case for document navigation clarity.

## 8. Voice

Second person is avoided in favor of direct statements ("Delivery is attempted, not guaranteed on the first try" rather than "You should expect delivery to sometimes fail"). Confident, declarative technical voice — take positions on tradeoffs rather than presenting all options as equally valid.
