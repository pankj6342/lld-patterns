# Decision Trees

This expands on [Part VII, Chapter 1's](../part-7-interview-guide/01-decision-tree/README.md) main classification tree with additional, narrower decision trees for specific recurring choices.

## Tree 1: Classification (primary tree)

See [Part VII, Chapter 1](../part-7-interview-guide/01-decision-tree/README.md) for the full walkthrough. Summary form:

```
Identity-specific or fungible? 
  -> Time model (instant/duration/recurring)?
    -> Contention level?
      -> Allocation timing (immediate/deferred)?
        -> Multi-resource atomicity needed?
          -> Consistency model per component?
```

## Tree 2: Concurrency mechanism choice

```mermaid
flowchart TD
    A[Is the resource counter-based,
calendar-bucket, or unit-ledger?] --> B{Counter or
calendar-bucket?}
    B -->|Yes| C[Guarded single-statement
UPDATE ... WHERE]
    B -->|No, unit-ledger| D{Time model?}
    D -->|Instant| E[UNIQUE constraint
on unit+time-point]
    D -->|Duration| F[EXCLUDE USING gist
on unit+time-range]
    C --> G{Contention level?}
    E --> G
    F --> G
    G -->|High, sustained, few rows| H[Add pessimistic locking
SELECT FOR UPDATE]
    G -->|Low-medium, general case| I[Optimistic locking
version column]
```

Reference: [Part IV, Chapters 1-2](../part-4-distributed-systems/01-concurrency-and-double-booking/README.md).

## Tree 3: CAP/consistency choice per component

```mermaid
flowchart TD
    A[Which component?] --> B{Allocation or
Payment commit path?}
    B -->|Yes| C[CP: refuse rather than
risk inconsistent commit]
    B -->|No| D{Search, browse,
or notification delivery?}
    D -->|Yes| E[AP: serve stale rather
than be unavailable]
    D -->|No, other| F{Does this read gate
a subsequent write?}
    F -->|Yes| C
    F -->|No| E
```

Reference: [Part IV, Chapter 6](../part-4-distributed-systems/06-cap-theorem-and-consistency/README.md).

## Tree 4: Allocation timing choice

```mermaid
flowchart TD
    A[Does the customer or any downstream
process need the specific unit's identity
before the moment of consumption?] -->|Yes| B[Immediate allocation]
    A -->|No| C[Deferred allocation]
    C --> D{Does deferring provide
real operational benefit?
e.g. reassignment flexibility}
    D -->|Yes| E[Confirmed: defer to
fulfillment/check-in]
    D -->|No benefit, just convention| F[Reconsider - immediate
may be simpler with no real cost]
```

Reference: [Part I, Chapter 7](../part-1-foundations/07-reservation-vs-allocation/README.md).

## Tree 5: Architecture split decision

```mermaid
flowchart TD
    A[Bounded contexts identified?] -->|No| B[Stop - draw bounded
contexts first]
    A -->|Yes| C{Concrete evidence of:
load asymmetry, release
cadence mismatch, compliance
isolation, or team boundary?}
    C -->|No| D[Stay in modular monolith]
    C -->|Yes, which context?| E{Load asymmetry -
usually Availability}
    E -->|Yes| F[Extract as first
service candidate]
    C -->|Compliance - usually Payment| G[Extract for
isolation, not load]
```

Reference: [Part III, Chapter 3](../part-3-architecture/03-monolith-vs-microservices/README.md).

## Tree 6: Scheduling policy tier choice

```mermaid
flowchart TD
    A[Are assignment decisions
independent of each other?] -->|Yes| B{Is there meaningful
value in optimizing the
assignment, not just filling it?}
    B -->|No| C[First-fit]
    B -->|Yes| D[Best-fit / scoring]
    A -->|No, interdependent
e.g. sequencing matters| E[Batch / global optimization]
```

Reference: [Part III, Chapter 5](../part-3-architecture/05-scheduling/README.md).

## How these trees relate

Tree 1 is the entry point for any new system. Trees 2-6 are zoom-ins invoked once Tree 1 has surfaced the relevant question — e.g., Tree 1 asking "allocation timing?" hands off to Tree 4 for the detailed reasoning, and "concurrency?" hands off to Tree 2. Use Tree 1 to navigate, and the others as the detailed justification once you're at that specific decision point.
