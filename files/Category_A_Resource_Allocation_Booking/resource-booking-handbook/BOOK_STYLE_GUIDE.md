# BOOK_STYLE_GUIDE.md

This file is binding for every chapter. Its purpose is to make ~60 chapters read as if written by one engineer in one sitting, not assembled from independent fragments.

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
| **Resource** | The real-world thing being booked (a seat, a room, a VM, a doctor's time) | Inventory |
| **Inventory** | The trackable, countable representation of resource capacity over time | Resource |
| **Availability** | A computed, time-scoped answer to "is there free capacity" — derived from Inventory minus committed Reservations/Allocations | Inventory |
| **Reservation** | A customer's declared *intent* to use a resource, which may or may not yet be bound to a specific unit | Allocation |
| **Allocation** | The binding of a Reservation to one specific, identifiable resource unit | Reservation |
| **Hold** | A time-boxed, provisional Reservation that reduces Availability without being a confirmed booking | Reservation |
| **Ticket** | The artifact issued to the customer confirming a completed, paid Reservation | Invoice |
| **Invoice** | The financial record of what is owed/paid for a Reservation | Ticket |
| **Fulfillment** | The act of the customer actually consuming the allocated resource (boarding, check-in, entry) | Allocation |
| **Cancellation** | Reversal of a Reservation/Allocation, releasing Inventory back to Availability | Refund |

Always use these exact terms. Never substitute "booking" for "reservation" in technical contexts (colloquial use in chapter titles/case studies is fine — e.g. "movie ticket booking" as a domain name — but the technical noun is always Reservation/Allocation).

## 4. Naming conventions (code & schema)

- Entities: singular PascalCase — `Reservation`, `Allocation`, `InventoryUnit`.
- Services: `<Entity>Service` for orchestration, `<Entity>Repository` for persistence.
- Strategy interfaces: `<Concern>Strategy` — e.g. `PricingStrategy`, `AllocationStrategy`.
- DB tables: plural snake_case — `reservations`, `allocations`, `inventory_units`.
- DB primary keys: `id` (UUID). Foreign keys: `<entity>_id`.
- Enum-like state columns: `status` (never `state` in DB, to avoid clash with state-machine terminology used in prose).
- Java package root for all code samples: `com.handbook.booking.<module>`.

## 5. Java / Spring conventions

- Java 21, Spring Boot 3.x idioms (constructor injection, records for DTOs/value objects, sealed interfaces where they clarify a closed state set).
- Show interfaces before implementations.
- Favor small, focused snippets (10-30 lines) over full files. Elide unrelated boilerplate with `// ...`.
- Exceptions: a shared hierarchy rooted at `BookingException`, with subtypes like `AvailabilityException`, `ConcurrentAllocationException`.

## 6. Diagram conventions

- Default to Mermaid; use PlantUML only for diagrams Mermaid cannot express well (e.g., complex deployment diagrams).
- One diagram should communicate one idea. Do not cram lifecycle + architecture + sequence into a single diagram.
- State machines: `stateDiagram-v2`. Flows/pipelines: `flowchart TD`. Timing/interaction: `sequenceDiagram`. Data model: `erDiagram` or `classDiagram`.
- Label edges when the label adds information (state transitions, event names); omit labels on purely structural edges.

## 7. Markdown & cross-referencing rules

- One `README.md` per chapter folder; the folder name is the chapter slug.
- All cross-references use relative links: `[Availability](../06-availability/README.md)`.
- Every chapter opens with **Depends on** links (backward references) directly under the title line.
- Do not duplicate content across chapters — link instead. If two chapters seem to need the same explanation, one of them owns it and the other links to it.
- Headings: sentence case (`## Locking strategies`, not `## Locking Strategies`) — exception: the chapter H1 title and this style guide's own headers, which use title case for document navigation clarity.

## 8. Voice

Second person is avoided in favor of direct statements ("Availability is computed, not stored" rather than "You should compute availability rather than storing it"). Confident, declarative technical voice — take positions on tradeoffs rather than presenting all options as equally valid.
