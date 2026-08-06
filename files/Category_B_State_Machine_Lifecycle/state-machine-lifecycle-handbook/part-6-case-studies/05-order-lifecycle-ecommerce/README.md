# Order Lifecycle (E-Commerce)

> The linear lifecycle from Part II, fully realized — and then confronted with the fact that an order is not one thing moving through States but a set of line items that progress independently.

**Depends on:** [Part II — State Machines Consolidated](../../part-2-domain-model/12-state-machines-consolidated/README.md), [Entities, Aggregates, Relationships](../../part-2-domain-model/01-entities-aggregates-relationships/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Part III — Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md), [Part IV — Saga as a Distributed State Machine](../../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md), [Optimistic Locking with Version Columns](../../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md), [Part V — Observer Pattern](../../part-5-design-patterns/04-observer-pattern/README.md)
**Used by:** [Document and Approval Workflow](../06-document-and-approval-workflow/README.md), [Subscription and Billing Lifecycle](../09-subscription-and-billing-lifecycle/README.md)

## Core Idea

[State Machines Consolidated](../../part-2-domain-model/12-state-machines-consolidated/README.md) used the order lifecycle as its canonical linear machine, and that diagram is the starting point here rather than something to re-derive. The case study's work is what the consolidated diagram deliberately simplified: an order's status is a *rollup* of independently-progressing line items and shipments, inventory reservation is a compensable Action across a service boundary, and the return window is a Guard whose truth value changes with the passage of time rather than with any Trigger.

## Concept

### The order lifecycle

```mermaid
stateDiagram-v2
    [*] --> Placed : placeOrder [cartNonEmpty && addressValid && allItemsSellable] / reserveInventory, armTimer(authTimeout 15m)

    Placed --> PaymentAuthorized : authorizePayment [cardValid && fundsAvailable && !fraudHold] / placeHold, armTimer(fulfilmentSla 24h)
    Placed --> PaymentFailed : authorizePayment [issuerDeclined] / releaseInventory, notifyCustomer
    Placed --> Cancelled : cancel / releaseInventory
    Placed --> Cancelled : authTimeout [noAuthorizationAttempt] / releaseInventory

    PaymentFailed --> PaymentAuthorized : retryPayment [newInstrumentProvided && inventoryStillHeld] / placeHold
    PaymentFailed --> Cancelled : retryTimeout [24h elapsed] / releaseInventory

    PaymentAuthorized --> Fulfilling : beginFulfilment [inventoryReserved && warehouseAssigned] / createPickTasks
    PaymentAuthorized --> Cancelled : cancel / voidAuthorization, releaseInventory

    Fulfilling --> Shipped : allLinesShipped [everyLineHasTracking] / captureFunds, notifyCustomer
    Fulfilling --> PartiallyShipped : someLinesShipped [atLeastOneShipped && atLeastOneUnshipped] / capturePartial, notifyCustomer
    Fulfilling --> Cancelled : cancel [noLinePicked] / voidAuthorization, releaseInventory
    Fulfilling --> Backordered : allLinesShort [noLineFulfillable] / notifyCustomer, armTimer(backorderWindow 14d)

    PartiallyShipped --> Shipped : remainingLinesShipped [noUnshippedLinesRemain] / captureRemainder
    PartiallyShipped --> Delivered : allShipmentsDelivered [remainingLinesCancelled] / refundUnshipped
    PartiallyShipped --> Backordered : remainingLinesShort [restockUnavailable] / armTimer(backorderWindow 14d)

    Backordered --> Fulfilling : restockArrived [inventoryAvailable] / createPickTasks
    Backordered --> Cancelled : backorderExpired / voidRemainingAuthorization, refundShipped

    Shipped --> Delivered : deliveryConfirmed / startReturnWindow, armTimer(returnWindow 30d)
    Shipped --> Lost : deliveryTimeout [noScanFor 14d] / openCarrierClaim
    Lost --> Refunded : claimSettled / refundCustomer
    Lost --> Delivered : lateDeliveryConfirmed / startReturnWindow

    Delivered --> ReturnRequested : requestReturn [withinReturnWindow && itemReturnable] / issueRma, armTimer(rmaExpiry 14d)
    Delivered --> Closed : returnWindowExpired / finaliseRevenue

    ReturnRequested --> Returned : returnReceived [inspectionPassed] / restockInventory
    ReturnRequested --> Delivered : rmaExpired [noReturnReceived] / voidRma
    ReturnRequested --> Delivered : returnReceived [inspectionFailed] / notifyCustomer, returnToSender

    Returned --> Refunded : refundProcessed / creditCustomer
    Returned --> PartiallyRefunded : refundProcessed [restockingFeeApplied] / creditCustomerNet

    Refunded --> [*]
    PartiallyRefunded --> [*]
    Cancelled --> [*]
    Closed --> [*]
```

The consolidated Part II diagram had ten States; this has sixteen, and every addition is a real-world complication rather than decoration.

`PaymentFailed` is separate from `Cancelled` because an order whose card declined is recoverable — the customer supplies another instrument and the order proceeds, with inventory still held. Collapsing it into `Cancelled` releases inventory immediately and loses a conversion that a retry prompt would have saved. The Guard `[inventoryStillHeld]` on the retry edge is what makes that recovery honest: after the hold expires, the retry must re-reserve and may fail.

`Backordered` is what a real catalogue needs and a textbook lifecycle omits. When every line is short, the order is neither fulfilling nor cancelled; it is waiting, with a bounded window. Its timer resolving to `Cancelled` is the escape that stops backorders accumulating forever.

`Lost` exists because carriers lose parcels and the order must not sit in `Shipped` indefinitely. Note that it is not Terminal — a parcel found three weeks later transitions to `Delivered`, which is why `Lost → Delivered` is drawn. Designs that make `Lost` Terminal cannot represent a late delivery and produce a refunded customer who also received the goods.

`Closed` is the Terminal State the return window produces. `Delivered` is *not* Terminal, because a return can still start; once the window expires, `Closed` is, and revenue is finalized. This is the distinction [Terminal State](../../part-2-domain-model/08-terminal-state/README.md) draws between a State that looks final to a customer and one that is final to the machine. An order sitting in `Delivered` forever means revenue is never recognized and returns are never barred.

### Order status is a rollup, not a State the order chooses

