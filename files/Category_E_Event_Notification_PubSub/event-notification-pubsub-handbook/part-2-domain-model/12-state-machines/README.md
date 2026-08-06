# State Machines

> Every lifecycle in Part II in one place, with the invariants that make invalid states unreachable rather than merely undocumented.

**Depends on:** [Event](../02-event/README.md), [Subscription](../04-subscription/README.md), [Delivery Attempt](../07-delivery-attempt/README.md), [Notification](../08-notification/README.md), [Template](../09-template/README.md), [Dead Letter](../11-dead-letter/README.md)
**Used by:** [Part III — Layered Architecture](../../part-3-architecture/01-layered-architecture/README.md), [Part IV — Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)

## Core Idea

Part II defined seven entities; five of them have a lifecycle, and those lifecycles are where correctness actually lives. A state machine drawn in a document is documentation; the same machine expressed as a guarded transition table plus a database constraint is an invariant. This chapter consolidates every lifecycle into one reference, states the rules they share, and shows the two enforcement mechanisms — guarded transitions in code and conditional `UPDATE` statements in the database — that make illegal states unreachable.

## Concept

### Which entities have state, and which deliberately do not

| Entity | Lifecycle? | Why |
|---|---|---|
| [Event](../02-event/README.md) | No — one terminal state | Immutable by definition; "processing state" is per-Subscription |
| [Topic](../03-topic-and-channel/README.md) | Minimal (`ACTIVE` → `ARCHIVED`) | Configuration, not a workflow |
| [Subscription](../04-subscription/README.md) | Yes | Can be paused, disabled by the system, cancelled |
| [Delivery Attempt](../07-delivery-attempt/README.md) | Yes, short-lived | One try, from scheduled to a terminal outcome |
| [Notification](../08-notification/README.md) | Yes, the richest | Suppression, deferral, retry, delivery, engagement, expiry |
| [Template Version](../09-template/README.md) | Yes | Draft, active, archived — with a rollback edge |
| [Dead Letter](../11-dead-letter/README.md) | Yes | Pending, replaying, resolved, discarded, archived |

The Event's absence from this list is the most important entry. An Event has exactly one state — *recorded* — and every question that sounds like Event state ("has it been processed?", "was it delivered?") is answered by a different entity: the [Subscription](../04-subscription/README.md) cursor, the [Delivery Attempt](../07-delivery-attempt/README.md), or the [Notification](../08-notification/README.md). This is what [Chapter 1](../01-entities-aggregates-relationships/README.md) meant by keeping delivery state off the append-only table, stated as a lifecycle rule.

### Four rules every lifecycle in this book obeys

**1. Forward-only, with explicitly named exceptions.** States advance; they do not rewind. Two edges in Part II go "backward" and both are deliberate and named: `SENDING → PENDING` on a transient failure (the retry loop) and `ARCHIVED → ACTIVE` on a Template rollback. Every other backward transition is a bug. A `DELIVERED` Notification never returns to `PENDING`; a re-send is a new Notification.

**2. Terminal states are final.** `DELIVERED`, `FAILED`, `SUPPRESSED`, `EXPIRED`, `RESOLVED`, `DISCARDED` accept no outgoing transitions except the audit-only `DELIVERED → READ`. Enforcing this is what prevents a late-arriving provider webhook from resurrecting a Notification that was already failed and dead-lettered.

**3. Every transition is guarded at the point of change.** Not validated in a service method that callers may bypass, and not merely documented — checked inside the entity or in the `WHERE` clause of the `UPDATE`.

**4. In-flight states carry a lease.** `SENDING`, `IN_FLIGHT`, and `REPLAYING` all mean "a worker owns this right now." Each needs a timestamp so a sweeper can distinguish an active worker from a dead one. A state that means "someone is working on this" without a lease is how work silently disappears.

### The composite view

The five lifecycles are not independent — a transition in one drives a transition in another. This is the coupling that must be understood before any of the individual diagrams are useful.

