# Clock Drift and Time

> Part IV closing chapter: Hold expiry, TTLs, and event ordering all depend on time — and distributed clocks are never perfectly synchronized. What actually breaks, and how is it mitigated?

**Depends on:** [Retries, DLQ, and Backpressure](../09-retries-dlq-and-backpressure/README.md), [Part II — Reservation](../../part-2-domain-model/02-reservation/README.md) (`holdExpiresAt`)

## Core Idea

Every mechanism in this book that compares timestamps across machines — Hold expiry, distributed lock TTLs (Chapter 3), event ordering, saga timeouts — implicitly assumes clocks are synchronized closely enough that the comparison means what it appears to mean. In reality, clock drift between machines (typically milliseconds, occasionally much more under NTP failure or VM pause/resume) is a real, if usually small, source of subtle bugs specifically at the boundaries this domain cares most about: "has this hold expired yet."

## Concept

### Where clock drift bites

```mermaid
flowchart TD
    M1[Machine A: creates Hold, records expiresAt using its local clock] 
    M2[Machine B: sweeper job, compares now to expiresAt using its own local clock]
    M1 -.clock drift.-> M2
```

If Machine A's clock is running fast, a hold might be recorded with an `expiresAt` that's actually a few hundred milliseconds earlier than intended relative to true time; if the sweeper (Machine B) has a slightly slow clock, it might not expire the hold until slightly later than the customer-visible countdown implied. For a checkout countdown timer with a 10-minute TTL, sub-second drift is invisible. For a distributed lock (Chapter 3) with a 30-second TTL used to prevent concurrent processing, the same magnitude of drift is a meaningful fraction of the safety margin — this is exactly why Chapter 3 flagged lock-expiry-vs-process-pause as a real hazard, and clock drift compounds that hazard rather than being a separate, unrelated concern.

### Logical clocks vs. wall-clock time for ordering

For determining "which event happened first" across distributed services — needed for correct event handler ordering (Part IV, Chapter 3's Kafka partitioning) — wall-clock timestamps are not reliable, because two events on different machines with even slightly drifted clocks can be recorded with timestamps in the wrong relative order. The standard fix is to not rely on wall-clock time for ordering at all: Kafka's partition-level offset (a strictly increasing sequence number assigned by the broker, not by the producing machine's clock) is what actually guarantees ordering within a partition, exactly as described in Chapter 3 — this chapter makes explicit *why* that mechanism, rather than event timestamps, is the one to trust.

For cases needing causal ordering across multiple aggregates without a shared broker-assigned sequence, vector clocks or hybrid logical clocks (HLC) are the standard academic and increasingly practical answer — they combine a logical counter with wall-clock time to get both rough real-time meaning and a reliable causal ordering guarantee, at the cost of real implementation complexity most booking systems don't need to take on directly (this is typically handled by the underlying database/streaming platform, e.g., CockroachDB's HLC-based transaction ordering, rather than application code implementing its own).

### Practical mitigations

| Mitigation | Addresses |
|---|---|
| NTP (or better, PTP for tighter sync) on all servers | Keeps drift small (sub-millisecond to low-millisecond) under normal conditions |
| Never trust a client-supplied timestamp for anything authoritative | A customer's device clock can be wildly wrong or manipulated; always timestamp authoritative events server-side |
| Use database-assigned timestamps/sequence numbers for ordering, not application-server clocks | The database (or broker) has one clock/sequence source, eliminating cross-machine drift for that specific comparison |
| Add a safety margin to TTLs used for correctness-critical locks | Reduces (doesn't eliminate) the chance that drift plus a process pause together exceed the TTL |

The "never trust a client-supplied timestamp" rule connects directly to something worth stating plainly: a Hold's `expiresAt` should always be computed server-side at creation time (`now() + ttl`, using the server's clock), never accepted from the client — this is both a clock-drift concern and, separately, a basic security concern (a malicious client could otherwise supply an artificially extended expiry).

### Clock drift and idempotency keys

A subtle interaction: if an idempotency key's uniqueness window is implemented with a TTL (rather than permanent storage), clock drift on the server processing the expiry check could cause a key to be treated as expired slightly earlier or later than intended, in rare edge cases allowing a very-late retry to be treated as a new, distinct request. In practice, permanent (or very long-retention) storage of idempotency keys, rather than a short TTL, sidesteps this entirely — the tradeoff is storage growth, mitigated by archiving keys older than any plausible retry window rather than expiring them precisely.

## Model / Design

```java
public class Hold {
    public static Hold create(Duration ttl, Clock serverClock) {
        Instant expiresAt = Instant.now(serverClock).plus(ttl);  // always server-side, never client-supplied
        return new Hold(HoldId.generate(), expiresAt);
    }
}
```

Injecting `Clock` explicitly (rather than calling `Instant.now()` directly) is a small but real practice worth naming: it makes time-dependent logic testable (a test can supply a fixed or advancing fake clock) without needing to sleep real wall-clock time in test suites — a pattern broadly useful whenever correctness depends on time comparisons, which, as this chapter has shown, is more often than it first appears in a booking system.

## Tradeoffs

| Approach | Wall-clock timestamps for ordering | Broker/database-assigned sequence numbers |
|---|---|---|
| Reliability | Vulnerable to cross-machine clock drift | Reliable — one authoritative source |
| Availability | Works even without a central sequencer | Requires the broker/DB to be the arbiter |
| Recommendation | Avoid for correctness-critical ordering | Default — this is what Kafka partition offsets and DB transaction IDs already give you |

## Interview Angle

- "How do you know which event happened first across two services?" — the strong answer names broker-assigned sequence numbers (Kafka offsets) or database transaction ordering, explicitly rejecting wall-clock timestamps as the mechanism, with the drift reasoning from this chapter.
- A good, concrete detail to volunteer: Hold expiry timestamps must always be computed server-side, never trusted from a client — this is a small detail that signals real security and correctness awareness simultaneously.

## Key Takeaways

- Clock drift between machines is real and small under normal NTP-synchronized conditions, but it erodes exactly the safety margins that TTLs (locks, holds) depend on — compounding, not separate from, the lock-expiry-vs-pause hazard from Chapter 3.
- Never trust client-supplied timestamps for anything authoritative; compute expiry and other time-sensitive fields server-side.
- For event ordering across machines, use broker-assigned sequence numbers or database transaction ordering, not wall-clock timestamps compared across different machines' clocks.
- Injecting a `Clock` dependency rather than calling `Instant.now()` directly makes time-dependent domain logic testable without real-time sleeps.
- Part IV is complete. Next: [Part V, Chapter 1 — Strategy Pattern](../../part-5-design-patterns/01-strategy-pattern/README.md) begins the patterns part, applying reusable code shapes to the problems just covered.
