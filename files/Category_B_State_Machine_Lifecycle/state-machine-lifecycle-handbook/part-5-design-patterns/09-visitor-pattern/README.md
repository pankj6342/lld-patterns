# Visitor Pattern

> How is a new State-dependent operation added without editing every State class?

**Depends on:** [State Pattern](../01-state-pattern/README.md), [State](../../part-2-domain-model/03-state/README.md), [Factory Pattern](../07-factory-pattern/README.md), [Terminal State](../../part-2-domain-model/08-terminal-state/README.md)
**Used by:** [Specification Pattern](../10-specification-pattern/README.md)

## Core Idea

Once behavior lives in State classes, every new question that varies by State wants to become a new method on the State interface: how to render this State in the app, what its SLA timer is, which columns a report needs, what a support agent may do. Ten such questions produce a State interface with fourteen methods, most of which have nothing to do with Transitions. Visitor moves each operation into its own class that has one method per State, so adding an operation adds a class instead of widening the interface every State must implement.

## Concept

### The interface-bloat problem

Start with a clean sealed State set. Then the requests arrive.

```java
public sealed interface TripState {
    // Legitimate: these are about Transitions and lifecycle
    Status status();
    boolean isTerminal();

    // Everything below is a different concern that leaked in
    String riderFacingLabel(Locale locale);
    String driverFacingLabel(Locale locale);
    String iconName();
    Duration slaTimeout();
    boolean countsTowardDriverUtilization();
    boolean visibleInSupportConsole();
    List<String> supportActions();
    ReportBucket reportBucket();
    boolean billable();
    int mapPinColor();
}
```

Two things went wrong. The State interface now has fourteen methods, twelve of which are presentation, reporting, or operational concerns — a `TripState` implementation cannot be written without knowing about localization, map pin colors, and report buckets. And each of those concerns is now scattered across seven State classes, so "what are all the rider-facing labels?" requires reading seven files.

This is the dual of the problem [State Pattern](../01-state-pattern/README.md) solved. That chapter transposed the *States × Triggers* matrix so that adding a State was cheap. But there is a second matrix, *States × Operations*, and the State pattern's layout makes adding an **operation** expensive: every State class must be edited. Visitor transposes that second matrix.

| Layout | Adding a State costs | Adding an operation costs |
|---|---|---|
| Status ladder (`switch` per Trigger) | Editing every method | One new method |
| State classes (one class per State) | One new class | Editing every State class |
| State classes + Visitor | One class, plus one method in every Visitor | One new Visitor class |

The third row is honest about the cost: Visitor does not make everything free, it chooses which axis is cheap. Use it when the State set is stable and operations keep arriving, which is the normal situation for a mature lifecycle system — trip Statuses change once a year, reports and UI surfaces change monthly.

### Double dispatch, and why Java 21 changes the calculus

Classic Visitor uses double dispatch: the caller invokes `state.accept(visitor)`, each State's `accept` calls `visitor.visitInProgress(this)`, and the runtime picks the method by the State's concrete type on the first dispatch and by the Visitor's type on the second.

```mermaid
sequenceDiagram
    participant Client
    participant S as InProgress (State)
    participant V as RiderLabelVisitor

    Client->>S: accept(visitor)
    Note over S: first dispatch — resolved by<br/>the State's concrete type
    S->>V: visitInProgress(this)
    Note over V: second dispatch — resolved by<br/>the Visitor's concrete type
    V-->>S: "On the way to destination"
    S-->>Client: "On the way to destination"
```

The reason for this machinery in older Java was the absence of pattern matching: without `accept`, a Visitor had to do `instanceof` chains, which the compiler could not check for completeness. Java 21 removes that constraint. An exhaustive `switch` over a sealed interface gives the same completeness guarantee with none of the `accept` boilerplate.

