# Waitlist and Back-in-Stock Notifier

> When the thing being announced is scarce, Fan-out becomes wrong — how does a notification system deliberately serialize Delivery and hold a claim open while it waits?

**Depends on:** [Multi-Channel Notification Service](../04-multi-channel-notification-service/README.md), [Part I — Universal Event Lifecycle](../../part-1-foundations/02-universal-event-lifecycle/README.md), [Part II — Subscription](../../part-2-domain-model/04-subscription/README.md), [Part II — Notification](../../part-2-domain-model/08-notification/README.md), [Part II — State Machines](../../part-2-domain-model/12-state-machines/README.md), [Part III — Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md), [Part IV — Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md), [Part IV — Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), [Part V — Command Pattern](../../part-5-design-patterns/08-command-pattern/README.md)
**Used by:** [Stock Price Alert System](../11-stock-price-alert-system/README.md), [Generic Notification Engine](../12-generic-notification-engine/README.md)

## Core Idea

Every earlier chapter maximized Fan-out: get the Event to as many Subscribers as possible, as fast as possible. This one inverts that goal. When one unit of inventory becomes available and 4,000 people are waiting, notifying all 4,000 is a design error — it produces 3,999 disappointed Recipients and a stampede on the checkout path. The correct design serializes Delivery down an ordered queue, holds an exclusive claim for the notified Recipient, and advances to the next entry when the claim expires. The entire chapter is about that timeout-driven advance and the two failure modes it introduces: the silent stall, and the double-claim.

## Concept

### Two problems that look identical and are not

Getting this distinction wrong is the most common error in this design, so it comes first.

| | **Exclusive claim** | **Broadcast availability** |
|---|---|---|
| Example | Library book, concert seat release, limited-edition drop | Back-in-stock on a general-inventory product |
| Units | One (or few), indivisible | Many, replenished |
| Ordering | Strict — fairness is the product | Irrelevant |
| Notify | One Recipient at a time | All interested Recipients |
| Claim | Held exclusively during the response window | None; first to check out wins |
| Failure to act | Advance to the next entry | Nothing happens |
| Chain shape | Queue, not Fan-out | Fan-out with pacing |

A single system serves both, and the mode is a property of the item, not of the system. `waitlists.mode` in the schema below carries it. Modelling only the broadcast case yields a library that emails 300 people about one copy; modelling only the exclusive case yields a retailer that notifies one person about a pallet of 5,000 units and takes six months to work through the list.

The middle case — 40 units, 4,000 waiters — is handled by *windowed batch* Delivery: notify the first 40 × *k* entries (where *k* compensates for the historical conversion rate, typically 2–3), wait, then notify the next batch with the remaining stock. This is the honest answer to "what if there are 40 units," and it is neither pure serialization nor pure Fan-out.

### Requirements

| Functional | Detail |
|---|---|
| Join / leave waitlist | Idempotent join; one active entry per (Recipient, item) |
| Position visibility | "You are 14th in line" with an honest estimate |
| Priority tiers | Premium Recipients ahead of standard, without starving standard |
| Availability ingestion | `item.available` Events from inventory, at-least-once and possibly duplicated |
| Exclusive offer | Notify one entry, hold the unit, expire the hold after a window |
| Advance on timeout | Expiry releases the unit and offers it to the next entry |
| Claim | Recipient converts an offer into a reservation or purchase |
| Batch mode | Windowed batches sized from stock and conversion rate |
| Notification | Delegated to the [multi-channel service](../04-multi-channel-notification-service/README.md) |
| Expiry of interest | Entries older than *N* days lapse; stale waitlists are not notified |

Non-functional: thousands of items may change availability per second; the same `item.available` Event may arrive twice and must never produce two concurrent offers for one unit; and the advance loop must never stall silently, because a stalled waitlist is invisible to everyone except the people waiting in it.

### Chain instantiation

| Chain link | Instantiation |
|---|---|
| **Event** | `item.available` — inventory crossed zero, with quantity and a stable `availability_event_id` |
| **Topic** | The item (`item:{sku}` or `item:{isbn}:{branch}`) — the natural scope of interest |
| **Subscription** | A `WaitlistEntry`: durable, ordered, priority-tiered, expiring |
| **Delivery** | An `Offer` — a Notification plus a *held unit* plus a deadline |
| **Acknowledgment** | The Recipient claiming the unit. Reading the email is not an Acknowledgment |
| **Retry / DLQ** | Notification-level retry is delegated; waitlist-level "retry" is *advance to the next entry* |
| **Ordering** | Strict FIFO within a priority tier — the core guarantee of the product |
| **Idempotency** | `UNIQUE (availability_event_id)` on ingestion; `UNIQUE (item_id) WHERE status='OFFERED'` on offers |

The redefinition of Acknowledgment is the most important row. Everywhere else in this book an Acknowledgment means "the Message arrived." Here it means "the Recipient acted." A Notification that is delivered, opened, and ignored is a *failed* Delivery from the waitlist's perspective, because the unit is still held and the queue is still blocked. This is why the escalation machinery from the [previous chapter](../04-multi-channel-notification-service/README.md) is exactly the right foundation: it already distinguishes `DELIVERED` from `ENGAGED`.

### The offer lifecycle

