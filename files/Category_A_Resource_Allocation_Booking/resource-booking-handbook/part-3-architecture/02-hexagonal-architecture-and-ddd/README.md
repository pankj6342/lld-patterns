# Hexagonal Architecture and DDD

> Making the "domain must not depend on infrastructure" rule structural instead of a convention that erodes over time.

**Depends on:** [Layered Architecture](../01-layered-architecture/README.md), [Part I — Domain Boundaries](../../part-1-foundations/08-domain-boundaries/README.md)
**Used by:** [Monolith vs Microservices](../03-monolith-vs-microservices/README.md)

## Core Idea

Hexagonal architecture (ports and adapters) puts the domain model at the center, with **ports** (interfaces the domain defines) and **adapters** (implementations that plug into those ports from the outside — REST controllers, database repositories, message consumers, payment gateway clients). The domain never imports an adapter; adapters always depend inward on ports. This isn't a new idea relative to layered architecture's dependency rule — it's that same rule made unavoidable by the package/module structure itself.

## Concept

### Ports vs adapters

```mermaid
flowchart TB
    subgraph Adapters_In[Inbound Adapters]
        REST[REST Controller]
        Batch[Batch Job Trigger]
        MQ[Kafka Consumer]
    end
    subgraph Core[Domain Core]
        Ports_In[Inbound Ports: use case interfaces]
        Domain[Entities: Reservation, Allocation...]
        Ports_Out[Outbound Ports: Repository, PaymentGateway interfaces]
    end
    subgraph Adapters_Out[Outbound Adapters]
        DB[(PostgreSQL)]
        Stripe[Payment Gateway Client]
        Redis[(Redis Cache)]
    end

    REST --> Ports_In
    Batch --> Ports_In
    MQ --> Ports_In
    Ports_In --> Domain
    Domain --> Ports_Out
    Ports_Out --> DB
    Ports_Out --> Stripe
    Ports_Out --> Redis
```

An **inbound port** is a use-case interface (`CreateReservation`, `CancelReservation`) that inbound adapters call into. An **outbound port** is an interface the domain needs fulfilled by the outside world (`ReservationRepository`, `PaymentGatewayClient`, `AvailabilityCache`) — the domain defines the interface; infrastructure provides the implementation and is injected in.

### Why this matters more for booking systems than typical CRUD apps

Booking systems integrate with an unusually large number of external systems: payment gateways, notification providers (Chapter 8), search indexes (Chapter 7), and often external inventory sources (channel managers, GDSs in travel). Each of these is a natural outbound port. Without hexagonal discipline, it's extremely tempting to call a payment SDK directly from inside a Reservation's confirmation logic — which then makes that domain logic untestable without a live (or heavily mocked) payment gateway, and impossible to swap providers without touching domain code.

### DDD building blocks, mapped to Part II

Hexagonal architecture is usually paired with DDD, and Part II already used its vocabulary without naming it explicitly:

| DDD concept | Part II realization |
|---|---|
| Entity | `Reservation`, `Allocation`, `Payment` |
| Value Object | `Money`, `TimeWindow`, `ReservationItem` (immutable record) |
| Aggregate Root | `Reservation` (owns `ReservationItem`s) |
| Domain Event | `PaymentSucceeded`, `HoldExpired` (Part II Ch. 12) |
| Repository (port) | `ReservationRepository` interface |
| Bounded Context | Reservation, Allocation, Pricing, Payment (Part I Ch. 8) |

Naming these explicitly matters because DDD's vocabulary is what most engineers and interviewers use when discussing this architecture — Part I and II taught the concepts; this chapter attaches the standard names.

## Model / Design

```java
// outbound port — defined by the domain, fulfilled by infrastructure
public interface PaymentGatewayPort {
    PaymentResult charge(Money amount, String idempotencyKey);
}

// inbound port — the use case contract
public interface ConfirmReservationUseCase {
    void confirm(ReservationId id);
}

// domain core implementation — knows nothing about Stripe, PostgreSQL, or HTTP
public class ConfirmReservationService implements ConfirmReservationUseCase {
    private final ReservationRepository reservations;
    private final PaymentGatewayPort paymentGateway;

    public void confirm(ReservationId id) {
        Reservation r = reservations.findById(id).orElseThrow();
        PaymentResult result = paymentGateway.charge(r.totalPrice(), r.id().toString());
        if (result.succeeded()) {
            r.confirm();
            reservations.save(r);
        }
    }
}

// outbound adapter — the only place that knows about Stripe
public class StripePaymentAdapter implements PaymentGatewayPort {
    private final StripeClient stripeClient;
    public PaymentResult charge(Money amount, String idempotencyKey) {
        // translates domain types to Stripe's SDK types and back
        return null;
    }
}
```

`ConfirmReservationService` can be fully unit-tested with a fake `PaymentGatewayPort`, with zero network calls and zero Stripe SDK involvement — this is the concrete payoff of the architecture, not an abstract benefit.

## Tradeoffs

| Aspect | Cost | Benefit |
|---|---|---|
| Extra interfaces/boilerplate | More files, more indirection for simple cases | Domain logic testable in complete isolation from infrastructure |
| Swapping providers (e.g., Stripe → Adyen) | N/A upfront cost | Only the adapter changes; domain and use cases untouched |

For a genuinely small, single-integration system, full hexagonal ceremony may be overkill — but booking systems' typical breadth of external integrations (payment, notifications, search, sometimes external inventory) makes the investment pay off quickly, usually within the first one or two provider swaps or the first serious attempt at unit testing confirmation logic.

## Interview Angle

- "How would you test the reservation confirmation flow without hitting a real payment gateway?" is a direct hexagonal-architecture probe — the answer is a fake/mock implementation of the outbound port, made possible because the domain depends on an interface, not a concrete SDK client.
- Using DDD vocabulary precisely (aggregate root, bounded context, domain event) when discussing the design, rather than generic terms, signals fluency expected at senior/staff level.

## Key Takeaways

- Hexagonal architecture makes the domain-must-not-depend-on-infrastructure rule structural: ports are domain-owned interfaces, adapters are infrastructure-owned implementations plugged in from outside.
- Outbound ports (repository, payment gateway, notification sender) are what make domain logic unit-testable without live external dependencies — a significant practical benefit given how many integrations booking systems typically have.
- DDD vocabulary (entity, value object, aggregate root, bounded context, domain event) formally names concepts already built in Part I and II.
- Next: [Monolith vs Microservices](../03-monolith-vs-microservices/README.md) addresses the deployment-topology decision that bounded contexts set up but don't resolve on their own.
