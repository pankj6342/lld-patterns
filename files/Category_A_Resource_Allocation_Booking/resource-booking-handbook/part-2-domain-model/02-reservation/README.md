# Reservation

> The aggregate root of the entire domain model — full field-level design, responsibilities, and the mistakes made most often when building it.

**Depends on:** [Entities, Aggregates, Relationships](../01-entities-aggregates-relationships/README.md), [Part I — Universal Booking Lifecycle](../../part-1-foundations/02-universal-booking-lifecycle/README.md)
**Used by:** [Reservation Item](../03-reservation-item/README.md), [Allocation](../04-allocation/README.md), [Ticket](../08-ticket/README.md), [State Machines](../12-state-machines/README.md)

## Core Idea

Reservation is the aggregate root representing a customer's claim against resource capacity. It owns its line items, enforces its own lifecycle transitions, and is the single object every other part of the system (Allocation, Payment, Ticket) refers back to by ID. If one entity in the whole system deserves the most design care, it's this one — mistakes here propagate everywhere.

## Responsibilities

Reservation is responsible for: holding customer intent and its line items; enforcing valid state transitions (Part I, Chapter 2's lifecycle); computing its own total price from its items; and exposing enough identity (`id`) for Allocation, Payment, and Ticket to reference it. Reservation is explicitly **not** responsible for: deciding which physical unit gets allocated (that's Allocation's job), computing availability (that's the Inventory/Availability context's job, queried before a Reservation is even created), or processing payment (that's Payment's job, triggered by, but not embedded in, Reservation).

## Fields

| Field | Type | Notes |
|---|---|---|
| `id` | `ReservationId` (UUID) | Primary identity |
| `customerId` | `CustomerId` | Who made the reservation |
| `status` | `ReservationStatus` | Part I Chapter 2 lifecycle enum |
| `items` | `List<ReservationItem>` | Owned, see Chapter 3 |
| `window` | `TimeWindow` (start, end) | Null/instant for point-in-time reservations |
| `allocationId` | `AllocationId`, nullable | Reference only, set once allocation happens |
| `invoiceId` | `InvoiceId`, nullable | Reference only |
| `holdExpiresAt` | `Instant`, nullable | Set only while status is `HELD` |
| `version` | `int` | Optimistic locking column, see Part IV Ch. 2 |
| `createdAt`, `updatedAt` | `Instant` | Audit |

## Relationships

```mermaid
erDiagram
    RESERVATION ||--o{ RESERVATION_ITEM : owns
    RESERVATION }o--|| CUSTOMER : "made by"
    RESERVATION ||..o| ALLOCATION : "references (nullable)"
    RESERVATION ||..o| INVOICE : "references (nullable)"
```

The dashed relationships to `ALLOCATION` and `INVOICE` are deliberately weak (reference, not ownership) per [Chapter 1](../01-entities-aggregates-relationships/README.md).

## Model / Design

```java
public class Reservation {
    private final ReservationId id;
    private final CustomerId customerId;
    private final List<ReservationItem> items = new ArrayList<>();
    private ReservationStatus status;
    private TimeWindow window;
    private AllocationId allocationId;
    private InvoiceId invoiceId;
    private Instant holdExpiresAt;
    private int version;

    public static Reservation createHold(CustomerId customerId, TimeWindow window, Duration holdTtl) {
        Reservation r = new Reservation(ReservationId.generate(), customerId, window);
        r.status = ReservationStatus.HELD;
        r.holdExpiresAt = Instant.now().plus(holdTtl);
        return r;
    }

    public void confirm() {
        requireStatus(ReservationStatus.PAID);
        this.status = ReservationStatus.CONFIRMED;
    }

    public void cancel(CancellationReason reason) {
        if (status == ReservationStatus.FULFILLED) {
            throw new IllegalStateException("Cannot cancel a fulfilled reservation");
        }
        this.status = ReservationStatus.CANCELLED;
        // domain event published here — see Part V Ch. 4 (Observer/Domain Events)
    }

    private void requireStatus(ReservationStatus expected) {
        if (status != expected) {
            throw new InvalidReservationStateException(status, expected);
        }
    }
}
```

Note `requireStatus` guarding every transition — this is what makes the Part I lifecycle diagram enforceable in code rather than just documentation.

## Database

```sql
CREATE TABLE reservations (
    id               UUID PRIMARY KEY,
    customer_id      UUID NOT NULL,
    status           VARCHAR(32) NOT NULL,
    window_start     TIMESTAMPTZ,
    window_end       TIMESTAMPTZ,
    allocation_id    UUID,
    invoice_id       UUID,
    hold_expires_at  TIMESTAMPTZ,
    version          INT NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_reservations_customer ON reservations(customer_id);
CREATE INDEX idx_reservations_hold_expiry ON reservations(hold_expires_at)
    WHERE status = 'HELD';   -- partial index, used by the hold-expiry sweeper job
```

The partial index on `hold_expires_at` matters operationally: a background job (Part III, Chapter 10) periodically scans expired holds, and without filtering to `status = 'HELD'`, that scan degrades as the reservations table grows into the millions.

## Common Mistakes

- **Embedding pricing logic directly in Reservation** rather than delegating to a Pricing context — makes promotions and dynamic pricing require reservation-service redeploys (Part I, Chapter 8).
- **Allowing status to move backward** (e.g., `CONFIRMED` back to `HELD`) — the lifecycle is forward-only; "undo" is always a new `CANCELLED` transition, never a rewind.
- **Storing the allocated unit directly on Reservation** instead of via a separate Allocation entity — breaks deferred allocation (Part I, Chapter 7) and makes reassignment (e.g., room changes) awkward.
- **Missing the `version` column** — without optimistic locking, concurrent updates to the same reservation (rare, but happens with double-submitted requests) silently overwrite each other.

## Tradeoffs

| Decision | Option A | Option B |
|---|---|---|
| Window representation | Single `TimeWindow` on Reservation | Per-item windows on `ReservationItem` (needed if items have different date ranges, e.g. multi-city flight) |
| Status storage | Single enum column | Separate `reservation_status_history` audit table + current column |

## Interview Angle

- Asked to design the Reservation table, naming the `version` column and explaining optimistic locking unprompted is a strong signal — it shows awareness of Part IV's concurrency concerns without being asked.
- A frequent follow-up: "what if the customer wants to add an item after the hold started?" — correct answer references the `requireStatus` guard: mutation is only allowed pre-confirmation, and the guard should be explicit, not implicit.

## Key Takeaways

- Reservation owns its items and its own lifecycle transitions; it references Allocation and Invoice by ID only.
- Every state transition should be guarded explicitly in code, mirroring the Part I lifecycle diagram — this is what prevents invalid states like going from `CONFIRMED` back to `HELD`.
- A partial index on hold-expiry fields is a small but real operational necessity once the table has real volume.
- Pricing and unit-selection logic belong outside Reservation, in Pricing and Allocation respectively.
- Next: [Reservation Item](../03-reservation-item/README.md) covers the line-item entity Reservation owns.
