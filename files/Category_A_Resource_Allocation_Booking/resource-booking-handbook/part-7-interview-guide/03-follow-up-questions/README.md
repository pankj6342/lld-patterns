# Follow-up Questions

> The probes interviewers reach for once your initial design is on the board — organized by what each one is actually testing.

**Depends on:** all of Parts I-VI

## Availability and concurrency probes

**"Two users click book on the last unit at the same time — what happens?"** Tests whether you understand the check-then-act race ([Part IV, Chapter 1](../../part-4-distributed-systems/01-concurrency-and-double-booking/README.md)). The answer must name an atomic mechanism (guarded `UPDATE`, exclusion constraint), not "we check availability first."

**"How fresh does the availability shown in search need to be?"** Tests the read-write asymmetry and cached-vs-authoritative split ([Part I, Chapter 6](../../part-1-foundations/06-availability/README.md); [Part III, Chapter 9](../../part-3-architecture/09-caching/README.md)). Answer: stale is fine for search, never for the commit-time check.

**"What if the cache and the database disagree?"** Tests whether the database is understood as the actual source of truth ([Part II, Chapter 7](../../part-2-domain-model/07-availability-entity/README.md)) and whether you have a reconciliation mechanism ([Part IV, Chapter 7](../../part-4-distributed-systems/07-inventory-synchronization/README.md)).

## Failure and retry probes

**"What if the payment succeeds but the allocation call times out?"** Tests saga/compensation understanding ([Part IV, Chapter 5](../../part-4-distributed-systems/05-saga-and-outbox/README.md)) and idempotency ([Part IV, Chapter 8](../../part-4-distributed-systems/08-failure-recovery-and-idempotency/README.md)). A correct answer distinguishes "the allocation call actually failed" from "we don't know if it failed" and explains how the system disambiguates (idempotency key, saga-state check) before deciding to retry or compensate.

**"What if the same webhook is delivered twice?"** Tests idempotent handler design ([Part II, Chapter 12](../../part-2-domain-model/12-state-machines/README.md)). Answer: guard conditions or dedupe ledger, never assume single delivery.

**"The service crashes mid-transaction — what state is the system in when it comes back?"** Tests whether you've thought about partial failure at all, and whether saga-state or transactional guarantees (Part II's aggregate boundaries) bound the blast radius.

## Scaling probes

**"This works for 100 requests/second — what breaks at 100,000?"** Tests whether your design's bottleneck is identified and whether you know the standard lever (caching, read replicas, sharding — [Part III, Chapter 10](../../part-3-architecture/10-background-jobs-and-scaling/README.md)). Naming Availability as the first thing to extract/scale/cache, with the load-asymmetry justification, is a strong answer.

**"How would you shard this?"** Tests whether you understand the exclusion-constraint/uniqueness guarantees only hold within a shard ([Part III, Chapter 10](../../part-3-architecture/10-background-jobs-and-scaling/README.md)) — the sharding key must keep a given resource unit's allocations together.

## Consistency probes

**"Is this system eventually consistent or strongly consistent?"** A trap if answered for the whole system at once. Correct response: per bounded context — CP for Allocation/Payment, AP for Search ([Part IV, Chapter 6](../../part-4-distributed-systems/06-cap-theorem-and-consistency/README.md)).

**"The customer says they booked it but the app still shows it as available — why?"** Tests read-your-own-writes awareness ([Part IV, Chapter 6](../../part-4-distributed-systems/06-cap-theorem-and-consistency/README.md)).

## Domain-shift probes

**"Now assume it's a hotel instead of a movie."** or **"Now assume high contention instead of low."** These are classification-axis flips ([Part I, Chapter 3](../../part-1-foundations/03-classification-framework/README.md)), not new problems — recognize them explicitly and re-walk the decision tree ([Part VII, Chapter 1](../01-decision-tree/README.md)) rather than starting from scratch.

**"What if two resources need to be booked together atomically?"** Tests multi-resource aggregate/saga reasoning ([Hospital case study](../../part-6-case-studies/06-hospital-and-doctor-appointments/README.md)).

## Pattern-justification probes

**"Why did you use [pattern X] here?"** Tests whether the pattern was applied because it fit a real, present need, or reflexively. The strongest answers name the specific problem (recurring variation, need for composability, need for retry/queueing) the pattern solves, per [Part V's "Where NOT to use" sections](../../part-5-design-patterns/01-strategy-pattern/README.md).

## Key Takeaways

- Most follow-up questions are testing whether your design was reasoned from first principles (this book's framework) or memorized — recognizing which axis or concept a question is probing lets you answer precisely instead of guessing.
- Domain-shift questions ("now assume X") are classification-axis flips, not new problems — say so explicitly.
- Next: [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md) compiles the tradeoff tables from across the book into one reference.
