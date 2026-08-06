# Decorator Pattern

> How are redaction, compression, signing, metrics, and idempotency headers added to Delivery without any of them appearing inside a `ChannelSender`?

**Depends on:** [Strategy Pattern](../04-strategy-pattern/README.md), [Factory Pattern](../05-factory-pattern/README.md), [Template Method Pattern](../06-template-method-pattern/README.md), [Chain of Responsibility](../03-chain-of-responsibility/README.md)
**Used by:** [Circuit Breaker Pattern](../10-circuit-breaker-pattern/README.md)

## Core Idea

Decorator wraps an object in another object of the *same interface*, adding behaviour before or after delegation. In Delivery this is how cross-cutting transformations compose: a `ChannelSender` that only knows how to talk to a provider gets PII redaction, payload compression, HMAC signing, idempotency headers, and metrics without a single line of that logic entering the provider adapter. Unlike [Chain of Responsibility](../03-chain-of-responsibility/README.md), a decorator never terminates the flow — it always delegates, because its purpose is augmentation, not routing.

## Concept

### Wrapping preserves substitutability

The defining constraint is interface preservation. A decorated `ChannelSender` is still a `ChannelSender`, so the [Factory](../05-factory-pattern/README.md) can hand it to the orchestrator with nothing else changing. That is what allows a decorator to be added, removed, or reordered as a wiring change.

```mermaid
flowchart LR
    O[DeliveryOrchestrator] --> M[MetricsSender]
    M --> R[RedactingAuditSender]
    R --> I[IdempotencySender]
    I --> Z[CompressingSender]
    Z --> G[SigningSender]
    G --> B[TwilioSmsSender<br/>base]
    B -.->|DeliveryResult unwinds<br/>back through each layer| O
```

Every box implements `ChannelSender`. The orchestrator holds a reference to `MetricsSender` and cannot tell how many layers exist beneath it.

### Order is semantics, not preference

This is the part that gets shipped wrong. Decorator order changes correctness, not just style, and three orderings in particular are non-negotiable:

| Constraint | Correct placement | What breaks otherwise |
|---|---|---|
| Signing must see the exact transmitted bytes | `SigningSender` **innermost**, below compression | Compressing after signing invalidates the signature; the Recipient rejects every Webhook |
| Redaction must precede any logging or auditing | `RedactingAuditSender` **above** anything that persists the payload | Raw PII lands in audit logs — a compliance incident, not a bug |
| Metrics must include everything they claim to measure | `MetricsSender` **outermost** | Latency excludes compression and signing cost, so the dashboard understates real Delivery time |

The general rule that resolves most cases: transformations that change the payload belong closest to the base; observers of the payload belong farther out, and must be positioned relative to redaction according to whether they are allowed to see raw content.

```mermaid
sequenceDiagram
    participant O as Orchestrator
    participant M as MetricsSender
    participant R as RedactingAuditSender
    participant Z as CompressingSender
    participant S as SigningSender
    participant B as Base provider sender
    O->>M: send(message)
    M->>M: start timer
    M->>R: send(message)
    R->>R: audit-log redacted copy
    R->>Z: send(message)
    Z->>Z: gzip body
    Z->>S: send(compressed message)
    S->>S: HMAC over final bytes
    S->>B: send(signed, compressed message)
    B-->>S: DeliveryResult
    S-->>Z: pass through
    Z-->>R: pass through
    R-->>M: pass through
    M->>M: stop timer, emit metric
    M-->>O: DeliveryResult
```

### Decorating the Message versus decorating the sender

Both are legitimate and they solve different problems.

Decorating the **sender** is right when the added behaviour involves the call itself: timing it, retrying it (though see [Circuit Breaker](../10-circuit-breaker-pattern/README.md) for why breaker state belongs in a decorator too), logging its outcome, or adding transport headers.

Decorating the **Message** — or more precisely, composing payload transformations as a pipeline of `UnaryOperator<OutboundMessage>` — is right when the behaviour is a pure content transformation with no I/O. It keeps the transform stack testable without any sender at all and avoids a class per trivial mutation.

The Logging Framework's `Formatter` shows the Message-side form cleanly. A `Formatter` produces a string from a `LogMessage`; decorating it composes formatting concerns:

```mermaid
classDiagram
    class Formatter {
        <<interface>>
        +String format(LogMessage m)
    }
    class PlainTextFormatter
    class JsonFormatter
    class FormatterDecorator {
        <<abstract>>
        #Formatter delegate
    }
    class TimestampFormatter
    class ThreadContextFormatter
    class RedactingFormatter
    Formatter <|.. PlainTextFormatter
    Formatter <|.. JsonFormatter
    Formatter <|.. FormatterDecorator
    FormatterDecorator <|-- TimestampFormatter
    FormatterDecorator <|-- ThreadContextFormatter
    FormatterDecorator <|-- RedactingFormatter
    FormatterDecorator --> Formatter : delegates
```

