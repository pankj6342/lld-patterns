# Decision Tree

> The full interactive expansion of Part I, Chapter 9's fourteen-question framework — walk this top to bottom in any booking-system interview.

**Depends on:** [Part I — Glossary and Decision Framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md)

## How to use this chapter

This is reference material, not new teaching — every branch below links back to the chapter that actually explains the reasoning. In an interview, narrate your way down this tree out loud; it demonstrates structured thinking and naturally surfaces the clarifying questions you need answered before designing anything.

## The tree

```mermaid
flowchart TD
    Start[New booking system prompt] --> Q1{Resource identity-specific
or fungible?}
    Q1 -->|Identity-specific| Q2A[Customer selects unit
directly - Part I Ch.4]
    Q1 -->|Fungible| Q2B[System assigns unit,
possibly deferred - Part I Ch.4]

    Q2A --> Q3{Time model?}
    Q2B --> Q3
    Q3 -->|Instant| M1[Counter or unit-ledger
inventory - Part I Ch.5]
    Q3 -->|Duration| M2[Calendar-bucket
inventory - Part I Ch.5]
    Q3 -->|Recurring| M3[Expand occurrences into
concrete Allocations - Ch.9 case study]

    M1 --> Q4{Contention level?}
    M2 --> Q4
    M3 --> Q4
    Q4 -->|High| C1[Hold stage required,
short TTL - Part I Ch.2]
    Q4 -->|Low| C2[Hold optional or skipped
- Part I Ch.2]

    C1 --> Q5{Allocation timing?}
    C2 --> Q5
    Q5 -->|Immediate| A1[Bind at reservation time
- Part I Ch.7]
    Q5 -->|Deferred| A2[Reservation commits inventory,
scheduler assigns unit later - Part III Ch.5]

    A1 --> Q6{Multiple resources
must succeed atomically?}
    A2 --> Q6
    Q6 -->|Yes| R1[Saga with compensation,
or single-DB transaction - Part IV Ch.5]
    Q6 -->|No| R2[Independent per-item
allocation]

    R1 --> Q7{Consistency requirement?}
    R2 --> Q7
    Q7 -->|Commit path| CP[CP: atomic UPDATE guard
or EXCLUDE constraint - Part IV Ch.1]
    Q7 -->|Search/browse path| AP[AP: cached, eventually
consistent - Part IV Ch.6]
```

## Walking through it verbally

A strong verbal walkthrough sounds like this: "First, is the resource identity-specific or fungible — does the customer care which exact unit they get? That tells me whether allocation can be automatic. Next, what's the time model — instant, duration, or recurring — which determines the inventory shape. Then, contention level, which decides whether I need a Hold stage. Then, allocation timing — immediate or deferred — which is really asking whether the customer picks the unit or the system does, and when. Then I check whether multiple resources need to succeed together atomically, which tells me whether I need a saga. Finally, I split consistency requirements by path: strong consistency on the commit path, eventual consistency acceptable on search."

This is literally the classification framework (Part I, Chapter 3) plus the decision framework (Part I, Chapter 9) plus the concurrency chapter (Part IV, Chapter 1) plus the saga chapter (Part IV, Chapter 5), compressed into one narratable sequence.

## Fast classification lookup

| If the prompt mentions... | Likely axis values | Nearest case study |
|---|---|---|
| Seat map, specific seat selection | Identity-specific, instant, high contention, immediate | [Movie Booking](../../part-6-case-studies/01-movie-ticket-booking/README.md) |
| Room type, nights, check-in/out | Fungible→identity at check-in, duration, deferred | [Hotel Booking](../../part-6-case-studies/03-hotel-booking/README.md) |
| "Any available X", drive-up | Fungible, instant/open duration, no allocation needed | [Parking Lot](../../part-6-case-studies/04-parking-lot/README.md) |
| Doctor + room + equipment together | Multi-resource atomic, identity-specific for provider | [Hospital](../../part-6-case-studies/06-hospital-and-doctor-appointments/README.md) |
| Recurring weekly booking | Duration + recurrence expansion | [Meeting Rooms](../../part-6-case-studies/09-meeting-rooms/README.md) |
| Compute/capacity/instance placement | Fungible, deferred, automated scheduler | [Cloud VM](../../part-6-case-studies/11-cloud-vm-capacity-reservation/README.md) |

## Key Takeaways

- This tree is the executable form of the fourteen-question framework — narrate it verbally in an interview rather than jumping straight to schema or code.
- Every branch maps to a specific chapter's reasoning; use this as an index, not a replacement for understanding why each branch resolves the way it does.
- Next: [Common Mistakes](../02-common-mistakes/README.md) compiles every mistake flagged throughout the book into one reference list.
