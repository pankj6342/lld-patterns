# Interview Checklist

> A pre-flight list to run through before declaring a booking-system design finished.

**Depends on:** all of Parts I-VI

## Modeling

- [ ] Named the resource and classified it (identity-specific vs. fungible) — [Part I, Ch. 3-4](../../part-1-foundations/03-classification-framework/README.md)
- [ ] Chosen an inventory model matching the resource's time model (counter, calendar, unit-ledger) — [Part I, Ch. 5](../../part-1-foundations/05-inventory-models/README.md)
- [ ] Stated explicitly whether Reservation and Allocation happen together or are deferred, and why — [Part I, Ch. 7](../../part-1-foundations/07-reservation-vs-allocation/README.md)
- [ ] Drawn aggregate boundaries — what's inside the Reservation aggregate vs. referenced by ID — [Part II, Ch. 1](../../part-2-domain-model/01-entities-aggregates-relationships/README.md)
- [ ] Decided whether a Hold stage is needed, based on contention — [Part I, Ch. 2-3](../../part-1-foundations/02-universal-booking-lifecycle/README.md)

## Concurrency

- [ ] Identified the specific race condition (check-then-act) and named the atomic fix — [Part IV, Ch. 1](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md)
- [ ] Chosen optimistic or pessimistic locking with a stated criterion, not a default — [Part IV, Ch. 2](../../part-4-distributed-systems/02-locking-strategies/README.md)
- [ ] Named a database-level backstop (exclusion/unique constraint or guarded `UPDATE...WHERE`) — [Part II, Ch. 4-5](../../part-2-domain-model/04-allocation/README.md)

## Availability and caching

- [ ] Distinguished cached/search-time availability from authoritative/commit-time availability — [Part I, Ch. 6](../../part-1-foundations/06-availability/README.md)
- [ ] Stated the cache invalidation strategy and its staleness tolerance — [Part III, Ch. 9](../../part-3-architecture/09-caching/README.md)

## Failure and consistency

- [ ] Addressed what happens if a step in a multi-step flow fails partway (saga/compensation) — [Part IV, Ch. 5](../../part-4-distributed-systems/05-saga-and-outbox/README.md)
- [ ] Named the idempotency mechanism for any retryable write — [Part IV, Ch. 8](../../part-4-distributed-systems/08-failure-recovery-and-idempotency/README.md)
- [ ] Stated the consistency model per component, not for the whole system — [Part IV, Ch. 6](../../part-4-distributed-systems/06-cap-theorem-and-consistency/README.md)

## API and operations

- [ ] Idempotency-Key on mutating endpoints — [Part III, Ch. 6](../../part-3-architecture/06-api-design/README.md)
- [ ] Distinguished 409 (conflict) from 422 (business rule) from 400 (malformed) — [Part III, Ch. 6](../../part-3-architecture/06-api-design/README.md)
- [ ] Named the background jobs needed (hold expiry, reminders, reconciliation) — [Part III, Ch. 10](../../part-3-architecture/10-background-jobs-and-scaling/README.md)

## Scaling

- [ ] Identified the actual bottleneck (usually Availability reads) and its scaling lever — [Part III, Ch. 10](../../part-3-architecture/10-background-jobs-and-scaling/README.md)
- [ ] If sharding was proposed, confirmed the sharding key keeps a resource unit's allocations together — [Part III, Ch. 10](../../part-3-architecture/10-background-jobs-and-scaling/README.md)

## Patterns

- [ ] Every design pattern used is justified by a present, real need — not applied reflexively — [Part V, all chapters](../../part-5-design-patterns/01-strategy-pattern/README.md)

## Honesty

- [ ] Explicitly named what the design does NOT handle yet, or what would need to change to handle it (e.g., "this doesn't yet address multi-currency pricing") — this is a stronger signal than pretending completeness.

## Key Takeaways

- This checklist is a closing pass, not a design procedure — use the [Decision Tree](../01-decision-tree/README.md) to actually build the design, then this list to verify nothing load-bearing was skipped.
- The "Honesty" item matters more than it looks — explicitly scoping what's out of bounds is a senior-level signal, not a weakness.
- Next: [How to Think in the Interview](../06-how-to-think-in-the-interview/README.md) closes the book with guidance on pacing and structuring the conversation itself, not just the technical content.