```java
// Pattern-matching Visitor: no accept(), still exhaustive, still one class per operation.
String riderLabel(TripState state, Locale locale) {
    return switch (state) {
        case TripState.Scheduled s      -> msg("trip.scheduled", locale, s.scheduledFor());
        case TripState.Requested r      -> msg("trip.finding_driver", locale);
        case TripState.DriverAssigned d -> msg("trip.driver_on_way", locale, d.etaMinutes());
        case TripState.InProgress p     -> msg("trip.in_progress", locale);
        case TripState.Completed c      -> msg("trip.completed", locale, c.fareTotal());
        case TripState.Cancelled x      -> msg("trip.cancelled", locale);
        case TripState.Expired e        -> msg("trip.no_driver_found", locale);
    };
}
```

So the position taken here: **in Java 21, prefer the pattern-matching form for most Visitors.** The classic `accept`/`visit` form remains justified in three cases — when the State hierarchy is not sealed (States contributed by plugins), when the Visitor must be selected at runtime from a registry and dispatched polymorphically, and when the operation returns a generically-typed result that a `switch` expression cannot express cleanly. Both forms are shown below because both appear in real codebases and the `accept` form is what an interviewer usually means by "Visitor."

### The interface stays clean either way

The gain is not primarily boilerplate reduction; it is that `TripState` shrinks back to what it is *for*.

```java
public sealed interface TripState {
    Status status();
    boolean isTerminal();          // a Terminal State question: genuinely lifecycle
    <R> R accept(TripStateVisitor<R> visitor);   // the only concession to Visitor
}
```

Three methods. Localization, reporting, SLA, and support-console concerns live in `RiderLabelVisitor`, `ReportBucketVisitor`, `SlaVisitor`, and `SupportActionsVisitor` — each one file, each answering its whole question in one place, each independently testable and independently ownable by the team that cares about it.

### Which operations belong in a Visitor

The test is whether the operation is *about the lifecycle* or merely *keyed by it*.

**Belongs on the State interface:** anything the state machine itself consults — the Status, whether it is a [Terminal State](../../part-2-domain-model/08-terminal-state/README.md), which Triggers are legal. The Transition pipeline calls these.

**Belongs in a Visitor:** anything a *consumer* of the State asks — how to display it, how to bucket it in a report, what timer applies, what a support agent may do, whether it counts toward a billing metric. The state machine never calls these.

The dividing line in one sentence: if removing the operation would break a Transition, it belongs on the interface; if it would only break a screen or a dashboard, it belongs in a Visitor.

### The lifecycle the Visitors interpret

```mermaid
stateDiagram-v2
    [*] --> Scheduled
    [*] --> Requested
    Scheduled --> Requested : dispatchWindowOpened [scheduledFor - now < 10min]
    Requested --> DriverAssigned : assignDriver [driverAvailable]
    Requested --> Expired : expireTrip [noDriverFound within 5min]
    DriverAssigned --> InProgress : startTrip [driverAtPickup]
    DriverAssigned --> Requested : driverCancels [reassignmentAttempts < 3]
    DriverAssigned --> Cancelled : cancelTrip [statusCancellable and feeAccepted]
    Requested --> Cancelled : cancelTrip
    InProgress --> Completed : completeTrip [atDropoff]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Seven States. `RiderLabelVisitor` has seven methods, `ReportBucketVisitor` has seven, `SlaVisitor` has seven. Each visitor's seven methods sit next to each other, which is why a reviewer can verify that every State has a rider-facing label — a property that is unverifiable when those labels are spread across seven State classes.

## Model / Design

```mermaid
classDiagram
    class TripState {
        <<sealed interface>>
        +Status status()
        +boolean isTerminal()
        +accept(TripStateVisitor~R~) R
    }
    class TripStateVisitor~R~ {
        <<interface>>
        +visitScheduled(Scheduled) R
        +visitRequested(Requested) R
        +visitDriverAssigned(DriverAssigned) R
        +visitInProgress(InProgress) R
        +visitCompleted(Completed) R
        +visitCancelled(Cancelled) R
        +visitExpired(Expired) R
    }
    class RiderLabelVisitor {
        -Locale locale
        -MessageSource messages
    }
    class ReportBucketVisitor
    class SlaVisitor
    class SupportActionsVisitor
    TripState ..> TripStateVisitor : accept (double dispatch)
    TripStateVisitor <|.. RiderLabelVisitor
    TripStateVisitor <|.. ReportBucketVisitor
    TripStateVisitor <|.. SlaVisitor
    TripStateVisitor <|.. SupportActionsVisitor
