# Concurrency Checklist

Consolidated from [Part IV](../part-4-distributed-systems/01-concurrency-and-double-booking/README.md) in full.

## Diagnosing the race

- [ ] The specific check-then-act sequence that could race has been identified explicitly
- [ ] Confirmed whether the resource is counter-based, calendar-bucket-based, or unit-ledger-based (determines the correct fix)

## Choosing a mechanism

- [ ] Counter-based inventory: guarded single-statement `UPDATE ... WHERE committed_count < total_capacity` used, not separate read-then-write
- [ ] Unit-ledger inventory: `EXCLUDE USING gist` (duration) or `UNIQUE` (instant) constraint present as the authoritative defense
- [ ] Locking strategy (optimistic vs. pessimistic) chosen based on stated contention level, not a default
- [ ] Locking granularity matches the smallest unit whose consistency actually matters — not over-broad

## Distributed coordination

- [ ] Redis distributed locks (if used) are not the sole defense against double-booking — a database-level constraint remains authoritative
- [ ] Fencing tokens used if a distributed lock's correctness matters beyond a work-avoidance optimization
- [ ] Kafka/event-bus consumers partition by aggregate ID to preserve per-aggregate ordering

## Idempotency

- [ ] Every retryable operation uses one of: idempotency key + unique constraint, guard-conditioned write, or state-check in handler
- [ ] Idempotency keys are stored durably (not short-TTL) to avoid clock-drift-related edge cases

## Sagas and multi-step workflows

- [ ] Multi-aggregate workflows have explicit compensating actions defined for every step that can fail after a prior step committed
- [ ] Saga progress is durably tracked (saga-state table) to support recovery after a crash
- [ ] Orchestration used for 3+ step workflows; choreography reserved for simple 2-step reactions

## Consistency

- [ ] CP chosen explicitly for the Allocation/Payment commit path
- [ ] AP chosen explicitly for search/browse and notification delivery
- [ ] Read-your-own-writes addressed for the "I just booked it but it still shows available" case

## Resilience

- [ ] Exponential backoff with jitter used for retries, not fixed-delay
- [ ] Circuit breakers present for calls to external dependencies (payment gateways, third-party channels)
- [ ] Dead letter queue with alerting present for exhausted retries — never silent drop
- [ ] Backpressure strategy defined for overload scenarios (reject, shed, or rate-limit)

## Time

- [ ] All authoritative timestamps (hold expiry, lock TTLs) computed server-side, never trusted from a client
- [ ] Event ordering relies on broker-assigned sequence numbers or DB transaction order, not cross-machine wall-clock comparison

Full reasoning: [Part IV, Chapters 1-10](../part-4-distributed-systems/01-concurrency-and-double-booking/README.md).