```mermaid
flowchart TD
    E["Event recorded<br/>(no lifecycle)"] --> SUB{"Subscription<br/>ACTIVE?"}
    SUB -->|no| SKIP["No delivery<br/>(cursor advances)"]
    SUB -->|yes| N["Notification PENDING<br/>or SUPPRESSED"]
    N --> DA["Delivery Attempt n<br/>SCHEDULED -> IN_FLIGHT"]
    DA -->|SUCCEEDED| ND["Notification DELIVERED"]
    DA -->|FAILED_TRANSIENT<br/>budget remains| N
    DA -->|FAILED_TRANSIENT<br/>budget exhausted| NF["Notification FAILED"]
    DA -->|FAILED_PERMANENT| NF
    DA -->|ABANDONED<br/>lease expired| N
    NF --> DL["Dead Letter PENDING"]
    DL -->|replay| DA
    ND --> NR["Notification READ<br/>(optional)"]
```

Read the two edges out of `FAILED_TRANSIENT` carefully: the same attempt outcome drives two different parent transitions depending on the retry budget. That branch is the single most consequential piece of logic in the delivery path, and it lives on the *parent*, not on the attempt — the attempt records what happened, the parent decides what it means.

### Subscription

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : subscribe (idempotent)
    ACTIVE --> PAUSED : operator pause / circuit breaker opens
    PAUSED --> ACTIVE : resume
    ACTIVE --> ERRORED : sustained permanent failures<br/>system disables
    ERRORED --> ACTIVE : operator repairs endpoint and resumes
    ACTIVE --> CANCELLED : unsubscribe
    PAUSED --> CANCELLED : unsubscribe
    ERRORED --> CANCELLED : unsubscribe
    CANCELLED --> [*]
```

`PAUSED` and `ERRORED` are distinct because the first is intentional and the second is not — [Subscription](../04-subscription/README.md) argued this, and the diagram is where it becomes enforceable. Two behavioural consequences: a `PAUSED` durable Subscription retains its cursor and accumulates lag, so resuming replays the backlog; and `CANCELLED` is terminal, so re-subscribing creates a new Subscription with a fresh cursor rather than reviving the old one. A system that allows `CANCELLED → ACTIVE` will eventually replay months of Events to a Subscriber that expected to start fresh.

### Delivery Attempt

```mermaid
stateDiagram-v2
    [*] --> SCHEDULED : created, due at T
    SCHEDULED --> IN_FLIGHT : worker claims (lease starts)
    IN_FLIGHT --> SUCCEEDED : provider accepted
    IN_FLIGHT --> FAILED_TRANSIENT : timeout, 5xx, 429
    IN_FLIGHT --> FAILED_PERMANENT : 4xx, hard bounce, render failure
    IN_FLIGHT --> ABANDONED : lease expired, worker presumed dead
    SUCCEEDED --> [*]
    FAILED_TRANSIENT --> [*]
    FAILED_PERMANENT --> [*]
    ABANDONED --> [*]
```

Four terminal states rather than one, because the parent's next action differs for each. `ABANDONED` is the honest state: the attempt's true outcome is unknown, and the Message may already have reached the Recipient. Recovering from it reuses the abandoned attempt's idempotency key so a provider that already accepted the send returns its original result rather than sending twice — the mechanism from [Delivery Attempt](../07-delivery-attempt/README.md).

Attempt rows are append-only in spirit: once terminal, they are never revisited. Attempt *n+1* is a new row.

### Notification

```mermaid
stateDiagram-v2
    [*] --> PENDING : created from Event
    [*] --> SUPPRESSED : Preference / rate limit / dedupe at creation
    PENDING --> SCHEDULED : quiet hours or collapse window defers
    SCHEDULED --> PENDING : window opens
    PENDING --> SENDING : worker claims (lease starts)
    SENDING --> DELIVERED : attempt SUCCEEDED
    SENDING --> PENDING : attempt FAILED_TRANSIENT, budget remains
    SENDING --> PENDING : attempt ABANDONED, lease swept
    SENDING --> FAILED : attempt FAILED_PERMANENT<br/>or budget exhausted
    PENDING --> EXPIRED : expiresAt passed before send
    SCHEDULED --> EXPIRED : expiresAt passed while deferred
    DELIVERED --> READ : engagement signal
    FAILED --> [*]
    SUPPRESSED --> [*]
    EXPIRED --> [*]
    READ --> [*]