```mermaid
stateDiagram-v2
    [*] --> WAITING : joinWaitlist(item, recipient)
    WAITING --> OFFERED : unit available and this entry is at the head
    WAITING --> LAPSED : entry older than retention window
    WAITING --> WITHDRAWN : Recipient leaves the waitlist
    OFFERED --> CLAIMED : Recipient claims within the window
    OFFERED --> EXPIRED : response deadline passed
    OFFERED --> DECLINED : Recipient explicitly declines
    OFFERED --> REVOKED : unit disappeared (sold elsewhere, damaged)
    EXPIRED --> WAITING : re-queue at the tail (policy: one grace re-queue)
    EXPIRED --> LAPSED : second expiry — genuine disinterest
    DECLINED --> [*]
    CLAIMED --> [*]
    WITHDRAWN --> [*]
    LAPSED --> [*]
    REVOKED --> WAITING : returned to the head, position preserved
```

Three transitions carry policy that must be decided explicitly rather than defaulted.

`EXPIRED → WAITING` is the re-queue rule. Dropping an entry entirely on one missed window is harsh — the Notification may have arrived at 3 a.m. — but re-queueing indefinitely lets a bot hold a place forever while never claiming. One grace re-queue at the *tail*, then lapse, is the defensible middle. Re-queueing at the head is wrong: it lets an inattentive Recipient block the queue repeatedly.

`DECLINED` is distinct from `EXPIRED` and worth the extra state because it is a strong, fast signal: an explicit decline advances the queue immediately instead of waiting out the full window, which materially improves throughput on slow-moving items. Every offer Notification should therefore carry a decline link, not just a claim link.

`REVOKED → WAITING` with position preserved is the fairness rule for a unit that vanishes after being offered. The Recipient did nothing wrong, so they must not lose their place. Implementing this requires the entry to keep its original `sequence_number` rather than being re-appended — which is exactly why ordering is modelled as a stored monotonic sequence rather than by `created_at` or by array position.

### The advance loop

```mermaid
flowchart TD
    AV["item.available Event<br/>(quantity = q)"] --> IDEM{"availability_event_id<br/>already processed?"}
    IDEM -- yes --> STOP["Ack and discard"]
    IDEM -- no --> LOCK["SELECT waitlist FOR UPDATE<br/>(serializes per item)"]
    LOCK --> MODE{"waitlist mode"}
    MODE -- BROADCAST --> BATCH["Notify all WAITING entries,<br/>paced by rate limiter"]
    MODE -- EXCLUSIVE --> OPEN{"an OFFERED entry<br/>already exists?"}
    MODE -- WINDOWED --> WB["Notify first q x k entries<br/>as one batch with a shared deadline"]
    OPEN -- yes --> HOLD["Increment available_units,<br/>do not offer — one offer at a time"]
    OPEN -- no --> HEAD["Select head entry:<br/>ORDER BY priority, sequence_number"]
    HEAD -- none --> IDLE["No waiters: leave stock available"]
    HEAD --> OFF["entry -> OFFERED,<br/>hold 1 unit, deadline = now + window"]
    OFF --> NOTIF["Enqueue Notification<br/>(ESCALATE chain, URGENT)"]
    NOTIF --> TIMER["offer_deadline row swept every 5s"]
    TIMER --> DUE{"deadline passed<br/>and still OFFERED?"}
    DUE -- no --> WAIT2["Keep waiting"]
    DUE -- yes --> EXP["entry -> EXPIRED,<br/>release the held unit"]
    EXP --> RECUR["Re-enter the loop for this item"]
    RECUR --> OPEN
```

The `OPEN` check — refusing to make a second offer while one is outstanding — is the invariant that makes the whole thing correct: **at most one `OFFERED` entry per unit held**. It is enforced in the database, not only in code, because two concurrent `item.available` Events for the same item will otherwise both pass an application-level check and both offer the same unit. The partial unique index in the schema below does that enforcement for the single-unit case; for multi-unit exclusive waitlists the invariant is `count(OFFERED) + count(CLAIMED_UNCONSUMED) <= units_available`, checked inside the row lock.

Idempotent ingestion of `item.available` is the other half. Inventory systems emit at-least-once, and a restock that flips quantity 0 → 5 → 4 → 5 can emit several Events describing the same underlying availability. The design handles this with two mechanisms: a unique constraint on `availability_event_id` so exact redeliveries are discarded, and — more importantly — treating the Event as a *level* rather than an *edge*. The handler reads current inventory and reconciles the offer count against it, instead of trusting the Event's delta. Level-based reconciliation is idempotent by construction; edge-based increment is not, and no amount of Deduplication makes it safe against a missed Event.

### Happy path