This is the structural insight the case study exists to deliver. An order for three items ships two from Mumbai and one from Delhi, in two shipments, three days apart, and one of them gets returned. There is no single sequence of States the *order* moves through that captures that; the order's status is a function of its lines' statuses.

```mermaid
flowchart TD
    subgraph LINES["Order lines — each with its own lifecycle"]
        L1["Line 1: SHIPPED"]
        L2["Line 2: SHIPPED"]
        L3["Line 3: BACKORDERED"]
    end
    ROLL["Rollup function"]
    ORD["Order status = PARTIALLY_SHIPPED"]
    L1 --> ROLL
    L2 --> ROLL
    L3 --> ROLL
    ROLL --> ORD
```

Two candidate architectures, and the choice is consequential.

**Order as the only Context, lines as data.** One `status` on the order, one `version`, one machine. Simple, and it breaks the moment two warehouses progress two lines concurrently: both read the order, both compute a new order status, one write wins, and the order's status reflects only one warehouse's work.

**Lines and shipments as Contexts, order status derived.** Each `order_line` has its own `status` and `version` and its own small machine (`RESERVED → PICKED → SHIPPED → DELIVERED`, with `CANCELLED`, `BACKORDERED`, `RETURNED`). The order's `status` is recomputed from its lines after any line Transition. Concurrent warehouses touch different rows and never conflict.

The second is correct, and it comes with an obligation: the rollup must be a pure, total function of line statuses, computed in one place, and the order's `status` column becomes a *derived* value that is maintained rather than commanded.

This is also the clean answer to a question the shape invites: why is the order not a [Composite State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md) with lines as its substates? Because a composite has exactly one current leaf, and an order with three lines in three different States has three. Hierarchy models one object whose current State has internal structure; this is many objects whose States are aggregated. Getting that distinction right is what keeps the design from a `status`/`substatus` pair that cannot represent `PARTIALLY_SHIPPED` at all. Composite States do appear one level down — `Picking` and `Packed` share the fulfilment centre's entry obligations on a line — but the order-to-line relationship is aggregation, not nesting.

```java
/** Total, pure, and the single definition of order status. Order of checks is the priority order. */
public static OrderStatus rollup(List<LineStatus> lines) {
    if (lines.stream().allMatch(LineStatus::isCancelled))            return CANCELLED;
    var active = lines.stream().filter(l -> !l.isCancelled()).toList();
    if (active.stream().allMatch(LineStatus::isRefunded))            return REFUNDED;
    if (active.stream().anyMatch(LineStatus::isReturnInFlight))      return RETURN_REQUESTED;
    if (active.stream().allMatch(LineStatus::isDelivered))           return DELIVERED;
    if (active.stream().anyMatch(LineStatus::isShipped)
     && active.stream().anyMatch(LineStatus::isUnshipped))           return PARTIALLY_SHIPPED;
    if (active.stream().allMatch(LineStatus::isShipped))             return SHIPPED;
    if (active.stream().allMatch(LineStatus::isBackordered))         return BACKORDERED;
    if (active.stream().anyMatch(LineStatus::isPicking))             return FULFILLING;
    return PAYMENT_AUTHORIZED;
}
```

That function is the most-tested twelve lines in an order service, and it is worth writing as a table-driven test over every reachable combination of line statuses. It also makes explicit a decision that is otherwise made by accident: **which line status dominates**. An order with one shipped line and one return in flight shows `RETURN_REQUESTED` here, because that is the state the customer needs to act on. A different business might prioritize differently. Either is defensible; making the choice implicit in scattered `if` statements is not.

The rollup must never disagree with the lines. Two mechanisms keep it honest: it is recomputed inside the same transaction as any line Transition, and a reconciliation job asserts agreement across all open orders. The second exists because the first is exactly the kind of code that gets bypassed by a data fix or a new code path.

### Inventory reservation: an Action that crosses a service boundary

`reserveInventory` on `placeOrder` is the canonical compensable Action, and it is where the order lifecycle stops being a local state machine and becomes a [Saga](../../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md). Inventory lives in a different service with its own database, so the order transaction cannot include the reservation atomically.

```mermaid
sequenceDiagram
    autonumber
    participant C as Customer
    participant O as OrderService
    participant DB as Orders DB
    participant I as InventoryService
    participant P as PaymentService

    C->>O: POST /orders (3 lines)
    O->>DB: BEGIN; INSERT order (status='PLACED'), lines (status='PENDING_RESERVATION')
    O->>DB: INSERT outbox (ReserveInventoryRequested, key=order:9f2:RESERVE)
    O->>DB: COMMIT
    O-->>C: 201 {orderId, status: PLACED}

    Note over O,I: outbox relay delivers at-least-once
    O->>I: reserve(order 9f2, lines, key=order:9f2:RESERVE)
    I-->>O: reserved lines 1,2; line 3 unavailable
    O->>DB: line 1,2 -> RESERVED; line 3 -> BACKORDERED
    O->>DB: rollup -> PLACED (partial reservation is still PLACED)

    O->>P: authorize(amount for lines 1,2 only, key=order:9f2:AUTH)
    P-->>O: authorized, holdRef=h77
    O->>DB: PLACED -> PAYMENT_AUTHORIZED, version += 1
    Note over O: authorize only what can be fulfilled —<br/>never hold funds for a backordered line
```

Three properties make this correct, and all three are general.

The reservation request is emitted through a transactional **outbox** in the same transaction as the order insert, so the order and the intent to reserve commit atomically. Without it, a crash between the two leaves an order with no reservation and no record that one was wanted. This is the pattern from [Saga as a Distributed State Machine](../../part-4-distributed-systems/06-saga-as-a-distributed-state-machine/README.md); the cross-service delivery mechanics are the sibling handbook's subject, in [Category E — Saga and Outbox for Reliable Publishing](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md).

The reservation carries an idempotency key derived from the order, so an at-least-once outbox relay cannot double-reserve. The inventory service's own concurrency control — a conditional `UPDATE` decrementing available stock — is what makes the reservation itself safe against other orders; that is the double-booking problem, and it is treated in depth in [Category A — Concurrency and Double Booking](../../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-4-distributed-systems/01-concurrency-and-double-booking/README.md).