```

Three points where implementations commonly go wrong.

`SUPPRESSED` is entered *at creation*, not from `PENDING`. A suppressed Notification was never sendable, and modelling it as a transition out of `PENDING` invites a worker to claim it in the window before suppression is evaluated.

The `SENDING → PENDING` loop is the retry cycle, and it is the only cycle in the machine. Each traversal increments `attempt_count` and sets `next_attempt_at`; the bound on the loop is the retry budget, checked before the transition is taken. An unbounded version of this edge is the failure the [Dead Letter](../11-dead-letter/README.md) chapter exists to prevent.

`EXPIRED` is reachable from both waiting states but never from `SENDING`. Once a send is in flight, letting it complete is preferable to abandoning it mid-provider-call — the expiry check belongs immediately before the provider call, inside the claim.

`DELIVERED → READ` is the only transition driven entirely by an external, unreliable signal, and it is audit-only: no retry logic, rate limit, or alert depends on it. Treating `READ` as a correctness signal is a mistake, because SMS has no read receipt at all and email read tracking is blocked by most modern clients.

### Template Version

```mermaid
stateDiagram-v2
    [*] --> DRAFT : author creates version n
    DRAFT --> DRAFT : edit content
    DRAFT --> ACTIVE : publish (pointer moves)
    ACTIVE --> ARCHIVED : superseded by version n+1
    ARCHIVED --> ACTIVE : rollback (pointer moves back)
    DRAFT --> [*] : discarded
```

The only machine in Part II with a legitimate return from a non-initial state, and the exception is justified: rollback must be instant and must not require creating a new version, because it happens under incident pressure. The compensating invariant is that content is frozen on publish, so `ARCHIVED → ACTIVE` restores exactly the bytes that were previously live. Combined with the partial unique index from [Template](../09-template/README.md) — at most one `ACTIVE` version per Template — the rollback is atomic and unambiguous.

### Dead Letter

```mermaid
stateDiagram-v2
    [*] --> PENDING : budget exhausted or permanent failure
    PENDING --> REPLAYING : claim (lease starts, replay_count++)
    REPLAYING --> RESOLVED : replay delivered
    REPLAYING --> PENDING : replay failed again
    PENDING --> DISCARDED : operator judgement
    PENDING --> DISCARDED_EXPIRED : past expiresAt
    PENDING --> ARCHIVED : retention elapsed, payload nulled
    RESOLVED --> [*]
    DISCARDED --> [*]
    DISCARDED_EXPIRED --> [*]
    ARCHIVED --> [*]
```

The `REPLAYING → PENDING` edge is the second bounded cycle in Part II, capped by `replay_count`. `ARCHIVED` is reachable only from `PENDING` because a resolved or discarded dead letter has already had its disposition recorded; archival is about shedding payload data, not about closing out work.

## Model / Design

### Guarded transitions in code

A transition table plus one entry point beats scattered `if` statements, because the legal set is then readable in one place and testable exhaustively.

```java
package com.handbook.events.notification;

public enum NotificationStatus {
    PENDING, SCHEDULED, SENDING, DELIVERED, READ, FAILED, SUPPRESSED, EXPIRED;

    private static final Map<NotificationStatus, Set<NotificationStatus>> ALLOWED = Map.of(
            PENDING,    EnumSet.of(SCHEDULED, SENDING, EXPIRED),
            SCHEDULED,  EnumSet.of(PENDING, EXPIRED),
            SENDING,    EnumSet.of(DELIVERED, PENDING, FAILED),
            DELIVERED,  EnumSet.of(READ),
            READ,       EnumSet.noneOf(NotificationStatus.class),
            FAILED,     EnumSet.noneOf(NotificationStatus.class),
            SUPPRESSED, EnumSet.noneOf(NotificationStatus.class),
            EXPIRED,    EnumSet.noneOf(NotificationStatus.class));

    public boolean canTransitionTo(NotificationStatus target) {
        return ALLOWED.get(this).contains(target);
    }

    public boolean isTerminal() {
        return ALLOWED.get(this).isEmpty() || this == DELIVERED;
    }
}
```

```java
public class Notification {
    private NotificationStatus status;
    private int attemptCount;
    private Instant nextAttemptAt;
    private Instant leaseExpiresAt;

