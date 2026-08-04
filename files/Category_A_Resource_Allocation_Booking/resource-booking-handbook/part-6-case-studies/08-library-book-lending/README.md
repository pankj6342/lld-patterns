# Library Book Lending

> A deliberately low-stakes, low-contention case study — useful for showing which parts of this book's machinery are unnecessary here, and why that's a correct design decision, not a gap.

**Depends on:** [Parking Lot](../04-parking-lot/README.md), [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md)

## Classification

| Axis | Value |
|---|---|
| Granularity | Fungible across copies of the same title, identity-specific per physical copy (barcode) |
| Time model | Duration (loan period), typically weeks |
| Contention | Low (occasional holds-queues for popular new releases) |
| Allocation timing | Immediate at checkout, or deferred via a holds queue for unavailable titles |
| Cancellation cost | Free (a hold can simply be cancelled; a returned book has no "cancellation" concept) |

## Why this system needs almost none of Part IV

Library lending has none of the properties that made Part IV necessary: no payment step in most public library systems, low contention (a title being fully checked out is common, but the "race" for the last copy is rarely simultaneous down to the millisecond the way flash-sale flights are), and cancellation has near-zero cost (returning a book early, or cancelling a hold, has no financial or scheduling consequence). This is worth stating explicitly, because a common mistake — over-applying this book's heaviest machinery regardless of actual domain needs — would suggest distributed locks, sagas, and CQRS read models for a system that needs a `status` column and a `holds` queue table.

## Decision framework answers

1. **Resource**: a title (fungible) composed of many physical copies (identity-specific by barcode). 2. **Inventory**: unit-ledger — each copy has a status (`AVAILABLE`, `CHECKED_OUT`, `LOST`). 3. **Availability**: count of `AVAILABLE` copies for a title. 4. **Inventory changes**: copies added (new acquisitions), removed (lost/damaged). 5. **Hold**: yes, but "hold" here means a holds-queue reservation for a currently-unavailable title, not a short-TTL checkout hold. 6. **Reservation without allocation**: yes — a holds-queue entry is a reservation against the title category; a specific copy is allocated only once one becomes available. 7. **Allocation timing**: immediate at checkout if a copy is on the shelf; deferred (queued) if not. 8. **Pricing**: none, or a flat/no fee; late fees are a penalty, not a booking price. 9. **Ticket**: none. 10. **Fulfillment**: physical checkout scan. 11. **Cancellation**: trivial, free. 12. **Concurrency**: a simple guarded status update suffices; no need for exclusion constraints or distributed locks. 13. **Consistency**: eventual consistency is entirely acceptable even for the checkout path — a rare double-checkout (two patrons somehow both walk out with copies checked out under the same barcode due to a sync glitch) is an inconvenience, not a serious incident. 14. **Scaling**: negligible; even a large library system's read/write volume is far below any of this book's high-contention examples.

## Model

```java
public class BookLendingFlow {   // deliberately NOT extending BookingFlowTemplate's full saga/payment machinery
    public void checkout(CopyId copyId, PatronId patronId) {
        int updated = jdbc.update(
            "UPDATE copies SET status = 'CHECKED_OUT', patron_id = ? WHERE id = ? AND status = 'AVAILABLE'",
            patronId, copyId);
        if (updated == 0) throw new CopyNotAvailableException();
    }

    public void placeHold(TitleId titleId, PatronId patronId) {
        holdsQueue.enqueue(titleId, patronId);   // simple FIFO queue, no TTL/expiry complexity needed
    }

    public void onReturn(CopyId copyId) {
        jdbc.update("UPDATE copies SET status = 'AVAILABLE', patron_id = NULL WHERE id = ?", copyId);
        holdsQueue.notifyNextIfAny(copyId.titleId());
    }
}
```

Note the explicit choice not to extend `BookingFlowTemplate` — the template assumes a payment step and a saga-worthy allocation process, neither of which this domain needs; forcing this system through that template would mean overriding most methods to no-ops, which is itself the signal that the template doesn't fit and shouldn't be used here.

## Data model

```sql
CREATE TABLE copies (id UUID PRIMARY KEY, title_id UUID NOT NULL, barcode VARCHAR(32) UNIQUE,
                      status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE', patron_id UUID);
CREATE TABLE holds_queue (title_id UUID NOT NULL, patron_id UUID NOT NULL, queued_at TIMESTAMPTZ NOT NULL DEFAULT now());
```

## Sequence

```mermaid
sequenceDiagram
    participant Patron
    participant Desk as Checkout Desk
    participant Copies

    Patron->>Desk: scan book barcode
    Desk->>Copies: UPDATE status='CHECKED_OUT' WHERE status='AVAILABLE'
    alt success
        Desk-->>Patron: checked out
    else already checked out (sync glitch, extremely rare)
        Desk-->>Patron: error, notify staff
    end
```

## Key Takeaways

- Library lending is this book's deliberate low-complexity case study — nearly all of Part IV's machinery (distributed locks, sagas, CQRS, exclusion constraints) is correctly *absent* here, because the domain's contention and consequence profile don't justify it.
- Recognizing when *not* to apply heavyweight patterns is as much a part of this book's teaching as knowing how to apply them — the classification framework (Part I, Chapter 3) is what makes this an informed decision rather than an oversight.
- A holds queue (reservation without allocation, deferred to whenever a copy becomes free) is functionally similar to deferred allocation elsewhere in the book, implemented here with a plain FIFO queue rather than any scheduling optimization, because there's no meaningful scoring decision to make among identical copies.
- Next: [Meeting Rooms](../09-meeting-rooms/README.md) covers a recurring-booking system with its own conflict-detection wrinkle.
