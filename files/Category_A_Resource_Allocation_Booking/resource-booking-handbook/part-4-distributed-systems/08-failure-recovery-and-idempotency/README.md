# Failure Recovery and Idempotency

> Idempotency has been previewed in Payment, API design, event handlers, and the outbox pattern. This chapter gives it one precise, general definition and shows the complete set of mechanisms that implement it.

**Depends on:** [Saga and Outbox](../05-saga-and-outbox/README.md), [Part II — Payment](../../part-2-domain-model/11-payment/README.md), [Part III — API Design](../../part-3-architecture/06-api-design/README.md)
**Used by:** [Retries, DLQ, and Backpressure](../09-retries-dlq-and-backpressure/README.md)

## Core Idea

An operation is idempotent if executing it multiple times produces the same effect as executing it once. In a distributed system, every operation that can be retried — and nearly every operation can be, because networks fail, processes crash, and messages get redelivered — must be idempotent, or retries themselves become a source of bugs indistinguishable from the original failure they were meant to fix.

## Concept

### Why "at least once" is the honest default

Distributed systems cannot generally achieve reliable exactly-once delivery end-to-end without cooperation from the receiver (this is a fundamental result, not an engineering oversight) — a sender that doesn't get an acknowledgment cannot distinguish "the request was lost" from "the response was lost," and the safe choice is always to retry, which risks duplicate delivery. Every mechanism introduced so far in this book that touches retries — Kafka consumers (Chapter 3), saga steps (Chapter 5), outbox relays (Chapter 5), API clients (Part III, Chapter 6) — inherits this reality. Idempotency is how the *receiver* makes at-least-once delivery behave like exactly-once from the domain's point of view.

### The three implementation mechanisms, consolidated

This book has shown three concrete idempotency mechanisms across earlier chapters; this is where they're named as a set:

1. **Idempotency keys with a uniqueness constraint** (Part II, Chapter 11's `payments.idempotency_key UNIQUE`; Part III, Chapter 6's `idempotency_keys` table) — the caller supplies a key; the receiver's database rejects a duplicate insert, and application logic returns the original result instead of reprocessing.
2. **Natural idempotency via guard conditions** (Part III, Chapter 10's `UPDATE ... WHERE status = 'HELD'`) — the operation itself is written so that re-running it against already-processed data has no effect, with no separate key needed.
3. **State-check guards in event handlers** (Part II, Chapter 12's `if (reservation.status() == RESERVED)`) — the handler checks whether the effect has already been applied before applying it again.

```mermaid
flowchart TD
    Retry[Retry / redelivered request] --> Check{Which mechanism?}
    Check -->|Client-supplied key| KeyLookup[Look up existing result by key; return it if found]
    Check -->|Guard-conditioned write| GuardedWrite[WHERE clause naturally no-ops on already-applied state]
    Check -->|Event handler| StateGuard[Check current state before applying effect]
```

### Choosing the right mechanism

Idempotency keys are necessary when the operation has no natural way to detect "this exact request was already processed" from its own parameters (e.g., "charge $50" gives no signal about whether it's a retry or a second, legitimate $50 charge — only the caller-supplied key distinguishes them). Guard conditions and state checks are sufficient, and simpler, when the operation is naturally idempotent by what it's changing (setting a status forward, decrementing a counter with a floor) — no extra key infrastructure needed.

### Recovery after partial failure — the saga-completion problem

If a process crashes mid-saga (Chapter 5) — payment succeeded, allocation call was in flight — recovery means resuming from a known point, not restarting from scratch (which could double-charge) and not silently abandoning the saga (which leaves the customer's money taken but nothing allocated). This requires the saga's own progress to be durably recorded (a `saga_state` row updated at each step, checked on recovery) so a recovery process can determine "payment succeeded, allocation not yet attempted" and resume exactly there.

```sql
CREATE TABLE saga_state (
    saga_id       UUID PRIMARY KEY,
    reservation_id UUID NOT NULL,
    current_step  VARCHAR(32) NOT NULL,   -- 'PAYMENT_PENDING', 'PAYMENT_DONE', 'ALLOCATION_DONE', ...
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

A recovery sweep (a background job, Part III Chapter 10's pattern) periodically finds sagas stuck in a non-terminal state for longer than expected and resumes or compensates them — this is the operational safety net that makes sagas trustworthy in production, not just correct in the happy-path diagram from Chapter 5.

## Model / Design

```java
public class IdempotentPaymentService {
    public PaymentResult charge(Money amount, String idempotencyKey) {
        Optional<Payment> existing = paymentRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return PaymentResult.from(existing.get());  // return prior result, do not recharge
        }
        try {
            Payment payment = Payment.initiate(invoiceId, amount, idempotencyKey);
            paymentRepository.save(payment);   // UNIQUE constraint on idempotency_key backs this up
            return doCharge(payment);
        } catch (DuplicateKeyException e) {
            // race: another concurrent request with the same key won; fetch and return its result
            return PaymentResult.from(paymentRepository.findByIdempotencyKey(idempotencyKey).orElseThrow());
        }
    }
}
```

The `catch (DuplicateKeyException e)` branch matters: even with an initial `findByIdempotencyKey` check, a genuine race (two requests with the same key arriving at nearly the same instant) can both pass the check before either inserts — the database's own unique constraint is what ultimately resolves the race, and the catch block handles the losing side gracefully instead of surfacing an error to the caller.

## Tradeoffs

| Mechanism | Overhead | When required |
|---|---|---|
| Idempotency key + unique constraint | Extra column, extra lookup | Operations with real-world side effects with no natural idempotence (charges, external API calls) |
| Guard-conditioned writes | None beyond normal `WHERE` clause discipline | State transitions that are naturally monotonic or floor/ceiling-bounded |
| State-check in handlers | Small — one extra check per handler | All event-driven reactions (Part II, Chapter 12) |

## Interview Angle

- "What happens if the client retries a request after a timeout, and the original request actually succeeded?" is the single most common idempotency probe in booking-system interviews — the expected answer names the idempotency-key mechanism and, ideally, the race-condition subtlety in the catch block above.
- "How do you recover from a crash mid-saga?" — the expected answer references durable saga-state tracking and a recovery sweep, not "the saga just retries from the start," which risks double-charging or double-allocating.

## Key Takeaways

- At-least-once delivery is the honest default for any distributed operation; idempotency is what makes retries safe rather than a new source of bugs.
- Three mechanisms cover essentially every case: idempotency keys with a uniqueness constraint, guard-conditioned writes, and state-check guards in event handlers — pick based on whether the operation is naturally idempotent.
- Saga recovery requires durable progress tracking (a saga-state table) and a recovery sweep — without this, a crash mid-saga is unrecoverable except by risky guesswork.
- Next: [Retries, DLQ, and Backpressure](../09-retries-dlq-and-backpressure/README.md) covers what happens when idempotent operations still keep failing.
