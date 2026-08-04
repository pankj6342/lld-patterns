# Invoice

> The financial record of a reservation — line items, taxes, and why Invoice must be able to outlive and diverge from the Reservation it originated from.

**Depends on:** [Reservation Item](../03-reservation-item/README.md), [Ticket](../08-ticket/README.md)
**Used by:** [Promotion and Addon](../10-promotion-and-addon/README.md), [Payment](../11-payment/README.md)

## Core Idea

Invoice is the entity recording what is owed and what has been paid for a Reservation. It's separate from Reservation because financial records have different integrity, retention, and correction requirements than reservation state — an invoice might be corrected (a billing adjustment) long after the reservation itself is `CONFIRMED` and immutable in every other respect, and tax/accounting rules typically require invoices to never be deleted or overwritten, only amended via new records.

## Responsibilities

Invoice owns: line items mirroring (but not identical to) `ReservationItem`s, tax calculation, discounts/promotions applied (Chapter 10), and the running total owed vs. paid. It does not own the payment transaction itself (Payment's job, Chapter 11) — Invoice says what's owed; Payment says what actually happened when collecting it.

## Fields

| Field | Type | Notes |
|---|---|---|
| `id` | `InvoiceId` | |
| `reservationId` | `ReservationId` | |
| `lineItems` | `List<InvoiceLineItem>` | Snapshotted from ReservationItems + promotions/addons |
| `subtotal`, `tax`, `discount`, `total` | `Money` | |
| `amountPaid` | `Money` | Updated as Payments settle |
| `status` | `DRAFT` \| `ISSUED` \| `PAID` \| `PARTIALLY_PAID` \| `VOID` | |

## Relationships

```mermaid
erDiagram
    RESERVATION ||--|| INVOICE : "financial record of"
    INVOICE ||--o{ INVOICE_LINE_ITEM : contains
    INVOICE ||--o{ PAYMENT : "settled by"
```

## Model / Design

```java
public class Invoice {
    private final InvoiceId id;
    private final ReservationId reservationId;
    private final List<InvoiceLineItem> lineItems = new ArrayList<>();
    private Money discount = Money.ZERO;
    private Money amountPaid = Money.ZERO;
    private InvoiceStatus status;

    public Money total() {
        Money subtotal = lineItems.stream().map(InvoiceLineItem::amount).reduce(Money.ZERO, Money::add);
        Money afterDiscount = subtotal.subtract(discount);
        return afterDiscount.add(afterDiscount.multiply(TAX_RATE));
    }

    public void recordPayment(Money amount) {
        amountPaid = amountPaid.add(amount);
        status = amountPaid.isGreaterOrEqual(total()) ? InvoiceStatus.PAID : InvoiceStatus.PARTIALLY_PAID;
    }

    public Money balanceDue() { return total().subtract(amountPaid); }
}
```

`recordPayment` is deliberately additive-only: Invoice never has its `amountPaid` set directly, only incremented, because payments can arrive in multiple installments (partial payment plans) or be split across payment methods.

## Database

```sql
CREATE TABLE invoices (
    id              UUID PRIMARY KEY,
    reservation_id  UUID NOT NULL REFERENCES reservations(id),
    subtotal        NUMERIC(12,2) NOT NULL,
    discount        NUMERIC(12,2) NOT NULL DEFAULT 0,
    tax             NUMERIC(12,2) NOT NULL,
    total           NUMERIC(12,2) NOT NULL,
    amount_paid     NUMERIC(12,2) NOT NULL DEFAULT 0,
    status          VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE invoice_line_items (
    id          UUID PRIMARY KEY,
    invoice_id  UUID NOT NULL REFERENCES invoices(id) ON DELETE CASCADE,
    description VARCHAR(255) NOT NULL,
    amount      NUMERIC(12,2) NOT NULL,
    kind        VARCHAR(32) NOT NULL   -- 'BASE', 'ADDON', 'DISCOUNT', 'TAX'
);
```

Invoices, unlike Reservations, are frequently required by accounting/regulatory rules to be append-only — corrections are modeled as new, linked credit-note invoices, not as `UPDATE` statements on an existing invoice row. This is a normalization/process decision worth naming explicitly, not an accident of the schema.

## Common Mistakes

- **Reusing ReservationItem rows directly as invoice line items** instead of snapshotting into `invoice_line_items` — breaks the moment a promotion or addon needs its own line item that doesn't correspond 1:1 to a reservation item.
- **Allowing direct `UPDATE` of `total` or `amount_paid`** instead of computing/incrementing through domain methods — invites drift between the stored total and the sum of line items, especially once discounts are involved.
- **Deleting or overwriting invoices for corrections** — violates standard accounting practice; issue a credit note / adjustment invoice instead.

## Tradeoffs

| Decision | Compute total on the fly from line items | Store total as a column, updated on write |
|---|---|---|
| Correctness | Always consistent by construction | Risk of drift if update logic has a bug |
| Performance | Slightly more compute per read | Faster reads |
| Recommendation | Store the column for read performance, but always write it through a domain method that recomputes from line items — never allow independent direct writes |

## Interview Angle

- "Can you cancel/edit an invoice?" — the strong answer references append-only accounting practice: corrections are new linked records, not in-place edits.
- Distinguishing Invoice (what's owed) from Payment (what actually happened attempting to collect it) cleanly, when asked to design "the billing part" of a booking system, is a good signal of financial-domain modeling maturity.

## Key Takeaways

- Invoice is the financial record of what's owed; it's a separate entity from Reservation because of different integrity/retention rules (append-only, regulatory).
- Line items are snapshotted into the invoice, not directly reused from ReservationItem, because promotions/addons/tax need their own line-item representation.
- Payments are recorded additively against an invoice, supporting partial/split payments without special-casing.
- Corrections to an issued invoice should be new linked records (credit notes), never in-place edits.
- Next: [Promotion and Addon](../10-promotion-and-addon/README.md) covers how discounts and extras attach to a reservation and invoice.