```mermaid
sequenceDiagram
    participant INV as Inventory service
    participant WL as Waitlist service
    participant DB as Postgres
    participant NS as Notification service
    participant R as Recipient
    participant CO as Checkout
    INV->>WL: item.available {itemId, qty=1, availabilityEventId}
    WL->>DB: INSERT availability_events ... ON CONFLICT DO NOTHING
    DB-->>WL: inserted (first time)
    WL->>DB: SELECT * FROM waitlists WHERE item_id=$1 FOR UPDATE
    WL->>DB: head entry: priority=PREMIUM, sequence_number=1042
    WL->>DB: UPDATE entry SET status='OFFERED',<br/>offer_deadline = now() + interval '4 hours',<br/>offer_token = gen_random_uuid()
    Note over DB: partial unique index guarantees<br/>one OFFERED entry per item
    WL->>NS: POST /v1/events {category: WAITLIST, urgency: URGENT,<br/>chainMode: ESCALATE, payload: {item, offerToken, deadline}}
    NS->>R: Push, then Email 2 min later if unacknowledged
    R->>CO: opens claim link with offerToken
    CO->>WL: POST /v1/offers/{token}/claim
    WL->>DB: UPDATE entry SET status='CLAIMED'<br/>WHERE offer_token=$1 AND status='OFFERED'
    DB-->>WL: 1 row — the token is single-use
    WL->>CO: reservation created, unit consumed
    CO-->>R: checkout page
    WL->>NS: cancel remaining escalation links
```

The `offer_token` is a capability, and it must not be guessable. It is a random UUID, single-use, scoped to one entry, and expiring with the offer. Using `entryId` in the claim URL instead would let anyone enumerate and claim other people's offers — a real vulnerability in this design, because the claim link is emailed and therefore lands in logs, proxies, and forwarded messages. Single-use is enforced by the `WHERE status = 'OFFERED'` predicate on the claim update: a second claim with the same token updates zero rows and returns 409.

### Failure path: the silent stall

The characteristic failure of this system is not a crash. It is a waitlist that stops advancing while every component reports healthy.

```mermaid
sequenceDiagram
    participant WL as Waitlist service
    participant DB as Postgres
    participant SW as Expiry sweeper
    participant NS as Notification service
    participant OPS as Alerting
    WL->>DB: entry #1042 -> OFFERED, deadline = T+4h
    WL->>NS: offer Notification
    NS--xNS: SMS provider permanently rejects (invalid number)
    NS->>NS: notification -> FAILED, dead-lettered
    Note over WL,DB: the Recipient never learns about the offer,<br/>but the entry is still OFFERED and the unit is still held
    SW->>DB: at T+4h: sweep deadline < now() AND status='OFFERED'
    DB-->>SW: entry #1042
    SW->>DB: entry -> EXPIRED, release unit, re-queue at tail
    SW->>DB: re-enter advance loop -> offer to #1043
    Note over SW: four hours of throughput lost to a bad phone number
    SW->>OPS: alert: offer expired with notification_status = FAILED
    Note over WL: mitigation — a FAILED offer Notification<br/>expires the offer immediately rather than waiting out the window
```

Two lessons come out of this trace. First, the sweeper is the system's only guaranteed liveness mechanism, so it must be a persistent-row sweep rather than an in-memory timer, and it must be monitored: "count of items with stock available, waiters present, and no `OFFERED` entry" is the alert that catches every variant of the stall, including the ones nobody anticipated. Second, a *permanent* Notification failure should collapse the offer window to zero rather than waiting it out. If the Recipient provably cannot be reached, holding the unit for four hours serves nobody. That is a small callback from the notification service into the waitlist, and it recovers most of the lost throughput.

The stall has other causes worth enumerating because they share the same detector: a sweeper that has been down since the last deploy; an item whose entire waitlist has lapsed while stock sits available; a database lock held by a long transaction on the waitlist row; and an offer whose deadline was set with a null window because the item's configuration was incomplete. All of them are caught by monitoring the invariant rather than the components.

### Priority without starvation

Priority tiers are a product requirement — premium members are notified first — and a naïve `ORDER BY priority, sequence_number` starves the standard tier whenever premium demand exceeds supply. On a popular item that means standard members never advance, which converts a retention feature into a churn feature.

Three mechanisms fix it, and they compose:

Reserved capacity dedicates a share of each availability batch to each tier — 70 % premium, 30 % standard — so standard members always advance, just more slowly. Aging promotes an entry's effective priority the longer it waits, computed as `priority_weight - floor(days_waiting / 7)`, so a standard member waiting a month eventually outranks a premium member who joined yesterday. Tier-based *window* differentiation gives premium members a longer response window rather than an earlier position, which is a softer form of the same benefit and does not affect ordering at all.

Aging is the mechanism to prefer if only one is implemented, because it makes the wait bounded rather than merely probable, and it is expressible directly in the ordering clause: `ORDER BY (priority_weight - LEAST(days_waiting / 7, max_promotion)), sequence_number`. Computing it in SQL rather than maintaining a mutable `effective_priority` column avoids a background job that rewrites rows and can itself stall.

### API surface

```
POST   /v1/items/{itemId}/waitlist         {recipientId, channels[]}
                                            Idempotency-Key: <uuid>       -> 201 {entryId, position}
DELETE /v1/items/{itemId}/waitlist/{entryId}                              -> 204
GET    /v1/items/{itemId}/waitlist/{entryId}                              -> 200 {position, estimatedWait, status}
GET    /v1/recipients/{id}/waitlist-entries?cursor=                       -> 200
POST   /v1/offers/{offerToken}/claim                                      -> 200 {reservationId} | 409 | 410
POST   /v1/offers/{offerToken}/decline                                    -> 204
GET    /v1/offers/{offerToken}                                            -> 200 {item, deadline, status}
POST   /v1/internal/availability                {itemId, quantity, availabilityEventId}
                                                                          -> 202
GET    /v1/admin/waitlists/{itemId}                                       -> 200 {depth, mode, offerState, conversionRate}
POST   /v1/admin/waitlists/{itemId}/advance                               -> 202 (manual unstick)
```

