# Optimization and Tradeoffs

> Every major tradeoff table from Parts I-VI, consolidated for fast lookup under interview time pressure.

**Depends on:** all of Parts I-VI

## Concurrency control

| | Optimistic locking | Pessimistic locking | DB constraint (exclusion/unique) |
|---|---|---|---|
| Best for | Low-to-medium contention, most operations | Sustained high contention on few rows | Any correctness-critical invariant, as a backstop |
| Cost | Retry on conflict | Blocking/waiting | None at read time; enforced at write |
| Reference | [Part IV, Ch. 2](../../part-4-distributed-systems/02-locking-strategies/README.md) | [Part IV, Ch. 2](../../part-4-distributed-systems/02-locking-strategies/README.md) | [Part II, Ch. 4](../../part-2-domain-model/04-allocation/README.md) |

## Allocation timing

| | Immediate | Deferred |
|---|---|---|
| Best for | Identity-specific resources, customer selects unit | Fungible resources, operational flexibility valued |
| Cost | No flexibility for reassignment | Extra fulfillment-time assignment step |
| Reference | [Part I, Ch. 7](../../part-1-foundations/07-reservation-vs-allocation/README.md) | [Part I, Ch. 7](../../part-1-foundations/07-reservation-vs-allocation/README.md) |

## Architecture

| | Modular monolith | Microservices |
|---|---|---|
| Best for | Default starting point; most systems | Concrete evidence of load/cadence/compliance/team-boundary mismatch |
| Cost | Shared fate, coupled deploys | Network calls replace function calls; needs sagas |
| Reference | [Part III, Ch. 3](../../part-3-architecture/03-monolith-vs-microservices/README.md) | same |

## Consistency

| | CP (strong) | AP (available, eventual) |
|---|---|---|
| Best for | Allocation/Payment commit path | Search/browse, notifications |
| Cost | Reduced availability under partition | Staleness window |
| Reference | [Part IV, Ch. 6](../../part-4-distributed-systems/06-cap-theorem-and-consistency/README.md) | same |

## Event coordination

| | Orchestration (saga) | Choreography |
|---|---|---|
| Best for | 3+ step workflows, complex compensation | Simple 2-step reactions |
| Cost | Central coordinator component | Scattered failure-path logic |
| Reference | [Part IV, Ch. 5](../../part-4-distributed-systems/05-saga-and-outbox/README.md) | same |

## Caching

| | TTL-only | TTL + event-driven invalidation |
|---|---|---|
| Best for | General availability caching | High-demand/scarce items where staleness is highly visible |
| Cost | Staleness window equal to TTL | Extra invalidation wiring |
| Reference | [Part III, Ch. 9](../../part-3-architecture/09-caching/README.md) | same |

## Idempotency mechanism

| | Idempotency key + unique constraint | Guard-conditioned write | State-check in handler |
|---|---|---|---|
| Best for | Side effects with no natural idempotence (charges) | Naturally monotonic/bounded state changes | All event-driven reactions |
| Reference | [Part IV, Ch. 8](../../part-4-distributed-systems/08-failure-recovery-and-idempotency/README.md) | same | same |

## Event sourcing

| | Conventional mutable row | Event sourcing |
|---|---|---|
| Best for | Most entities | Reservation/Payment where audit/dispute value is high |
| Cost | Separate audit mechanism needed if required | Projection complexity |
| Reference | [Part IV, Ch. 4](../../part-4-distributed-systems/04-event-sourcing/README.md) | same |

## Scheduling policy

| | First-fit | Best-fit/scoring | Batch/global optimization |
|---|---|---|---|
| Best for | Low-stakes assignment | Meaningful utilization/satisfaction gains | Interdependent assignments (dock scheduling) |
| Cost | Leaves value on the table | Scoring function tuning | Implementation complexity, external solvers |
| Reference | [Part III, Ch. 5](../../part-3-architecture/05-scheduling/README.md) | same | same |

## How to use this under time pressure

When an interviewer asks "why did you choose X over Y," reach for the specific row above, state the criterion (not just the conclusion), and connect it to the concrete system being designed — e.g., "optimistic locking here because most reservation edits don't contend with each other; I'd switch to pessimistic specifically for the last-few-units-of-a-flash-sale case."

## Key Takeaways

- Every tradeoff in this book resolves to a criterion, not a universal preference — cite the criterion, not just the choice.
- This table is a lookup aid; the reasoning behind each row lives in the linked chapter and should be understood, not memorized verbatim.
- Next: [Interview Checklist](../05-interview-checklist/README.md) gives a pre-flight list to run through before finalizing any design in an interview setting.
