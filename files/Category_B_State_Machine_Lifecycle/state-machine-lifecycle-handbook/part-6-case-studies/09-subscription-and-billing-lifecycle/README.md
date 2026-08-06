# Subscription and Billing Lifecycle

> The lifecycle where every Transition moves money, most Triggers are timers, and the customer-visible Status is deliberately not the internal State.

**Depends on:** [Universal Lifecycle Pattern](../../part-1-foundations/02-universal-lifecycle-pattern/README.md), [Guards and Invariants](../../part-1-foundations/06-guards-and-invariants/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Transition Log and History](../../part-2-domain-model/09-transition-log-and-history/README.md), [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md), [Idempotent Transition Handling](../../part-4-distributed-systems/04-idempotent-transition-handling/README.md), [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md), [Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md), [Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
**Used by:** [Generic State Machine Engine](../12-generic-state-machine-engine/README.md)

## Core Idea

Three properties make billing the hardest lifecycle in this book despite having only seven States. Almost every Trigger is a **timer** — trial end, period end, grace expiry, retry schedule — so the machine advances with nobody watching. Every Action **moves money**, so an Action fired twice is a duplicate charge and an Action not fired is unbilled revenue. And the internal State is **not** what the customer is told: a subscription in `PAST_DUE` shows as "Active" for the first several days, because telling a customer their card failed and simultaneously cutting off service loses the customer and the money.

That last point is where the State-versus-Status distinction from [BOOK_STYLE_GUIDE](../../BOOK_STYLE_GUIDE.md) stops being pedantic and becomes the design.

## Concept

### The machine

```mermaid
stateDiagram-v2
    [*] --> Trialing : subscribe [planActive && !trialAlreadyUsed] / armTrialEndTimer
    [*] --> Incomplete : subscribe [planActive && paymentRequiresAction] / armAuthWindow(23h)

    Incomplete --> Active : paymentConfirmed [authCompleted] / issueInvoice, armRenewalTimer
    Incomplete --> IncompleteExpired : authWindowTimeout [status unchanged]

    Trialing --> Active : trialEndTimer [paymentMethodOnFile && chargeSucceeded] / issueInvoice, armRenewalTimer
    Trialing --> PastDue : trialEndTimer [paymentMethodOnFile && chargeFailed] / armDunningRetry(1)
    Trialing --> Expired : trialEndTimer [!paymentMethodOnFile] / revokeEntitlement
    Trialing --> Cancelled : cancelNow / revokeEntitlement

    Active --> Active : renewalTimer [chargeSucceeded] / issueInvoice, rollPeriod, armRenewalTimer
    Active --> PastDue : renewalTimer [chargeFailed] / armDunningRetry(1), startGracePeriod
    Active --> PendingCancellation : cancelAtPeriodEnd / armCancellationTimer
    Active --> Cancelled : cancelNow [refundPolicyAllowsProration] / prorateRefund, revokeEntitlement
    Active --> Paused : pause [pauseAllowanceRemaining] / suspendEntitlement, cancelRenewalTimer

    Paused --> Active : resume [paymentMethodValid] / restoreEntitlement, armRenewalTimer
    Paused --> Cancelled : pauseMaxTimeout [status unchanged] / revokeEntitlement

    PastDue --> PastDue : dunningRetryTimer [chargeFailed && attempt < 4] / armDunningRetry(attempt+1)
    PastDue --> Active : dunningRetryTimer [chargeSucceeded] / settleInvoice, rollPeriod, armRenewalTimer
    PastDue --> Active : updatePaymentMethod [chargeSucceeded] / settleInvoice, rollPeriod
    PastDue --> Cancelled : dunningRetryTimer [attempt >= 4 && dunningPolicy == CANCEL] / revokeEntitlement
    PastDue --> Unpaid : dunningRetryTimer [attempt >= 4 && dunningPolicy == LEAVE_UNPAID] / suspendEntitlement
    PastDue --> Cancelled : cancelNow / revokeEntitlement

    Unpaid --> Active : updatePaymentMethod [allOutstandingInvoicesSettled] / restoreEntitlement
    Unpaid --> Cancelled : unpaidMaxTimeout [status unchanged] / revokeEntitlement

    PendingCancellation --> Cancelled : cancellationTimer [periodEnded] / revokeEntitlement
    PendingCancellation --> Active : reactivate [beforePeriodEnd] / cancelCancellationTimer

    Cancelled --> [*]
    Expired --> [*]
    Unpaid --> [*]
    IncompleteExpired --> [*]
```

`Unpaid` appears twice in that reading — as a State with outgoing edges and in the Terminal list — which is a contradiction worth resolving explicitly, because real billing systems get it wrong. `Unpaid` is **not** a Terminal State: it has `updatePaymentMethod` and `unpaidMaxTimeout` edges. It is drawn near the terminal cluster because it *behaves* like an ending from the customer's perspective. Per [Terminal State](../../part-2-domain-model/08-terminal-state/README.md), the test is outgoing edges, not sentiment, and the practical consequence is that `Unpaid` subscriptions must stay in the timer sweep and the reactivation path, not be archived.

### Timers are the primary Trigger source

Count the Triggers by mode and the shape of the system becomes obvious.

| Trigger | Mode | Expected to fire? | Consequence if it does not |
|---|---|---|---|
| `subscribe`, `cancelNow`, `cancelAtPeriodEnd`, `pause`, `resume`, `updatePaymentMethod` | COMMAND | on demand | none |
| `paymentConfirmed`, `chargeSucceeded`, `chargeFailed` | EVENT (provider webhook) | yes | stuck `Incomplete` / missed settlement |
| `trialEndTimer` | TIMER | **yes** | free service forever |
| `renewalTimer` | TIMER | **yes** | unbilled revenue |
| `dunningRetryTimer` | TIMER | usually | permanently `PAST_DUE`, entitlement never revoked |
| `cancellationTimer` | TIMER | **yes** | cancelled customer keeps access |
| `authWindowTimeout`, `pauseMaxTimeout`, `unpaidMaxTimeout` | TIMER | no | rows accumulate in limbo |

Four of these are *scheduled phase changes* in the vocabulary of [Timers and Scheduled Transitions](../../part-3-architecture/08-timers-and-scheduled-transitions/README.md), not timeouts: firing is the normal path and failing to fire is an outage. This inverts the alerting from most systems in this book — a monitor that alerts when the renewal sweeper processes *zero* rows in an hour is more valuable than one that alerts on errors, because silent non-firing is the failure mode that costs money and produces no logs.

The corollary is that the timer store must be transactional with the Transition. An in-memory scheduler loses every armed renewal on deploy, and the loss is invisible until the finance team reconciles a month later. The `pending_timer` table from Part III Ch8 is not a preference here; it is a requirement.

### Grace periods: State and Status diverge on purpose

Entering `PAST_DUE` does not revoke access. A grace period runs — commonly 7 to 14 days — during which the subscription is internally `PAST_DUE` while the customer is shown "Active" and retains full entitlement. Only when dunning exhausts does the customer-visible Status change.

```mermaid
flowchart TD
    A["Internal State"] --> B["Customer-visible Status"]
    T["TRIALING"] --> S1["Trial - N days left"]
    AC["ACTIVE"] --> S2["Active"]
    PD1["PAST_DUE, dunning attempt 1-2<br/>within grace window"] --> S2
    PD2["PAST_DUE, dunning attempt 3-4<br/>grace expiring"] --> S3["Action required"]
    UN["UNPAID"] --> S4["Suspended"]
    PC["PENDING_CANCELLATION"] --> S5["Active - ends 30 Sep"]
    PS["PAUSED"] --> S6["Paused"]
    CA["CANCELLED"] --> S7["Cancelled"]
    EX["EXPIRED"] --> S7
    IE["INCOMPLETE_EXPIRED"] --> S8["Never started"]
```

Note the two many-to-one collapses. `ACTIVE` and early `PAST_DUE` both present as "Active"; `CANCELLED` and `EXPIRED` both present as "Cancelled". And one State splits into two Statuses depending on Context data (`dunning_attempt`), which is the case that breaks any design that treats Status as a stored column duplicating State. The mapping is a **derived projection**, computed on read, never persisted — persisting it produces the incident where a subscription is internally `ACTIVE` and displayed as "Suspended" because a projection update was lost.

The entitlement decision is a separate projection with a different shape, and it is the one that must be fast because [Media Player Session](../08-media-player-session/README.md) calls it on every session creation:

```
entitled = status IN ('TRIALING','ACTIVE','PENDING_CANCELLATION')
        OR (status = 'PAST_DUE' AND now() < grace_expires_at)
```

Two projections from one State, each shaped for its consumer. Deriving both from the same column is what keeps them consistent.

### The dunning cycle is a bounded self-transition

`PastDue → PastDue` is a legitimate cycle, and like the elevator's door obstruction in [Elevator Control System](../07-elevator-control-system/README.md) it must be bounded or it never terminates.

```mermaid
stateDiagram-v2
    [*] --> PastDue : chargeFailed / attempt = 1, armRetry(+1d), sendDunning(1)
    PastDue --> PastDue : dunningRetryTimer [chargeFailed && attempt < 4] / attempt++, armRetry(backoff), sendDunning(attempt)
    PastDue --> Active : dunningRetryTimer [chargeSucceeded] / attempt = 0, settleInvoice, rollPeriod
    PastDue --> Active : updatePaymentMethod [chargeSucceeded] / attempt = 0, cancelRetryTimer
    PastDue --> Cancelled : dunningRetryTimer [attempt >= 4] / revokeEntitlement, sendFinalNotice
    Active --> [*]
    Cancelled --> [*]
```

The retry schedule is not exponential backoff. Card retries succeed on a *calendar* rhythm — payday, statement date — so the production schedule is day 1, day 3, day 5, day 7 with a jitter of a few hours to avoid hammering the provider at midnight. This is a genuine domain difference from the retry policies in [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md), where backoff is about relieving load on a struggling dependency. Here the dependency is not struggling; the customer's bank balance is.

Two Guards on the retry Transition are less obvious and both matter. A hard decline (`card_stolen`, `do_not_honor` with a permanent code) must skip the remaining schedule and go straight to the terminal Transition — retrying a stolen card four times generates four fraud flags against the merchant. And a retry must not fire if the invoice was settled out of band, which is why the success path is expressed as a Guard on the timer's own Transition rather than as a separate cancellation race.

### Dunning notifications are Actions that leave this domain

Each `sendDunning(n)` is an Action, and it must not be an inline call to an email provider. Per [Action](../../part-2-domain-model/07-action/README.md) the Transition commits the Status change and an outbox row in one transaction; a separate publisher delivers it. This is the boundary where this handbook hands off to the [Event/Notification handbook](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/README.md).

The handoff is worth being precise about, because it is the clearest example in this book of two lifecycles meeting without either depending on the other:

| Concern | Owned here | Owned by the notification domain |
|---|---|---|
| Deciding that attempt 3 warrants a message | yes — it is a Guard on a Transition | no |
| Which channels the customer accepts | no | yes — [Preference](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-2-domain-model/10-preference/README.md) |
| Rendering the message | no | yes — [Template](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-2-domain-model/09-template/README.md) |
| Retrying a failed email | no | yes — [Retries, Backoff, and DLQ](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md) |
| Not double-sending on a retried Transition | shared — the outbox row's id is the idempotency key | shared |
| Whether the subscription is cancelled | yes — a Terminal State here | no |

A dunning email that bounces must never block or reverse the billing Transition. The subscription's lifecycle is authoritative and the notification is a consequence; inverting that dependency — "do not cancel until the final notice is confirmed delivered" — creates a system where an email outage suspends revenue collection.

### Plan changes are Actions, not Transitions

An upgrade from Standard to Premium mid-period is the single most common modelling error in this domain. It feels like a change, so it gets a State: `UPGRADING`, or worse, `ACTIVE_PREMIUM` as a distinct State from `ACTIVE_STANDARD`.

It is neither. The subscription's lifecycle position does not move — it was `ACTIVE` before and is `ACTIVE` after. What changes is Context data (`plan_id`, `unit_amount`) plus a proration Action that issues invoice line items. The evidence: every Guard, every timer, and every entitlement rule in the machine above is identical before and after. A State that changes nothing about which Transitions are legal is not a State.

```mermaid
sequenceDiagram
    participant U as Customer
    participant API as SubscriptionController
    participant SS as SubscriptionService
    participant PR as ProrationCalculator
    participant INV as InvoiceService
    participant PSP as Payment provider

    U->>API: PATCH /subscriptions/{id} {planId: PREMIUM}
    API->>SS: changePlan(id, PREMIUM, idempotencyKey)
    SS->>SS: Guard: status IN (TRIALING, ACTIVE); plan is upgrade
    SS->>PR: prorate(oldPlan, newPlan, periodStart, periodEnd, now)
    PR-->>SS: credit -6.34 unused Standard, charge +14.19 partial Premium
    SS->>INV: append line items to the open invoice
    SS->>PSP: charge net 7.85 (idempotency key = subscription:plan_change:{seq})
    PSP-->>SS: succeeded
    SS->>SS: UPDATE plan_id, unit_amount, version+1 — status unchanged
    SS->>SS: append Transition Log entry: ACTIVE -> ACTIVE, trigger CHANGE_PLAN
    SS-->>API: 200 {status: ACTIVE, plan: PREMIUM, prorationAmount: 785}
```

The log entry with `from_status = to_status = 'ACTIVE'` is deliberate. The plan change is a consequential event that must be reconstructible, and the Transition Log is the existing durable record of consequential events — an INTERNAL self-transition is the honest way to record "something billable happened and the lifecycle position did not move." Inventing a parallel `plan_change_history` table duplicates infrastructure for the same purpose.

Downgrades are treated differently and the asymmetry is a business rule, not an accident: upgrades apply immediately with a prorated charge (the customer gets more, pays now), downgrades apply at period end with no refund (the customer keeps what they paid for). A scheduled downgrade is therefore a *pending change* stored on the row and applied by the renewal Transition — not a State, because a subscription with a pending downgrade behaves identically to one without.

### Clock correctness at period boundaries

`renewalTimer` fires at `current_period_end`, and computing that instant is where billing systems produce their most embarrassing bugs. Per [Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md), the rules that survive contact with reality:

**Anchor on the subscription's own day-of-month, and clamp.** A subscription started 31 January renews 28 February, then 31 March — not 28 March. Storing the *anchor day* (31) separately from the computed period end is what makes this work; deriving the next period from the previous computed end drifts a subscription off its intended day within four months.

**Compute in the customer's billing timezone, store in UTC.** "Monthly on the 1st" means the 1st where the customer lives, and a subscription anchored to a timezone with DST must not renew an hour early for half the year. `TIMESTAMPTZ` for the stored instant, plus an explicit `billing_timezone` column used at computation time.

**Never let the sweeper's clock decide legality.** The renewal Transition's Guard is `now() >= current_period_end` evaluated in the database, not in the worker. A worker with a fast clock renewing subscriptions an hour early charges customers early, which is a chargeback.

**Proration uses seconds, not days.** Day-granularity proration is off by up to a day's revenue per change and produces amounts customers can dispute arithmetically. Second-granularity against the exact period bounds is defensible in writing.

## Model / Design

```mermaid
erDiagram
    PLAN ||--o{ SUBSCRIPTION : "priced by"
    CUSTOMER ||--o{ SUBSCRIPTION : owns
    SUBSCRIPTION ||--o{ INVOICE : "bills through"
    INVOICE ||--o{ INVOICE_LINE : contains
    INVOICE ||--o{ PAYMENT_ATTEMPT : "charged by"
    SUBSCRIPTION ||--o{ PENDING_TIMER : "schedules"
    SUBSCRIPTION ||--o{ TRANSITION_LOG : records
    SUBSCRIPTION {
        uuid id
        uuid customer_id
        uuid plan_id
        string status
        smallint dunning_attempt
        timestamptz current_period_start
        timestamptz current_period_end
        smallint anchor_day
        string billing_timezone
        timestamptz grace_expires_at
        uuid pending_plan_id
        bigint version
    }
    INVOICE {
        uuid id
        uuid subscription_id
        string status
        timestamptz period_start
        timestamptz period_end
        bigint total_cents
        bigint amount_paid_cents
    }
    PAYMENT_ATTEMPT {
        uuid id
        uuid invoice_id
        smallint attempt_no
        string status
        string decline_code
        string idempotency_key
    }
```

Two Contexts with their own lifecycles: the `Subscription` (the machine above) and the `Invoice` (`DRAFT → OPEN → PAID | VOID | UNCOLLECTIBLE`). They are separate aggregates because an invoice outlives the subscription — a cancelled subscription's unpaid invoice remains collectable, and collapsing them makes that record disappear.

### The renewal happy path

```mermaid
sequenceDiagram
    participant SW as Timer sweeper
    participant SS as SubscriptionService
    participant PG as PostgreSQL
    participant INV as InvoiceService
    participant PSP as Payment provider
    participant OB as Outbox

    SW->>PG: SELECT ... FROM pending_timer WHERE status='PENDING' AND fire_at <= now() FOR UPDATE SKIP LOCKED
    PG-->>SW: timer{subscription 88, trigger RENEWAL, expected_status ACTIVE, expected_version 12}
    SW->>SS: applyTrigger(88, RENEWAL_TIMER, timerId)
    SS->>PG: SELECT subscription 88 -> status ACTIVE, version 12
    SS->>SS: fence: status and version match the arming point
    SS->>INV: openInvoice(88, period) — unique on (subscription_id, period_start)
    INV-->>SS: invoice 4417, total 1499
    SS->>PSP: charge(1499, idempotencyKey = "inv:4417:attempt:1")
    PSP-->>SS: succeeded, charge_id ch_9f2
    SS->>PG: BEGIN
    SS->>PG: invoice 4417 -> PAID
    SS->>PG: subscription 88: period rolls forward, version 13, status stays ACTIVE
    SS->>PG: transition_log: ACTIVE -> ACTIVE, trigger RENEWAL_TIMER, seq 7
    SS->>PG: pending_timer: this timer FIRED; arm next RENEWAL for new period end
    SS->>OB: outbox: SubscriptionRenewed, InvoicePaid
    SS->>PG: COMMIT
```

The `FOR UPDATE SKIP LOCKED` claim, the `(status, version)` fence, and the arming of the next timer inside the same transaction are the three things that make this loop survive multiple sweeper replicas, a deploy mid-sweep, and a duplicate claim.

### Failure path: crash after charge, before commit

This is the canonical money-losing failure, and it is why the charge happens *outside* the transaction with an idempotency key derived from durable data.

```mermaid
sequenceDiagram
    participant SS as SubscriptionService (instance A)
    participant PSP as Payment provider
    participant PG as PostgreSQL
    participant SS2 as SubscriptionService (instance B)

    SS->>PG: invoice 4417 created OPEN (committed)
    SS->>PSP: charge(1499, key="inv:4417:attempt:1")
    PSP-->>SS: succeeded ch_9f2
    Note over SS: process killed before the local transaction commits
    Note over PG: invoice still OPEN, subscription still ACTIVE at old period
    Note over PSP: money has moved
    SS2->>PG: timer still PENDING (claim lease expired) -> reclaim
    SS2->>PG: invoice 4417 exists and is OPEN — reuse, do not create
    SS2->>PSP: charge(1499, key="inv:4417:attempt:1")
    PSP-->>SS2: succeeded ch_9f2 (same charge replayed, not a second charge)
    SS2->>PG: invoice PAID, period rolls, log, arm next timer, COMMIT
```

Three properties combine to make this safe, and removing any one of them breaks it. The invoice is created and committed *before* the charge, so a stable id exists to key on. The idempotency key is derived from that durable id plus the attempt number — never from a UUID generated in memory, which a restarted process cannot reproduce. And the recovery path reuses the open invoice rather than creating a second one, which the unique index on `(subscription_id, period_start)` enforces even if the code forgets.

The residual risk is honest and bounded: money can be taken while the local record says `OPEN`, for as long as it takes the timer lease to expire. That window is a *reconciliation* problem, not a correctness problem, and the mitigation is a daily job comparing provider charges to invoice rows — the pattern from [Recovery After Crash Mid-Transition](../../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md). Claiming this window can be eliminated without a distributed transaction across a third-party API would be false.

### Failure path: out-of-order webhooks

Payment providers deliver webhooks at least once and without ordering guarantees. A `payment_failed` for attempt 2 can arrive after the `payment_succeeded` for attempt 3.

```mermaid
stateDiagram-v2
    [*] --> PastDue : chargeFailed(attempt 2) / attempt = 2
    PastDue --> Active : chargeSucceeded(attempt 3) [attemptNo > lastAppliedAttempt] / settle
    Active --> Active : chargeFailed(attempt 2) [attemptNo <= lastAppliedAttempt] / ignore as stale
    Active --> Active : chargeSucceeded(attempt 3) [duplicate providerEventId] / ignore as duplicate
```

Two independent Guards, doing two different jobs. `providerEventId` deduplication catches the same webhook delivered twice. `attemptNo > lastAppliedAttempt` catches a genuinely different, genuinely older webhook — which deduplication cannot catch because it is not a duplicate. Systems that implement only the first one revert healthy subscriptions to `PAST_DUE` at a low but nonzero rate, and the incident is nearly impossible to diagnose from the subscription row alone. It is trivially diagnosable from the Transition Log, which is the strongest argument for keeping one.

## Code

```java
package com.handbook.statemachine.billing;

public sealed interface SubscriptionState {

    String name();
    default boolean terminal() { return false; }
    default boolean entitled() { return false; }

    record Trialing(Instant trialEnd) implements SubscriptionState {
        public String name() { return "TRIALING"; }
        public boolean entitled() { return true; }
    }
    record Incomplete(Instant authWindowEnd) implements SubscriptionState {
        public String name() { return "INCOMPLETE"; }
    }
    record Active(Instant periodStart, Instant periodEnd) implements SubscriptionState {
        public String name() { return "ACTIVE"; }
        public boolean entitled() { return true; }
    }
    record PastDue(int attempt, Instant graceExpiresAt, UUID openInvoiceId)
            implements SubscriptionState {
        public String name() { return "PAST_DUE"; }
        /** The grace period made explicit: State alone does not decide entitlement. */
        public boolean entitled() { return Instant.now().isBefore(graceExpiresAt); }
    }
    record Paused(Instant resumeBy) implements SubscriptionState {
        public String name() { return "PAUSED"; }
    }
    record PendingCancellation(Instant effectiveAt) implements SubscriptionState {
        public String name() { return "PENDING_CANCELLATION"; }
        public boolean entitled() { return true; }
    }
    record Unpaid(long outstandingCents) implements SubscriptionState {
        public String name() { return "UNPAID"; }
    }
    record Cancelled(Instant at, String reason) implements SubscriptionState {
        public String name() { return "CANCELLED"; }
        public boolean terminal() { return true; }
    }
    record Expired(Instant at) implements SubscriptionState {
        public String name() { return "EXPIRED"; }
        public boolean terminal() { return true; }
    }
    record IncompleteExpired() implements SubscriptionState {
        public String name() { return "INCOMPLETE_EXPIRED"; }
        public boolean terminal() { return true; }
    }
}
```

`entitled()` on the State itself, with `PastDue` consulting its own grace deadline, keeps the entitlement rule in one place instead of scattered across every caller. The customer-facing Status projection is separate, because it depends on data the State does not carry:

```java
public record CustomerStatus(String label, String detail, boolean actionRequired) {

    public static CustomerStatus of(SubscriptionState state, Plan plan) {
        return switch (state) {
            case SubscriptionState.Trialing t ->
                    new CustomerStatus("Trial", daysUntil(t.trialEnd()) + " days left", false);
            case SubscriptionState.Active a -> new CustomerStatus("Active", null, false);
            // One State, two Statuses — decided by Context data, not by the State.
            case SubscriptionState.PastDue p when p.entitled() && p.attempt() <= 2 ->
                    new CustomerStatus("Active", null, false);
            case SubscriptionState.PastDue p ->
                    new CustomerStatus("Action required", "Update your payment method", true);
            case SubscriptionState.PendingCancellation c ->
                    new CustomerStatus("Active", "Ends " + formatDate(c.effectiveAt()), false);
            case SubscriptionState.Paused p -> new CustomerStatus("Paused", null, false);
            case SubscriptionState.Unpaid u ->
                    new CustomerStatus("Suspended", formatMoney(u.outstandingCents()) + " due", true);
            case SubscriptionState.Cancelled c, SubscriptionState.Expired e ->
                    new CustomerStatus("Cancelled", null, false);
            case SubscriptionState.IncompleteExpired i ->
                    new CustomerStatus("Never started", null, false);
            case SubscriptionState.Incomplete i ->
                    new CustomerStatus("Confirming payment", null, true);
        };
    }
}
```

The renewal Transition, with the fence, the invoice reuse, and the outbox:

```java
@Service
@RequiredArgsConstructor
public class RenewalService {

    private final SubscriptionRepository subscriptions;
    private final InvoiceService invoices;
    private final PaymentGateway psp;
    private final TimerService timers;
    private final OutboxWriter outbox;
    private final TransitionLogger log;

    public void onRenewalTimer(UUID subscriptionId, UUID timerId) {
        var sub = subscriptions.findById(subscriptionId).orElseThrow();
        // Fence: the timer describes an intention about a State that may have been left.
        if (!timers.fenceMatches(timerId, sub.getStatus(), sub.getVersion())) {
            timers.markSuperseded(timerId);
            return;
        }
        if (Instant.now().isBefore(sub.getCurrentPeriodEnd())) {
            timers.reschedule(timerId, sub.getCurrentPeriodEnd());   // fast worker clock
            return;
        }

        // Committed before the charge, so a stable idempotency key exists after a crash.
        Invoice invoice = invoices.openOrReuse(sub, sub.getCurrentPeriodStart(),
                                               sub.getCurrentPeriodEnd());
        int attempt = invoice.nextAttemptNo();
        ChargeResult result = psp.charge(invoice.getTotalCents(),
                sub.getPaymentMethodId(), "inv:%s:attempt:%d".formatted(invoice.getId(), attempt));

        if (result.succeeded()) {
            settleAndRoll(sub, invoice, result, timerId);
        } else if (result.permanentDecline()) {
            enterPastDue(sub, invoice, result, /*skipRemainingRetries*/ true, timerId);
        } else {
            enterPastDue(sub, invoice, result, false, timerId);
        }
    }

    @Transactional
    void settleAndRoll(Subscription sub, Invoice invoice, ChargeResult result, UUID timerId) {
        invoices.markPaid(invoice.getId(), result.chargeId());
        Instant nextEnd = BillingPeriod.next(sub.getCurrentPeriodEnd(),
                sub.getAnchorDay(), sub.getBillingTimezone(), sub.getInterval());
        int rows = subscriptions.rollPeriod(sub.getId(), sub.getCurrentPeriodEnd(), nextEnd,
                                           sub.getVersion());
        if (rows == 0) throw new ConcurrentTransitionException(sub.getId(), sub.getVersion());

        log.append("SUBSCRIPTION", sub.getId(), "ACTIVE", "ACTIVE",
                   "RENEWAL_TIMER", TriggerMode.TIMER);
        timers.markFired(timerId);
        timers.arm(sub.getId(), "RENEWAL_TIMER", nextEnd, "ACTIVE", sub.getVersion() + 1);
        outbox.write("SubscriptionRenewed", sub.getId(),
                     Map.of("invoiceId", invoice.getId(), "periodEnd", nextEnd));
    }

    @Transactional
    void enterPastDue(Subscription sub, Invoice invoice, ChargeResult result,
                      boolean skipRemaining, UUID timerId) {
        Instant graceEnd = Instant.now().plus(Duration.ofDays(14));
        int rows = subscriptions.transitionToPastDue(sub.getId(), 1, graceEnd,
                                                     invoice.getId(), sub.getVersion());
        if (rows == 0) throw new ConcurrentTransitionException(sub.getId(), sub.getVersion());

        log.append("SUBSCRIPTION", sub.getId(), "ACTIVE", "PAST_DUE",
                   "RENEWAL_TIMER", TriggerMode.TIMER);
        timers.markFired(timerId);
        if (skipRemaining) {
            // A stolen card is not retried four times.
            timers.arm(sub.getId(), "DUNNING_EXHAUSTED", Instant.now(), "PAST_DUE",
                       sub.getVersion() + 1);
        } else {
            timers.arm(sub.getId(), "DUNNING_RETRY_TIMER", DunningSchedule.at(1),
                       "PAST_DUE", sub.getVersion() + 1);
        }
        // The handoff: this domain decides a message is warranted; another delivers it.
        outbox.write("PaymentFailed", sub.getId(),
                     Map.of("attempt", 1, "declineCode", result.declineCode(),
                            "graceExpiresAt", graceEnd));
    }
}
```

Second-granularity proration, written out because day-granularity is the common shortcut and it is wrong:

```java
public record ProrationResult(long creditCents, long chargeCents) {
    long netCents() { return chargeCents - creditCents; }
}

@Component
public class ProrationCalculator {

    public ProrationResult prorate(Plan oldPlan, Plan newPlan,
                                   Instant periodStart, Instant periodEnd, Instant now) {
        long total = Duration.between(periodStart, periodEnd).getSeconds();
        long remaining = Math.max(0, Duration.between(now, periodEnd).getSeconds());
        // Round half-up on each side independently; never round the net, which hides a cent.
        long credit = Math.round(oldPlan.unitAmountCents() * (double) remaining / total);
        long charge = Math.round(newPlan.unitAmountCents() * (double) remaining / total);
        return new ProrationResult(credit, charge);
    }
}
```

## Database

```sql
CREATE TABLE subscriptions (
    id                   UUID PRIMARY KEY,
    customer_id          UUID         NOT NULL REFERENCES customers(id),
    plan_id              UUID         NOT NULL REFERENCES plans(id),
    plan_family_id       UUID         NOT NULL,               -- denormalised from plans, for the live-uniqueness index
    pending_plan_id      UUID         REFERENCES plans(id),   -- scheduled downgrade
    status               VARCHAR(24)  NOT NULL DEFAULT 'TRIALING',
    dunning_attempt      SMALLINT     NOT NULL DEFAULT 0,
    current_period_start TIMESTAMPTZ  NOT NULL,
    current_period_end   TIMESTAMPTZ  NOT NULL,
    anchor_day           SMALLINT     NOT NULL,               -- 1..31, clamped at compute time
    billing_interval     VARCHAR(8)   NOT NULL DEFAULT 'MONTH',
    billing_timezone     VARCHAR(64)  NOT NULL DEFAULT 'UTC',
    trial_end            TIMESTAMPTZ,
    grace_expires_at     TIMESTAMPTZ,
    cancel_effective_at  TIMESTAMPTZ,
    cancelled_at         TIMESTAMPTZ,
    payment_method_id    VARCHAR(64),
    version              BIGINT       NOT NULL DEFAULT 0,
    status_changed_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT sub_status_valid CHECK (status IN
        ('TRIALING','INCOMPLETE','ACTIVE','PAST_DUE','PAUSED','PENDING_CANCELLATION',
         'UNPAID','CANCELLED','EXPIRED','INCOMPLETE_EXPIRED')),
    CONSTRAINT sub_period_ordered CHECK (current_period_end > current_period_start),
    CONSTRAINT sub_anchor_range CHECK (anchor_day BETWEEN 1 AND 31),
    -- PAST_DUE without a grace deadline cannot answer the entitlement question.
    CONSTRAINT sub_pastdue_has_grace CHECK ((status = 'PAST_DUE') = (grace_expires_at IS NOT NULL)),
    CONSTRAINT sub_dunning_bounded CHECK (dunning_attempt BETWEEN 0 AND 4),
    CONSTRAINT sub_pending_cancel_has_date CHECK (
        (status = 'PENDING_CANCELLATION') = (cancel_effective_at IS NOT NULL)),
    CONSTRAINT sub_terminal_has_timestamp CHECK (
        (status IN ('CANCELLED','EXPIRED','INCOMPLETE_EXPIRED')) = (cancelled_at IS NOT NULL))
);

-- One live subscription per customer per plan family: prevents double-subscribe on retry.
CREATE UNIQUE INDEX idx_sub_live_per_family
    ON subscriptions (customer_id, plan_family_id)
    WHERE status IN ('TRIALING','INCOMPLETE','ACTIVE','PAST_DUE','PAUSED','PENDING_CANCELLATION');

-- The renewal sweeper's only query. Partial index stays small as history grows.
CREATE INDEX idx_sub_due_renewal ON subscriptions (current_period_end)
    WHERE status IN ('ACTIVE','TRIALING');

-- The dunning sweeper and the grace-expiry projection.
CREATE INDEX idx_sub_grace ON subscriptions (grace_expires_at)
    WHERE status = 'PAST_DUE';

-- Entitlement lookup on the hot path (called per playback session creation).
CREATE INDEX idx_sub_entitlement ON subscriptions (customer_id, status)
    WHERE status IN ('TRIALING','ACTIVE','PAST_DUE','PENDING_CANCELLATION');

CREATE TABLE invoices (
    id                UUID PRIMARY KEY,
    subscription_id   UUID         NOT NULL REFERENCES subscriptions(id),
    status            VARCHAR(16)  NOT NULL DEFAULT 'DRAFT',
    period_start      TIMESTAMPTZ  NOT NULL,
    period_end        TIMESTAMPTZ  NOT NULL,
    currency          CHAR(3)      NOT NULL,
    total_cents       BIGINT       NOT NULL,
    amount_paid_cents BIGINT       NOT NULL DEFAULT 0,
    finalized_at      TIMESTAMPTZ,
    paid_at           TIMESTAMPTZ,
    version           BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT inv_status_valid CHECK (status IN
        ('DRAFT','OPEN','PAID','VOID','UNCOLLECTIBLE')),
    CONSTRAINT inv_paid_consistent CHECK ((status = 'PAID') = (paid_at IS NOT NULL)),
    CONSTRAINT inv_amounts CHECK (amount_paid_cents >= 0 AND amount_paid_cents <= total_cents),
    -- Double-billing a period is impossible even if the renewal Transition runs twice.
    UNIQUE (subscription_id, period_start)
);

CREATE TABLE payment_attempts (
    id              UUID PRIMARY KEY,
    invoice_id      UUID         NOT NULL REFERENCES invoices(id),
    attempt_no      SMALLINT     NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    amount_cents    BIGINT       NOT NULL,
    decline_code    VARCHAR(48),
    provider_charge_id VARCHAR(64),
    idempotency_key VARCHAR(128) NOT NULL,
    attempted_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT pa_status_valid CHECK (status IN
        ('PENDING','SUCCEEDED','SOFT_DECLINED','HARD_DECLINED','ERRORED')),
    -- The same attempt can never be charged twice, whatever the caller does.
    UNIQUE (invoice_id, attempt_no),
    UNIQUE (idempotency_key)
);

-- Provider webhook dedupe and reorder rejection, both from one table.
CREATE TABLE provider_events (
    provider_event_id VARCHAR(128) PRIMARY KEY,
    subscription_id   UUID        NOT NULL REFERENCES subscriptions(id),
    invoice_id        UUID        REFERENCES invoices(id),
    attempt_no        SMALLINT,
    event_type        VARCHAR(48) NOT NULL,
    received_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    applied           BOOLEAN     NOT NULL DEFAULT FALSE
);
CREATE INDEX idx_provider_events_invoice ON provider_events (invoice_id, attempt_no DESC);
```

Queries the finance and support teams actually run:

```sql
-- Involuntary churn: cancellations caused by dunning exhaustion, not by the customer.
SELECT date_trunc('week', recorded_at) AS week, count(*) AS involuntary_cancels
  FROM transition_log
 WHERE context_type = 'SUBSCRIPTION'
   AND to_status = 'CANCELLED'
   AND trigger = 'DUNNING_RETRY_TIMER'
   AND recorded_at >= now() - INTERVAL '90 days'
 GROUP BY 1 ORDER BY 1;

-- Dunning funnel: recovery rate per attempt. Drives how many attempts are worth making.
SELECT (metadata->>'attempt')::INT AS attempt,
       count(*) FILTER (WHERE to_status = 'ACTIVE')   AS recovered,
       count(*) FILTER (WHERE to_status = 'PAST_DUE') AS still_failing
  FROM transition_log
 WHERE context_type = 'SUBSCRIPTION' AND trigger = 'DUNNING_RETRY_TIMER'
 GROUP BY 1 ORDER BY 1;

-- Reconciliation: charges the provider says succeeded with no PAID invoice locally.
-- This is the query that closes the crash-after-charge window.
SELECT pa.provider_charge_id, pa.invoice_id, pa.amount_cents, pa.attempted_at
  FROM payment_attempts pa
  JOIN invoices i ON i.id = pa.invoice_id
 WHERE pa.status = 'SUCCEEDED' AND i.status <> 'PAID'
   AND pa.attempted_at < now() - INTERVAL '15 minutes';

-- Subscriptions whose renewal timer never fired: the silent revenue leak.
SELECT s.id, s.current_period_end, s.status
  FROM subscriptions s
  LEFT JOIN pending_timer t
         ON t.context_id = s.id AND t.trigger = 'RENEWAL_TIMER' AND t.status = 'PENDING'
 WHERE s.status IN ('ACTIVE','TRIALING') AND t.id IS NULL;
```

That last query is the one to put on a dashboard. Its result should always be zero, and when it is not, revenue is being lost silently — which is the failure mode this entire chapter is organised around.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Grace period | revoke on first failed charge | `PAST_DUE` with entitlement until grace expiry | Grace. Immediate revocation converts a card expiry into churn. |
| Customer Status | stored column | derived projection from State + data | Derived. One State maps to two Statuses depending on `dunning_attempt`; a stored copy will drift. |
| Plan change | a State (`UPGRADING`) | Context data change + proration Action | Data change. No Guard, timer, or entitlement rule differs before and after. |
| Recording plan changes | separate history table | INTERNAL self-transition in the Transition Log | Self-transition. Do not build a parallel audit mechanism. |
| Downgrade timing | immediate with refund | applied at period end via `pending_plan_id` | At period end. The customer paid for the period. |
| Retry schedule | exponential backoff | calendar schedule (1, 3, 5, 7 days) with jitter | Calendar. The failing dependency is a bank balance, not a struggling service. |
| Hard declines | retry the full schedule | skip to terminal | Skip. Retrying a stolen card generates fraud flags. |
| Timer storage | in-memory scheduler | `pending_timer` table in the Transition's transaction | Table. A lost renewal timer is invisible unbilled revenue. |
| Charge placement | inside the transaction | after committing the invoice, keyed on its id | Outside, keyed on durable data. A third-party call cannot be in a database transaction. |
| Idempotency key | generated UUID per attempt | `inv:{invoiceId}:attempt:{n}` | Derived. A restarted process must reproduce the key exactly. |
| Period-boundary safety | trust the invoice table | unique `(subscription_id, period_start)` | Unique index. It makes double-billing impossible rather than unlikely. |
| Webhook handling | dedupe by event id | dedupe **and** reject stale by `attempt_no` | Both. Dedupe cannot catch a genuinely older, genuinely different event. |
| Invoice modelling | fields on the subscription | separate Context with its own lifecycle | Separate. Unpaid invoices must outlive cancelled subscriptions. |
| Proration granularity | days | seconds | Seconds. Day granularity is disputable arithmetic. |
| Period anchoring | derive next from previous end | store `anchor_day` and clamp | Anchor. Deriving drifts a 31st-of-month subscription within four months. |
| Dunning notifications | inline provider call in the Action | outbox row consumed by the notification domain | Outbox. An email outage must not block revocation. |
| `UNPAID` | Terminal State | non-terminal, recoverable | Non-terminal. It has `updatePaymentMethod`, so it stays in sweeps. |

## Interview Angle

- The strongest opening move is naming the Trigger mix: most Transitions here are timer-driven, which immediately raises transactional timer storage, fencing, and the observation that a timer that fails to fire is the expensive failure.
- "Where does an upgrade fit in your state machine" is a trap with a clean answer: nowhere. It is a data change plus a proration Action, and the proof is that no Guard, timer, or entitlement rule differs across it.
- Expect to be pushed on the crash-after-charge window. A candidate who commits the invoice first, derives the idempotency key from its id, and then names reconciliation as the residual mitigation is describing what production systems actually do.
- The grace-period question tests whether the candidate separates State from Status. Two Statuses from one State, decided by `dunning_attempt`, and both projections derived rather than stored, is the answer.
- Webhook handling separates people who have integrated a payment provider from people who have read about one. Deduplication alone is the common answer and it silently reverts healthy subscriptions.
- A good closing probe is the month-end anchor. 31 January renewing to 28 February and then 31 March requires storing the anchor day, and almost nobody volunteers it unprompted.

## Key Takeaways

- Billing is a timer-driven machine: trial end, renewal, grace expiry, dunning retries, and scheduled cancellation are all clock Triggers, so timers must be armed transactionally with the Status change and fenced on `(status, version)` when they fire.
- The customer-visible Status is a derived projection, never a stored column: `ACTIVE` and early `PAST_DUE` both read as "Active", and `PAST_DUE` splits into two Statuses based on `dunning_attempt`.
- Entitlement is a second projection from the same State, with `PAST_DUE` granting access until `grace_expires_at` — which is why the grace deadline is a NOT NULL obligation whenever the State is `PAST_DUE`.
- Dunning is a bounded self-transition on `PastDue` with a calendar retry schedule, and hard declines skip the remaining attempts rather than burning them.
- Plan changes are Context data changes plus a proration Action, recorded as INTERNAL self-transitions in the Transition Log; inventing a State for them is the standard modelling error.
- The charge happens outside the database transaction with an idempotency key derived from the committed invoice id, and the crash window is closed by reconciliation rather than pretended away.
- Provider webhooks need both duplicate suppression by event id and staleness rejection by attempt number; either alone leaves a real, hard-to-diagnose bug.
- Notification delivery is handed off through an outbox to the [Event/Notification](../../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/README.md) domain, and a failed email never blocks or reverses a billing Transition.
- Next: [Connection and Session State Machine](../10-connection-and-session-state-machine/README.md) turns to the canonical machine every engineer has already met, and asks what half-open detection costs.