Three status codes on claim, each meaning something distinct: 200 claimed, 409 the token was already used, 410 the offer expired and the unit has moved on. Collapsing 409 and 410 into one error makes the Recipient-facing message wrong in one of the two cases — "you already claimed this" versus "you were too late" are very different messages.

`GET /v1/offers/{token}` existing without authentication (the token *is* the credential) is deliberate, and it is why the token must be a high-entropy random value rather than a sequential id.

## Model / Design

```mermaid
classDiagram
    class Waitlist {
        +UUID id
        +String itemId
        +WaitlistMode mode
        +Duration responseWindow
        +int availableUnits
        +int heldUnits
        +BigDecimal conversionRate
        +int version
    }
    class WaitlistEntry {
        +UUID id
        +UUID waitlistId
        +UUID recipientId
        +long sequenceNumber
        +PriorityTier tier
        +EntryStatus status
        +int requeueCount
        +Instant joinedAt
        +Instant expiresAt
        +effectivePriority(Instant) int
    }
    class Offer {
        +UUID entryId
        +UUID offerToken
        +Instant offeredAt
        +Instant deadline
        +UUID notificationEventId
        +OfferStatus status
    }
    class AvailabilityEvent {
        <<record>>
        +UUID availabilityEventId
        +String itemId
        +int quantity
        +Instant observedAt
    }
    class WaitlistAdvancer {
        <<interface>>
        +advance(String itemId) AdvanceResult
    }
    class OfferPolicy {
        <<interface>>
        +batchSize(Waitlist, int) int
        +responseWindow(Waitlist, PriorityTier) Duration
        +onExpiry(WaitlistEntry) ExpiryDisposition
    }
    Waitlist "1" --> "*" WaitlistEntry
    WaitlistEntry "1" --> "0..1" Offer
    WaitlistAdvancer --> Waitlist
    WaitlistAdvancer --> OfferPolicy
    WaitlistAdvancer ..> AvailabilityEvent
```

`OfferPolicy` isolates the three decisions that differ per business — how many to notify, how long to wait, and what to do on expiry — behind one interface. A library sets a 48-hour window with no re-queue; a sneaker drop sets a 10-minute window with no re-queue and a batch factor of 3; a general retailer runs in broadcast mode with no offer at all. Without this seam those variations become conditionals scattered through the advancer.

### Concurrency model

| Concern | Mechanism |
|---|---|
| Serializing advance per item | `SELECT ... FROM waitlists WHERE item_id = $1 FOR UPDATE` — one advance per item at a time |
| One offer per held unit | Partial unique index on `(waitlist_id) WHERE status = 'OFFERED'` for single-unit waitlists |
| Multi-unit invariant | `held_units <= available_units`, checked and updated inside the row lock |
| Duplicate availability Events | `UNIQUE (availability_event_id)` plus level-based reconciliation |
| Position assignment | `sequence_number` from a per-waitlist sequence, assigned once and never rewritten |
| Duplicate join | `UNIQUE (waitlist_id, recipient_id) WHERE status IN ('WAITING','OFFERED')` |
| Claim race | `UPDATE ... WHERE offer_token = $1 AND status = 'OFFERED'` — zero rows means already used |
| Expiry sweep | `SELECT ... WHERE status='OFFERED' AND deadline < now() FOR UPDATE SKIP LOCKED` |
| Sweeper and claim racing | Both are conditional updates on `status = 'OFFERED'`; exactly one wins |
| Waitlist metadata updates | Optimistic locking on `version` |

The claim-versus-expiry race is the one to be able to narrate. A Recipient clicking "claim" at the exact moment the sweeper expires their offer must produce one outcome, not two. Both operations are conditional updates predicated on `status = 'OFFERED'`, so Postgres row-level locking serializes them and the loser updates zero rows. If the sweeper wins, the Recipient gets a 410 and the unit goes to the next entry; if the claim wins, the sweeper skips the row. No distributed lock, no lease, no ambiguity — the conditional update is the whole mechanism.

Row-locking the waitlist per item is a deliberate serialization point, and it is affordable because contention is per item: 10,000 items becoming available simultaneously take 10,000 independent locks. The pathological case is one extremely hot item — a ticket release — where every availability Event contends on one row. There, the advance work should be queued per item and processed by a single consumer keyed on `hash(item_id)`, which converts lock contention into partitioned sequential processing, the same technique as [Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md) uses for per-key ordering.

## Code

```java
package com.handbook.events.waitlist;

public enum WaitlistMode { EXCLUSIVE, WINDOWED, BROADCAST }
public enum PriorityTier { PREMIUM(10), STANDARD(20);
    private final int weight;
    PriorityTier(int weight) { this.weight = weight; }
    public int weight() { return weight; }
}

public record WaitlistEntry(
        UUID id, UUID waitlistId, UUID recipientId,
        long sequenceNumber, PriorityTier tier, EntryStatus status,
        int requeueCount, Instant joinedAt, Instant expiresAt
) {
    /** Aging: a long wait promotes the entry, bounding standard-tier starvation. */
    public int effectivePriority(Instant now) {
        long weeks = Duration.between(joinedAt, now).toDays() / 7;
        return tier.weight() - (int) Math.min(weeks, 10);
    }
}
```

