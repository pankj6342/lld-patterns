# Generic Booking Engine

> Part VI closing chapter: a single, configurable reference implementation proving the book's central claim — every case study is a configuration, not a rewrite.

**Depends on:** every prior chapter in this book
**Used by:** [Part VII — Interview Guide](../../part-7-interview-guide/01-decision-tree/README.md)

## Core Idea

If the thirteen prior case studies are genuinely just different configurations of one architecture — as claimed since [Part I, Chapter 1](../../part-1-foundations/01-understanding-reservation-systems/README.md) — then it should be possible to build one engine, parameterized along the classification axes from [Part I, Chapter 3](../../part-1-foundations/03-classification-framework/README.md), that produces each case study's behavior purely through configuration, not through subclassing or rewriting core logic. This chapter builds that engine and shows several case studies expressed as configuration objects against it.

## The configuration surface

Every axis from Part I, Chapter 3's classification framework becomes a configuration parameter:

```java
public record BookingEngineConfig(
    Granularity granularity,                    // FUNGIBLE, IDENTITY_SPECIFIC
    TimeModel timeModel,                          // INSTANT, DURATION, RECURRING
    AllocationTiming allocationTiming,            // IMMEDIATE, DEFERRED
    boolean holdRequired,
    Duration holdTtl,
    CancellationPolicy cancellationPolicy,        // Strategy, Part V Ch. 1
    PricingStrategy pricingStrategy,              // Strategy, Part V Ch. 1
    SchedulingPolicy schedulingPolicy,            // Strategy, Part III Ch. 5 / Part V Ch. 1
    boolean paymentRequired,
    boolean ticketRequired
) {}
```

## The engine, built on the Template Method skeleton

```java
public class ConfigurableBookingEngine extends BookingFlowTemplate {
    private final BookingEngineConfig config;
    private final AvailabilityReader availabilityReader;   // Decorator-wrapped cache+authoritative, Part V Ch. 9
    private final AllocationStrategyFactory allocationFactory;   // Part V Ch. 3

    protected AvailabilityView checkAvailability(BookingRequest request) {
        return availabilityReader.read(request.categoryId(), request.window());
        // one implementation, correct whether backed by a counter, calendar bucket,
        // or unit-ledger table — selected by config.granularity()/timeModel() at wiring time
    }

    protected Reservation createHold(BookingRequest request) {
        return config.holdRequired()
            ? Reservation.createHold(request.customerId(), request.window(), config.holdTtl())
            : Reservation.createDirect(request.customerId(), request.window());
    }

    protected Allocation performAllocation(Reservation hold, PaymentResult payment) {
        if (config.allocationTiming() == AllocationTiming.DEFERRED) {
            pendingAllocationQueue.enqueue(hold);
            return null;
        }
        AllocationStrategy strategy = allocationFactory.forConfig(config);
        return strategy.allocate(hold.items().get(0));
    }

    protected PaymentResult collectPayment(Reservation hold) {
        return config.paymentRequired() ? super.collectPayment(hold) : PaymentResult.notRequired();
    }

    protected void issueConfirmation(Reservation hold, Allocation allocation) {
        if (config.ticketRequired()) ticketService.issue(hold.id(), allocation != null ? allocation.id() : null);
        else confirmationService.sendConfirmation(hold.id());
    }
}
```

Every `if (config....)` branch here corresponds directly to one Part I classification axis or one Part I decision-framework question — this is the entire point: the engine's control flow *is* the decision framework, executable.

## Expressing case studies as configuration