Partial reservation is a normal outcome, not an error. Two lines reserved and one short means the order proceeds with two lines and the third is `BACKORDERED` — and, critically, payment authorizes only the reservable amount. Authorizing the full order total and refunding later is a worse customer experience and a worse accounting outcome than authorizing what can actually be shipped.

Every reservation needs an expiry, because a reservation held by an order that never authorizes is inventory removed from sale for no revenue. The `authTimeout` on `Placed` and the reservation's own TTL are two views of the same requirement, and they must be consistent — the order's timer should fire before the reservation expires, so the order releases the reservation deliberately rather than discovering it gone.

### Partial fulfilment, properly

Partial fulfilment is where most order designs quietly break, because it forces four things to be per-line rather than per-order.

| Concern | Per-order (wrong) | Per-line (right) |
|---|---|---|
| Status | one `status` | line `status` plus a derived order rollup |
| Payment capture | capture the full total on ship | capture the shipped subtotal per shipment |
| Cancellation | cancel the whole order | cancel unshipped lines; shipped lines go to return |
| Return window | one window from delivery | one window per shipment, from *that* shipment's delivery |

Payment is the one that draws blood. A card authorization can generally be captured incrementally, and each shipment captures its own subtotal. So an order for ₹5,000 that ships ₹3,000 today and ₹2,000 next week performs two captures against one authorization — and if the second shipment never happens, the remaining authorization is voided rather than refunded, which avoids a refund fee and a customer-visible charge-then-credit.

```java
/** Capture only what shipped, and only the amount not already captured. */
@Transactional
public void onShipmentDispatched(UUID orderId, UUID shipmentId) {
    var order = orders.lockForUpdate(orderId);
    var shipped = lines.byShipment(shipmentId);
    Money amount = shipped.stream().map(OrderLine::extendedPrice).reduce(Money.ZERO, Money::plus)
                          .plus(shippingFor(shipmentId)).plus(taxFor(shipmentId));

    payments.captureIncremental(order.holdRef(), amount,
            "order:%s:shipment:%s:CAPTURE".formatted(orderId, shipmentId));  // idempotency key

    shipped.forEach(l -> lineMachine.fire(l.id(), new LineTrigger.Shipped(shipmentId)));
    order.setStatus(Rollup.rollup(lines.statusesOf(orderId)));   // derived, never commanded
    order.bumpVersion();
}
```

The idempotency key including the shipment id is what allows several captures against one authorization while still deduplicating retries of *each* capture. A key of `order:9f2:CAPTURE` would let the first capture through and silently swallow the second, shipping goods that were never charged for.

Cancellation under partial fulfilment is the other trap. "Cancel my order" after one shipment has left cannot mean what it means before: the shipped lines must become a return, and the unshipped lines are cancelled with their authorization voided. Modelling this as a single order-level `cancel` produces either a refusal (bad experience) or a lie (order marked `CANCELLED` while a parcel is in transit). The correct shape is that `cancel` is dispatched per line by the line's own State, and the order's rollup reports the mixed outcome.

### The return window: a Guard that changes without a Trigger

`requestReturn [withinReturnWindow]` is a Guard whose truth value changes with the passage of time, and that makes it different in kind from `[fundsAvailable]`. Two consequences follow.

**The Guard must read a stored deadline, not compute a duration.** Storing `return_window_ends_at` at delivery time, rather than evaluating `delivered_at + 30 days` at request time, means the policy in force at delivery governs, and a policy change next quarter does not retroactively reopen or close windows. It also makes the deadline visible to the customer, indexable, and auditable.

**Expiry needs its own Trigger.** A window that merely stops permitting returns leaves the order in `Delivered` forever. The `returnWindowExpired` timer moves it to `Closed`, which is what finalizes revenue and lets the order be archived. This is the general rule from [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md): a time-bounded Guard needs a companion Timer-driven Transition, or the Context accumulates in a State nobody is watching.

The per-shipment subtlety matters here too. With two shipments delivered a week apart, there are two windows. Storing the deadline on the line (or shipment) rather than the order is what makes that expressible, and the order-level `returnWindowExpired` fires only when the *last* window closes.

```sql
-- Extend a window (goodwill, or a holiday policy) without touching business logic.
UPDATE order_lines
   SET return_window_ends_at = return_window_ends_at + INTERVAL '15 days'
 WHERE order_id = $1 AND status = 'DELIVERED' AND return_window_ends_at > now();

-- The Guard, as a query. One row means the return is permitted.
SELECT 1 FROM order_lines
 WHERE id = $1 AND status = 'DELIVERED'
   AND return_window_ends_at > now()
   AND returnable;
```

Some categories are never returnable — perishables, personalized goods, digital downloads that have been accessed. That is a per-line boolean, not a per-order policy, and it belongs in the Guard alongside the window.

### Notifications: Observer, and why the machine must not know about email

Every Transition in this lifecycle has customer-visible consequences: order confirmation, shipping notice, delivery confirmation, refund notice. Wiring those into the transition function couples the order machine to an email service, an SMS gateway, a push service, and a marketing analytics pipeline — and makes the machine untestable without all four.

The [Observer](../../part-5-design-patterns/04-observer-pattern/README.md) shape is to publish a domain event per Transition and let subscribers decide. The publication is an after-commit Action, and it goes through the same outbox as the inventory request so that a Transition and its notification cannot diverge.

```java
// One event type per Transition, published after commit via the outbox.
public sealed interface OrderEvent {
    record OrderPlaced(UUID orderId, Money total, Instant at) implements OrderEvent { }
    record PaymentAuthorized(UUID orderId, String holdRef, Instant at) implements OrderEvent { }
    record ShipmentDispatched(UUID orderId, UUID shipmentId, String tracking, Instant at)
            implements OrderEvent { }
    record OrderDelivered(UUID orderId, UUID shipmentId, Instant returnWindowEndsAt)
            implements OrderEvent { }
    record RefundIssued(UUID orderId, Money amount, String reason, Instant at) implements OrderEvent { }
}
```

The important discipline is that the *order machine does not know who is listening*. A marketing team adding a "your return window closes in 3 days" campaign subscribes to `OrderDelivered` and schedules from `returnWindowEndsAt`; no change to the order service. That is the whole payoff, and it is worth naming because the alternative — a `notificationService.sendReturnWindowReminder()` call inside the machine — is how order services grow to forty dependencies.

## Model / Design