```

The visitor interface is generic in its return type `R`, which is what makes one interface serve a `String`-returning label visitor, a `Duration`-returning SLA visitor, and a `List<String>`-returning support-actions visitor. A non-generic visitor interface forces one visitor interface per return type, which multiplies the very boilerplate the pattern is meant to contain.

## Code

The State set with `accept`, and the visitor interface:

```java
package com.handbook.statemachine.trip;

public sealed interface TripState {

    Status status();
    default boolean isTerminal() {
        return switch (this) {
            case Completed c, Cancelled x, Expired e -> true;
            default -> false;
        };
    }

    <R> R accept(TripStateVisitor<R> visitor);

    record Scheduled(Instant scheduledFor, Location pickup, Location dropoff) implements TripState {
        @Override public Status status() { return Status.SCHEDULED; }
        @Override public <R> R accept(TripStateVisitor<R> v) { return v.visitScheduled(this); }
    }
    record Requested(Location pickup, Location dropoff, Instant requestedAt) implements TripState {
        @Override public Status status() { return Status.REQUESTED; }
        @Override public <R> R accept(TripStateVisitor<R> v) { return v.visitRequested(this); }
    }
    record DriverAssigned(DriverId driverId, int etaMinutes, Instant assignedAt) implements TripState {
        @Override public Status status() { return Status.DRIVER_ASSIGNED; }
        @Override public <R> R accept(TripStateVisitor<R> v) { return v.visitDriverAssigned(this); }
    }
    record InProgress(DriverId driverId, Instant startedAt) implements TripState {
        @Override public Status status() { return Status.IN_PROGRESS; }
        @Override public <R> R accept(TripStateVisitor<R> v) { return v.visitInProgress(this); }
    }
    record Completed(Money fareTotal, String pricingStrategyKey, Instant endedAt) implements TripState {
        @Override public Status status() { return Status.COMPLETED; }
        @Override public <R> R accept(TripStateVisitor<R> v) { return v.visitCompleted(this); }
    }
    record Cancelled(String reason, String cancelledBy, Instant endedAt) implements TripState {
        @Override public Status status() { return Status.CANCELLED; }
        @Override public <R> R accept(TripStateVisitor<R> v) { return v.visitCancelled(this); }
    }
    record Expired(Instant requestedAt, Instant expiredAt) implements TripState {
        @Override public Status status() { return Status.EXPIRED; }
        @Override public <R> R accept(TripStateVisitor<R> v) { return v.visitExpired(this); }
    }
}

public interface TripStateVisitor<R> {
    R visitScheduled(TripState.Scheduled s);
    R visitRequested(TripState.Requested s);
    R visitDriverAssigned(TripState.DriverAssigned s);
    R visitInProgress(TripState.InProgress s);
    R visitCompleted(TripState.Completed s);
    R visitCancelled(TripState.Cancelled s);
    R visitExpired(TripState.Expired s);
}
```

Three visitors, three unrelated concerns, three files — none of which required touching a State class.

```java
/** Presentation. Note it uses each State's own data: the ETA, the fare, the reason. */
public final class RiderLabelVisitor implements TripStateVisitor<String> {

    private final MessageSource messages;
    private final Locale locale;

    public RiderLabelVisitor(MessageSource messages, Locale locale) {
        this.messages = messages;
        this.locale = locale;
    }

