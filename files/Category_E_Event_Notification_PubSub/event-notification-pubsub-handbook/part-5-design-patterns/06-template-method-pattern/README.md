# Template Method Pattern

> Every Delivery must validate, render, send, and record — in that order, without exception. How is that invariant made structurally impossible to violate?

**Depends on:** [Strategy Pattern](../04-strategy-pattern/README.md), [Factory Pattern](../05-factory-pattern/README.md), [Part II — Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Part II — Template](../../part-2-domain-model/09-template/README.md), [Chain of Responsibility](../03-chain-of-responsibility/README.md)
**Used by:** [Decorator Pattern](../07-decorator-pattern/README.md), [Command Pattern](../08-command-pattern/README.md)

## Core Idea

Template Method fixes the sequence of an algorithm in a base class and defers only the varying steps to subclasses. In Delivery, the sequence is the invariant that matters most: validate the Notification, render it through a Template, hand it to the Channel, and record the Delivery Attempt — always, in that order, including when the send throws. Subclasses that own the whole method inevitably forget the recording step for some failure path, and a Delivery that happened without a recorded attempt is the single hardest class of bug to diagnose in a notification system.

## Concept

### The invariant that justifies inheritance here

Strategy (Chapter 4) leaves the *whole* method to the implementation. That is right when the implementations genuinely differ end to end. It is wrong when every implementation must perform the same bookkeeping, because "must" enforced by convention is not enforced.

```mermaid
flowchart TD
    S[deliver: final] --> V[1. validate<br/>hook, default impl]
    V --> R[2. render<br/>abstract per Channel]
    R --> P[3. preSend<br/>optional hook]
    P --> D[4. dispatch<br/>abstract per Channel]
    D --> C[5. classify result<br/>hook, default impl]
    C --> RC[6. record DeliveryAttempt<br/>final, in finally]
    D -.->|throws| RC
    V -.->|invalid| RC
    R -.->|template missing| RC
    RC --> OUT[Return DeliveryResult]
```

The dashed edges are the point. Validation failure, a missing Template, and a provider exception all converge on the recording step, because recording sits in a `finally` block inside a `final` method. No subclass can bypass it, and no future maintainer can accidentally add a fifth early-return path that skips it.

### Which steps vary, and how

| Step | Varies by Channel? | Mechanism |
|---|---|---|
| validate | Yes, in the details | Hook with a shared default, overridden to add Channel constraints (E.164 format, device-token shape, payload ceiling) |
| render | Yes, always | Abstract — an Email has subject plus HTML plus plaintext; an SMS has one plain body; a Push has title, body, and data map |
| preSend | Rarely | Optional no-op hook; used for Channel-specific concerns like SMS segmentation or Push collapse keys |
| dispatch | Yes, always | Abstract — the actual provider call |
| classify | Sometimes | Hook with a default mapping HTTP status to transient/permanent, overridden where a provider's semantics differ |
| record | No | `final`, non-overridable |

Two abstract steps and three hooks with defaults is the correct balance. A base class with eight abstract methods has not fixed an algorithm — it has written an interface with extra ceremony.

### Template Method versus Strategy, decided honestly

They are not competitors at the same level. Template Method fixes the *skeleton*; Strategy varies a *step*. The two compose, and the useful rule is:

- The step varies **per Channel** and is chosen at compile time by which subclass exists → subclass hook.
- The step varies **per Notification, tenant, or configuration** at runtime → Strategy injected into the base class and invoked from a hook.

Retry policy is the clean example. It varies per Channel *and* per Notification class, so it must be a `RetryStrategy` injected into the base class, not an overridden method — otherwise a `SmsDeliveryHandler` would need to become `SmsTransactionalDeliveryHandler` and `SmsMarketingDeliveryHandler`, and the class count multiplies across both axes.

```mermaid
classDiagram
    class AbstractDeliveryHandler {
        <<abstract>>
        +final DeliveryResult deliver(Notification n)
        #validate(Notification n) void
        #abstract render(Notification n) OutboundMessage
        #preSend(OutboundMessage m) void
        #abstract dispatch(OutboundMessage m) ProviderResponse
        #classify(ProviderResponse r) DeliveryResult
        -final record(...) void
    }
    class EmailDeliveryHandler
    class SmsDeliveryHandler
    class PushDeliveryHandler
    class WebhookDeliveryHandler
    class TemplateRenderer {
        <<interface>>
    }
    class RetryStrategy {
        <<interface>>
    }
    AbstractDeliveryHandler <|-- EmailDeliveryHandler
    AbstractDeliveryHandler <|-- SmsDeliveryHandler
    AbstractDeliveryHandler <|-- PushDeliveryHandler
    AbstractDeliveryHandler <|-- WebhookDeliveryHandler
    AbstractDeliveryHandler --> TemplateRenderer : injected strategy
    AbstractDeliveryHandler --> RetryStrategy : injected strategy
```

## Model / Design