    /** Single choke point: no field assignment to status happens anywhere else. */
    private void transitionTo(NotificationStatus target) {
        if (!status.canTransitionTo(target)) {
            throw new InvalidNotificationStateException(id, status, target);
        }
        this.status = target;
    }

    void beginSending(Duration leaseDuration) {
        transitionTo(NotificationStatus.SENDING);
        this.attemptCount++;
        this.leaseExpiresAt = Instant.now().plus(leaseDuration);
    }

    void recordTransientFailure(RetryPolicy policy) {
        if (attemptCount >= policy.maxAttempts()) {
            transitionTo(NotificationStatus.FAILED);   // caller escalates to the DLQ
            return;
        }
        transitionTo(NotificationStatus.PENDING);      // the bounded retry cycle
        this.nextAttemptAt = policy.nextAttemptAt(attemptCount);
        this.leaseExpiresAt = null;
    }

    void markDelivered() {
        transitionTo(NotificationStatus.DELIVERED);
        this.deliveredAt = Instant.now();
        this.nextAttemptAt = null;
        this.leaseExpiresAt = null;
    }
}
```

Clearing `nextAttemptAt` and `leaseExpiresAt` on terminal transitions is not tidiness. Both feed the worker claim query, and a `DELIVERED` row with a non-null `nextAttemptAt` will be claimed again and re-sent.

### Enforcement in the database

Code guards protect a single process. The claim query protects against every process, including a future one written by someone who has not read this chapter.

```sql
-- Claim: the WHERE clause is simultaneously the transition guard and the mutual-exclusion lock.
UPDATE notifications
   SET status = 'SENDING',
       attempt_count = attempt_count + 1,
       lease_expires_at = now() + interval '60 seconds'
 WHERE id = :id
   AND status IN ('PENDING', 'SCHEDULED')
   AND next_attempt_at <= now()
   AND (expires_at IS NULL OR expires_at > now())
RETURNING id, channel, recipient_id, attempt_count;
```

Zero rows returned means the Notification was already claimed, already terminal, or expired — all of which are correct reasons not to send. Two workers cannot both claim it, because the second one's `status IN ('PENDING','SCHEDULED')` predicate no longer matches.

```sql
-- Lease sweeper: recover work owned by dead workers. Runs every 30 seconds.
UPDATE notifications
   SET status = 'PENDING',
       next_attempt_at = now(),
       lease_expires_at = NULL
 WHERE status = 'SENDING'
   AND lease_expires_at < now();
```

This sweeper is what makes `SENDING` recoverable rather than a permanent stall, and it is why every in-flight state in Part II carries a lease. Note the consequence, stated plainly: a swept Notification may be sent twice if the original worker's provider call actually succeeded. That is at-least-once semantics working as designed, and the idempotency key is what absorbs it.

```sql
-- Terminal states are final, enforced regardless of application code.
CREATE OR REPLACE FUNCTION forbid_terminal_transition() RETURNS trigger AS $$
BEGIN
    IF OLD.status IN ('FAILED','SUPPRESSED','EXPIRED','READ')
       AND NEW.status <> OLD.status THEN
        RAISE EXCEPTION 'Illegal transition from terminal status % to %', OLD.status, NEW.status;
    END IF;
    IF OLD.status = 'DELIVERED' AND NEW.status NOT IN ('DELIVERED','READ') THEN
        RAISE EXCEPTION 'DELIVERED may only advance to READ, not %', NEW.status;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER notifications_terminal_guard
    BEFORE UPDATE ON notifications
    FOR EACH ROW EXECUTE FUNCTION forbid_terminal_transition();
