# Notifications

> Turning domain events into customer-facing (and operational) communication — reliably, without becoming a bottleneck for the core booking flow.

**Depends on:** [Part II — State Machines](../../part-2-domain-model/12-state-machines/README.md), [Event-Driven Architecture and CQRS](../04-event-driven-architecture-and-cqrs/README.md)
**Used by:** Part VI case studies

## Core Idea

Notifications (confirmation emails, SMS reminders, push alerts for gate changes) are a pure consumer of the domain events already defined in Part II's coupling table — never a dependency the core booking flow waits on. A Reservation confirmation must succeed or fail independently of whether the email provider is up; coupling them is one of the most common reliability mistakes in booking-system implementations.

## Concept

### Notifications as an event consumer, never a blocking dependency

```mermaid
sequenceDiagram
    participant Res as Reservation Service
    participant Bus as Event Bus
    participant Notif as Notification Service
    participant Email as Email Provider

    Res->>Bus: publish ReservationConfirmed
    Res-->>Res: transaction commits, response returned to customer
    Bus->>Notif: deliver ReservationConfirmed (async, later)
    Notif->>Email: send confirmation email
    Email-->>Notif: delivery result
```

The customer receives their booking confirmation response the moment the reservation transaction commits — the email send happens afterward, asynchronously, and its failure (email provider down, bounced address) must never roll back or delay the reservation itself. This is a direct application of [Chapter 4](../04-event-driven-architecture-and-cqrs/README.md)'s event-driven decoupling, applied to the most visible customer-facing consequence of getting it wrong.

### Notification types and urgency tiers

| Type | Example | Latency tolerance |
|---|---|---|
| Transactional confirmation | Booking confirmed, ticket issued | Seconds to low minutes acceptable |
| Time-sensitive operational | Gate change, flight delay, hold about to expire | Must be near-real-time; often push/SMS, not email |
| Reminders | Check-in opens, upcoming reservation | Scheduled, not event-triggered — driven by a time-based job, not a domain event |

Reminders are worth calling out separately: they're not triggered by a domain event at all, but by a scheduled query ("find all confirmed reservations starting in 24 hours") — this connects to [Part III, Chapter 10 (Background Jobs)](../10-background-jobs-and-scaling/README.md) rather than the event bus.

### Idempotency and duplicate suppression

Because events may be delivered more than once (Part II, Chapter 12's idempotency requirement applies here too), the notification service must deduplicate — sending the same confirmation email three times because of at-least-once delivery is a customer-visible bug, even though it causes no data corruption. A `notifications_sent` ledger, keyed by `(event_id, channel)`, is the standard mechanism.

### Failure and retry

Email/SMS providers fail transiently. A notification-send failure should retry with backoff (Part IV, Chapter 9) and, after exhausting retries, land in a dead-letter queue for manual inspection — but it should never propagate a failure back to the domain event's publisher, since by design the publisher has already moved on.

## Model / Design

```java
public class NotificationConsumer {
    private final NotificationLedger ledger;
    private final EmailSender emailSender;

    public void onReservationConfirmed(ReservationConfirmed event) {
        String dedupeKey = event.eventId() + ":EMAIL";
        if (ledger.alreadySent(dedupeKey)) return;   // idempotent

        try {
            emailSender.send(buildConfirmationEmail(event));
            ledger.markSent(dedupeKey);
        } catch (EmailProviderException e) {
            throw new RetryableNotificationException(e);  // handled by retry/backoff, Part IV Ch. 9
        }
    }
}
```

## Database

```sql
CREATE TABLE notifications_sent (
    dedupe_key   VARCHAR(128) PRIMARY KEY,
    channel      VARCHAR(16) NOT NULL,
    sent_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

## Tradeoffs

| Decision | Send synchronously in the request path | Send asynchronously via event consumer |
|---|---|---|
| Reliability | Provider outage blocks/delays the booking response | Provider outage has zero effect on booking flow |
| Complexity | Simpler, but fragile | Requires event bus + dedupe ledger, but robust |
| Recommendation | Never for transactional confirmations at any real scale | Default |

## Interview Angle

- "What happens to the booking if the confirmation email fails to send?" — the correct answer is nothing happens to the booking; email is a downstream, async, retryable concern, fully decoupled. Answering that a failed email should fail the booking is a clear design mistake to flag.
- Distinguishing scheduled reminders (time-based job, not event-driven) from transactional notifications (event-driven) is a detail few candidates raise unprompted, and a good one to mention.

## Key Takeaways

- Notifications consume domain events asynchronously; they must never be in the critical path of the booking transaction itself.
- Deduplicate notification sends against at-least-once event delivery using a ledger keyed by event ID and channel.
- Reminders are scheduled-job-driven, not event-driven — a different mechanism from transactional confirmations.
- Retry with backoff on provider failures; never propagate notification failure back into domain logic.
- Next: [Caching](../09-caching/README.md) covers the mechanism making the read-heavy Availability path fast.
