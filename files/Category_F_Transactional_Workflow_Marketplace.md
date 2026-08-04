# Category F — Transactional / Workflow / Marketplace (Enriched)

**Analogy:** A restaurant order ticket traveling from waiter to kitchen to cashier, stamped with a status at every stage, recorded so nothing is double-charged or lost. This category is closest to real backend engineering — the Repository habit from the main roadmap matters most here.

**Common skeleton:** see the main Problem Bank doc — `Repository<T>` + `Transaction/Order` (with `status` and `idempotencyKey`) + orchestrator `Service`.

---

## 1. Library Management System — Easy

**Problem Statement**
Design a library system: books can have multiple physical copies; members borrow and return copies with due dates and overdue fines; members can place a hold/reservation on a currently-checked-out book and get notified when a copy becomes free.

**Entities / Classes**
- `Book` — title, ISBN
- `BookCopy` — status (AVAILABLE/CHECKED_OUT)
- `Member` — borrowedLoans, outstandingFines
- `Loan` — copy, member, dueDate, returnDate
- `Reservation` — book, member, timestamp (FIFO waitlist — reuse Category E's notifier)
- `LibraryService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class LibraryService:
    method borrow(member, copy) -> Loan:
        if member.borrowedLoans.size >= MAX_BOOKS_PER_MEMBER: raise BorrowLimitExceeded
        if copy.status != AVAILABLE: raise CopyNotAvailable
        copy.status = CHECKED_OUT
        loan = new Loan(copy, member, dueDate=now()+LOAN_PERIOD)
        loanRepository.save(loan)
        return loan

    method returnBook(loan):
        loan.returnDate = now()
        if loan.returnDate > loan.dueDate:
            fine = fineCalculator.calculate(loan.dueDate, loan.returnDate)
            loan.member.outstandingFines += fine
        loan.copy.status = AVAILABLE
        reservationService.onItemAvailable(loan.copy.book)   // notify next in waitlist
```

**Common Follow-Up Questions**
- How would you enforce and cleanly communicate a max-books-per-member limit?
- How would you cap overdue fines so they don't grow unboundedly?
- How would you make the reservation queue fair when a popular book has a long waitlist?
- How would you support renewing a loan, with a limit on the number of renewals?

---

## 2. Splitwise (Expense Sharing / Ledger) — Medium

**Problem Statement**
Design a system where a group of users logs shared expenses, splits each one (equally, by percentage, or by exact amount), and the system maintains running pairwise balances ("who owes whom how much"), supporting settle-up between two users.

**Entities / Classes**
- `User`, `Group` — members
- `Expense` — payer, amount, splitType, participants
- `SplitStrategy` (interface) — `computeShares(expense)` — `EqualSplit`, `PercentSplit`, `ExactSplit`
- `Balance` — userA, userB, amount (signed)
- `LedgerService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class LedgerService:
    method addExpense(expense, splitStrategy):
        shares = splitStrategy.computeShares(expense)   // Map<user, amountOwed>
        for user, amountOwed in shares:
            if user != expense.payer:
                updateBalance(user, expense.payer, amountOwed)   // user owes payer amountOwed
        expenseRepository.save(expense)

    method updateBalance(debtor, creditor, amount):
        balance = balanceRepository.findOrCreate(debtor, creditor)
        balance.amount += amount
        balanceRepository.save(balance)

    method settleUp(userA, userB, amount):
        updateBalance(userA, userB, -amount)   // reduces what A owes B
```

**Common Follow-Up Questions**
- How would you implement debt simplification (minimizing the number of transactions needed to settle an entire group)?
- How would you handle a user leaving a group while they still have an outstanding balance?
- How would you support expenses logged in different currencies?
- How would you make concurrent expense additions safe against lost updates on shared balances?

---

## 3. Restaurant / Food Ordering System — Medium

**Problem Statement**
Design an online food ordering system: a customer browses a restaurant's menu, places an order, the order progresses through a lifecycle (placed → confirmed → preparing → ready → out-for-delivery → delivered), and a delivery agent is assigned via some strategy. Customers should get status updates as the order progresses.

**Entities / Classes**
- `Restaurant`, `MenuItem` — availability, price
- `Order` — status, items, customer, restaurant
- `DeliveryAgent` — status (AVAILABLE/BUSY), location
- `AssignmentStrategy` (interface) — `assignAgent(order, availableAgents)`
- `OrderService` (orchestrator) — uses Observer to notify the customer on each transition

**Sample Solution (Pseudocode)**
```
class Order:
    status: OrderStatus = PLACED

    method confirm(): requireStatus(PLACED); status = CONFIRMED; notifyObservers()
    method startPreparing(): requireStatus(CONFIRMED); status = PREPARING; notifyObservers()
    method markReady(): requireStatus(PREPARING); status = READY; notifyObservers()

class OrderService:
    method markReady(order):
        order.markReady()
        agent = assignmentStrategy.assignAgent(order, deliveryAgentPool.available())
        if agent is null: waitlistForAgent(order)
        else:
            agent.status = BUSY
            order.status = OUT_FOR_DELIVERY
            order.notifyObservers()
```

**Common Follow-Up Questions**
- How would you handle a menu item becoming unavailable after the order is placed but before it's confirmed?
- How would you reassign a delivery agent who cancels mid-delivery?
- How would you support a cancellation window that closes once the kitchen starts preparing?
- How would you extend this to a marketplace supporting multiple restaurants in a single cart?

---

## 4. Inventory Management System — Medium

**Problem Statement**
Design a system tracking stock levels for products across one or more warehouses: support stock-in/stock-out operations, low-stock alerts, and — critically — temporarily reserving stock during checkout so two concurrent orders can't oversell the same last unit.

**Entities / Classes**
- `Product`, `Warehouse`
- `StockRecord` — product, warehouse, totalQuantity, reservedQuantity (available = total - reserved)
- `Reservation` — product, quantity, TTL, status
- `InventoryService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class InventoryService:
    method reserveStock(product, warehouse, quantity) -> Reservation:
        record = stockRepository.find(product, warehouse)
        available = record.totalQuantity - record.reservedQuantity
        if available < quantity: raise InsufficientStock
        record.reservedQuantity += quantity            // atomic compare-and-set in practice
        reservation = new Reservation(product, quantity, expiryTime=now()+CHECKOUT_WINDOW)
        return reservation

    method confirmReservation(reservation):
        record = stockRepository.find(reservation.product, reservation.warehouse)
        record.totalQuantity -= reservation.quantity
        record.reservedQuantity -= reservation.quantity

    method releaseReservation(reservation):            // on timeout or cancelled checkout
        record.reservedQuantity -= reservation.quantity

    // background job checks for a low totalQuantity and fires a reorder alert
```

**Common Follow-Up Questions**
- How would you guarantee no overselling when many checkout reservations and new orders race concurrently?
- How would you fulfill an order from the nearest warehouse that actually has enough stock?
- How would you design the low-stock/reorder alert mechanism (tie into Category E's Notification Service)?
- How would a product return correctly adjust stock back without double-counting?

---

## 5. Order Matching Engine — Hard

**Problem Statement**
Design the core of an exchange's order matching engine: buy and sell limit orders arrive continuously; the engine matches a new order against the best-priced resting orders on the opposite side, respecting price-time priority, and supports partial fills.

**Entities / Classes**
- `Order` — side (BUY/SELL), price, quantity, timestamp, status, filledQuantity
- `OrderBook` — buy side (max-heap by price, then by earliest timestamp), sell side (min-heap by price, then earliest timestamp)
- `Trade` — buyOrder, sellOrder, price, quantity
- `MatchingEngine` (orchestrator)

**Sample Solution (Pseudocode)**
```
class MatchingEngine:
    method submitOrder(order):
        oppositeSide = order.side == BUY ? orderBook.sellSide : orderBook.buySide
        while order.remainingQuantity() > 0 and oppositeSide.hasBestOrder() and pricesCross(order, oppositeSide.peek()):
            bestOpposite = oppositeSide.peek()
            tradedQuantity = min(order.remainingQuantity(), bestOpposite.remainingQuantity())
            trades.add(new Trade(order, bestOpposite, bestOpposite.price, tradedQuantity))
            order.fill(tradedQuantity); bestOpposite.fill(tradedQuantity)
            if bestOpposite.remainingQuantity() == 0: oppositeSide.pop()
        if order.remainingQuantity() > 0:
            (order.side == BUY ? orderBook.buySide : orderBook.sellSide).add(order)   // rests on the book

    method pricesCross(incoming, resting):
        return incoming.side == BUY ? incoming.price >= resting.price : incoming.price <= resting.price
```

**Common Follow-Up Questions**
- How would you support cancelling an order that's currently resting on the book?
- How would you add other order types (market orders, stop-loss) alongside limit orders?
- How would you guarantee deterministic ordering for two orders that arrive at effectively the same timestamp?
- How would you make the order book durable so it can be recovered after a crash without losing resting orders?

---

## 6. Payment Processor — Hard

**Problem Statement**
Design a payment processing system: it charges a customer through a chosen payment method, guarantees a client retry never results in a double charge (idempotency), tracks a transaction through a state machine (Initiated → Processing → Completed/Failed), and supports refunds as a reversible operation on a completed transaction.

**Entities / Classes**
- `PaymentRequest` — amount, method, idempotencyKey
- `Transaction` — status, amount, idempotencyKey
- `PaymentMethodStrategy` (interface) — `CreditCardStrategy`, `WalletStrategy`, `BankTransferStrategy`
- `RefundCommand` — encapsulates a reversible charge operation
- `PaymentGatewayAdapter` — talks to the external provider
- `PaymentService` (orchestrator)

**Sample Solution (Pseudocode)**
```
class PaymentService:
    method charge(request):
        existing = transactionRepository.findByIdempotencyKey(request.idempotencyKey)
        if existing != null: return existing            // safe to retry — same result returned, no re-charge

        txn = new Transaction(status=INITIATED, amount=request.amount, key=request.idempotencyKey)
        transactionRepository.save(txn)

        txn.status = PROCESSING
        strategy = paymentMethodFactory.create(request.method)
        result = strategy.executeCharge(request, gatewayAdapter)

        txn.status = result.success ? COMPLETED : FAILED
        transactionRepository.save(txn)
        return txn

    method refund(transactionId):
        txn = transactionRepository.findById(transactionId)
        if txn.status != COMPLETED: raise CannotRefundNonCompletedTransaction
        refundCommand = new RefundCommand(txn)
        refundCommand.execute()                          // Command pattern: reversible, auditable operation
        txn.status = REFUNDED
```

**Common Follow-Up Questions**
- Walk through exactly how the idempotency key prevents a double charge if the client retries after a network timeout.
- How does modeling a refund as a `Command` object help vs. just decrementing a balance directly?
- How would you handle a gateway timeout where you genuinely don't know whether the charge succeeded or not?
- How would you support multiple payment providers with different APIs behind one `PaymentMethodStrategy` interface?

---

## 7. Task Scheduler — Hard

**Problem Statement**
Design a task scheduler that executes tasks respecting dependencies (task B cannot start until task A completes), supports priority ordering among tasks that are currently ready to run, and retries failed tasks with exponential backoff before giving up.

**Entities / Classes**
- `Task` — id, dependencies (list of task ids), status, priority
- Dependency graph (DAG) built from tasks
- `ReadyQueue` — priority queue of tasks with zero pending dependencies
- `TaskScheduler` (orchestrator)
- `RetryPolicy` — max attempts, backoff calculation

**Sample Solution (Pseudocode)**
```
class TaskScheduler:
    method submit(tasks):
        graph = buildDependencyGraph(tasks)
        if graph.hasCycle(): raise InvalidDependencyGraph
        for task in tasks:
            if task.pendingDependencyCount() == 0:
                readyQueue.push(task, priority=task.priority)

    method runNext():                                  // called by a worker
        task = readyQueue.pop()
        result = execute(task)
        if result.success:
            task.status = COMPLETED
            for dependent in graph.dependentsOf(task):
                dependent.pendingDependencyCount -= 1
                if dependent.pendingDependencyCount == 0: readyQueue.push(dependent, dependent.priority)
        else:
            if task.attempts < retryPolicy.maxAttempts:
                scheduleRetry(task, delay=retryPolicy.backoff(task.attempts))
            else:
                task.status = FAILED
                cancelDependents(graph.dependentsOf(task))   // or hold them, depending on policy
```

**Common Follow-Up Questions**
- How would you detect and reject a cyclic dependency graph at submission time?
- If a task permanently fails, should its dependents be automatically cancelled, held indefinitely, or something else — and how would you make that configurable?
- How would you support cancelling a task that's already mid-execution?
- How would you scale this across multiple worker machines (distributed task scheduling) at a system-design level?