    @Override public String visitScheduled(TripState.Scheduled s) {
        return msg("trip.scheduled", s.scheduledFor());
    }
    @Override public String visitRequested(TripState.Requested s) {
        return msg("trip.finding_driver");
    }
    @Override public String visitDriverAssigned(TripState.DriverAssigned s) {
        return msg("trip.driver_arriving", s.etaMinutes());
    }
    @Override public String visitInProgress(TripState.InProgress s) {
        return msg("trip.on_the_way");
    }
    @Override public String visitCompleted(TripState.Completed s) {
        return msg("trip.completed_with_fare", s.fareTotal().format(locale));
    }
    @Override public String visitCancelled(TripState.Cancelled s) {
        return msg("trip.cancelled_by", s.cancelledBy());
    }
    @Override public String visitExpired(TripState.Expired s) {
        return msg("trip.no_drivers_available");
    }

    private String msg(String key, Object... args) {
        return messages.getMessage(key, args, locale);
    }
}
```

```java
/** Reporting. One place that defines how every State rolls up — auditable in one read. */
public final class ReportBucketVisitor implements TripStateVisitor<ReportBucket> {
    @Override public ReportBucket visitScheduled(TripState.Scheduled s)      { return ReportBucket.PIPELINE; }
    @Override public ReportBucket visitRequested(TripState.Requested s)      { return ReportBucket.PIPELINE; }
    @Override public ReportBucket visitDriverAssigned(TripState.DriverAssigned s) { return ReportBucket.ACTIVE; }
    @Override public ReportBucket visitInProgress(TripState.InProgress s)    { return ReportBucket.ACTIVE; }
    @Override public ReportBucket visitCompleted(TripState.Completed s)      { return ReportBucket.REVENUE; }
    @Override public ReportBucket visitCancelled(TripState.Cancelled s)      { return ReportBucket.LOST; }
    @Override public ReportBucket visitExpired(TripState.Expired s)          { return ReportBucket.LOST_SUPPLY; }
}
```

```java
/** Operations. Returns Optional because not every State has an SLA. */
public final class SlaVisitor implements TripStateVisitor<Optional<Duration>> {
    @Override public Optional<Duration> visitScheduled(TripState.Scheduled s)      { return Optional.empty(); }
    @Override public Optional<Duration> visitRequested(TripState.Requested s)      { return Optional.of(Duration.ofMinutes(5)); }
    @Override public Optional<Duration> visitDriverAssigned(TripState.DriverAssigned s) { return Optional.of(Duration.ofMinutes(10)); }
    @Override public Optional<Duration> visitInProgress(TripState.InProgress s)    { return Optional.of(Duration.ofHours(4)); }
    @Override public Optional<Duration> visitCompleted(TripState.Completed s)      { return Optional.empty(); }
    @Override public Optional<Duration> visitCancelled(TripState.Cancelled s)      { return Optional.empty(); }
    @Override public Optional<Duration> visitExpired(TripState.Expired s)          { return Optional.empty(); }
}
```

The `SlaVisitor` is a good illustration of the pattern's real payoff. The timeout policy for the whole lifecycle is now a single 7-line file. Distributed as a `slaTimeout()` method across seven State records, the same policy is unreviewable, and the fact that `Completed` and `Cancelled` correctly have no SLA is a fact nobody can check without opening seven files.

Usage, with the visitor bound per request:

```java
@RestController
class TripViewController {

    private final TripRepository trips;
    private final MessageSource messages;

    @GetMapping("/trips/{id}/view")
    TripView view(@PathVariable UUID id, Locale locale) {
        TripState state = trips.require(id).state();
        return new TripView(
                state.status().name(),
                state.accept(new RiderLabelVisitor(messages, locale)),
                state.accept(new ReportBucketVisitor()).name(),
                state.accept(new SlaVisitor()).map(Duration::toSeconds).orElse(null),
                state.isTerminal());
    }
}
```

### The pattern-matching alternative

For a sealed hierarchy, the same three operations without `accept` or a visitor interface:

```java
@Component
public class TripStatePresenter {