```mermaid
classDiagram
    class Order {
        +UUID id
        +UUID customerId
        +Status status
        +long version
        +Money subtotalMinor
        +Money capturedMinor
        +String holdRef
        +Instant nextTimerAt
        +recomputeStatus()
    }
    class OrderLine {
        +UUID id
        +UUID orderId
        +UUID skuId
        +int quantity
        +Money unitPriceMinor
        +Status status
        +long version
        +UUID shipmentId
        +boolean returnable
        +Instant returnWindowEndsAt
    }
    class Shipment {
        +UUID id
        +UUID orderId
        +UUID warehouseId
        +Status status
        +String carrier
        +String trackingNumber
        +Money capturedMinor
        +Instant deliveredAt
    }
    class InventoryReservation {
        +UUID id
        +UUID orderLineId
        +UUID skuId
        +int quantity
        +Status status
        +Instant expiresAt
    }
    class PaymentAuthorization {
        +String holdRef
        +Money authorizedMinor
        +Money capturedMinor
        +Status status
    }
    class Rma {
        +UUID id
        +UUID orderLineId
        +Status status
        +String reasonCode
        +Money refundMinor
        +Money restockingFeeMinor
        +Instant expiresAt
    }
    class OutboxMessage {
        +UUID id
        +String aggregateType
        +UUID aggregateId
        +String eventType
        +JSONB payload
        +Instant publishedAt
    }
    Order "1" --> "*" OrderLine
    Order "1" --> "*" Shipment
    Order "1" --> "0..1" PaymentAuthorization
    OrderLine "1" --> "0..1" InventoryReservation
    OrderLine "1" --> "0..1" Rma
    Shipment "1" --> "*" OrderLine
```

`Shipment` is a Context in its own right with its own lifecycle (`CREATED → PICKING → PACKED → DISPATCHED → IN_TRANSIT → DELIVERED`, plus `LOST`). It exists because a carrier's tracking events belong to a parcel, not to an order, and because a delivery date — which starts a return window — is a property of a shipment. An order with three shipments has three delivery dates, and no order-level field can hold that.

### The line lifecycle

```mermaid
stateDiagram-v2
    [*] --> PendingReservation : create
    PendingReservation --> Reserved : reserved [stockAvailable] / holdStock
    PendingReservation --> Backordered : reservationFailed [noStock] / addToBackorderQueue

    Reserved --> Picking : pickTaskCreated [warehouseAssigned]
    Reserved --> Cancelled : cancel / releaseStock
    Reserved --> Backordered : reservationExpired [orderNotAuthorized] / releaseStock

    Picking --> Packed : picked [quantityPickedMatches] / assignToShipment
    Picking --> Backordered : pickShort [physicalStockMissing] / adjustInventory, notifyCustomer
    Picking --> Cancelled : cancel [notYetPicked] / releaseStock

    Packed --> Shipped : dispatched [trackingAssigned] / captureLineAmount
    Shipped --> Delivered : deliveryConfirmed / setReturnWindow(30d)
    Shipped --> Lost : deliveryTimeout [noScanFor 14d] / openCarrierClaim

    Delivered --> ReturnInFlight : rmaIssued [withinReturnWindow && returnable] / createRma
    Delivered --> Closed : returnWindowExpired / recogniseRevenue

    ReturnInFlight --> Returned : returnInspected [inspectionPassed] / restockStock
    ReturnInFlight --> Delivered : rmaExpired [notReceived] / voidRma
    Returned --> Refunded : refundIssued / creditCustomer

    Lost --> Refunded : claimSettled / creditCustomer
    Backordered --> Reserved : restocked [stockAvailable] / holdStock
    Backordered --> Cancelled : backorderExpired / notifyCustomer

    Refunded --> [*]
    Cancelled --> [*]
    Closed --> [*]
```

`Picking → Backordered` on `pickShort` is the edge that acknowledges physical reality: the system said there were four units and the shelf had three. Inventory systems drift from shelves, and a line lifecycle without this edge forces a warehouse operator to either ship nothing or lie. Note the `adjustInventory` Action — the discrepancy is recorded, which is what makes cycle counting and shrinkage analysis possible.

### The failure path: two warehouses shipping concurrently

```mermaid
sequenceDiagram
    autonumber
    participant W1 as Warehouse Mumbai
    participant W2 as Warehouse Delhi
    participant OS as OrderService
    participant DB as PostgreSQL

    Note over DB: Order 9f2 v=4: line1 PACKED (W1), line2 PACKED (W2), line3 SHIPPED

    W1->>OS: dispatched(line1, shipment S1)
    W2->>OS: dispatched(line2, shipment S2)

    OS->>DB: UPDATE order_lines SET status='SHIPPED' WHERE id=line1 AND version=2
    DB-->>OS: 1 row — line-level, no conflict with line2
    OS->>DB: UPDATE order_lines SET status='SHIPPED' WHERE id=line2 AND version=1
    DB-->>OS: 1 row — different row, no conflict

    OS->>DB: SELECT ... FROM orders WHERE id=9f2 FOR UPDATE   (W1's txn)
    OS->>DB: rollup(lines) -> SHIPPED; UPDATE orders SET status='SHIPPED', version=5
    Note over DB: W2's txn blocks on the order row lock, then proceeds
    OS->>DB: rollup(lines) -> SHIPPED; UPDATE orders SET status='SHIPPED', version=6
    Note over DB: rollup is idempotent — recomputing it twice<br/>yields the same answer, so the second write is harmless
```

Two properties make this work. Line Transitions never contend, because they touch different rows with their own `version` columns — which is the payoff for making lines Contexts. And the rollup is *idempotent and derived*, so serializing it behind an order-row lock costs a brief wait and cannot produce a wrong answer regardless of interleaving. Contrast with an order-level status that each warehouse *computes and commands*: there, the second writer would need to know what the first decided, and an optimistic-lock retry loop would be mandatory.

The order row lock is deliberately taken *after* the line update, and held briefly. Taking it first would serialize all warehouse activity on an order, which for a large multi-line order is real throughput lost for no correctness gain.

## Code