```java
public interface OfferPolicy {
    int batchSize(Waitlist waitlist, int availableUnits);
    Duration responseWindow(Waitlist waitlist, PriorityTier tier);
    ExpiryDisposition onExpiry(WaitlistEntry entry);
}

@Component
class DefaultOfferPolicy implements OfferPolicy {

    @Override
    public int batchSize(Waitlist waitlist, int availableUnits) {
        return switch (waitlist.mode()) {
            case EXCLUSIVE -> 1;
            case BROADCAST -> Integer.MAX_VALUE;
            // Over-notify by the inverse conversion rate, capped so a low rate
            // cannot notify the entire waitlist for two units.
            case WINDOWED -> Math.min(
                    (int) Math.ceil(availableUnits / waitlist.conversionRate().doubleValue()),
                    availableUnits * 5);
        };
    }

    @Override
    public Duration responseWindow(Waitlist waitlist, PriorityTier tier) {
        Duration base = waitlist.responseWindow();
        return tier == PriorityTier.PREMIUM ? base.multipliedBy(2) : base;
    }

    @Override
    public ExpiryDisposition onExpiry(WaitlistEntry entry) {
        // One grace re-queue at the tail; a second expiry means genuine disinterest.
        return entry.requeueCount() == 0
                ? ExpiryDisposition.REQUEUE_AT_TAIL
                : ExpiryDisposition.LAPSE;
    }
}
```

The batch-size cap deserves a note: with a 5 % conversion rate and two units, the uncapped formula notifies 40 people for two units, which is a stampede by another name. Capping at `availableUnits * 5` bounds the disappointment, and the residual is handled by simply running another batch after the window.

```java
@Service
public class WaitlistAdvancer {

    private final WaitlistRepository waitlists;
    private final WaitlistEntryRepository entries;
    private final AvailabilityEventRepository availabilityEvents;
    private final OfferPolicy policy;
    private final NotificationGateway notifications;

    /** Level-based, not edge-based: reconciles against current stock so redelivery is safe. */
    @Transactional
    public AdvanceResult onAvailability(AvailabilityEvent event) {
        if (!availabilityEvents.recordIfNew(event)) {
            return AdvanceResult.duplicate();             // UNIQUE(availability_event_id)
        }
        Waitlist waitlist = waitlists.lockByItemId(event.itemId())   // FOR UPDATE
                .orElseThrow(() -> new WaitlistNotFoundException(event.itemId()));
        waitlists.setAvailableUnits(waitlist.id(), event.quantity());
        return advanceLocked(waitlist.withAvailableUnits(event.quantity()));
    }

    /** Called after an expiry, a decline, or a revocation; assumes the row lock is held. */
    AdvanceResult advanceLocked(Waitlist waitlist) {
        int free = waitlist.availableUnits() - waitlist.heldUnits();
        if (free <= 0) {
            return AdvanceResult.noCapacity();           // an offer is already outstanding
        }
        int batch = policy.batchSize(waitlist, free);
        List<WaitlistEntry> head = entries.findHead(waitlist.id(), batch, Instant.now());
        if (head.isEmpty()) {
            return AdvanceResult.noWaiters();            // stock stays available for walk-ins
        }

        List<UUID> offered = new ArrayList<>(head.size());
        for (WaitlistEntry entry : head) {
            Duration window = policy.responseWindow(waitlist, entry.tier());
            UUID token = UUID.randomUUID();              // capability: unguessable, single-use
            entries.markOffered(entry.id(), token, Instant.now().plus(window));
            notifications.publishOffer(entry, waitlist, token, Instant.now().plus(window));
            offered.add(entry.id());
        }
        waitlists.addHeldUnits(waitlist.id(),
                waitlist.mode() == WaitlistMode.BROADCAST ? 0 : offered.size());
        return AdvanceResult.offered(offered);
    }
}
```

Broadcast mode holds zero units, which is the structural difference between the modes expressed in one line: nothing is reserved, so the Fan-out is purely informational and the race is resolved at checkout.

```java
@Service
public class OfferClaimService {

    @Transactional
    public ClaimResult claim(UUID offerToken) {
        // Single-use enforced by the status predicate, not by a read-then-write.
        int updated = entries.claimByToken(offerToken);
        if (updated == 0) {
            return entries.findByToken(offerToken)
                    .map(e -> e.status() == EntryStatus.CLAIMED
                            ? ClaimResult.alreadyClaimed()      // 409
                            : ClaimResult.expired())            // 410
                    .orElse(ClaimResult.notFound());            // 404
        }
        WaitlistEntry entry = entries.findByToken(offerToken).orElseThrow();
        Waitlist waitlist = waitlists.lockById(entry.waitlistId()).orElseThrow();
        waitlists.consumeHeldUnit(waitlist.id());                // held -> consumed
        notifications.cancelEscalation(entry.id());
        return ClaimResult.claimed(reservations.create(entry));
    }
}
```

