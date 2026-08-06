# Factory Pattern

> Who decides which `ChannelSender` handles this Notification — and why must that decision never be `new EmailSender()`?

**Depends on:** [Strategy Pattern](../04-strategy-pattern/README.md), [Part I — Channel Models](../../part-1-foundations/05-channel-models/README.md), [Part III — Multi-Channel Routing](../../part-3-architecture/06-multi-channel-routing/README.md)
**Used by:** [Template Method Pattern](../06-template-method-pattern/README.md), [Decorator Pattern](../07-decorator-pattern/README.md), [Circuit Breaker Pattern](../10-circuit-breaker-pattern/README.md)

## Core Idea

Strategy defines the interchangeable senders; Factory is where the choice is made. Centralising resolution in one place matters more here than in most domains, because Channel senders are not stateless helpers — they own connection pools, per-provider rate limiter state, and Circuit Breaker state. A factory that constructs a fresh sender per Delivery discards exactly the state that protects the system from a failing provider.

## Concept

### The seed design's hidden bug

The seed pseudocode reads:

```
case EMAIL: return new EmailSender()
```

Functionally correct, operationally wrong. Each `new EmailSender()` gets its own HTTP client (new TCP and TLS handshake per Delivery), its own empty rate-limiter bucket (per-provider quotas become unenforceable), and its own Circuit Breaker with zero failure history (the breaker can never trip, because every attempt is the first attempt for a brand-new instance). Under a provider outage this design produces the maximum possible retry storm while reporting a healthy breaker.

The correct factory returns a **shared, long-lived** sender per Channel and provider. Resolution, not construction, is the factory's job.

```mermaid
flowchart TD
    A[Notification: channel=SMS, tenant=acme, region=EU] --> F[SenderFactory.resolve]
    F --> K[Build resolution key:<br/>channel + provider + region]
    K --> C{registry contains key?}
    C -- yes --> R[Return shared sender instance<br/>with warm pool, live breaker]
    C -- no --> U[Throw UnsupportedChannelException]
```

### Three factory shapes, three fits

| Shape | Mechanism | When it fits |
|---|---|---|
| **Switch factory** | `switch (type) -> new X()` | Never, for senders. Acceptable only for cheap immutable value objects |
| **Registry factory** | `Map<Key, ChannelSender>` populated at startup from injected beans | The default: shared instances, O(1) resolution, no reflection |
| **Provider-family factory** | Registry keyed by `(ChannelType, providerId)`; provider chosen per tenant/region | Multi-provider setups — primary SMS gateway plus a failover gateway, or per-region Email providers for data residency |

The registry factory is what Spring gives almost free: inject `List<ChannelSender>` and index by `supports()`. Writing an explicit factory class on top of that is justified when resolution needs more than the Channel type — tenant, region, Notification class, or provider health.

### Resolution keys grow, and that is the design pressure

Real systems do not resolve by Channel alone. They resolve by a composite key, and the factory is where that composite logic belongs so it does not smear across the orchestrator, the retry worker, and the replay tooling.

```mermaid
classDiagram
    class SenderFactory {
        <<interface>>
        +ChannelSender resolve(SenderKey key)
        +Set~ChannelType~ supportedChannels()
    }
    class RegistrySenderFactory {
        -Map~SenderKey, ChannelSender~ registry
        -ProviderSelector selector
    }
    class SenderKey {
        +ChannelType channel
        +String providerId
        +String region
    }
    class ProviderSelector {
        <<interface>>
        +String selectProvider(ChannelType c, String tenantId)
    }
    SenderFactory <|.. RegistrySenderFactory
    RegistrySenderFactory --> SenderKey
    RegistrySenderFactory --> ProviderSelector
    RegistrySenderFactory --> ChannelSender
```

Splitting `ProviderSelector` out of the factory keeps two concerns separate: *which provider should be used* (policy, possibly health- or cost-driven) versus *which object implements it* (lookup). Fusing them produces a factory that silently makes routing decisions, which is precisely the kind of hidden policy that makes production incidents hard to explain.

### Failing on an unknown Channel