```java
BookingEngineConfig movieTicket = new BookingEngineConfig(
    Granularity.IDENTITY_SPECIFIC, TimeModel.INSTANT, AllocationTiming.IMMEDIATE,
    /* holdRequired */ true, Duration.ofMinutes(8),
    CancellationPolicy.NONE, PricingStrategy.PER_SEAT_TIER, SchedulingPolicy.NONE,
    /* paymentRequired */ true, /* ticketRequired */ true
);

BookingEngineConfig hotelRoom = new BookingEngineConfig(
    Granularity.FUNGIBLE, TimeModel.DURATION, AllocationTiming.DEFERRED,
    /* holdRequired */ true, Duration.ofMinutes(15),
    CancellationPolicy.TIERED_BY_DAYS_BEFORE, PricingStrategy.PER_NIGHT_DYNAMIC, SchedulingPolicy.FIRST_FIT,
    /* paymentRequired */ true, /* ticketRequired */ false
);

BookingEngineConfig libraryBook = new BookingEngineConfig(
    Granularity.IDENTITY_SPECIFIC, TimeModel.DURATION, AllocationTiming.IMMEDIATE,
    /* holdRequired */ false, Duration.ZERO,
    CancellationPolicy.FREE, PricingStrategy.NONE, SchedulingPolicy.NONE,
    /* paymentRequired */ false, /* ticketRequired */ false
);
```

Three completely different domains, zero new classes — only configuration values differ. This is the concrete, executable proof of the claim made in the book's very first chapter.

## What configuration alone cannot express

Honesty about the limits matters as much as the demonstration itself. Configuration cleanly captures the axes from Part I, but genuinely novel domain logic — Hospital's multi-resource atomic booking (Chapter 6), Warehouse Dock's batch global optimization (Chapter 12), Restaurant's party-size-to-table-size fit scoring (Chapter 5) — requires real code, specifically a new `SchedulingPolicy` or `AllocationStrategy` implementation, not just a new configuration value. The engine's honest claim is narrower than "every booking system is pure configuration": it's "every booking system shares one skeleton and one set of extension points; most domain variation is configuration, and genuine domain-specific logic is isolated to small, well-defined Strategy implementations, never scattered through the skeleton itself."

This distinction is worth stating explicitly because overclaiming it (pretending literally everything is configuration) would be a design bait to avoid: the value of this architecture is that novel logic is *contained* to a small number of pluggable seams, not that novel logic is eliminated entirely.

## Database — a generic schema underneath the engine

```sql
-- One schema, parameterized by the same config, serving every case study's Inventory model
CREATE TABLE resource_categories (id UUID PRIMARY KEY, granularity VARCHAR(24), time_model VARCHAR(16));
CREATE TABLE inventory_counters (category_id UUID PRIMARY KEY REFERENCES resource_categories(id),
    total INT NOT NULL, committed INT NOT NULL DEFAULT 0, CHECK (committed <= total));
CREATE TABLE inventory_calendar (category_id UUID NOT NULL, bucket_date DATE NOT NULL,
    total INT NOT NULL, committed INT NOT NULL DEFAULT 0, PRIMARY KEY (category_id, bucket_date));
CREATE TABLE allocations (id UUID PRIMARY KEY, category_id UUID NOT NULL, unit_id UUID,
    window_start TIMESTAMPTZ, window_end TIMESTAMPTZ, status VARCHAR(16) NOT NULL,
    CONSTRAINT no_overlap EXCLUDE USING gist (unit_id WITH =, tstzrange(window_start, window_end) WITH &&)
        WHERE (status = 'CONFIRMED' AND unit_id IS NOT NULL));
```

Which table a given `resource_category` actually uses (`inventory_counters` vs. `inventory_calendar` vs. relying purely on `allocations`) is determined by its `granularity`/`time_model` columns — the same decision the classification framework makes at the modeling level, now made at the schema level.

## Key Takeaways

- A single configurable engine, built on Part V's Template Method skeleton and parameterized by Part I's classification axes, reproduces the majority of behavior seen across thirteen prior case studies through configuration alone.
- Configuration cleanly captures the "which mechanism" decisions (granularity, time model, allocation timing, hold requirement); genuinely novel domain logic (multi-resource atomicity, batch optimization, custom scoring) still requires real Strategy implementations, not just config values — and this is a feature of the design, not a limitation to apologize for.
- The generic schema mirrors the generic engine: which underlying inventory table a resource category uses is itself a configuration-driven decision, not a schema fork per domain.
- Part VI is complete. Next: [Part VII, Chapter 1 — Decision Tree](../../part-7-interview-guide/01-decision-tree/README.md) compresses everything into an interview-ready procedure.