    private final MessageSource messages;

    /** Exhaustive: adding an eighth State breaks this at compile time, exactly like a Visitor. */
    public String riderLabel(TripState state, Locale locale) {
        return switch (state) {
            case TripState.Scheduled(Instant when, var p, var d) ->
                    messages.getMessage("trip.scheduled", new Object[]{when}, locale);
            case TripState.Requested r      -> messages.getMessage("trip.finding_driver", null, locale);
            case TripState.DriverAssigned(var driver, int eta, var at) ->
                    messages.getMessage("trip.driver_arriving", new Object[]{eta}, locale);
            case TripState.InProgress p     -> messages.getMessage("trip.on_the_way", null, locale);
            case TripState.Completed(Money fare, var key, var at) ->
                    messages.getMessage("trip.completed_with_fare", new Object[]{fare}, locale);
            case TripState.Cancelled(var reason, var by, var at) ->
                    messages.getMessage("trip.cancelled_by", new Object[]{by}, locale);
            case TripState.Expired e        -> messages.getMessage("trip.no_drivers_available", null, locale);
        };
    }

    public ReportBucket reportBucket(TripState state) {
        return switch (state) {
            case TripState.Scheduled s, TripState.Requested r -> ReportBucket.PIPELINE;
            case TripState.DriverAssigned d, TripState.InProgress p -> ReportBucket.ACTIVE;
            case TripState.Completed c -> ReportBucket.REVENUE;
            case TripState.Cancelled x -> ReportBucket.LOST;
            case TripState.Expired e   -> ReportBucket.LOST_SUPPLY;
        };
    }
}
```

Same completeness guarantee, no `accept` method polluting the State interface, and record deconstruction patterns give direct access to each State's fields. The one thing lost is runtime-selectable dispatch: if the operation must be chosen from a registry of pluggable implementations, the visitor interface is still the right tool.

## Database

Visitor is a code-shape pattern with no schema of its own. What it does affect is how State-derived values reach reporting, and there the choice is between computing them in the application via a Visitor or duplicating the mapping in SQL.

```sql
-- Reporting mapping expressed once as a view, generated from ReportBucketVisitor
-- rather than hand-written. Hand-writing it duplicates the mapping in two languages
-- and they drift within one quarter.
CREATE VIEW trip_report_buckets AS
SELECT
    t.id,
    t.status,
    CASE t.status
        WHEN 'SCHEDULED'       THEN 'PIPELINE'
        WHEN 'REQUESTED'       THEN 'PIPELINE'
        WHEN 'DRIVER_ASSIGNED' THEN 'ACTIVE'
        WHEN 'IN_PROGRESS'     THEN 'ACTIVE'
        WHEN 'COMPLETED'       THEN 'REVENUE'
        WHEN 'CANCELLED'       THEN 'LOST'
        WHEN 'EXPIRED'         THEN 'LOST_SUPPLY'
    END AS report_bucket,
    t.fare_total,
    t.created_at
FROM trips t;

-- A contract test that fails when the view and the Visitor disagree:
-- every Status must map to a bucket in both places.
SELECT status
FROM trips
GROUP BY status
HAVING max(CASE WHEN status IN
    ('SCHEDULED','REQUESTED','DRIVER_ASSIGNED','IN_PROGRESS','COMPLETED','CANCELLED','EXPIRED')
    THEN 1 ELSE 0 END) = 0;