A factory must never return `null` for an unrecognised Channel. A `null` sender surfaces as a `NullPointerException` deep inside the Delivery path, at which point the Notification's disposition is ambiguous — attempted or not? The correct behaviour is an explicit exception from the shared hierarchy, caught by the orchestrator and recorded as a permanent failure routed to the [Dead Letter](../../part-2-domain-model/11-dead-letter/README.md), because no amount of Retry will invent a missing sender.

## Model / Design

Startup-time validation is the second reason to have an explicit factory: the set of Channels the system claims to support (from `channel_policies` configuration) must equal the set of registered senders. Detecting the mismatch at boot is trivial; detecting it at 3 a.m. when the first Push Notification of a new release fails is not.

```mermaid
sequenceDiagram
    participant B as Spring context startup
    participant F as RegistrySenderFactory
    participant C as ChannelPolicyRepository
    B->>F: construct with List<ChannelSender>
    F->>F: index senders by (channel, provider)
    F->>C: load configured channel policies
    C-->>F: [EMAIL/ses, SMS/twilio, PUSH/fcm]
    F->>F: verify every policy has a sender
    F--xB: fail fast if PUSH/fcm sender missing
```

## Code

```java
package com.handbook.events.channel;

public record SenderKey(ChannelType channel, String providerId) {
    public static SenderKey of(ChannelType channel, String providerId) {
        return new SenderKey(channel, Objects.requireNonNull(providerId));
    }
}

public interface SenderFactory {
    ChannelSender resolve(ChannelType channel, String tenantId);
    Set<ChannelType> supportedChannels();
}
```

Each sender declares its own identity, so registration needs no central list to maintain:

```java
package com.handbook.events.channel;

public interface ChannelSender {
    ChannelType supports();
    default String providerId() { return "default"; }
    DeliveryResult send(OutboundMessage message);
}

@Component
public class TwilioSmsSender implements ChannelSender {
    @Override public ChannelType supports() { return ChannelType.SMS; }
    @Override public String providerId() { return "twilio"; }
    // ... shared, singleton-scoped HTTP client, rate limiter, and breaker live here ...
}
```

```java
package com.handbook.events.channel;

@Component
public class RegistrySenderFactory implements SenderFactory {

    private final Map<SenderKey, ChannelSender> registry;
    private final ProviderSelector selector;

    public RegistrySenderFactory(List<ChannelSender> senders,
                                 ProviderSelector selector,
                                 ChannelPolicyRepository policies) {
        this.registry = senders.stream().collect(toUnmodifiableMap(
                s -> SenderKey.of(s.supports(), s.providerId()),
                identity()));
        this.selector = selector;
        verifyCoverage(policies.findAllEnabled());   // fail fast at startup
    }

    @Override
    public ChannelSender resolve(ChannelType channel, String tenantId) {
        var providerId = selector.selectProvider(channel, tenantId);
        var sender = registry.get(SenderKey.of(channel, providerId));
        if (sender == null) {
            throw new UnsupportedChannelException(channel, providerId);
        }
        return sender;   // shared instance: warm connections, live breaker state
    }

    @Override
    public Set<ChannelType> supportedChannels() {
        return registry.keySet().stream().map(SenderKey::channel).collect(toUnmodifiableSet());
    }

    private void verifyCoverage(List<ChannelPolicy> enabled) {
        var missing = enabled.stream()
                .map(p -> SenderKey.of(p.channelType(), p.providerId()))
                .filter(k -> !registry.containsKey(k))
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("No ChannelSender registered for: " + missing);
        }
    }
}
```

The exception belongs to the shared hierarchy so the orchestrator handles it uniformly:

```java
package com.handbook.events.error;

public class UnsupportedChannelException extends EventException {
    public UnsupportedChannelException(ChannelType channel, String providerId) {
        super("No sender for channel=%s provider=%s".formatted(channel, providerId));
    }
}
```

A health-aware `ProviderSelector` is where multi-provider failover lives, and keeping it outside the factory means it can be tested without any sender at all:

