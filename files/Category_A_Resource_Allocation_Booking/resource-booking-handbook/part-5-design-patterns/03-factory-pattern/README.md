# Factory Pattern

> Strategy and State both need something to decide *which* implementation to construct. Factory is that something.

**Depends on:** [Strategy Pattern](../01-strategy-pattern/README.md), [Part II — Resource](../../part-2-domain-model/06-resource/README.md)
**Used by:** Part VI case studies

## Core Idea

A Factory centralizes the decision of which concrete class to instantiate, based on some input (a type discriminator, configuration, resource category attributes), so that calling code depends only on an interface/abstract type and never needs to know about the concrete implementations directly. In booking systems, this is the natural companion to Strategy: something has to map "this resource category has `cancellationPolicyType = TIERED`" to an actual `TieredByTimeToWindowPolicy` instance, and that mapping logic belongs in one place, not scattered at every call site.

## Concept

### The problem without a factory

Without centralization, every place that needs a `CancellationFeePolicy` would need its own lookup/branching logic:

```java
// Repeated, scattered, error-prone if the mapping ever changes
CancellationFeePolicy policy = category.policyType().equals("FLAT")
    ? new FlatFeePolicy(category.flatFee())
    : new TieredByTimeToWindowPolicy();
```

Every caller re-implementing this mapping means a new policy type requires hunting down every call site — exactly the maintenance problem Strategy solved for the policies themselves, reappearing one level up at the point of construction.

### Factory as the single point of construction

```java
public interface CancellationFeePolicyFactory {
    CancellationFeePolicy forCategory(ResourceCategory category);
}

public class DefaultCancellationFeePolicyFactory implements CancellationFeePolicyFactory {
    public CancellationFeePolicy forCategory(ResourceCategory category) {
        return switch (category.cancellationPolicyType()) {
            case FLAT -> new FlatFeePolicy(category.flatFee());
            case TIERED -> new TieredByTimeToWindowPolicy();
            case NONE -> new NoFeePolicy();
        };
    }
}
```

Now exactly one place maps configuration to concrete strategy — adding a new policy type means adding one case here and one new class, with zero changes to any calling code, which already depends only on the `CancellationFeePolicy` interface.

### Factory for Resource/Allocation type variation

Applied to [Part I, Chapter 4's Resource models](../../part-1-foundations/04-resource-models/README.md): constructing the correct concrete `Resource` subtype (identity-specific vs. fungible category) from, say, a database row or an admin-created catalog entry is exactly a factory's job — the persistence/creation layer shouldn't scatter `if (kind.equals("IDENTITY_SPECIFIC"))` checks across multiple places any more than the cancellation-policy example above should.

```java
public class ResourceFactory {
    public Resource create(ResourceCreationRequest request) {
        return switch (request.kind()) {
            case IDENTITY_SPECIFIC -> new IdentitySpecificResource(
                ResourceId.generate(), request.label(), request.attributes());
            case FUNGIBLE_CATEGORY -> new FungibleResourceCategory(
                ResourceCategoryId.generate(), request.categoryName(), request.attributes());
        };
    }
}
```

### Abstract Factory, briefly

When an entire *family* of related strategies needs to vary together consistently (e.g., a specific tenant/region uses one full set of pricing + cancellation + allocation policies, and another tenant uses a coherent, different set), an Abstract Factory — a factory of factories, or a factory returning a bundle of related strategies — prevents mismatched combinations (using tenant A's pricing strategy with tenant B's cancellation policy by mistake). This is a real but less common need in booking systems; most benefit from simple factories per concern (as above) rather than full Abstract Factory machinery, and reaching for Abstract Factory without a genuine "families must vary together" requirement is unnecessary ceremony.

## Where NOT to use Factory

If there's only one concrete implementation, a factory is pure indirection with no payoff — just construct the object directly (`new FlatFeePolicy(fee)`), or use dependency injection to provide the single implementation. Factories earn their place specifically when the concrete type must be chosen based on runtime data, not compile-time wiring.

## Tradeoffs

| | Direct instantiation / DI-wired singleton | Factory |
|---|---|---|
| When appropriate | One implementation, known at compile/config time | Multiple implementations, selected by runtime data |
| Indirection cost | None | One extra layer, worth it only when selection logic is non-trivial |

## Interview Angle

- "How would you support different cancellation policies per resource category?" — naming Strategy for the policies themselves and Factory for selecting/constructing the right one, together, is a complete and precise answer.
- A subtle but valuable point: Factory centralizes the *mapping* from configuration to implementation, which is what actually prevents the scattered-branching problem — stating this reasoning, not just naming the pattern, is what separates genuine understanding from pattern-name recall.

## Key Takeaways

- Factory centralizes the decision of which concrete Strategy/State/Resource implementation to construct, based on runtime configuration or data — preventing that mapping logic from being duplicated at every call site.
- It pairs naturally with Strategy: Strategy defines the interchangeable behaviors, Factory decides which one to instantiate for a given context.
- Abstract Factory (families of related strategies varying together) is a real but less common need — don't reach for it without a genuine "must vary together" requirement.
- Don't introduce a Factory for a single, statically-known implementation — that's what dependency injection is for.
- Next: [Observer and Domain Events](../04-observer-and-domain-events/README.md) covers the pattern underlying Part II's state-machine coupling table and Part III's event-driven architecture.