The base class is also where cross-cutting observability belongs: attempt numbering, latency measurement, correlation-ID propagation, and metric emission. Putting these in the skeleton means a new Channel gets full observability on the day it is written, rather than three incidents later.

```mermaid
sequenceDiagram
    participant W as Delivery worker
    participant H as SmsDeliveryHandler (extends base)
    participant T as TemplateRenderer
    participant G as SMS gateway
    participant DB as delivery_attempts
    W->>H: deliver(notification)
    H->>H: validate (base default + E.164 check)
    H->>T: render(template, variables)
    T-->>H: OutboundMessage
    H->>H: preSend (segment if > 160 chars)
    H->>G: dispatch
    G--xH: 503 Service Unavailable
    H->>H: classify -> TransientFailure
    H->>DB: record attempt (finally block)
    H-->>W: TransientFailure(retryAfter)
```

## Code

```java
package com.handbook.events.delivery;

public abstract class AbstractDeliveryHandler {

    private final DeliveryAttemptRepository attempts;
    private final Clock clock;

    protected AbstractDeliveryHandler(DeliveryAttemptRepository attempts, Clock clock) {
        this.attempts = attempts;
        this.clock = clock;
    }

    /** The fixed algorithm. Deliberately final: the order and the recording are invariants. */
    public final DeliveryResult deliver(Notification notification, int attemptNumber) {
        var startedAt = clock.instant();
        DeliveryResult result;
        try {
            validate(notification);
            var message = render(notification);
            preSend(message);
            var response = dispatch(message);
            result = classify(response);
        } catch (ValidationException ex) {
            result = new DeliveryResult.PermanentFailure(ex.getMessage(), "validation");
        } catch (TemplateNotFoundException ex) {
            result = new DeliveryResult.PermanentFailure(ex.getMessage(), "template_missing");
        } catch (RuntimeException ex) {
            result = new DeliveryResult.TransientFailure(ex.getClass().getSimpleName(), null);
        } finally {
            // Nothing below this line is optional, and no subclass can skip it.
        }
        record(notification, attemptNumber, startedAt, result);
        return result;
    }

    // --- hooks with sensible defaults ---

    protected void validate(Notification n) {
        if (n.destination() == null || n.destination().isBlank()) {
            throw new ValidationException("missing destination");
        }
    }

    protected void preSend(OutboundMessage message) {
        // no-op by default
    }

    protected DeliveryResult classify(ProviderResponse response) {
        if (response.isSuccess()) {
            return new DeliveryResult.Sent(response.providerMessageId(), response.latency());
        }
        return response.statusCode() >= 500 || response.statusCode() == 429
                ? new DeliveryResult.TransientFailure(response.body(), response.retryAfter())
                : new DeliveryResult.PermanentFailure(response.body(),
                        String.valueOf(response.statusCode()));
    }

    // --- steps every Channel must supply ---

    protected abstract OutboundMessage render(Notification n);

    protected abstract ProviderResponse dispatch(OutboundMessage message);

    // --- invariant bookkeeping, not overridable ---

    private void record(Notification n, int attemptNumber, Instant startedAt, DeliveryResult r) {
        attempts.save(DeliveryAttemptRecord.from(n, attemptNumber, startedAt,
                clock.instant(), r));
    }
}
```

A concrete Channel supplies only what genuinely differs:

```java
package com.handbook.events.delivery;

@Component
public class SmsDeliveryHandler extends AbstractDeliveryHandler {

    private static final int SEGMENT_SIZE = 160;

    private final TemplateRenderer renderer;
    private final SmsGatewayClient gateway;

    public SmsDeliveryHandler(DeliveryAttemptRepository attempts, Clock clock,
                              TemplateRenderer renderer, SmsGatewayClient gateway) {
        super(attempts, clock);
        this.renderer = renderer;
        this.gateway = gateway;
    }

    @Override
    protected void validate(Notification n) {
        super.validate(n);                     // keep the shared invariant
        if (!n.destination().matches("\\+[1-9]\\d{7,14}")) {
            throw new ValidationException("destination is not E.164");
        }
    }

    @Override
    protected OutboundMessage render(Notification n) {
        var body = renderer.renderPlainText(n.templateId(), n.variables());
        return new OutboundMessage(n.id(), n.idempotencyKey(), ChannelType.SMS,
                n.destination(), null, body, Map.of());
    }

    @Override
    protected void preSend(OutboundMessage message) {
        if (message.body().length() > SEGMENT_SIZE * 3) {
            throw new ValidationException("body exceeds 3 SMS segments");
        }
    }

    @Override
    protected ProviderResponse dispatch(OutboundMessage message) {
        return gateway.submit(message.destination(), message.body(), message.idempotencyKey());
    }
}
```

`super.validate(n)` is a fragile-by-design point: a subclass that forgets it silently loses the base check. Where that risk is unacceptable, split the hook — make `validate` final and add an abstract `validateChannelSpecific` that the final method calls. That is the same hardening applied to `handle` in the [log handler chain](../03-chain-of-responsibility/README.md).

