# Out-of-Order and Duplicate Event Handling

> A duplicate and a reordering are different failures with different symptoms, and idempotency alone only fixes the first one.

**Depends on:** [Race Conditions on Concurrent Transitions](../01-race-conditions-on-concurrent-transitions/README.md), [Idempotent Transition Handling](../04-idempotent-transition-handling/README.md), [Event Sourcing for State History](../05-event-sourcing-for-state-history/README.md), [Recovery After Crash Mid-Transition](../08-recovery-after-crash-mid-transition/README.md), [Part II — Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Part II — Guard](../../part-2-domain-model/05-guard/README.md)
**Used by:** [Clock-Driven Transitions and Drift](../10-clock-driven-transitions-and-drift/README.md)

## Core Idea

[Idempotent Transition Handling](../04-idempotent-transition-handling/README.md) solved *duplication*: the same Trigger delivered twice. It did not solve *reordering*: two different Triggers, each delivered exactly once, arriving at the Context in the wrong order. A network that reorders `cancel` and `complete` produces no duplicate for a dedup table to catch, yet applying them in arrival order rather than intended order can resurrect a cancelled Trip as completed. The defense is structural, not a table: a Guard that checks the Context's *current State* rather than trusting that a Trigger's arrival implies its precondition still holds, plus a sequence number that lets a Guard distinguish "this is stale" from "this is next."

## Concept

### Two failures that look similar and are not

A duplicate Trigger is the *same* logical event, delivered more than once, carrying the same idempotency key. A reordered Trigger is a *different* logical event, delivered exactly once, arriving later or earlier than a human would expect relative to another event for the same Context.

```mermaid
flowchart TD
    subgraph DUP["Duplication"]
        D1["complete(trip42, key=abc)"] --> D2["network retransmits"]
        D2 --> D3["complete(trip42, key=abc)"]
        D3 --> D4["Same key. Dedup table catches it."]
    end
    subgraph REORDER["Reordering"]
        R1["driver sends complete(trip42)"] --> R2["rider sends cancel(trip42)<br/>moments earlier, but arrives later"]
        R2 --> R3["Different keys. No dedup table<br/>will ever flag this pair."]
    end
```

This matters because the two failures need different machinery, and a system that ships only a dedup table has solved half the problem while believing it solved all of it. The remainder of this chapter is about the half a dedup table cannot see.

### Why reordering happens even with reliable delivery

Reordering does not require an unreliable network. It is a consequence of any system where messages can travel independent paths with independent latency, which describes almost every distributed Trigger source:

- Two microservices each publish a Trigger for the same Context to a shared queue; the queue delivers per-partition ordering but the two services may be on different partitions.
- A mobile client goes offline mid-Trip, queues a `cancel` locally, reconnects, and flushes its queue — arriving well after a `complete` sent moments ago by the driver's continuously-connected device.
- A load balancer routes retries of one Trigger to a different backend instance than the original attempt, and that instance's outbound call to the Context service races a different, later Trigger already in flight.
- A Kafka consumer group rebalances mid-processing; an in-flight message is redelivered to a new consumer while a *later* message that a different partition's consumer already finished is committed first.

None of these require a bug. They are what "distributed" means. A design that assumes Triggers for one Context arrive in the order they were produced is a design that assumes a guarantee the transport does not make — see [Part IV — Ordering Guarantees](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-4-distributed-systems/04-ordering-guarantees/README.md) in the sibling Event/Notification handbook for the transport-side version of this same problem; this chapter is its Guard-side counterpart.

### The defense: check State, not arrival order

The single load-bearing idea in this chapter is that a Guard's job was never "is this the next expected Trigger" — it was always, since [Part I — Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md), "does the current State permit this Trigger." A Guard that correctly re-checks current State on every attempt is *already* immune to a wide class of reordering, for free, because a Trigger that arrives after the Context has moved past its applicable State is rejected as an Invalid Transition regardless of why it arrived late.

```mermaid
sequenceDiagram
    autonumber
    participant D as Driver app
    participant R as Rider app (was offline)
    participant T as Trip (Context)

    D->>T: complete(trip42)
    T->>T: status = IN_PROGRESS -> Guard [IN_PROGRESS] holds -> apply
    T->>T: status = COMPLETED, version = 5
    Note over R: rider's queued cancel(trip42),<br/>sent BEFORE complete, arrives AFTER
    R->>T: cancel(trip42)
    T->>T: Guard checks: is status in {REQUESTED, DRIVER_ASSIGNED, IN_PROGRESS}?
    T->>T: status = COMPLETED -> Guard fails
    T-->>R: 422 InvalidTransitionException — Trip already completed
```