```

The scenario this trigger is written for is concrete: a provider delivery webhook arrives forty minutes late for a Notification that already exhausted its budget, was marked `FAILED`, and was dead-lettered. Without the guard, the webhook handler flips it to `DELIVERED`, the dead letter is orphaned, and delivery metrics silently disagree with the DLQ.

### Status history

Current status answers "what is it now"; incidents ask "how did it get here." A single append-only history table covering every entity is cheap and repeatedly valuable.

```sql
CREATE TABLE status_history (
    id          BIGSERIAL PRIMARY KEY,
    entity_type VARCHAR(32) NOT NULL,   -- NOTIFICATION, SUBSCRIPTION, DEAD_LETTER, ...
    entity_id   UUID        NOT NULL,
    from_status VARCHAR(32),
    to_status   VARCHAR(32) NOT NULL,
    reason      TEXT,
    actor       VARCHAR(128) NOT NULL DEFAULT 'system',
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_status_history_entity ON status_history (entity_type, entity_id, occurred_at);
```

For [Notification](../08-notification/README.md) this partially overlaps `delivery_attempts`, and that is acceptable: the attempt table records provider interactions, while this table records lifecycle decisions including the ones no attempt was made for (suppression, expiry, deferral). For `SUBSCRIPTION` and `DEAD_LETTER` it is the only record of who paused, resumed, replayed, or discarded — which is the first question asked when a Subscription turns out to have been paused for three weeks.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Transition enforcement | Service-layer validation | Entity guard + conditional `UPDATE` + trigger | All three; each catches what the others miss |
| Retry representation | `RETRYING` state | Return to `PENDING` with `next_attempt_at` | Return to `PENDING` — one claim query serves first attempts and retries |
| In-flight state | Omit it | `SENDING`/`IN_FLIGHT` with a lease | Include it; without a lease, crashed workers strand work permanently |
| Suppression | Transition from `PENDING` | Terminal state entered at creation | At creation — a suppressed Notification was never claimable |
| Terminal enforcement | Application only | Database trigger | Trigger; late provider webhooks will resurrect terminal rows otherwise |
| History | Current status only | Append-only `status_history` | History — "how did it get here" is the incident question |
| `READ` tracking | Part of the delivery machine | Audit-only advance from `DELIVERED` | Audit-only; the signal is unavailable on SMS and unreliable on email |
| Rollback edges | Forbid all backward transitions | Allow `ARCHIVED → ACTIVE` for Templates only | Allow it, narrowly; incident rollback must not require a new version |

## Interview Angle

- Drawing the Notification lifecycle unprompted is a strong structural signal, but the differentiating detail is the `SENDING → PENDING` retry cycle *with* the budget check on the edge, rather than a vague "then it retries."
- "How do two workers avoid sending the same Notification twice?" is answered by the conditional `UPDATE` claim, not by a distributed lock. Say the `WHERE status IN (...)` clause out loud.
- The lease-and-sweeper pattern invites the honest follow-up: a swept Notification may be sent twice. Acknowledging that as at-least-once working correctly, absorbed by an idempotency key, is better than claiming exactly-once.
- The late-provider-webhook scenario is a memorable justification for terminal-state enforcement in the database, and it is a real production bug rather than a theoretical one.
- Being asked "does an Event have a status?" is a trap. The answer is no — it has exactly one state, and every apparent Event status is Subscription, Delivery Attempt, or Notification state.
- Distinguishing `PAUSED` from `ERRORED` on Subscriptions, and `FAILED` from `SUPPRESSED` from `EXPIRED` on Notifications, shows the model was built for operators rather than for a happy path.

## Key Takeaways

- Five entities carry lifecycles: Subscription, Delivery Attempt, Notification, Template Version, Dead Letter. Events do not — they have one state, and all apparent Event status belongs to other entities.
- Lifecycles are forward-only with exactly two intentional backward edges: the bounded `SENDING → PENDING` retry cycle and the Template `ARCHIVED → ACTIVE` rollback.
- Every in-flight state (`SENDING`, `IN_FLIGHT`, `REPLAYING`) carries a lease, and a sweeper recovers expired leases; this is what makes crashed workers survivable and at-least-once unavoidable.
- Enforce transitions in three layers: an entity-level guard, a conditional `UPDATE` that doubles as the claim lock, and a trigger that makes terminal states final.
- Clear `next_attempt_at` and `lease_expires_at` on terminal transitions, or the claim query will re-send delivered work.
- An append-only `status_history` table answers the question current status cannot: how the entity arrived here, and who moved it.
- Part II is complete. [Part III](../../part-3-architecture/01-layered-architecture/README.md) assembles these entities into a running architecture.
