# Understanding Reservation Systems

> What actually makes a "booking system" a booking system, underneath the domain-specific vocabulary?

**Depends on:** none (starting point)
**Used by:** every later chapter

## Core Idea

A reservation system is any system that mediates access to a **scarce, time-bound resource** by tracking who has claimed how much of it, when. Movie seats, hotel rooms, EC2 instances, and hospital appointment slots are different nouns wrapped around the identical problem: capacity is finite, demand exceeds guaranteed access, and the system must decide — correctly, and under concurrent load — who gets what.

Strip away the UI, the payment gateway, and the domain vocabulary, and every one of these systems answers the same four questions: what is being tracked, how much of it exists, who wants it, and how conflicts are resolved.

## Concept

### The scarcity problem

Reservation systems only exist because of scarcity. If a resource is infinitely available (e.g., streaming a movie you already own), there is no reservation system — there's just access control. The moment capacity is finite and shared, you need a system that can say no. This single fact — that saying "no, not available" is a core function, not an edge case — separates booking systems from ordinary CRUD systems. A significant fraction of the engineering complexity in this book exists to make "no" fast, correct, and consistent under concurrent access.

### The four questions every reservation system answers

```mermaid
flowchart LR
    Q1[What is the resource?] --> Q2[How much exists?]
    Q2 --> Q3[Who can claim it, and when?]
    Q3 --> Q4[How are conflicting claims resolved?]
```

1. **What is the resource?** A physical seat, a time slot, a unit of compute, a book copy. Chapter 4 formalizes this.
2. **How much exists?** Fixed count, renewable count, or capacity-over-time. Chapter 5 (Inventory Models).
3. **Who can claim it, and when?** This is the reservation request itself — an intent expressed against a time window.
4. **How are conflicting claims resolved?** First-come-first-served, priority, auction/pricing, waitlists. This recurs through the whole book, especially Part IV.

### Why domain vocabulary is misleading

"Book a flight," "reserve a table," "rent a car," and "schedule an appointment" sound like different verbs because natural language names the *domain*, not the *mechanism*. Underneath, every one of them:

- Checks availability over a time window against finite inventory.
- Creates a record expressing intent (a Reservation).
- At some point binds that intent to a specific unit (an Allocation).
- Confirms the commitment (a Ticket) and eventually reconciles payment (an Invoice).

Engineers who design "a movie booking system" and "a hotel booking system" as unrelated problems end up reinventing the same state machine, the same concurrency bugs, and the same schema shape twice — usually with two different, incompatible sets of mistakes. This handbook's premise is that you design the abstraction once and configure it per domain, which is exactly the path Part I through Part VI follows.

### What makes reservation systems hard

Three properties combine to make this domain genuinely difficult, more so than typical CRUD services:

| Property | Why it matters |
|---|---|
| **Time-boxed scarcity** | Availability isn't a static number; it changes as a function of time windows overlapping, not just count |
| **High-concurrency contention** | Popular resources (a concert, a flash-sale flight) get many simultaneous claims for the same unit — this is where double-booking bugs live |
| **Irreversible external consequences** | Once fulfillment happens (the flight departs, the surgery is performed), you cannot roll back the way you'd roll back a database transaction — compensating actions (refunds, rebooking) are all you have |

## Tradeoffs

There isn't a tradeoff table yet — this chapter establishes vocabulary. Tradeoffs begin appearing from Chapter 4 (Resource Models) onward, once there's a model to have tradeoffs about.

## Interview Angle

- If a candidate jumps straight to database schema or API endpoints for "design a movie ticket booking system," that's a signal they haven't internalized that this is fundamentally a **scarcity + concurrency** problem, not a CRUD problem.
- A strong opening move in any booking-system interview is naming the four questions above before writing anything — it demonstrates the interviewer is dealing with someone who has a mental model, not someone pattern-matching to a memorized diagram.
- Expect interviewers to swap the domain noun mid-interview ("now what if it's a hotel instead of a movie") specifically to test whether your model was domain-specific or abstraction-based. If your design collapses when the noun changes, it was too coupled to the domain.

## Key Takeaways

- Reservation systems exist because of scarcity; "saying no" is core functionality, not an edge case.
- Every reservation system answers the same four questions regardless of domain: what's the resource, how much exists, who can claim it, how are conflicts resolved.
- Domain vocabulary (book/reserve/rent/schedule) obscures a shared underlying mechanism — this book teaches the mechanism once.
- The core difficulty comes from three combined properties: time-boxed scarcity, high-concurrency contention, and irreversible real-world consequences.
- Next: [Universal Booking Lifecycle](../02-universal-booking-lifecycle/README.md) formalizes the chain of states every reservation moves through.