No sequence number, no vector clock, no dedup table participated in rejecting the late `cancel`. The Guard's ordinary job — verify current State before applying a Transition — is sufficient, provided the Guard is evaluated against the Context's *live, just-read* State inside the same optimistic-locking attempt described in [Optimistic Locking with Version Columns](../02-optimistic-locking-with-version-columns/README.md), never against a cached or assumed State. This is why [Part I — Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md) insisted a Guard is a precondition on current State rather than a precondition on request order: that design choice, made for a different reason at the time, turns out to be most of the fix for reordering.

### Where State-checking alone is not enough

State-checking rejects a late Trigger whose target State the Context has already left. It does *not* help when two Triggers are both legal from the *same* current State and their relative order changes the outcome. The canonical case is two updates that are each individually valid but not commutative:

- `updateFare(trip42, amount=45.00)` followed by `updateFare(trip42, amount=52.00)` — arriving in the wrong order silently keeps the wrong fare, because both Transitions are `IN_PROGRESS → IN_PROGRESS` and neither Guard has anything to reject.
- `setDestination(trip42, addr=A)` and `setDestination(trip42, addr=B)`, both legal mid-trip, where the rider corrected a typo and the correction must win regardless of arrival order.

State-checking cannot catch this because there is no wrong *State* being entered — only a wrong *value* being written from a self-loop Transition. This needs a second mechanism: a per-Context, per-field sequence number carried by the Trigger and compared against the last-applied sequence number for that field, discarding any Trigger whose sequence number is not strictly greater.

```mermaid
flowchart TD
    T["Trigger arrives: updateFare(trip42, amount, seq)"] --> Q{"seq > trip.last_fare_update_seq?"}
    Q -->|yes| A["Apply: fare_amount = amount,<br/>last_fare_update_seq = seq"]
    Q -->|no| S["Stale — discard silently,<br/>respond 200 (idempotent no-op)"]
```

The sequence number here is produced by the *sender* at the moment the Trigger is created — a monotonic counter per Context maintained by whichever service issues fare updates — not by the receiver on arrival, since arrival order is exactly the thing that cannot be trusted. This is the same principle [Event Sourcing for State History](../05-event-sourcing-for-state-history/README.md) uses for its `sequence_no` column, applied here to a live field rather than to the Transition Log as a whole.

### Combining both defenses correctly

Duplication and reordering are independent axes, and a correct handler checks both, in the right order: reject duplicates first (cheap, no business logic needed), then check State-based legality, then check any field-level sequence numbers for self-loop Transitions.

```mermaid
flowchart TD
    IN["Trigger arrives"] --> D{"idempotency_key already<br/>seen for this Context?"}
    D -->|yes| RET["Return stored result — Ch4"]
    D -->|no| G{"Guard: does current<br/>status permit this Trigger?"}
    G -->|no| REJ["422 Invalid Transition"]
    G -->|yes| SEQ{"Self-loop Transition with a<br/>field sequence number?"}
    SEQ -->|"yes, and stale"| DISC["Discard as stale, 200 no-op"]
    SEQ -->|"yes, and current"| APP["Apply, record key + result"]
    SEQ -->|"no sequence check needed"| APP
```

### Code

```java
package com.handbook.statemachine.transition;

public sealed interface TriggerOutcome {
    record Applied(TripSnapshot resulting) implements TriggerOutcome { }
    record ReplayedResult(TripSnapshot original) implements TriggerOutcome { }   // Ch4: duplicate
    record DiscardedStale(String reason) implements TriggerOutcome { }          // this chapter: reordering
    record Rejected(String reason) implements TriggerOutcome { }                // Guard failed
}

public TriggerOutcome handle(UUID tripId, Trigger trigger) {
    // 1. Duplication check (Chapter 4) — cheapest, no business logic
    var existing = idempotencyStore.find(tripId, trigger.idempotencyKey());
    if (existing.isPresent()) {
        return new TriggerOutcome.ReplayedResult(existing.get().resultSnapshot());
    }

    return transactionally(() -> {
        Trip trip = tripRepository.findByIdForUpdate(tripId);

        // 2. State-based Guard — catches most reordering for free
        if (!trip.state().permits(trigger)) {
            return new TriggerOutcome.Rejected(
                "Trigger " + trigger.name() + " not valid from " + trip.status());
        }

        // 3. Field-level sequence check — for self-loop Transitions only
        if (trigger instanceof UpdateFareTrigger f) {
            if (f.sequenceNo() <= trip.lastFareUpdateSeq()) {
                return new TriggerOutcome.DiscardedStale(
                    "fare update seq " + f.sequenceNo() + " <= " + trip.lastFareUpdateSeq());
            }
        }

        TripSnapshot result = trip.apply(trigger);       // mutates status/fields, bumps version
        idempotencyStore.record(tripId, trigger.idempotencyKey(), result);
        transitionLog.append(tripId, trip.previousStatus(), trip.status(), trigger);
        return new TriggerOutcome.Applied(result);
    });
}
```