```java
package com.handbook.events.channel;

@Component
public class HealthAwareProviderSelector implements ProviderSelector {

    private final ChannelPolicyRepository policies;
    private final CircuitBreakerRegistry breakers;

    @Override
    public String selectProvider(ChannelType channel, String tenantId) {
        var ranked = policies.providersFor(channel, tenantId);   // ordered by preference
        return ranked.stream()
                .filter(p -> breakers.stateOf(channel, p) != BreakerState.OPEN)
                .findFirst()
                .orElse(ranked.getFirst());   // all open: let the breaker reject and record
    }
}
```

Falling back to the first provider when every breaker is OPEN is deliberate. Returning nothing would make the Notification undeliverable with no `delivery_attempts` row; letting the breaker reject it produces a recorded, retryable failure ([Circuit Breaker](../10-circuit-breaker-pattern/README.md)).

## Database

```sql
CREATE TABLE channel_providers (
    id            UUID PRIMARY KEY,
    channel_type  VARCHAR(16) NOT NULL,
    provider_id   TEXT NOT NULL,
    preference    INT NOT NULL,              -- lower is preferred
    enabled       BOOLEAN NOT NULL DEFAULT true,
    tenant_id     UUID,                       -- NULL = global default
    config        JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (channel_type, provider_id, tenant_id)
);

CREATE INDEX idx_channel_providers_lookup
    ON channel_providers(channel_type, tenant_id, preference)
    WHERE enabled = true;
```

Provider credentials do not belong in `config` — they belong in a secret store, referenced by name. The composite index matches the selector's exact access pattern: enabled providers for a Channel and tenant, in preference order.

## Where not to use Factory

- **When the DI container already resolves it.** A single `EmailSender` injected by constructor needs no factory. Introduce one when resolution depends on runtime data (Channel type, tenant, provider health) rather than on wiring.
- **For cheap immutable objects.** `new OutboundMessage(...)` needs no factory. Factories earn their keep when the created object is expensive, stateful, or one of several.
- **To hide construction complexity of one object.** That is a Builder's job, not a Factory's.
- **As a service locator.** A factory that resolves arbitrary beans by string name reintroduces global lookup and defeats compile-time wiring. Keep the key type narrow and typed (`SenderKey`, not `String`).

## Tradeoffs

| Concern | Registry factory (shared instances) | Per-call construction |
|---|---|---|
| Connection reuse | Pooled, warm | New TLS handshake per Delivery |
| Circuit Breaker state | Accumulates, can trip | Always empty, never trips |
| Rate limiter state | Enforceable per provider | Unenforceable |
| Thread safety burden | Senders must be thread-safe | Trivially safe, uselessly so |
| Testability | Inject fake senders into the registry | Must intercept construction |
| Hot-swap of provider | Config row change plus selector | Requires new code path |

The one genuine cost is that shared senders must be thread-safe. That is a small, well-understood constraint compared to losing breaker and pool state, and it is the correct trade in every case seen in practice.

## Interview Angle

- Volunteering that senders must be shared singletons — because Circuit Breaker and rate limiter state and connection pools live inside them — turns a routine Factory answer into a systems answer. The seed pseudocode's `new EmailSender()` is the wrong answer most candidates give.
- Never return `null` for an unknown Channel; throw a typed exception and treat it as a permanent failure. The follow-up "what happens to that Notification?" expects "recorded as a failed attempt and dead-lettered, not retried".
- Separating `ProviderSelector` from the factory shows awareness that provider choice is routing policy, not object lookup.
- Startup-time coverage validation between configured policies and registered senders is a strong operational detail.
- Multi-provider failover keyed by breaker state is the natural follow-up to "what if Twilio is down for an hour?".

## Key Takeaways

- The factory's job is resolution, not construction: return shared, long-lived senders so connection pools, rate limiters, and Circuit Breakers retain state.
- A registry keyed by `(ChannelType, providerId)` built from injected beans is the right default; a `switch` returning `new` is not.
- Keep provider-selection policy in a separate `ProviderSelector` so routing decisions are visible and testable independently.
- Unknown Channel means a typed exception and a permanent failure, never `null` and never a Retry.
- Validate at startup that every enabled Channel policy has a registered sender; boot-time failure is far cheaper than first-Delivery failure.
