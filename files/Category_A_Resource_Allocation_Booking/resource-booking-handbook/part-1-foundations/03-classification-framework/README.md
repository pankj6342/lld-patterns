# Classification Framework

> Given any new "booking system" prompt, how do you quickly place it on a map instead of designing from a blank page?

**Depends on:** [Understanding Reservation Systems](../01-understanding-reservation-systems/README.md), [Universal Booking Lifecycle](../02-universal-booking-lifecycle/README.md)
**Used by:** all of Part II onward; every case study in Part VI opens by classifying itself using this framework

## Core Idea

Every booking system can be placed along a small number of independent axes. Once you know a system's position on each axis, most of its architecture is implied — you're no longer designing from scratch, you're reading off consequences. This chapter is the lookup table the rest of the book keeps referring back to.

## Concept

### The five classification axes

```mermaid
flowchart TD
    S1[Unit granularity: fungible vs identity-specific]
    S2[Time model: instant vs duration vs recurring]
    S3[Contention level: low vs high]
    S4[Allocation timing: immediate vs deferred]
    S5[Cancellation cost: free vs penalized vs irreversible]
```

**1. Unit granularity — fungible vs identity-specific**
Fungible: any unit satisfies the request equally (any copy of a library book title, any EC2 instance of a given type, any parking spot in a general lot). Identity-specific: the customer cares which exact unit they get (seat 4B, room 214 with the ocean view, a specific rental car by plate number). This single axis massively changes UI, search, and allocation-time logic — fungible resources can be allocated by the system automatically; identity-specific ones usually require customer selection.

**2. Time model — instant, duration, or recurring**
Instant: consumption is a point in time (a ticket scan, a doctor's single appointment slot). Duration: consumption spans an interval (hotel night, rental car days, meeting room hours) and availability math must handle interval overlap, not just counts. Recurring: the same resource is booked repeatedly on a schedule (a weekly recurring meeting room, a subscription-based gym class). Duration and recurring models require interval-based Availability (Chapter 6); instant models can often get away with simple counters.

**3. Contention level — low vs high**
High-contention systems (concert tickets, flash-sale flights) must solve double-booking correctness under heavy concurrent load — this is most of Part IV. Low-contention systems (most meeting rooms, most library holds) can use simpler, even optimistic-only concurrency control because conflicts are rare enough that graceful failure is acceptable.

**4. Allocation timing — immediate vs deferred**
Covered in depth in [Reservation vs Allocation](../07-reservation-vs-allocation/README.md). Immediate: Reservation and Allocation are the same act (seat selection). Deferred: Reservation happens against a category, and Allocation happens later, sometimes at fulfillment time (hotel room number assigned at check-in; rental car assigned at pickup).

**5. Cancellation cost — free, penalized, or irreversible**
Free (most meeting rooms), penalized (airline change fees, hotel late-cancellation charges), or effectively irreversible past a point (a surgery slot once prep has started; a flight once boarding is complete). This drives how much of the state machine needs compensating-transaction logic (Part IV, Chapter 5 — Saga and Outbox).

### Reading the map

Placing a system on these five axes usually answers 80% of "how should I design this" before a single class is written. Two examples:

| System | Granularity | Time model | Contention | Allocation timing | Cancellation |
|---|---|---|---|---|---|
| Movie ticket | Identity-specific (seat) | Instant (showtime) | High | Immediate | Usually irreversible near showtime |
| Cloud VM reservation | Fungible (instance type) | Duration | Medium | Deferred (scheduler picks host) | Free/penalized by provider policy |

Once you know a movie booking system is identity-specific + instant + high-contention + immediate-allocation, you already know it needs: seat-level locking (Part IV Ch. 1-2), a Hold stage with a short TTL, and a UI that shows a seat map. None of that required "designing a movie booking system" as a novel problem — it's a direct readout of the classification.

## Model / Design

A lightweight way to encode this classification for any system under design, useful as an actual interview artifact:

```java
public record BookingSystemProfile(
    Granularity granularity,      // FUNGIBLE, IDENTITY_SPECIFIC
    TimeModel timeModel,          // INSTANT, DURATION, RECURRING
    ContentionLevel contention,   // LOW, MEDIUM, HIGH
    AllocationTiming allocation,  // IMMEDIATE, DEFERRED
    CancellationCost cancellation // FREE, PENALIZED, IRREVERSIBLE
) {}
```

Filling this in for a system, before writing any other code or schema, is the single highest-leverage first step in both real design work and interviews.

## Tradeoffs

Classification itself has no tradeoffs — it's a diagnostic tool, not a decision. Misclassifying a system, however, is the single most common root cause of over- or under-engineering seen in later chapters (e.g., building distributed locking for a low-contention meeting-room system, or skipping locking entirely for a high-contention flash-sale flight system).

## Interview Angle

- When given an ambiguous prompt ("design a booking system for X"), walk through these five axes out loud before designing anything. It reframes the conversation from guessing to structured analysis, and it surfaces the clarifying questions you actually need answered.
- Interviewers frequently use axis changes as follow-ups: "now assume it's high contention" or "now the resource is fungible, not identity-specific" — recognize these as classification-axis flips, not new problems.
- A frequent mistake: treating every system as high-contention by default, which leads to over-engineered locking/queueing for systems that don't need it (e.g., a corporate meeting room booking tool).

## Key Takeaways

- Five axes classify any booking system: unit granularity, time model, contention level, allocation timing, cancellation cost.
- Fungible vs identity-specific resources drive whether allocation can be automatic or requires customer selection.
- Instant vs duration/recurring time models drive whether Availability needs interval math or just counters.
- Classifying a system first turns "design X" into "read off consequences of X's position on five axes" — this is the fastest path to a correct architecture.
- Next: [Resource Models](../04-resource-models/README.md) dives into axis 1 (granularity) in depth.