```java
package com.handbook.statemachine.order;

public sealed interface OrderLineState
        permits OrderLineState.PendingReservation, OrderLineState.Reserved, OrderLineState.Picking,
                OrderLineState.Packed, OrderLineState.Shipped, OrderLineState.Delivered,
                OrderLineState.ReturnInFlight, OrderLineState.Returned, OrderLineState.Refunded,
                OrderLineState.Backordered, OrderLineState.Lost, OrderLineState.Cancelled,
                OrderLineState.Closed {

    record PendingReservation(int quantity) implements OrderLineState { }
    record Reserved(UUID reservationId, Instant expiresAt) implements OrderLineState { }
    record Picking(UUID warehouseId, UUID pickTaskId) implements OrderLineState { }
    record Packed(UUID shipmentId) implements OrderLineState { }
    record Shipped(UUID shipmentId, String tracking, Money capturedMinor) implements OrderLineState { }
    record Delivered(UUID shipmentId, Instant deliveredAt, Instant returnWindowEndsAt)
            implements OrderLineState { }
    record ReturnInFlight(UUID rmaId, Instant rmaExpiresAt) implements OrderLineState { }
    record Returned(UUID rmaId, boolean inspectionPassed) implements OrderLineState { }
    record Refunded(Money refundedMinor, Money restockingFeeMinor) implements OrderLineState { }
    record Backordered(Instant windowEndsAt, String reason) implements OrderLineState { }
    record Lost(String claimRef) implements OrderLineState { }
    record Cancelled(String reason, Money voidedMinor) implements OrderLineState { }
    record Closed(Instant revenueRecognisedAt) implements OrderLineState { }

    default boolean terminal() {
        return this instanceof Refunded || this instanceof Cancelled || this instanceof Closed;
    }

    /** Stock is held: a Transition out of these into a non-holding State must release it. */
    default boolean holdsStock() {
        return this instanceof Reserved || this instanceof Picking || this instanceof Packed;
    }

    /** Money has been captured: cancellation here means a refund, not a void. */
    default boolean capturedFunds() {
        return this instanceof Shipped || this instanceof Delivered
            || this instanceof ReturnInFlight || this instanceof Closed;
    }
}
```

`holdsStock()` and `capturedFunds()` are the two predicates that make the compensation obligations checkable rather than remembered:

```java
@Test
void everyTransitionOutOfStockHoldingReleasesStock() {
    for (var edge : lineMachine.allEdges()) {
        if (edge.from().holdsStock() && !edge.to().holdsStock() && !edge.to().capturedFunds()) {
            assertThat(edge.actionNames())
                .as("edge %s -> %s leaks reserved stock", edge.from().status(), edge.to().status())
                .containsAnyOf("releaseStock", "adjustInventory", "restockStock");
        }
    }
}

@Test
void cancellationAfterCaptureRefundsRatherThanVoids() {
    for (var edge : lineMachine.edgesWithTrigger("Cancel")) {
        if (edge.from().capturedFunds()) {
            assertThat(edge.actionNames()).contains("refundCustomer").doesNotContain("voidAuthorization");
        } else {
            assertThat(edge.actionNames()).contains("voidAuthorization").doesNotContain("refundCustomer");
        }
    }
}
```

The second test encodes a rule that is easy to state and easy to violate: voiding an authorization that has already been captured fails at the gateway, and refunding an uncaptured authorization creates a credit for money never taken. Which one is correct depends entirely on the origin State, which is exactly why it belongs in the machine.

The line transition function, showing the return-window Guard and the per-shipment capture:

```java
@Component
public class OrderLineTransitionFunction {

    private final ReturnPolicy returnPolicy;

    public TransitionResult apply(OrderLineState current, LineTrigger trigger, LineView view) {
        return switch (current) {
            case OrderLineState.Packed s     -> fromPacked(s, trigger, view);
            case OrderLineState.Shipped s    -> fromShipped(s, trigger, view);
            case OrderLineState.Delivered s  -> fromDelivered(s, trigger, view);
            case OrderLineState.Reserved s   -> fromReserved(s, trigger, view);
            case OrderLineState.Picking s    -> fromPicking(s, trigger, view);
            case OrderLineState.Backordered s -> fromBackordered(s, trigger, view);
            case OrderLineState.ReturnInFlight s -> fromReturnInFlight(s, trigger, view);
            case OrderLineState.Returned s   -> fromReturned(s, trigger, view);
            case OrderLineState.Lost s       -> fromLost(s, trigger, view);
            case OrderLineState.PendingReservation s -> fromPendingReservation(s, trigger, view);
            case OrderLineState.Refunded s   -> new Rejected("TERMINAL", "Line already refunded");
            case OrderLineState.Cancelled s  -> new Rejected("TERMINAL", "Line already cancelled");
            case OrderLineState.Closed s     -> new Rejected("TERMINAL", "Line closed");
        };
    }

    private TransitionResult fromPacked(OrderLineState.Packed s, LineTrigger t, LineView view) {
        return switch (t) {
            case LineTrigger.Dispatched d -> new Applied(
                    new OrderLineState.Shipped(s.shipmentId(), d.tracking(), view.lineAmount()),
                    List.of(// key includes the shipment: several captures, one per parcel
                            ActionSpec.of("captureIncremental", view.lineAmount(),
                                    "order:%s:shipment:%s:CAPTURE"
                                            .formatted(view.orderId(), s.shipmentId())),
                            ActionSpec.afterCommit("publish", "ShipmentDispatched")));
            case LineTrigger.Cancel c -> new Rejected("ALREADY_PACKED",
                    "Line is packed; cancel the shipment or start a return after delivery");
            default -> new Rejected("INVALID_TRANSITION", "Not legal in PACKED");
        };
    }

    private TransitionResult fromDelivered(OrderLineState.Delivered s, LineTrigger t, LineView view) {
        return switch (t) {
            // Time-bounded Guard: reads the STORED deadline, not a recomputed duration.
            case LineTrigger.RequestReturn rr when Instant.now().isAfter(s.returnWindowEndsAt()) ->
                    new Rejected("RETURN_WINDOW_CLOSED",
                            "Window closed on %s".formatted(s.returnWindowEndsAt()));
            case LineTrigger.RequestReturn rr when !view.returnable() ->
                    new Rejected("NOT_RETURNABLE", "This item cannot be returned");
            case LineTrigger.RequestReturn rr -> new Applied(
                    new OrderLineState.ReturnInFlight(UUID.randomUUID(),
                            Instant.now().plus(Duration.ofDays(14))),
                    List.of(ActionSpec.of("createRma", rr.reasonCode()),
                            ActionSpec.of("armTimer", "rmaExpiry", Duration.ofDays(14)),
                            ActionSpec.afterCommit("publish", "RmaIssued")));

            // The companion Timer-driven Transition: without it the line sits in DELIVERED forever.
            case LineTrigger.ReturnWindowExpired rwe -> new Applied(
                    new OrderLineState.Closed(Instant.now()),
                    List.of(ActionSpec.of("recogniseRevenue", view.lineAmount())));

            default -> new Rejected("INVALID_TRANSITION", "Not legal in DELIVERED");
        };
    }
}
```