For teams that prefer composition over inheritance, the same invariant can be expressed functionally, with the skeleton as a single method taking per-Channel functions:

```java
package com.handbook.events.delivery;

public record DeliverySteps(
        Consumer<Notification> validate,
        Function<Notification, OutboundMessage> render,
        Function<OutboundMessage, ProviderResponse> dispatch) {}

@Service
public class DeliveryPipeline {

    public DeliveryResult run(Notification n, int attemptNumber, DeliverySteps steps) {
        // identical skeleton; steps supplied per Channel from a Map<ChannelType, DeliverySteps>
        // ...
    }
}
```

This trades the compiler-enforced "you must implement render" for the flexibility of assembling steps at runtime. Either is defensible; what is not defensible is letting each Channel own the whole method.

## Database

The recording step is the reason the pattern exists, so its target table is part of the design:

```sql
CREATE TABLE delivery_attempts (
    id               UUID PRIMARY KEY,
    notification_id  UUID NOT NULL REFERENCES notifications(id),
    attempt_number   INT  NOT NULL,
    channel_type     VARCHAR(16) NOT NULL,
    provider_id      TEXT NOT NULL,
    status           VARCHAR(24) NOT NULL,   -- SENT | TRANSIENT_FAILURE | PERMANENT_FAILURE
    failure_reason   TEXT,
    provider_msg_id  TEXT,
    started_at       TIMESTAMPTZ NOT NULL,
    finished_at      TIMESTAMPTZ NOT NULL,
    UNIQUE (notification_id, attempt_number)
);

CREATE INDEX idx_delivery_attempts_notification
    ON delivery_attempts(notification_id, attempt_number DESC);

CREATE INDEX idx_delivery_attempts_failures
    ON delivery_attempts(channel_type, provider_id, finished_at DESC)
    WHERE status <> 'SENT';
```

The `UNIQUE (notification_id, attempt_number)` constraint turns a double-recorded attempt into a database error rather than a silently inflated attempt count that would then trip the Retry budget early. The partial index on failures is the query behind every provider-health dashboard and every Circuit Breaker's error-rate window.

## Where not to use Template Method

- **When steps vary independently along two or more axes.** Channel × Notification class × tenant produces a subclass explosion. Fix the skeleton once and inject Strategies for the independently varying steps.
- **When a subclass wants to change the order.** If one Channel must render before validating, the skeleton is wrong for it — that Channel is a different algorithm, not a variation of this one.
- **Beyond two levels of hierarchy.** `AbstractDeliveryHandler` → `AbstractHttpDeliveryHandler` → `WebhookDeliveryHandler` is already at the limit of comprehensibility; a fourth level makes behaviour impossible to reason about locally.
- **When there is one implementation.** A concrete class is clearer. The pattern earns its cost at three or more Channels.
- **For public extension points consumed by third parties.** Inheritance is a fragile published contract; adding a step later breaks every external subclass. Expose an interface plus a pipeline instead.

## Tradeoffs

| Concern | Template Method | Each Channel owns the full method |
|---|---|---|
| Invariant enforcement | Compiler and `final` enforce order and recording | Convention only; drifts within one quarter |
| New Channel effort | Implement two methods | Reimplement validation, metrics, recording, classification |
| Observability consistency | Uniform by construction | Diverges per Channel |
| Coupling | Subclasses coupled to base-class evolution | Fully independent |
| Testing | Base logic tested once; hooks tested in isolation | Every path retested per Channel |
| Flexibility | Order is fixed | Any order possible, including wrong ones |

## Interview Angle

- Making `deliver` final and recording the Delivery Attempt in a `finally` block is the detail that shows the pattern is understood as an invariant-enforcement tool, not a code-reuse trick.
- Be able to state the Strategy boundary crisply: varies per Channel at compile time → hook; varies per Notification or tenant at runtime → injected Strategy. Retry policy is the canonical example of the latter.
- The `super.validate(n)` fragility, and the fix (final method plus abstract channel-specific hook), is a strong senior-level observation.
- Interviewers often ask what happens when the provider call throws an unchecked exception. The correct answer is that the attempt is still recorded, classified as transient, and returned — not that the exception propagates and the Notification's state becomes unknown.

## Key Takeaways

- Template Method fixes the Delivery sequence — validate, render, send, record — and makes the recording step non-optional by putting it in a `final` method.
- Keep abstract steps few (render, dispatch) and give the rest sensible defaults; a base class with eight abstract methods is just an interface.
- Cross-cutting concerns — attempt numbering, latency, metrics, correlation IDs — belong in the skeleton so every new Channel inherits them.
- Use subclass hooks for per-Channel variation and injected Strategies for per-Notification or per-tenant variation; mixing them up multiplies classes.
- Never let a subclass reorder the steps; a different order is a different algorithm.
- A `UNIQUE (notification_id, attempt_number)` constraint converts double-recording from a silent Retry-budget bug into a loud failure.