This answers the seed material's follow-up — "add structured JSON logging with metadata without touching every call site" — directly: swap `PlainTextFormatter` for `JsonFormatter` at the base and wrap it with `ThreadContextFormatter`. No caller changes, because callers depend on `Logger`, and `Logger` depends on `Formatter`.

### Decorator against its neighbours

| Pattern | Interface | Terminates flow? | Varies by |
|---|---|---|---|
| Decorator | Same as wrapped object | Never — always delegates | Composition, at wiring time |
| Chain of Responsibility | Handler-specific | Yes, deliberately | Order plus short-circuit conditions |
| Template Method | Base class contract | No | Subclass, at compile time |
| Spring AOP / interceptors | Same (proxy) | Rarely | Pointcut expressions, declaratively |

Spring AOP is Decorator implemented by the container. It is the better choice for genuinely uniform concerns applied by annotation (`@Timed`, `@Transactional`). Explicit decorators are the better choice when order matters and must be visible, which is exactly the case here — no reader of an annotation stack can tell that signing happens after compression.

## Model / Design

Keep an abstract base decorator so each concrete decorator contains only its own behaviour, and assemble the stack in one place so the order is a single readable expression rather than a property distributed across six annotations.

## Code

```java
package com.handbook.events.channel.decorator;

public abstract class ChannelSenderDecorator implements ChannelSender {

    protected final ChannelSender delegate;

    protected ChannelSenderDecorator(ChannelSender delegate) {
        this.delegate = delegate;
    }

    @Override
    public ChannelType supports() {
        return delegate.supports();
    }

    @Override
    public String providerId() {
        return delegate.providerId();
    }
}
```

Redaction, positioned so nothing below it ever writes raw content to an audit sink:

```java
package com.handbook.events.channel.decorator;

public final class RedactingAuditSender extends ChannelSenderDecorator {

    private static final Pattern PAN = Pattern.compile("\\b\\d{13,19}\\b");
    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.]+");

    private final AuditSink audit;

    public RedactingAuditSender(ChannelSender delegate, AuditSink audit) {
        super(delegate);
        this.audit = audit;
    }

    @Override
    public DeliveryResult send(OutboundMessage message) {
        audit.record(message.notificationId(), redact(message.body()));
        return delegate.send(message);   // the unredacted Message continues downstream
    }

    private String redact(String body) {
        return EMAIL.matcher(PAN.matcher(body).replaceAll("[REDACTED-PAN]"))
                .replaceAll("[REDACTED-EMAIL]");
    }
}
```

Note that the *audit copy* is redacted while the transmitted Message is not. Redacting the outbound body would break the Notification itself — the Recipient's own email address legitimately appears in it. Conflating "redact for observability" with "redact for transmission" is a common and damaging mistake.

Compression and signing, with the ordering constraint made explicit in code:

```java
package com.handbook.events.channel.decorator;

public final class CompressingSender extends ChannelSenderDecorator {

    private final int minimumBytes;

    public CompressingSender(ChannelSender delegate, int minimumBytes) {
        super(delegate);
        this.minimumBytes = minimumBytes;
    }

    @Override
    public DeliveryResult send(OutboundMessage message) {
        var raw = message.body().getBytes(StandardCharsets.UTF_8);
        if (raw.length < minimumBytes) {
            return delegate.send(message);   // compression of small payloads costs more than it saves
        }
        var encoded = Base64.getEncoder().encodeToString(gzip(raw));
        var headers = new LinkedHashMap<>(message.headers());
        headers.put("Content-Encoding", "gzip");
        return delegate.send(new OutboundMessage(message.notificationId(), message.idempotencyKey(),
                message.channel(), message.destination(), message.subject(), encoded, headers));
    }
    // ... gzip(byte[]) omitted ...
}

public final class SigningSender extends ChannelSenderDecorator {

    private final HmacSigner signer;

    public SigningSender(ChannelSender delegate, HmacSigner signer) {
        super(delegate);
        this.signer = signer;
    }

    @Override
    public DeliveryResult send(OutboundMessage message) {
        // Must be the innermost transform: signs exactly the bytes that will be transmitted.
        var headers = new LinkedHashMap<>(message.headers());
        headers.put("X-Signature", signer.sign(message.body()));
        headers.put("X-Signature-Timestamp", Instant.now().toString());
        return delegate.send(message.withHeaders(headers));
    }
}
```