The order service, showing the rollup discipline:

```java
@Service
public class OrderService {

    @Transactional
    public OrderView fireLineTrigger(UUID lineId, LineTrigger trigger) {
        var line = lines.findById(lineId).orElseThrow();
        var result = lineFn.apply(StateCodec.decodeLine(line), trigger, LineView.of(line));

        if (result instanceof Rejected r)
            throw new InvalidTransitionException(r.code(), r.message(), line.getStatus());
        var applied = (Applied) result;

        dispatcher.runTransactional(applied.actions(), line);
        if (lines.updateStatus(lineId, applied.next().status(), line.getVersion()) == 0)
            throw new ConcurrentTransitionException(lineId);
        lineLog.append(lineId, line.getStatus(), applied.next().status(), trigger);

        // Order status is DERIVED. Lock the order briefly, recompute, write.
        var order = orders.lockForUpdate(line.getOrderId());
        var rolled = Rollup.rollup(lines.statusesOf(order.getId()));
        if (!rolled.equals(order.getStatus())) {
            orderLog.append(order.getId(), order.getStatus(), rolled, "ROLLUP");
            orders.updateStatus(order.getId(), rolled, order.getVersion());
        }
        dispatcher.runAfterCommit(applied.actions(), line);
        return OrderView.of(order, lines.byOrder(order.getId()));
    }
}
```

Logging the rollup as its own Transition-Log entry with Trigger `ROLLUP` is a small decision with real value: order-level status changes are then reconstructible and attributable to the line change that caused them, which is what a customer-service timeline needs.

## Database

```sql
CREATE TABLE orders (
    id                UUID PRIMARY KEY,
    customer_id       UUID NOT NULL REFERENCES customers(id),
    status            VARCHAR(24) NOT NULL DEFAULT 'PLACED',
    version           BIGINT      NOT NULL DEFAULT 0,
    subtotal_minor    BIGINT      NOT NULL CHECK (subtotal_minor >= 0),
    captured_minor    BIGINT      NOT NULL DEFAULT 0 CHECK (captured_minor >= 0),
    refunded_minor    BIGINT      NOT NULL DEFAULT 0 CHECK (refunded_minor >= 0),
    hold_ref          VARCHAR(64),
    currency          CHAR(3)     NOT NULL,
    timer_name        VARCHAR(32),
    next_timer_at     TIMESTAMPTZ,
    placed_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    status_changed_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT o_status_valid CHECK (status IN
        ('PLACED','PAYMENT_FAILED','PAYMENT_AUTHORIZED','FULFILLING','PARTIALLY_SHIPPED',
         'SHIPPED','BACKORDERED','DELIVERED','LOST','RETURN_REQUESTED','RETURNED',
         'REFUNDED','PARTIALLY_REFUNDED','CANCELLED','CLOSED')),
    CONSTRAINT o_hold_when_authorized CHECK (
        status NOT IN ('PAYMENT_AUTHORIZED','FULFILLING','PARTIALLY_SHIPPED') OR hold_ref IS NOT NULL),
    CONSTRAINT o_captured_within_subtotal CHECK (captured_minor <= subtotal_minor),
    CONSTRAINT o_refund_within_capture CHECK (refunded_minor <= captured_minor),
    -- Pre-shipment States must have an escape timer; Terminal States must not.
    CONSTRAINT o_timer_when_pending CHECK (
        status NOT IN ('PLACED','PAYMENT_FAILED','BACKORDERED') OR next_timer_at IS NOT NULL),
    CONSTRAINT o_no_timer_when_terminal CHECK (
        status NOT IN ('REFUNDED','PARTIALLY_REFUNDED','CANCELLED','CLOSED') OR next_timer_at IS NULL)
);

CREATE TABLE order_lines (
    id                     UUID PRIMARY KEY,
    order_id               UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    sku_id                 UUID NOT NULL REFERENCES skus(id),
    quantity               INTEGER     NOT NULL CHECK (quantity > 0),
    unit_price_minor       BIGINT      NOT NULL CHECK (unit_price_minor >= 0),
    tax_minor              BIGINT      NOT NULL DEFAULT 0,
    status                 VARCHAR(24) NOT NULL DEFAULT 'PENDING_RESERVATION',
    version                BIGINT      NOT NULL DEFAULT 0,
    shipment_id            UUID REFERENCES shipments(id),
    reservation_id         UUID,
    rma_id                 UUID,
    returnable             BOOLEAN     NOT NULL DEFAULT true,
    -- The stored deadline: the policy in force at delivery governs, permanently.
    return_window_ends_at  TIMESTAMPTZ,
    captured_minor         BIGINT      NOT NULL DEFAULT 0,
    delivered_at           TIMESTAMPTZ,
    status_changed_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT ol_status_valid CHECK (status IN
        ('PENDING_RESERVATION','RESERVED','PICKING','PACKED','SHIPPED','DELIVERED',
         'RETURN_IN_FLIGHT','RETURNED','REFUNDED','BACKORDERED','LOST','CANCELLED','CLOSED')),
    CONSTRAINT ol_shipment_when_packed CHECK (
        status NOT IN ('PACKED','SHIPPED','DELIVERED') OR shipment_id IS NOT NULL),
    CONSTRAINT ol_window_when_delivered CHECK (
        (status = 'DELIVERED') <= (return_window_ends_at IS NOT NULL)),
    CONSTRAINT ol_rma_when_returning CHECK (
        (status IN ('RETURN_IN_FLIGHT','RETURNED')) = (rma_id IS NOT NULL)),
    CONSTRAINT ol_captured_when_shipped CHECK (status <> 'SHIPPED' OR captured_minor > 0)
);

CREATE TABLE shipments (
    id               UUID PRIMARY KEY,
    order_id         UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    warehouse_id     UUID NOT NULL,
    status           VARCHAR(24) NOT NULL DEFAULT 'CREATED',
    version          BIGINT      NOT NULL DEFAULT 0,
    carrier          VARCHAR(32),
    tracking_number  VARCHAR(64),
    captured_minor   BIGINT      NOT NULL DEFAULT 0,
    dispatched_at    TIMESTAMPTZ,
    delivered_at     TIMESTAMPTZ,

    CONSTRAINT s_status_valid CHECK (status IN
        ('CREATED','PICKING','PACKED','DISPATCHED','IN_TRANSIT','DELIVERED','LOST')),
    CONSTRAINT s_tracking_when_dispatched CHECK (
        status NOT IN ('DISPATCHED','IN_TRANSIT','DELIVERED') OR tracking_number IS NOT NULL),
    CONSTRAINT s_unique_tracking UNIQUE (carrier, tracking_number)
);

CREATE TABLE outbox (
    id             UUID PRIMARY KEY,
    aggregate_type VARCHAR(24) NOT NULL,
    aggregate_id   UUID        NOT NULL,
    event_type     VARCHAR(48) NOT NULL,
    payload        JSONB       NOT NULL,
    idempotency_key VARCHAR(96) NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ,
    CONSTRAINT outbox_key_unique UNIQUE (idempotency_key)
);

CREATE INDEX idx_ol_by_order       ON order_lines (order_id, status);
CREATE INDEX idx_ol_window_expiry  ON order_lines (return_window_ends_at)
    WHERE status = 'DELIVERED';
CREATE INDEX idx_ol_backordered    ON order_lines (sku_id, status_changed_at)
    WHERE status = 'BACKORDERED';
CREATE INDEX idx_o_due_timers      ON orders (next_timer_at)
    WHERE status IN ('PLACED','PAYMENT_FAILED','BACKORDERED');
CREATE INDEX idx_outbox_unpublished ON outbox (created_at) WHERE published_at IS NULL;
CREATE INDEX idx_o_customer        ON orders (customer_id, placed_at DESC);
```

