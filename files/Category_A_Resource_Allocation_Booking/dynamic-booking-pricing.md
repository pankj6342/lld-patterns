# Dynamic Pricing - LLD Notes

## Movie Ticket Booking vs Flight Ticket Booking

Although both domains use **dynamic pricing**, the implementation differs significantly.

- **Movie Booking:** Price is computed using business rules.
- **Flight Booking:** Price is primarily selected from fare inventory managed by a revenue management system.

---

# Movie Ticket Booking

## Architecture

```text
BookingService
      |
      v
PricingEngine
      |
      +-- SeatTypeRule
      +-- WeekendRule
      +-- HolidayRule
      +-- DemandRule
      +-- DiscountRule
````

The `BookingService` delegates pricing to a `PricingEngine`.

Each pricing rule modifies the price independently.

---

## Pricing Rule Interface

```java
interface PricingRule {

    boolean isApplicable(PricingContext context);

    BigDecimal apply(BigDecimal currentPrice,
                     PricingContext context);
}
```

Each rule:

* Decides whether it should execute
* Modifies the current price
* Returns the updated price

---

## Example Rules

* Weekend pricing
* Holiday pricing
* Premium seat pricing
* Recliner pricing
* Occupancy surge pricing
* Membership discount
* Coupon discount

---

## Pricing Engine

```java
class PricingEngine {

    private List<PricingRule> rules;

    public BigDecimal calculatePrice(PricingContext context) {

        BigDecimal price = context.getSeat().getBasePrice();

        for (PricingRule rule : rules) {
            if (rule.isApplicable(context)) {
                price = rule.apply(price, context);
            }
        }

        return price;
    }
}
```

---

# Applying Only a Subset of Rules

## Option 1: Pass Required Rules

```java
calculatePrice(show,
               seat,
               List<PricingRule>);
```

**Pros**

* Very simple

**Cons**

* Caller knows business logic

---

## Option 2: `isApplicable()`

Each rule determines if it should execute.

```java
if(rule.isApplicable(context)){
    price = rule.apply(price, context);
}
```

---

## Option 3: Rule Categories

```java
enum RuleType {
    SURGE,
    WEEKEND,
    TAX,
    DISCOUNT
}
```

Only execute enabled rule categories.

---

## Option 4: Rule Selector (Recommended)

```text
BookingService
        |
        v
RuleSelector
        |
        v
PricingEngine
        |
        v
PricingRules
```

### Responsibilities

**RuleSelector**

* Selects applicable rules

**PricingEngine**

* Executes rules

**PricingRule**

* Encapsulates pricing logic

This follows the **Single Responsibility Principle** and **Open/Closed Principle**.

---

# Flight Ticket Booking

Movies **compute** prices.

Flights typically **select** prices.

This is the biggest conceptual difference.

---

# Airline Pricing

Most airlines use:

* Revenue Management
* Yield Management
* Fare Inventory

instead of simple pricing rules.

---

# Fare Buckets

Example

| Bucket |   Price | Seats |
| ------ | ------: | ----: |
| T      |  ₹4,000 |    20 |
| Q      |  ₹5,500 |    30 |
| M      |  ₹7,000 |    40 |
| Y      | ₹12,000 |    10 |

Initially

```text
Current Fare

T
```

After T sells out

```text
Current Fare

Q
```

The system does **not** calculate a new price.

It simply exposes the next available fare bucket.

---

# Flight Architecture

```text
BookingService
        |
        v
PricingService
        |
        v
FareInventory
        |
        +-- FareBucket T
        +-- FareBucket Q
        +-- FareBucket M
        +-- FareBucket Y
```

---

# Fare Bucket

```java
class FareBucket {

    private String code;

    private BigDecimal baseFare;

    private int availableSeats;

    public boolean hasSeats() {
        return availableSeats > 0;
    }

    public void reserveSeat() {
        availableSeats--;
    }
}
```

---

# Pricing Service

```java
class PricingService {

    public FareBucket getApplicableFare(Flight flight) {

        for (FareBucket bucket : flight.getFareBuckets()) {

            if (bucket.hasSeats()) {
                return bucket;
            }
        }

        throw new SoldOutException();
    }
}
```

Algorithm

```text
For every fare bucket

    if bucket has seats

        return bucket

throw SoldOutException
```

---

# Additional Charges

Once a fare bucket is selected

```text
Base Fare

+ Airport Tax

+ Fuel Surcharge

+ Convenience Fee

+ Seat Selection

+ Meal

+ Extra Baggage

+ Insurance

= Final Price
```

These are excellent candidates for a rule-based pricing engine.

---

# Price Rule Interface

```java
interface PriceRule {

    BigDecimal apply(BigDecimal amount,
                     BookingContext context);
}
```

Example rules

* Airport tax
* Fuel surcharge
* Convenience fee
* Seat selection
* Extra baggage
* Coupon
* Loyalty discount

---

# Price Calculator

```java
class PriceCalculator {

    private List<PriceRule> rules;

    public BigDecimal calculate(FareBucket bucket,
                                BookingContext context) {

        BigDecimal price = bucket.getBaseFare();

        for (PriceRule rule : rules) {
            price = rule.apply(price, context);
        }

        return price;
    }
}
```

---

# Booking Flow

```text
BookingService
        |
        v
PricingService
        |
        v
Select Cheapest Available Fare Bucket
        |
        v
PriceCalculator
        |
        +-- Taxes
        +-- Fees
        +-- Add-ons
        +-- Discounts
        |
        v
Reserve Seat
        |
        v
Return Booking
```

---

# Movie vs Flight Pricing

| Movie Ticket Booking   | Flight Ticket Booking           |
| ---------------------- | ------------------------------- |
| Compute price          | Select fare                     |
| Pricing rules          | Fare inventory                  |
| Weekend pricing        | Fare buckets                    |
| Demand surge           | Revenue management              |
| Base price + modifiers | Lowest available fare + add-ons |

---

# Design Patterns

## Movie Ticket Booking

* Strategy Pattern (`PricingRule`)
* Rule Selector
* Open/Closed Principle
* Single Responsibility Principle

---

## Flight Ticket Booking

* Strategy Pattern (fees/add-ons)
* Fare Inventory
* Revenue Management
* Price Calculator
* Booking Service
* Pricing Service

---

# Key Takeaways

## Movie Booking

```text
Price = Compute()
```

Example

```text
Base Price
+ Weekend
+ Premium Seat
+ Surge
+ Holiday
```

---

## Flight Booking

```text
Price = Lookup()

then

Apply Taxes & Add-ons
```

Example

```text
Fare Bucket Q

₹5,500

+ Airport Tax

+ Seat Selection

+ Meal

= Final Price
```

---

# Interview Talking Points

## Movie Booking

Mention:

* PricingEngine
* PricingRule
* RuleSelector
* PricingContext
* Strategy Pattern
* Open/Closed Principle

---

## Flight Booking

Mention:

* Fare Inventory
* Fare Buckets
* Revenue Management
* Pricing Service
* Price Calculator
* Taxes
* Add-ons
* Seat Reservation

---

# Interview One-Liners

### Movie Ticket Booking

> Dynamic pricing is implemented using a configurable `PricingEngine` that executes a set of independent pricing rules.

### Flight Ticket Booking

> Flight pricing is primarily inventory-driven. The booking system retrieves the lowest available fare bucket from the fare inventory, then applies taxes, fees, and optional services using a pricing engine.