### Sequence numbers are per-field, not global, on purpose

A single global sequence number per Context is tempting and usually wrong, because it forces every Trigger producer to coordinate on one counter, which reintroduces the ordering problem it was meant to solve — two producers racing to issue the "next" number. Scoping the sequence number to the specific field or sub-concern it protects (`last_fare_update_seq`, `last_destination_update_seq`) lets each producer of that specific update maintain its own counter independently, since only updates to the *same* field are ever compared against each other. Transitions that change `status` do not need a sequence number at all — the State-based Guard already handles them, per the earlier section, because moving between named States is precisely the case the Guard was built for.

## Database

```sql
ALTER TABLE trips
    ADD COLUMN last_fare_update_seq       BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN last_destination_update_seq BIGINT NOT NULL DEFAULT 0;

-- The update is unconditionally safe to retry: a stale seq simply
-- matches zero rows rather than corrupting state.
UPDATE trips
   SET fare_amount = $3,
       last_fare_update_seq = $2,
       version = version + 1
 WHERE id = $1
   AND $2 > last_fare_update_seq;
-- Application code checks affected-row count: 0 means "discarded as stale",
-- not an error — the caller's Trigger was legitimate, just superseded.
```

```sql
-- Detecting how often reordering actually occurs in production —
-- a health metric, not just a defensive mechanism.
SELECT context_type, count(*) AS discarded_stale_count
  FROM trigger_audit
 WHERE outcome = 'DISCARDED_STALE'
   AND received_at > now() - interval '1 day'
 GROUP BY context_type
 ORDER BY discarded_stale_count DESC;
```

A `trigger_audit` row per discarded-stale event (distinct from the Transition Log, which only records *applied* Transitions) is worth keeping deliberately: a spike in discard rate for one Context type is an early signal of a misbehaving producer or a partition-key change that broke ordering assumptions elsewhere in the system.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Primary defense against reordering | Global sequence number per Context | State-based Guard + per-field sequence numbers | Guard-first; it is free (already required for correctness) and handles State-changing Triggers. Reserve sequence numbers for self-loop field updates only. |
| Where sequence numbers are scoped | One counter per Context | One counter per field/concern | Per-field. A global counter forces cross-producer coordination, recreating the problem. |
| Stale Trigger response | Reject with an error | Discard silently, `200` no-op | Discard silently for legitimately-superseded updates (fare correction); reject only when the *State* Guard fails. |
| Detecting reordering in production | Rely on absence of bug reports | A `trigger_audit` table logging discards | Log discards. Reordering rate is a health signal, and its absence in logs does not mean its absence in the network. |
| Ordering guarantee at the transport layer vs. the Guard layer | Solve ordering upstream (partition by Context id) | Solve it at the Guard regardless of transport guarantees | Do both — partition upstream to *reduce* reordering frequency, but never depend on a transport guarantee as the only defense, because consumer rebalances and multi-hop routing defeat it anyway. |

## Interview Angle

- The fastest way to distinguish a candidate who has only memorized "add idempotency keys" from one who has actually operated a distributed state machine is to ask: "your dedup table has zero hits, but the Trip still ended up in the wrong state — what happened?" The answer is reordering of two distinct Triggers, which no dedup table can ever catch.
- A strong candidate volunteers that a correctly-written State Guard already rejects a large class of reordering as a side effect of doing its ordinary job, before reaching for sequence numbers as a heavier tool.
- Probing follow-up: "what if both Triggers are legal from the same current State?" — this is the self-loop case, and per-field sequence numbers are the expected answer. A candidate proposing a global Context-wide sequence number should be asked how two independent producers would coordinate it, which usually reveals the idea does not actually work.
- "How would you detect that this is happening in production, not just defend against it?" — an audit table of discarded-stale events, distinct from the Transition Log, is the sign of someone who has run this in anger.

## Key Takeaways

- Duplication and reordering are different failures. Idempotency (Chapter 4) solves duplication; it does nothing for two distinct Triggers arriving in the wrong order.
- A Guard that checks current State — its ordinary job since Part I — already rejects a late Trigger whose target State the Context has left, with no extra machinery.
- State-checking cannot catch reordering between two Triggers that are both legal from the same current State; that requires a per-field, sender-assigned sequence number compared on write.
- Scope sequence numbers to the specific field or concern they protect, never globally per Context — a global counter reintroduces the coordination problem it was meant to remove.
- Check duplication first, then State legality, then field-level staleness — in that order, because each check is progressively more expensive and progressively narrower in what it catches.
- Log discarded-stale events separately from the Transition Log; their rate is an operational health signal for how often the transport is actually reordering traffic.
- Next: [Clock-Driven Transitions and Drift](../10-clock-driven-transitions-and-drift/README.md) covers the special case where the "Trigger" is a timer and the ordering problem becomes a clock-synchronization problem.