`ol_window_when_delivered` uses `<=` on booleans, which in PostgreSQL reads as implication: if the line is `DELIVERED`, a return window must exist. It is written as an implication rather than an equality because the window persists into `CLOSED` and `RETURN_IN_FLIGHT`, where it remains useful evidence.

`ol_captured_when_shipped` is the constraint that catches the most expensive class of bug in this domain: goods shipped with no money captured. Any code path that ships without capturing fails at the database.

The reconciliation job that keeps the rollup honest:

```sql
-- Orders whose stored status disagrees with their lines. Should always be empty.
WITH derived AS (
    SELECT o.id,
           o.status AS stored,
           CASE
             WHEN bool_and(ol.status = 'CANCELLED')                             THEN 'CANCELLED'
             WHEN bool_and(ol.status IN ('REFUNDED','CANCELLED'))               THEN 'REFUNDED'
             WHEN bool_or(ol.status IN ('RETURN_IN_FLIGHT','RETURNED'))         THEN 'RETURN_REQUESTED'
             WHEN bool_and(ol.status IN ('DELIVERED','CLOSED','CANCELLED'))     THEN 'DELIVERED'
             WHEN bool_or(ol.status IN ('SHIPPED','DELIVERED'))
              AND bool_or(ol.status IN ('RESERVED','PICKING','PACKED','BACKORDERED'))
                                                                               THEN 'PARTIALLY_SHIPPED'
             WHEN bool_and(ol.status IN ('SHIPPED','CANCELLED'))                THEN 'SHIPPED'
             WHEN bool_and(ol.status IN ('BACKORDERED','CANCELLED'))            THEN 'BACKORDERED'
             WHEN bool_or(ol.status IN ('PICKING','PACKED'))                    THEN 'FULFILLING'
             ELSE 'PAYMENT_AUTHORIZED'
           END AS computed
      FROM orders o JOIN order_lines ol ON ol.order_id = o.id
     WHERE o.status NOT IN ('PLACED','PAYMENT_FAILED','CANCELLED','CLOSED')
     GROUP BY o.id, o.status)
SELECT * FROM derived WHERE stored <> computed;

-- Reservations held by orders that never authorized: inventory removed from sale for free.
SELECT ol.id, ol.sku_id, ol.quantity, o.placed_at, now() - o.placed_at AS held_for
  FROM order_lines ol JOIN orders o ON o.id = ol.order_id
 WHERE ol.status = 'RESERVED' AND o.status = 'PLACED'
   AND o.placed_at < now() - INTERVAL '20 minutes'
 ORDER BY held_for DESC;

-- Return-rate by SKU, from line history. Drives catalogue and sizing decisions.
SELECT sku_id,
       count(*) FILTER (WHERE status IN ('RETURNED','REFUNDED'))               AS returned,
       count(*) FILTER (WHERE status IN ('DELIVERED','CLOSED','RETURNED','REFUNDED')) AS delivered,
       round(100.0 * count(*) FILTER (WHERE status IN ('RETURNED','REFUNDED'))
             / nullif(count(*) FILTER (WHERE status IN
               ('DELIVERED','CLOSED','RETURNED','REFUNDED')), 0), 1) AS return_pct
  FROM order_lines
 WHERE status_changed_at > now() - INTERVAL '90 days'
 GROUP BY 1 HAVING count(*) > 50 ORDER BY return_pct DESC NULLS LAST;

-- Money integrity: captured must equal the sum of shipment captures, always.
SELECT o.id, o.captured_minor, coalesce(sum(s.captured_minor), 0) AS shipment_total
  FROM orders o LEFT JOIN shipments s ON s.order_id = o.id
 GROUP BY o.id, o.captured_minor
HAVING o.captured_minor <> coalesce(sum(s.captured_minor), 0);
```

