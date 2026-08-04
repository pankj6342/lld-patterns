# Glossary and Decision Framework

> Part I closing chapter: the vocabulary and the recurring question set, consolidated for reuse through the rest of the book.

**Depends on:** all prior Part I chapters
**Used by:** every chapter from Part II onward; [Part VII](../../part-7-interview-guide/01-decision-tree/README.md) is a direct expansion of the decision framework below

## Core Idea

Part I introduced ten terms and five classification axes across eight chapters. This chapter is the reference card: no new concepts, just consolidation, plus the recurring fourteen-question decision framework the book's preface promised. Bookmark this chapter — later parts assume this vocabulary without re-explaining it.

## Glossary

| Term | Definition |
|---|---|
| **Resource** | The real-world thing being booked — a seat, room, VM, time slot. Stable identity; not time-varying. |
| **Inventory** | The trackable count or calendar representing how much of a Resource exists and is committed, over time. |
| **Availability** | A computed, time-scoped answer: Inventory capacity minus committed claims. Never independently stored as source of truth. |
| **Reservation** | A customer's confirmed intent against a resource category, for a time window. May or may not be bound to a specific unit yet. |
| **Allocation** | The binding of a Reservation to one specific, identifiable resource unit. |
| **Hold** | A time-boxed, provisional Reservation that reduces Availability without being a confirmed booking; exists to close checkout race conditions. |
| **Ticket** | The artifact issued to the customer confirming a completed, paid Reservation. |
| **Invoice** | The financial record of what is owed/paid for a Reservation. |
| **Fulfillment** | The customer's actual consumption of the allocated resource (boarding, check-in, entry). |
| **Cancellation** | Reversal of a Reservation/Allocation, releasing Inventory back to Availability; cost depends on which lifecycle state it originates from. |

## Classification axes (Chapter 3)

| Axis | Values |
|---|---|
| Unit granularity | Fungible / Identity-specific |
| Time model | Instant / Duration / Recurring |
| Contention level | Low / Medium / High |
| Allocation timing | Immediate / Deferred |
| Cancellation cost | Free / Penalized / Irreversible |

## The recurring decision framework

These fourteen questions, first previewed in the book's premise, now have real content behind every one of them because of Chapters 1-8. This exact list reappears, expanded, in [Part VII, Chapter 1](../../part-7-interview-guide/01-decision-tree/README.md), and every case study in Part VI answers all fourteen explicitly.

```mermaid
flowchart TD
    Q1[What is the resource?] --> Q2[What is inventory?]
    Q2 --> Q3[How is availability computed?]
    Q3 --> Q4[Can inventory change over time?]
    Q4 --> Q5[Is a hold required?]
    Q5 --> Q6[Can reservation exist without allocation?]
    Q6 --> Q7[When is allocation performed?]
    Q7 --> Q8[What pricing model applies?]
    Q8 --> Q9[Is a ticket required?]
    Q9 --> Q10[How is fulfillment performed?]
    Q10 --> Q11[How is cancellation handled?]
    Q11 --> Q12[How is concurrency solved?]
    Q12 --> Q13[What consistency model is required?]
    Q13 --> Q14[How is scaling handled?]
```

1. **What is the resource?** — Chapter 4. Identity-specific or fungible; is it hierarchical (venue → screen → seat)?
2. **What is inventory?** — Chapter 5. Counter, calendar, or unit-ledger.
3. **How is availability computed?** — Chapter 6. Derived from inventory; cached for search, authoritative at commit.
4. **Can inventory change over time?** — Chapter 5. New capacity added, capacity removed (maintenance, decommission), overbooking factors.
5. **Is a hold required?** — Chapter 2. Function of contention level (Chapter 3).
6. **Can reservation exist without allocation?** — Chapter 7. Yes for fungible/deferred systems.
7. **When is allocation performed?** — Chapter 7. Immediate (customer selects) or deferred (system assigns later, e.g. at fulfillment).
8. **What pricing model applies?** — previewed here, fully covered in [Part II, Chapter 9 (Invoice)](../../part-2-domain-model/09-invoice/README.md) and [Part II, Chapter 10 (Promotion)](../../part-2-domain-model/10-promotion-and-addon/README.md).
9. **Is a ticket required?** — previewed here, covered in [Part II, Chapter 8](../../part-2-domain-model/08-ticket/README.md). Not every system issues one (a meeting room booking usually doesn't; a flight always does).
10. **How is fulfillment performed?** — Chapter 2's terminal lifecycle state; domain-specific mechanics covered per case study in Part VI.
11. **How is cancellation handled?** — Chapter 2; cost model from Chapter 3's fifth axis.
12. **How is concurrency solved?** — not yet covered; this is the entire subject of [Part IV, Chapters 1-2](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md).
13. **What consistency model is required?** — [Part IV, Chapter 6 (CAP)](../../part-4-distributed-systems/06-cap-theorem-and-consistency/README.md).
14. **How is scaling handled?** — [Part III, Chapter 10](../../part-3-architecture/10-background-jobs-and-scaling/README.md) and throughout Part IV.

Questions 1-11 are now answerable using only Part I; questions 12-14 are why Part IV exists. This is not accidental — it's the book's dependency graph ([ARCHITECTURE.md](../../ARCHITECTURE.md)) made concrete as a checklist.

## Interview Angle

- This fourteen-question list, asked of yourself out loud in an interview, is a complete design procedure — it prevents the two most common interview failure modes: freezing on an open-ended prompt, and jumping to code before the model is settled.
- Interviewers grade favorably on candidates who explicitly separate "questions I can answer from the domain description" (1-11) from "questions that require me to state and justify a tradeoff" (12-14) — conflating them (e.g., guessing at a consistency model before the domain is understood) reads as less senior.

## Key Takeaways

- Ten canonical terms and five classification axes, defined once, are reused without redefinition for the rest of the book — see [BOOK_STYLE_GUIDE.md](../../BOOK_STYLE_GUIDE.md) section 3 for the enforced version.
- The fourteen-question decision framework is the practical output of Part I: questions 1-11 are answered by domain modeling (Part I-II), questions 12-14 require distributed-systems reasoning (Part IV).
- This chapter is a reference, not new teaching — return to it when a later chapter uses a term whose definition is unclear.
- Part I is complete. Next: [Part II, Chapter 1 — Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) turns this vocabulary into a concrete domain model.
