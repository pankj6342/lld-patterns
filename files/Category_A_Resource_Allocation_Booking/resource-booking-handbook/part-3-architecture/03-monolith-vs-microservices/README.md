# Monolith vs Microservices

> Bounded contexts (Part I, Chapter 8) tell you where the seams are. This chapter answers whether to actually cut along them.

**Depends on:** [Hexagonal Architecture and DDD](../02-hexagonal-architecture-and-ddd/README.md), [Part I — Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md)
**Used by:** [Event-Driven Architecture and CQRS](../04-event-driven-architecture-and-cqrs/README.md), Part IV entirely

## Core Idea

Bounded contexts are a modeling decision; monolith vs. microservices is a deployment decision. They're independent axes — a monolith can (and should) have clean internal module boundaries mirroring bounded contexts, and microservices with wrong boundaries are strictly worse than a well-modularized monolith. The decision to split should be driven by independent scaling, independent deployment cadence, or organizational (team) boundaries — not by a belief that microservices are inherently more correct.

## Concept

### Start modular monolith, split by evidence

The recommended default for a new booking system: build a single deployable service with hexagonal module boundaries matching the bounded contexts from Part I (Reservation, Allocation, Availability/Inventory, Pricing, Payment, Notifications). Split a module into its own service only when there's concrete evidence: a load profile that scales independently (Availability reads are 100x the write volume of everything else — a strong first candidate to peel off), a release-cadence mismatch (Pricing/Promotions changes weekly, core Reservation logic changes rarely), or a team-ownership boundary that a monolith's shared deploy pipeline is actively blocking.

```mermaid
flowchart LR
    subgraph Monolith[Modular Monolith - starting point]
        M1[Reservation module]
        M2[Allocation module]
        M3[Availability module]
        M4[Pricing module]
        M5[Payment module]
    end
    Monolith -->|evidence: read load 100x| S1[Availability Service]
    Monolith -->|evidence: independent release cadence| S2[Pricing Service]
```

### Which contexts split first, in practice

Availability is almost always the first candidate for extraction because of the read-heavy asymmetry established in [Part I, Chapter 6](../../part-1-foundations/06-availability/README.md) — it benefits from independent caching infrastructure, independent horizontal scaling, and can be deployed far more aggressively (frequent releases, canarying) than the write-heavy, correctness-critical Reservation/Allocation core. Payment is often extracted next, but for a different reason: compliance/security isolation (PCI scope reduction) rather than load.

### The real cost of splitting

Every context boundary that becomes a service boundary converts what was a function call (with ACID guarantees if inside one transaction) into a network call with none of those guarantees. This is not a minor implementation detail — it's the reason Part IV exists. Sagas, outbox patterns, and eventual consistency (Part IV, Chapters 5-7) are the direct engineering cost of drawing a service boundary between, say, Reservation and Payment. A system that has correctly identified bounded contexts but keeps them in one deployable, one database, one transaction avoids all of that complexity — at the cost of shared fate (one bug can take down everything) and coupled deploys.

### Data ownership rule, restated for services

If Reservation and Allocation become separate services, the rule from [Part II, Chapter 1](../../part-2-domain-model/01-entities-aggregates-relationships/README.md) — exactly one context owns writes to its own data — becomes a hard requirement, not a discipline. The Allocation service must own the `allocations` table exclusively; the Reservation service must never run a direct SQL query against it, only call the Allocation service's API or consume its events. This is precisely where "shared database microservices" (a common anti-pattern) violates the whole point of splitting.

## Model / Design

Even inside a monolith, structuring modules so that a future split is a configuration change, not a rewrite:

```java
// Module boundary enforced by package + build tool (e.g., Java modules, ArchUnit rules)
// com.handbook.booking.availability — only this package may touch inventory tables
// com.handbook.booking.reservation — calls availability only through AvailabilityPort

public interface AvailabilityPort {
    AvailabilityView check(ResourceCategoryId categoryId, TimeWindow window);
}

// In-process implementation today:
public class InProcessAvailabilityAdapter implements AvailabilityPort { /* direct call */ }

// If/when extracted to a service, only this adapter changes:
public class HttpAvailabilityAdapter implements AvailabilityPort { /* REST/gRPC call */ }
```

The `AvailabilityPort` interface from Chapter 2 is exactly the seam that makes this swap possible without touching Reservation's business logic — this is the concrete architectural payoff of hexagonal design applied at the module level, not just the class level.

## Tradeoffs

| | Modular monolith | Microservices |
|---|---|---|
| Transactional consistency | Easy — one database, real ACID transactions across contexts if truly needed | Hard — requires sagas/outbox for cross-context consistency |
| Independent scaling | No — whole app scales together | Yes — scale Availability independently of Payment |
| Independent deployment | No — one deploy pipeline | Yes — deploy Pricing changes without touching Reservation |
| Operational complexity | Lower — one thing to run, monitor, debug | Higher — distributed tracing, service mesh, more failure modes |
| Team scaling | Struggles past a certain team size (merge conflicts, deploy contention) | Scales better across many independent teams |

## Interview Angle

- "Would you build this as microservices?" should be answered with the evidence-based framing above, not a default yes or no. State what would need to be true (load asymmetry, release cadence mismatch, compliance isolation, team boundary) before splitting.
- A strong, concrete answer to "which service would you extract first" is Availability, with the read-heavy justification from Part I, Chapter 6 — this is a specific, well-reasoned answer that outperforms a generic "probably the search service."
- Watch for the shared-database anti-pattern in your own designs: if two "services" both write to the same table, they're not actually separate services.

## Key Takeaways

- Bounded contexts (modeling) and monolith-vs-microservices (deployment) are independent decisions; draw contexts first regardless of deployment choice.
- Default to a modular monolith with hexagonal seams; split into services only with concrete evidence (load asymmetry, release cadence, compliance, team boundaries).
- Availability is typically the first extraction candidate due to its read-heavy load profile; Payment often follows for compliance isolation reasons.
- Splitting converts in-process function calls into network calls, which is the direct cause of needing sagas/outbox/eventual consistency — a real cost, not a free architectural upgrade.
- Next: [Event-Driven Architecture and CQRS](../04-event-driven-architecture-and-cqrs/README.md) covers the primary mechanism contexts use to stay loosely coupled, whether split into services or not.