The first and last queries are audits of derived data — the order rollup and the captured total — and they exist because derived values drift. Every design that maintains a denormalized value should ship the query that proves it right, and should run it on a schedule rather than during an incident.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Where status lives | one `status` on the order | per-line `status` with a derived order rollup | Per-line. Two warehouses progressing two lines concurrently cannot be modelled with one status and one `version`. |
| Order status semantics | commanded by whoever transitions | derived, recomputed after every line Transition | Derived. A derived value is idempotent under concurrent recomputation; a commanded one needs conflict resolution. |
| Rollup implementation | scattered `if`s at each call site | one pure, total function plus a reconciliation query | One function, plus the audit query. Which line status dominates is a business decision that must be visible. |
| Payment on partial shipment | capture the full total at first ship | incremental capture per shipment | Per shipment, keyed by shipment id. A single capture key silently swallows the second parcel's charge. |
| Unfulfilled remainder | refund | void the uncaptured authorization | Void. A refund means a visible charge-then-credit and a fee for nothing. |
| Declined payment | `Cancelled` | `PaymentFailed`, recoverable while stock is held | `PaymentFailed`. Collapsing it releases inventory and loses a recoverable order. |
| All lines short | `Cancelled` | `Backordered` with a bounded window | `Backordered`. Cancelling immediately abandons demand a restock would have satisfied. |
| Lost parcels | leave in `Shipped` | a `Lost` State that is *not* Terminal | `Lost`, non-Terminal. A parcel found three weeks later must be able to become `Delivered`. |
| `Delivered` terminality | Terminal | non-Terminal, with `Closed` after the return window | Non-Terminal. A return is still possible; revenue is finalized at `Closed`. |
| Return window Guard | compute `delivered_at + 30 days` at request time | store `return_window_ends_at` at delivery | Store it. The policy in force at delivery governs, and a policy change must not retroactively move windows. |
| Return window scope | one per order | one per shipment/line | Per shipment. Two deliveries a week apart genuinely have two windows. |
| Window expiry | let the Guard just stop passing | a `returnWindowExpired` Timer-driven Transition | Timer. Otherwise orders accumulate in `Delivered` and revenue is never recognized. |
| Non-returnable items | order-level policy | per-line `returnable` flag in the Guard | Per line. Perishables and personalized goods sit in the same order as normal goods. |
| Inventory reservation | direct synchronous call | transactional outbox plus an idempotency key | Outbox. Order insert and reservation intent must commit atomically. |
| Partial reservation | fail the whole order | proceed with reservable lines, backorder the rest | Proceed, and authorize only the reservable amount. |
| Cancel after partial shipment | refuse | per-line dispatch: void unshipped, return shipped | Per line. Refusing is bad experience; marking the order `CANCELLED` while a parcel flies is a lie. |
| Notifications | called from the transition function | domain events via the outbox, Observer-style | Events. Otherwise the order service accumulates a dependency per channel. |
| Order lock ordering | lock the order first | update the line, then briefly lock the order for the rollup | Line first. Locking the order first serializes all warehouse activity on it. |

## Interview Angle

- The question that separates levels is "what is the order's status when one of three lines has shipped?" Candidates who reach for a `PARTIALLY_SHIPPED` order State are halfway there; the strong answer is that lines are the Contexts and the order's status is a derived rollup — with the follow-up observation that this is also what makes two warehouses non-conflicting.
- Ask how payment works across two shipments a week apart. Incremental capture per shipment, keyed by shipment id, plus voiding the remainder rather than refunding, is the answer that shows familiarity with real payment rails.
- Ask what happens when the warehouse picks three of four units that the system said were in stock. A `Picking → Backordered` edge with an inventory adjustment is right; candidates who assume system stock is truth have not worked with a warehouse.
- Ask them to implement "returns allowed within 30 days." Watch for whether the deadline is stored or recomputed. Recomputing means a policy change retroactively reopens closed windows, which is a real incident, and storing it also makes the deadline visible to the customer and indexable for the expiry sweeper.
- Ask what moves the order out of `Delivered`. If there is no `returnWindowExpired` timer, orders accumulate in `Delivered` forever and revenue is never recognized. This is the "time-bounded Guard needs a companion Timer" rule and generalizes widely.
- Ask whether `Lost` is Terminal. Saying yes and then being asked about a parcel found three weeks later is a useful moment; the strong answer models the late-delivery edge from the start.
- Ask how inventory reservation stays consistent when it lives in another service. The outbox plus idempotency key is the expected answer; naming the reservation TTL and ensuring the order's own timeout fires *before* it is the detail that signals production experience.
- Ask how they would verify the rollup is correct in production. Shipping the reconciliation query alongside the derived column is a strong, uncommon answer.

## Key Takeaways

- An order is not a single Context with one lifecycle; its lines (and shipments) are the Contexts, and the order's `status` is a derived rollup. That is what makes concurrent multi-warehouse fulfilment work without lock contention.
- The rollup must be one pure, total function, recomputed inside every line Transition and independently audited by a reconciliation query, because derived values drift.
- Partial fulfilment forces four things per-line: status, payment capture, cancellation semantics, and the return window. Any of them left per-order produces a wrong answer for multi-shipment orders.
- Capture incrementally, keyed by shipment; void the uncaptured remainder rather than refunding it. Whether cancellation means void or refund depends on the origin State, which is why it belongs in the machine.
- `PaymentFailed`, `Backordered`, and a non-Terminal `Lost` are the States that let real-world recoveries be represented instead of destroying an order that could still be saved.
- `Delivered` is not Terminal; `Closed` is. A time-bounded Guard needs a companion Timer-driven Transition, or Contexts accumulate in the State where the Guard silently stopped passing.
- Store the return-window deadline at delivery rather than recomputing it, so the policy in force at delivery governs permanently and the deadline is visible, indexable, and extensible.
- Reserve inventory through a transactional outbox with an idempotency key, treat partial reservation as normal, and authorize only what can actually be fulfilled.
- Publish a domain event per Transition and let notification, analytics, and marketing subscribe; the machine must not know who is listening.
- Next: [Document and Approval Workflow](../06-document-and-approval-workflow/README.md) turns to a lifecycle whose Transitions are performed by people, where the Guard counts sign-offs and the Transition Log is the product rather than a diagnostic.

## Further Reading

- Category A — [Concurrency and Double Booking](../../../../Category_A_Resource_Allocation_Booking/resource-booking-handbook/part-4-distributed-systems/01-concurrency-and-double-booking/README.md) — the inventory service's side of the reservation, treated as the scarce-capacity problem it is.
- Category E — [Saga and Outbox for Reliable Publishing](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-4-distributed-systems/05-saga-and-outbox-for-reliable-publishing/README.md) — the delivery mechanics behind the outbox this chapter uses for both inventory requests and customer notifications.
