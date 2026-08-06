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

Do not include "Exercises" sections — this is a reference handbook, not a workbook. Do not include filler "Summary" sections that restate "Key Takeaways" in paragraph form.

## 3. Terminology (canonical, non-negotiable)

| Term | Definition | Do not confuse with |
|---|---|---|
| **State** | One discrete, named condition an object can occupy, which fully determines its allowed behavior at that moment | Status |
| **Status** | A user-facing or reporting label, which may or may not map 1:1 to an internal State (e.g., two internal States can share one Status shown to a customer) | State |
| **Context** | The object that holds the current State and delegates behavior to it; the thing whose lifecycle this chapter is about (a `VendingMachine`, a `Trip`, an `Order`) | State |
| **Transition** | A defined, named move from one State to another, triggered by a Trigger/Event and permitted only if its Guard holds | Trigger/Event |
| **Trigger** / **Event** | The stimulus that requests a Transition — a method call, an external event, a timer firing | Transition |
| **Guard** | A boolean precondition evaluated before a Transition is allowed to proceed; if false, the Transition is rejected, not silently skipped | Action |
| **Action** | A side effect executed as a consequence of a successful Transition — on entry to a State, on exit from one, or during the move itself | Guard |
| **Invalid Transition** | An attempted Transition whose Guard failed or whose origin State does not permit the requested move; must be handled explicitly (rejected with a typed error), never ignored | Illegal State |
| **Terminal State** | A State with no outgoing Transitions; the Context's lifecycle ends there | Final State (avoid "final" — reserved word collision in Java examples) |
| **Composite State** / **Hierarchical State** | A State that itself contains a nested state machine, used when several States share common entry/exit behavior or sub-phases | Parent State |
| **Transition Log** / **History** | The durable, ordered record of every Transition a Context has undergone, distinct from the Context's current State | Audit Log (Transition Log is a specific technical term in this book; "audit log" is the generic industry term) |
| **Idempotent Transition** | A Transition that, if requested more than once with the same Trigger, produces the same resulting State and fires its Action at most once | Retryable Transition |
| **Version** (optimistic locking) | A monotonically increasing counter on the Context row used to detect concurrent modification | Transition Log sequence number |

Always use these exact terms. Never use "state" and "status" interchangeably — a chapter that needs both must define, for that chapter, which internal States map to which external Status values. Colloquial use in chapter titles/case studies is fine (e.g., "Order Lifecycle" as a domain name), but the technical nouns inside a chapter are always State/Transition/Guard/Trigger/Action as defined above.

## 4. Naming conventions (code & schema)

- Entities: singular PascalCase — `Trip`, `Transition`, `GuardResult`, `TransitionLogEntry`.
- The Context class is named after the domain noun, not "Context" — `VendingMachine`, `Trip`, `Order`, `ATM`. "Context" is used only in prose when speaking generically across domains.
- Services: `<Entity>Service` for orchestration, `<Entity>Repository` for persistence.
- State representations: an `enum State` for flat machines, or a `sealed interface State` (Java 21) when each State carries different data.
- DB tables: plural snake_case — `trips`, `transition_log`, `guard_violations`.
- DB primary keys: `id` (UUID). Foreign keys: `<entity>_id`.
- The current-state column is named `status` in the database (never `state`, to avoid a reserved-word clash in some SQL dialects and to keep a consistent distinction: the column is the persisted **Status** value, the in-memory `State` object is richer).
- Optimistic-locking column: `version` (BIGINT, starts at 0).
- Java package root for all code samples: `com.handbook.statemachine.<module>`.

## 5. Java / Spring conventions

- Java 21, Spring Boot 3.x idioms (constructor injection, records for DTOs/value objects, sealed interfaces for closed State sets, exhaustive `switch` expressions over sealed States).
- Show interfaces before implementations.
- Favor small, focused snippets (10-30 lines) over full files. Elide unrelated boilerplate with `// ...`.
- Exceptions: a shared hierarchy rooted at `StateMachineException`, with subtypes like `InvalidTransitionException`, `GuardFailedException`, `ConcurrentTransitionException`.

## 6. Diagram conventions

- Default to Mermaid; use PlantUML only for diagrams Mermaid cannot express well (e.g., complex deployment diagrams).
- One diagram should communicate one idea. Do not cram lifecycle + architecture + sequence into a single diagram.
- State machines: `stateDiagram-v2` — this is the primary diagram type of this entire book and should appear in nearly every chapter that discusses a concrete lifecycle. Flows/pipelines: `flowchart TD`. Timing/interaction: `sequenceDiagram`. Data model: `erDiagram` or `classDiagram`.
- Label every transition edge with its Trigger name, and where relevant its Guard in square brackets — e.g. `Idle --> Dispensing : selectProduct [balance >= price]`. Never leave a state-diagram edge unlabeled; the label is the point of the diagram.

## 7. Markdown & cross-referencing rules

- One `README.md` per chapter folder; the folder name is the chapter slug.
- All cross-references use relative links: `[Guard](../05-guard/README.md)`.
- Every chapter opens with **Depends on** links (backward references) directly under the title line.
- Do not duplicate content across chapters — link instead. If two chapters seem to need the same explanation, one of them owns it and the other links to it.
- Headings: sentence case (`## Optimistic locking`, not `## Optimistic Locking`) — exception: the chapter H1 title and this style guide's own headers, which use title case for document navigation clarity.

## 8. Voice

Second person is avoided in favor of direct statements ("A Transition is rejected, not skipped, when its Guard fails" rather than "You should reject a Transition when its Guard fails"). Confident, declarative technical voice — take positions on tradeoffs rather than presenting all options as equally valid.