```java
@Component
public class OfferExpirySweeper {

    private final WaitlistAdvancer advancer;

    /** The system's only liveness guarantee. Persistent rows, never in-memory timers. */
    @Scheduled(fixedDelay = 5_000)
    void expireOverdueOffers() {
        for (WaitlistEntry entry : entries.claimExpiredOffers(200)) {   // SKIP LOCKED
            ExpiryDisposition disposition = policy.onExpiry(entry);
            switch (disposition) {
                case REQUEUE_AT_TAIL -> entries.requeueAtTail(entry.id(), sequences.next(entry.waitlistId()));
                case LAPSE -> entries.lapse(entry.id());
            }
            Waitlist waitlist = waitlists.lockById(entry.waitlistId()).orElseThrow();
            waitlists.releaseHeldUnit(waitlist.id());
            advancer.advanceLocked(waitlist);                            // offer to the next entry
            metrics.offerExpired(entry.waitlistId(), disposition);
        }
    }

    /** Catches every variant of the silent stall by monitoring the invariant, not the components. */
    @Scheduled(fixedDelay = 60_000)
    void detectStalls() {
        int stalled = waitlists.countStalled();   // stock free, waiters present, no OFFERED entry
        metrics.gauge("waitlist.stalled", stalled);
        if (stalled > 0) {
            alerts.waitlistStalled(waitlists.findStalled(50));
        }
    }
}
```

The permanent-notification-failure shortcut, which recovers the throughput lost in the failure trace above:

```java
@Component
class OfferNotificationFailureListener {

    /** A provably unreachable Recipient must not hold a unit for the full window. */
    @EventListener
    void onNotificationFailed(NotificationPermanentlyFailedEvent event) {
        if (event.category() != NotificationCategory.WAITLIST) return;
        entries.findByNotificationEventId(event.eventId())
               .filter(e -> e.status() == EntryStatus.OFFERED)
               .ifPresent(e -> entries.collapseDeadline(e.id(), Instant.now()));
    }
}
```

## Database

```sql
CREATE TYPE waitlist_mode AS ENUM ('EXCLUSIVE','WINDOWED','BROADCAST');
CREATE TYPE entry_status  AS ENUM
    ('WAITING','OFFERED','CLAIMED','EXPIRED','DECLINED','REVOKED','WITHDRAWN','LAPSED');
CREATE TYPE priority_tier AS ENUM ('PREMIUM','STANDARD');

CREATE TABLE waitlists (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    item_id          TEXT NOT NULL,
    scope            TEXT NOT NULL DEFAULT 'GLOBAL',     -- e.g. a branch or warehouse
    mode             waitlist_mode NOT NULL DEFAULT 'EXCLUSIVE',
    response_window  INTERVAL NOT NULL DEFAULT '4 hours',
    available_units  INT NOT NULL DEFAULT 0 CHECK (available_units >= 0),
    held_units       INT NOT NULL DEFAULT 0 CHECK (held_units >= 0),
    conversion_rate  NUMERIC(4,3) NOT NULL DEFAULT 0.400
                         CHECK (conversion_rate > 0 AND conversion_rate <= 1),
    entry_ttl        INTERVAL NOT NULL DEFAULT '90 days',
    version          INT NOT NULL DEFAULT 1,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (item_id, scope),
    -- The core inventory invariant, enforced by the database.
    CONSTRAINT held_within_available CHECK (held_units <= available_units)
);

CREATE TABLE waitlist_entries (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    waitlist_id      UUID NOT NULL REFERENCES waitlists(id),
    recipient_id     UUID NOT NULL,
    sequence_number  BIGINT NOT NULL,                   -- assigned once; ordering lives here
    tier             priority_tier NOT NULL DEFAULT 'STANDARD',
    status           entry_status NOT NULL DEFAULT 'WAITING',
    requeue_count    INT NOT NULL DEFAULT 0 CHECK (requeue_count <= 2),
    offer_token      UUID,
    offered_at       TIMESTAMPTZ,
    offer_deadline   TIMESTAMPTZ,
    notification_event_id UUID,
    joined_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at       TIMESTAMPTZ NOT NULL,
    resolved_at      TIMESTAMPTZ,
    version          INT NOT NULL DEFAULT 1,
    CONSTRAINT offer_fields_together CHECK (
        (status <> 'OFFERED') OR
        (offer_token IS NOT NULL AND offer_deadline IS NOT NULL))
);

-- One active entry per Recipient per waitlist: makes join idempotent.
CREATE UNIQUE INDEX idx_entry_active_unique
    ON waitlist_entries (waitlist_id, recipient_id)
    WHERE status IN ('WAITING','OFFERED');

-- THE invariant for EXCLUSIVE single-unit waitlists: at most one outstanding offer.
CREATE UNIQUE INDEX idx_entry_single_offer
    ON waitlist_entries (waitlist_id)
    WHERE status = 'OFFERED';

-- Head-of-queue selection. Aging is applied in the query, so no column needs rewriting.
CREATE INDEX idx_entry_head
    ON waitlist_entries (waitlist_id, tier, sequence_number)
    WHERE status = 'WAITING';

-- The expiry sweeper's index.
CREATE INDEX idx_entry_deadline
    ON waitlist_entries (offer_deadline)
    WHERE status = 'OFFERED';

-- Single-use claim lookup.
CREATE UNIQUE INDEX idx_entry_token ON waitlist_entries (offer_token)
    WHERE offer_token IS NOT NULL;

-- Lapse sweeper for stale interest.
CREATE INDEX idx_entry_expiry ON waitlist_entries (expires_at)
    WHERE status = 'WAITING';

CREATE SEQUENCE waitlist_entry_seq;   -- global; per-waitlist monotonicity is all that is needed

-- Ingestion Deduplication for at-least-once availability Events.
CREATE TABLE availability_events (
    availability_event_id UUID PRIMARY KEY,
    item_id               TEXT NOT NULL,
    quantity              INT NOT NULL CHECK (quantity >= 0),
    observed_at           TIMESTAMPTZ NOT NULL,
    processed_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_availability_item ON availability_events (item_id, observed_at DESC);

-- Append-only audit of every state transition: the answer to "why did I lose my place?"
CREATE TABLE waitlist_entry_history (
    id            BIGSERIAL PRIMARY KEY,
    entry_id      UUID NOT NULL,
    from_status   entry_status,
    to_status     entry_status NOT NULL,
    reason        TEXT,
    actor         TEXT NOT NULL,        -- 'SYSTEM', 'SWEEPER', or a user id
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_entry_history ON waitlist_entry_history (entry_id, occurred_at);
```

