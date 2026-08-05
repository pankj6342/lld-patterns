# Ticket

> The artifact a customer holds as proof of a confirmed reservation — and why it's a separate entity from both Reservation and Invoice.

**Depends on:** [Reservation](../02-reservation/README.md), [Allocation](../04-allocation/README.md)
**Used by:** [Invoice](../09-invoice/README.md), Part VI case studies (movie, flight, hospital)

## Core Idea

A Ticket is the confirmation artifact issued to a customer once a Reservation reaches a confirmed, paid state — it's what gets scanned, presented, or checked at fulfillment time. Not every booking system issues one (a corporate meeting-room booking usually doesn't), which makes Ticket a good example of an entity that's conditionally present depending on where a system lands in Part I's classification framework.

## Responsibilities

Ticket owns: a customer-facing confirmation code/QR payload, its own validity window, and its own status (`ISSUED`, `USED`, `VOID`) tracked independently of Reservation's status — because fulfillment (scanning a ticket) is a distinct event from the reservation lifecycle reaching `CONFIRMED`. Ticket does not own pricing or payment (Invoice's job) and does not own the resource binding (Allocation's job) — it references both.

## Fields

| Field | Type | Notes |
|---|---|---|
| `id` | `TicketId` | |
| `reservationId` | `ReservationId` | |
| `allocationId` | `AllocationId`, nullable | Null if resource hasn't been allocated yet at issuance time (rare, but possible for deferred-allocation systems that still issue an early confirmation) |
| `confirmationCode` | `String` | Customer-facing, often also encoded as a QR/barcode |
| `status` | `ISSUED` \| `USED` \| `VOID` | |
| `issuedAt`, `usedAt` | `Instant` | |

## Relationships

```mermaid
erDiagram
    RESERVATION ||--o| TICKET : "issued for"
    TICKET ||..o| ALLOCATION : "references (may be null pre-allocation)"
```

## Model / Design

```java
public class Ticket {
    private final TicketId id;
    private final ReservationId reservationId;
    private AllocationId allocationId;
    private final String confirmationCode;
    private TicketStatus status;
    private Instant usedAt;

    public static Ticket issue(ReservationId reservationId, AllocationId allocationId) {
        Ticket t = new Ticket(TicketId.generate(), reservationId, allocationId,
                               ConfirmationCodeGenerator.next());
        t.status = TicketStatus.ISSUED;
        return t;
    }

    public void markUsed() {
        if (status != TicketStatus.ISSUED) {
            throw new InvalidTicketStateException(status);
        }
        status = TicketStatus.USED;
        usedAt = Instant.now();
        // domain event: TicketFulfilled — transitions Reservation to FULFILLED
    }

    public void voidTicket(String reason) {
        status = TicketStatus.VOID;
        // triggered by cancellation
    }
}
```

`markUsed` is the code-level realization of the Part I lifecycle's `Confirmed → Fulfilled` transition — it's Ticket, not Reservation, that's directly touched at the point of physical fulfillment (a gate scan, a check-in desk), and it publishes an event that Reservation reacts to, rather than Reservation being mutated directly by a fulfillment-desk system that shouldn't have write access to reservation internals.

## Database

```sql
CREATE TABLE tickets (
    id                 UUID PRIMARY KEY,
    reservation_id     UUID NOT NULL REFERENCES reservations(id),
    allocation_id      UUID REFERENCES allocations(id),
    confirmation_code  VARCHAR(32) NOT NULL UNIQUE,
    status             VARCHAR(16) NOT NULL DEFAULT 'ISSUED',
    issued_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    used_at            TIMESTAMPTZ
);

CREATE UNIQUE INDEX idx_tickets_confirmation_code ON tickets(confirmation_code);
```

The `UNIQUE` constraint on `confirmation_code` matters operationally: it's the value customers type into a "manage my booking" search field, and collisions there are a customer-facing correctness bug, not just an internal one.

## Common Mistakes

- **Using the Reservation ID directly as the customer-facing confirmation code** — leaks internal identifiers (often sequential or otherwise guessable UUIDs) and makes rotating/regenerating a code impossible without changing the reservation's actual identity.
- **Coupling Ticket status directly into Reservation's status enum** rather than letting Ticket have its own status and publishing an event — creates tight coupling between the fulfillment desk system and the reservation aggregate.
- **Skipping Ticket for systems that don't obviously need one, then adding it later as an afterthought** — even simple systems benefit from a lightweight confirmation entity for "manage my booking" flows; retrofitting later is more painful than starting with one, even a minimal one.

## Tradeoffs

| Decision | No separate Ticket entity (Reservation itself is the "ticket") | Separate Ticket entity |
|---|---|---|
| When acceptable | Extremely simple internal tools, no customer-facing confirmation flow | Any system with a customer-facing confirmation/check-in step |
| Cost | None if genuinely never needed | One additional entity, small |

## Interview Angle

- "Does every booking system need a ticket?" — connect the answer back to Part I's classification: identity-specific, high-fulfillment-friction systems (flights, concerts, hospital check-in) need one; low-friction, low-identity-check systems (meeting rooms) usually don't.
- A sharp follow-up interviewers ask: "what if the ticket is scanned twice?" — the `markUsed` guard (`status != ISSUED` throws) is the direct answer: idempotent double-scan protection lives in Ticket's own state machine.

## Key Takeaways

- Ticket is the customer-facing confirmation artifact, separate from Reservation (intent) and Invoice (money) — it has its own status lifecycle tied to fulfillment, not reservation confirmation.
- Fulfillment-desk systems should mutate Ticket, publish an event, and let Reservation react — not reach into Reservation directly.
- A separate, unique, non-guessable confirmation code (not the raw Reservation ID) is the correct customer-facing identifier.
- Not every booking system needs a Ticket entity — it's driven by whether the domain has a real-world fulfillment/check step.
- Next: [Invoice](../09-invoice/README.md) covers the financial record, and how it relates to but stays independent from Ticket.