Assembly in one place, where the order is auditable by reading six lines:

```java
package com.handbook.events.config;

@Configuration
public class SenderStackConfig {

    /**
     * Decorator order is load-bearing:
     *   metrics (outermost, measures everything)
     *   -> redacting audit (must not see compressed/signed bytes)
     *   -> idempotency header
     *   -> compression (payload transform)
     *   -> signing (innermost transform, signs final bytes)
     *   -> base provider adapter
     */
    @Bean
    ChannelSender webhookSenderStack(WebhookSender base, HmacSigner signer,
                                     AuditSink audit, MeterRegistry meters) {
        ChannelSender stack = new SigningSender(base, signer);
        stack = new CompressingSender(stack, 1024);
        stack = new IdempotencyHeaderSender(stack);
        stack = new RedactingAuditSender(stack, audit);
        stack = new MetricsSender(stack, meters);
        return stack;
    }
}
```

The Message-transform variant, for pure content changes where a class per concern is overkill:

```java
package com.handbook.events.channel;

@Component
public class MessageTransformPipeline {

    private final List<UnaryOperator<OutboundMessage>> transforms;

    public MessageTransformPipeline(List<UnaryOperator<OutboundMessage>> transforms) {
        this.transforms = List.copyOf(transforms);   // order from @Order on each bean
    }

    public OutboundMessage apply(OutboundMessage message) {
        var current = message;
        for (var t : transforms) {
            current = t.apply(current);
        }
        return current;
    }
}
```

## Where not to use Decorator

- **When the behaviour must be able to stop the flow.** A decorator that sometimes does not delegate is a Chain of Responsibility wearing the wrong name, and callers will be surprised by a `DeliveryResult` that no provider produced.
- **When the added behaviour needs a wider interface.** If a concern needs data the interface does not carry, widening the interface for all implementations is worse than putting the concern in the [Template Method](../06-template-method-pattern/README.md) skeleton where the full `Notification` is available.
- **For a single always-on concern.** One permanent decorator is indirection with no variability; fold it into the base or the skeleton.
- **Beyond about five layers.** Stack traces become unreadable and latency attribution turns into guesswork. Past that point, consolidate related transforms into one decorator.
- **When order dependence is subtle and undocumented.** If nobody can say why signing is innermost, the next refactor will break Webhook signatures in a way that only the Recipient notices.

## Tradeoffs

| Concern | Explicit decorators | Spring AOP / interceptors | Logic inside the base sender |
|---|---|---|---|
| Order visibility | Explicit in one config method | Implicit, `@Order`-dependent | Explicit but tangled |
| Per-Channel variation | Different stacks per Channel, trivially | Pointcut gymnastics | Duplicated per sender |
| Debuggability | Deep but readable stack frames | Proxy frames obscure the flow | Shallowest stack |
| Testability | Each layer tested with a fake delegate | Requires container context | Cannot test concerns separately |
| Boilerplate | One class per concern | Almost none | None |
| Risk | Wrong order breaks correctness silently | Same risk, harder to see | Concerns cannot be reordered at all |

## Interview Angle

- The signing-innermost, compression-above-it constraint is the single best thing to volunteer here. It shows the pattern is understood as ordered composition with real semantics rather than as "wrapping things".
- Distinguish redaction-for-audit from redaction-for-transmission. Candidates who redact the outbound body have broken the Notification.
- The clean statement of Decorator versus Chain of Responsibility: a decorator always delegates and preserves the interface; a chain handler may terminate and its handlers need not share a caller-visible type.
- Naming Spring AOP as container-implemented Decorator, and explaining why explicit wiring is preferred when order is load-bearing, is a mature answer rather than a dogmatic one.
- A likely follow-up — "where would the Circuit Breaker go?" — has a precise answer: as a decorator immediately around the base provider sender, so it sees provider failures and nothing else.

## Key Takeaways

- A decorator implements the same interface as what it wraps and always delegates; that is what preserves substitutability for the Factory and the orchestrator.
- Decorator order is correctness: signing innermost, payload transforms below observers, redaction above anything that persists the payload, metrics outermost.
- Redact the audit copy, never the transmitted Message.
- Decorate the sender for concerns involving the call; compose Message transforms as a function pipeline for pure content changes.
- Swapping a base `Formatter` and wrapping it is how structured logging arrives without touching a single call site.
- Cap the stack depth; past roughly five layers, debuggability and latency attribution degrade faster than the flexibility is worth.