The `held_within_available` check constraint is the design's safety net. Every path that offers, claims, expires, or revokes touches `held_units`, and a bug in any of them either over-offers a unit or leaks capacity. Encoding the invariant as a constraint turns a silent over-allocation into a failed transaction, which is discoverable.

`waitlist_entry_history` exists because this is a fairness system, and fairness disputes are inevitable. "I was fourth and now I'm ninth" must be answerable with a row-by-row trace, and the derived `status` column alone cannot answer it.

```sql
-- Head of queue with aging applied. Premium starts ahead; a standard entry
-- waiting ten weeks eventually outranks a fresh premium entry.
SELECT id, recipient_id, tier, sequence_number
FROM   waitlist_entries
WHERE  waitlist_id = $1
  AND  status = 'WAITING'
  AND  expires_at > now()
ORDER  BY
  CASE tier WHEN 'PREMIUM' THEN 10 ELSE 20 END
      - LEAST(EXTRACT(EPOCH FROM (now() - joined_at)) / 604800, 10),
  sequence_number
LIMIT  $2;

-- Honest position: rank within the same ordering the advancer uses.
SELECT position FROM (
  SELECT id,
         row_number() OVER (
             ORDER BY CASE tier WHEN 'PREMIUM' THEN 10 ELSE 20 END
                        - LEAST(EXTRACT(EPOCH FROM (now() - joined_at)) / 604800, 10),
                      sequence_number) AS position
  FROM   waitlist_entries
  WHERE  waitlist_id = $1 AND status = 'WAITING' AND expires_at > now()
) ranked WHERE id = $2;

-- THE stall detector: stock free, waiters present, nothing offered.
SELECT w.id, w.item_id, w.available_units, w.held_units, count(e.id) AS waiting
FROM   waitlists w
JOIN   waitlist_entries e ON e.waitlist_id = w.id AND e.status = 'WAITING'
WHERE  w.available_units > w.held_units
  AND  NOT EXISTS (SELECT 1 FROM waitlist_entries o
                   WHERE o.waitlist_id = w.id AND o.status = 'OFFERED')
GROUP  BY w.id, w.item_id, w.available_units, w.held_units;

-- Conversion rate per item, feeding batchSize() for WINDOWED mode.
SELECT waitlist_id,
       count(*) FILTER (WHERE status = 'CLAIMED')::numeric
         / NULLIF(count(*) FILTER (WHERE status IN ('CLAIMED','EXPIRED','DECLINED')), 0) AS rate
FROM   waitlist_entries
WHERE  resolved_at > now() - interval '30 days'
GROUP  BY waitlist_id;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Notify strategy | Fan-out to all waiters | Serialize by mode | Mode-driven. Fan-out for one unit produces a stampede and mass disappointment |
| Ordering source | `created_at` | Stored `sequence_number` | Sequence. Timestamps collide, and revocation must restore an exact position |
| Availability handling | Edge (apply the delta) | Level (reconcile against current stock) | Level. Idempotent by construction; a redelivered delta double-offers |
| Advance concurrency | Optimistic retry | `SELECT ... FOR UPDATE` per item | Row lock. Contention is per item, and correctness here is worth the serialization |
| One-offer invariant | Application check | Partial unique index | Index. Two concurrent availability Events both pass an application check |
| Claim link | Entry id in the URL | Random single-use `offer_token` | Token. Claim links leak into logs and forwarded mail; ids are enumerable |
| Expiry timer | In-memory scheduler | Swept persistent deadline rows | Rows. An in-memory timer that dies stalls the queue with no signal |
| On expiry | Drop the entry | One grace re-queue at the tail, then lapse | Grace re-queue. Dropping is harsh; unlimited re-queue lets a place be held forever |
| Re-queue position | Head | Tail | Tail. Head lets an inattentive Recipient block the queue indefinitely |
| Priority | Strict tier ordering | Reserved capacity plus aging | Aging at minimum. Strict tiers starve the standard tier on popular items |
| Decline | Treat as expiry | Explicit `DECLINED` state | Explicit. It advances the queue immediately instead of waiting out the window |
| Permanent notification failure | Wait out the window | Collapse the deadline to now | Collapse. Holding a unit for an unreachable Recipient serves nobody |
| Position display | Exact live rank | Rank plus an estimate from conversion history | Both, with the estimate marked approximate — an exact position invites complaints when it moves |
| Batch factor | `units / conversionRate` | Same, capped at `units × 5` | Cap it. A 5 % conversion rate otherwise notifies 40 people for 2 units |

### Scaling

Item count scales trivially — waitlists are independent, and the per-item row lock means 100,000 items advance in parallel. Availability throughput of thousands of Events per second is comfortable because each advance is a short transaction touching a handful of rows.

Two shapes hurt. A single very hot item, where a ticket release fires availability Events continuously against one row, serializes on that row lock; the fix is to route advance work for an item to one consumer by `hash(item_id)`, turning contention into ordered queueing. A very deep waitlist — a million entries on one item — makes the position query expensive; the fix is to cache the head window (the next few hundred entries) in Redis while Postgres remains the source of truth, and to serve position as a cached approximation refreshed every few seconds rather than computed per request.

Broadcast mode has the opposite problem: it is a genuine Fan-out and inherits every concern from [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md). Notifying 400,000 back-in-stock subscribers must be paced, both to respect provider quotas and to avoid a self-inflicted traffic spike on the product page — sending in waves sized to the checkout system's capacity is a requirement, not an optimization. This is the one place where deliberately *slowing* Delivery improves the product outcome.

Expiry sweeping scales with the number of outstanding offers, which is bounded by inventory rather than by waitlist depth, so it stays small. The sweeper should nonetheless be sharded by `hash(waitlist_id)` and run on at least two nodes, because it is a single point of liveness failure for the whole system.

### Extensions

Conversion-driven batch sizing is already modelled above and is the first thing to make adaptive per item rather than global. Reminder Notifications partway through the response window — at 50 % and 90 % elapsed — measurably raise conversion and cost nothing structurally, since the escalation machinery from the [notification service](../04-multi-channel-notification-service/README.md) already exists.

Beyond that: substitute-item offers when the exact SKU is unavailable but a near-equivalent is, which turns a lapsed waitlist into a sale; transferable offers, where a Recipient can pass an unwanted offer to the next entry explicitly; waitlist depth exposed as a demand signal to merchandising, since it is the cleanest unmet-demand measurement a retailer has; and scheduled availability, where a known restock date lets the system pre-notify the head of the queue so they are ready when the window opens.

## Interview Angle

- Distinguishing exclusive-claim from broadcast availability, and asking which one the item is, is the first move. A candidate who fans out to the whole waitlist for a single library copy has not understood the problem.
- The one-offer-per-unit invariant belongs in the schema. "A partial unique index on `(waitlist_id) WHERE status = 'OFFERED'`" is a complete, verifiable answer; an application-level check is not, because two availability Events arrive concurrently.
- Redefine Acknowledgment out loud: here it means the Recipient *claimed*, not that the Message arrived. That reframing is what makes the timeout-driven advance necessary.
- Level-based rather than edge-based availability handling is the strongest idempotency answer available. Deduplication on the Event id handles exact redeliveries; reconciling against current stock handles the cases Deduplication cannot.
- Priority starvation is the follow-up to "support premium members." Aging or reserved capacity, with the reason, is expected; strict tier ordering is the wrong answer.
- The claim-versus-expiry race resolved by two conditional updates on `status = 'OFFERED'`, with no distributed lock, is a concise and convincing concurrency answer.
- Volunteer the stall detector. "Stock free, waiters present, nothing offered" as a monitored invariant shows an understanding that this system's characteristic failure is silence, not an exception.

## Key Takeaways

- Scarcity inverts Fan-out. One unit means one offer at a time; the waitlist is a queue, not a broadcast, and the mode is a property of the item.
- Redefine Acknowledgment as the Recipient's *claim*. Delivered-and-ignored is a failed Delivery here, because the unit stays held and the queue stays blocked.
- Enforce "at most one outstanding offer per held unit" with a partial unique index and a `held_units <= available_units` check constraint. Application checks lose to concurrent availability Events.
- Handle `item.available` as a level to reconcile against, not a delta to apply; that makes redelivery safe by construction rather than by Deduplication alone.
- The offer deadline is a swept persistent row. In-memory timers turn a missed claim into a permanently stalled waitlist with no error anywhere.
- Monitor the invariant, not the components: stock free plus waiters present plus nothing offered catches every variant of the silent stall.
- Ordering lives in an immutable `sequence_number` so a revoked offer can restore an exact position; priority uses aging or reserved capacity so the standard tier cannot starve.
- The claim link is a high-entropy single-use token, and single use is enforced by a conditional update predicated on `status = 'OFFERED'` — the same predicate that resolves the race against the expiry sweeper.
- Next: [Real-Time Chat Fan-out](../06-real-time-chat-fan-out/README.md) returns to maximal Fan-out, but with latency budgets in milliseconds and Subscribers that are live connections rather than durable rows.
