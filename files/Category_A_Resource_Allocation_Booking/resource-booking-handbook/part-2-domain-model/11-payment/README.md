# Payment

> The entity recording what actually happened when trying to collect money — and why it must be modeled as a sequence of attempts, not a single fact.

**Depends on:** [Invoice](../09-invoice/README.md)
**Used by:** [Part IV — Saga and Outbox](../../part-4-distributed-systems/05-saga-and-outbox/README.md), [State Machines](../12-state-machines/README.md)

## Core Idea

Payment records one attempt to collect money against an Invoice — successful, failed, or pending — via some external payment provider. It is modeled as potentially many records per Invoice (retries, partial payments, refunds) rather than a single payment fact, because real payment processing is inherently unreliable and asynchronous: gateways time out, cards get declined and retried, and refunds happen well after the original charge.

## Responsibilities

Payment owns: the amount attempted, the provider reference (so retries and webhooks can be correlated), and its own status independent of Invoice's aggregate status. It does not decide business logic about what's owed (Invoice's job) — it only reports what happened when trying to collect a specific amount.

## Fields

| Field | Type | Notes |
|---|---|---|
| `id` | `PaymentId` | |
| `invoiceId` | `InvoiceId` | |
| `amount` | `Money` | |
| `provider` | `String` | e.g. "stripe", "adyen" |
| `providerReference` | `String` | External transaction ID, used for idempotency and webhook correlation |
| `status` | `PENDING` \| `SUCCEEDED` \| `FAILED` \| `REFUNDED` | |
| `idempotencyKey` | `String` | Client-supplied, prevents duplicate charge on retry |

## Relationships

```mermaid
erDiagram
    INVOICE ||--o{ PAYMENT : "one or more attempts"
```

## Model / Design

```java
public class Payment {
    private final PaymentId id;
    private final InvoiceId invoiceId;
    private final Money amount;
    private final String idempotencyKey;
    private PaymentStatus status;
    private String providerReference;

    public static Payment initiate(InvoiceId invoiceId, Money amount, String idempotencyKey) {
        Payment p = new Payment(PaymentId.generate(), invoiceId, amount, idempotencyKey);
        p.status = PaymentStatus.PENDING;
        return p;
    }

    public void markSucceeded(String providerReference) {
        this.providerReference = providerReference;
        this.status = PaymentStatus.SUCCEEDED;
        // domain event: PaymentSucceeded — Invoice.recordPayment() reacts to this
    }

    public void markFailed(String reason) {
        this.status = PaymentStatus.FAILED;
        // domain event: PaymentFailed — Reservation may release Hold depending on policy
    }
}
```

The `idempotencyKey` field is not optional detail — it's the mechanism that makes retrying a payment request safe. If a client times out waiting for a response and retries with the same key, the payment provider (and this entity, mirroring it) must recognize the retry and avoid double-charging. This is elaborated fully in [Part IV, Chapter 8 (Idempotency)](../../part-4-distributed-systems/08-failure-recovery-and-idempotency/README.md).

## Database

```sql
CREATE TABLE payments (
    id                  UUID PRIMARY KEY,
    invoice_id          UUID NOT NULL REFERENCES invoices(id),
    amount              NUMERIC(12,2) NOT NULL,
    provider            VARCHAR(32) NOT NULL,
    provider_reference  VARCHAR(255),
    status              VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    idempotency_key     VARCHAR(64) NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    UNIQUE (idempotency_key)   -- enforces retry-safety at the DB level
);

CREATE INDEX idx_payments_invoice ON payments(invoice_id);
```

The `UNIQUE (idempotency_key)` constraint is what actually guarantees retry-safety — a duplicate request with the same key fails to insert a second row, and application logic treats that unique-violation as "this was already processed," returning the original result rather than a new charge.

## Common Mistakes

- **Treating Payment as a single mutable fact on Invoice** ("invoice.paid = true") instead of a sequence of attempt records — makes partial payments, retries, and refunds impossible to represent correctly.
- **Skipping idempotency keys** — under network retries (a very normal occurrence with payment gateways, which often have higher latency and timeout rates than internal services), this directly causes duplicate charges.
- **Updating Reservation directly from a payment webhook handler** instead of publishing a domain event that Reservation/Invoice react to — creates tight coupling between an external, less-trusted integration point and core domain state.

## Tradeoffs

| Decision | Synchronous payment capture (block until provider responds) | Asynchronous (webhook-driven) capture |
|---|---|---|
| Simplicity | Simpler control flow | Requires webhook handling, reconciliation for missed webhooks |
| Reliability | Vulnerable to client timeout during a slow provider response | More resilient — provider's own retry/webhook guarantees apply |
| Recommendation | Async for anything beyond a trivial prototype — payment providers are external systems and should be treated with the same suspicion as any unreliable network dependency |

## Interview Angle

- "How do you prevent double-charging on a network retry?" is a direct probe for idempotency keys — naming the unique constraint at the database level, not just "checking in application code," is the stronger answer.
- Payment as a saga step (this Payment entity is typically one step in a larger saga spanning Reservation → Allocation → Payment → Ticket) is worth naming explicitly — full treatment in [Part IV, Chapter 5](../../part-4-distributed-systems/05-saga-and-outbox/README.md).

## Key Takeaways

- Payment is a sequence of attempt records against an Invoice, not a single boolean fact — this is what makes partial payments, retries, and refunds representable.
- Idempotency keys, enforced with a database unique constraint, are the concrete mechanism preventing duplicate charges under retry.
- Payment status changes should be published as domain events for Invoice/Reservation to react to, not written directly by webhook handlers reaching into other aggregates.
- Next: [State Machines](../12-state-machines/README.md) closes Part II by consolidating every entity's lifecycle into one coherent view.