```

The defensible arrangement: the Visitor is the single source of truth, and the view's `CASE` expression is generated from it at build time. Where generation is impractical, a test that asserts the Visitor and the view agree for every Status value is the minimum acceptable substitute.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| New State-dependent operation | New method on the State interface | New Visitor | Visitor once operations outnumber lifecycle concerns on the interface |
| Dispatch mechanism | `accept`/`visit` double dispatch | Exhaustive `switch` over the sealed set | `switch` in Java 21; `accept` only for unsealed hierarchies or runtime-selected visitors |
| Visitor return type | One interface per return type | Generic `TripStateVisitor<R>` | Generic; otherwise the boilerplate multiplies |
| Cheap axis | Adding States (State pattern alone) | Adding operations (with Visitor) | Visitor when the State set is stable and operations keep arriving — the mature-system case |
| Presentation labels | On the State classes | In a presentation Visitor | Visitor; State classes must not know about `Locale` or `MessageSource` |
| Reporting mapping | Duplicated in SQL | Generated from the Visitor, or contract-tested | Single source of truth in the Visitor; drift is otherwise guaranteed |
| Partial operations | `default` method returning a fallback | Every method explicit | Explicit; a `default` silently swallows the new State the pattern exists to catch |

### Where not to use it

- **A volatile State set.** Visitor makes adding a State expensive: every visitor gains a method. If States are added monthly and operations rarely, the plain State pattern is correct and Visitor is backwards.
- **One or two operations.** Two methods on the State interface are fine. Visitor pays off around four or more non-lifecycle operations.
- **Flat enum States with no per-State data.** If a State carries no fields, "visiting" it is a `Map<Status, X>` lookup or a `switch`. A visitor interface for a plain enum is ceremony; enum-keyed maps or enum constant fields are simpler.
- **When the operation needs Transition authority.** A visitor that fires Triggers or mutates the Context is not a visitor; it is a badly-placed service. Visitors read.
- **Deep hierarchies with many shared cases.** A visitor with fourteen methods, eleven of which return the same value, is worse than a `switch` with a grouped case list. Use the pattern-matching form, which groups naturally (`case Completed c, Cancelled x, Expired e -> true`).

## Interview Angle

- Visitor is the least-loved GoF pattern and interviewers know it, so the value is in explaining *when* it fits: State set stable, operation set growing. Candidates who present it as generally good look like they are pattern-matching rather than designing.
- The strongest framing available is the two-matrices argument: the State pattern makes the *States* axis cheap, Visitor makes the *Operations* axis cheap, and no layout makes both cheap. That trade is the whole point.
- Saying that Java 21's exhaustive `switch` over a sealed interface supersedes `accept`/`visit` for most cases — while naming the exceptions (unsealed hierarchies, runtime-selected visitors) — shows current knowledge rather than a 1994 reading list.
- Be able to explain double dispatch concretely: which type is resolved at which call. Interviewers ask this specifically, and a vague answer reads as unfamiliarity.
- A common wrong answer is putting `render()` or `toDto()` on the State interface and calling it encapsulation. Point out that it forces domain State classes to depend on `Locale`, `MessageSource`, and DTO types, inverting the dependency direction the domain layer is supposed to protect.

## Key Takeaways

- Visitor transposes the second matrix: the State pattern makes adding a State cheap, Visitor makes adding a State-dependent *operation* cheap. Choose based on which axis actually moves.
- Keep the State interface to genuine lifecycle concerns — Status, terminality, legal Triggers — and move presentation, reporting, SLA, and support-console questions into Visitors.
- The dividing test: if removing the operation would break a Transition it belongs on the interface; if it would only break a screen or a dashboard it belongs in a Visitor.
- In Java 21, an exhaustive `switch` over a sealed State set gives the same compile-time completeness as `accept`/`visit` with none of the boilerplate; keep the classic form for unsealed hierarchies and runtime-selected visitors.
- Make the visitor interface generic in its return type so one interface serves `String`, `Duration`, and `List<String>` operations.
- Never add a `default` method to a visitor "for convenience" — it silently swallows exactly the new State the pattern exists to force attention onto.
- A State-derived mapping duplicated in SQL will drift; generate the view from the Visitor or contract-test that they agree.
