# Factory Pattern

> Where does a State object come from — at the start of a lifecycle, and when rehydrating a row from the database?

**Depends on:** [State Pattern](../01-state-pattern/README.md), [State](../../part-2-domain-model/03-state/README.md), [Memento Pattern](../05-memento-pattern/README.md), [Command Pattern](../06-command-pattern/README.md), [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md)
**Used by:** [Chain of Responsibility](../08-chain-of-responsibility/README.md), [Visitor Pattern](../09-visitor-pattern/README.md)

## Core Idea

A State object exists in memory; a `status` string exists in a database row. Something must translate between them, and that translation is the one place in a state machine where an invalid State can enter the system without any Guard ever running. Factory concentrates two responsibilities — choosing the correct *initial* State for a new Context, and reconstructing the correct State object from a persisted row — into a single audited boundary, so that "unknown status value in production" is a loud failure at one location rather than a silent `null` propagating through the machine.

## Concept

### Two distinct jobs that look like one

**Initial State selection.** A new Context does not always start in the same State. A trip created by a scheduled booking starts in `SCHEDULED`, not `REQUESTED`. An ATM session for a card already flagged for retention starts in `CARD_RETAINED`. A vending machine booted after a power failure starts in `OUT_OF_SERVICE` until an operator clears it. The initial State is a *decision*, and putting that decision in a constructor scatters it.

**Reconstruction (rehydration).** Loading a Context from a row means turning `status = 'DISPENSING'` plus `dispense_amount` plus a denomination plan JSON back into `new AtmState.Dispensing(acct, amount, plan)`. This is the dangerous direction, because the row is data the type system never validated.

The asymmetry matters. Construction happens once per Context and is easy to get right. Reconstruction happens on every read, from data written by code that may be older than the reader, and must handle values the current `permits` clause does not include.

### The unknown-status problem

The failure mode that justifies this chapter:

```mermaid
flowchart TD
    A["DB row: status = 'AWAITING_REFUND'"] --> B{Reconstruction}
    B -->|"switch with default -> null"| C[currentState is null]
    C --> D[NullPointerException 3 calls later,<br/>stack trace points nowhere useful]
    B -->|"switch with default -> Idle()"| E[Context silently in the wrong State]
    E --> F[Illegal Transition applied,<br/>data corrupted, no error logged]
    B -->|"exhaustive switch, no default"| G[Compile error when the State set grows]
    B -->|"explicit unknown handler"| H[UnknownStatusException at load time,<br/>with context id and raw value]
```

`AWAITING_REFUND` gets into the table one of three ways, all of them real: a newer service version wrote it and an older pod is still serving reads during a rolling deploy; a data migration or support script wrote it by hand; a bug wrote a Status the code no longer emits after a refactor. In every case the correct behavior is to fail loudly at reconstruction, naming the Context id and the raw value. Returning `null` or a default State converts a data problem into a behavior problem, and the two are debugged very differently.

The rolling-deploy case deserves a specific rule: **add the new Status to the reader before the writer.** Deploy the version that can parse `AWAITING_REFUND` first, then the version that writes it. This is the same forward-compatibility discipline as additive schema evolution, and the Factory is where it is enforced.

### Where the Factory sits

```mermaid
flowchart LR
    subgraph W[Write path]
        T[Command] --> E[TransitionExecutor] --> S["ctx.applyStatus(to)"] --> P[(trips row)]
    end
    subgraph R[Read path]
        P --> RM[Row mapper] --> F[StateFactory.reconstruct] --> C[Context with State object]
        C --> E
    end
    N["New Context request"] --> IF[StateFactory.initialFor] --> C
```

There is exactly one arrow into the State-object world from persistence, and exactly one from creation. That is the entire architectural claim. Every alternative — row mappers each doing their own `switch`, constructors picking initial States, tests building Contexts by field assignment — produces multiple unvalidated entry points, and the one that is wrong is always the one nobody remembers exists.

### Which flavor of Factory

Three forms appear in practice and they are not interchangeable.

**Static factory methods on the sealed interface.** `AtmState.initial()`, `AtmState.fromStatus(status, row)`. Zero infrastructure, testable, and correct when reconstruction needs no injected collaborators. This is the default.

**A Spring `@Component` factory.** Needed when initial-State selection depends on configuration or a repository — "does this tenant use the two-step approval flow?" Injection requires a bean.

**A registry keyed by Status.** A `Map<Status, StateReconstructor>` populated by Spring from all beans implementing a reconstructor interface. Justified only when reconstruction per State is genuinely complex (each State loading different associated data) or when the State set is plugin-extensible. For a closed sealed set, a registry is strictly worse than an exhaustive `switch`: it moves a compile-time completeness check to a runtime `map.get` that can return `null`.

The recommendation: exhaustive `switch` inside a static factory method, promoted to a `@Component` only when collaborators must be injected. Reach for a registry only when the State set is genuinely open.

### Abstract Factory for machine variants

The one place Abstract Factory earns its complexity in this domain: when a whole *family* of States and their rules varies by deployment configuration.

The document workflow is the clearest example. A single-approver flow has States `DRAFT, IN_REVIEW, APPROVED, PUBLISHED`. A dual-control flow has `DRAFT, IN_REVIEW, FIRST_APPROVED, APPROVED, PUBLISHED`. These are two different state machines, not one machine with a Guard difference — the node sets differ.

```mermaid
stateDiagram-v2
    state "Single-approver workflow" as SA {
        [*] --> Draft1
        Draft1 --> InReview1 : submit [hasContent]
        InReview1 --> Approved1 : approve [approverIsAssigned]
        InReview1 --> Draft1 : requestChanges
        Approved1 --> Published1 : publish [publisherRole]
        Published1 --> [*]
    }
    state "Dual-control workflow" as DC {
        [*] --> Draft2
        Draft2 --> InReview2 : submit [hasContent]
        InReview2 --> FirstApproved : approve [approverIsAssigned]
        FirstApproved --> Approved2 : approve [approverIsAssigned and approver != firstApprover]
        FirstApproved --> Draft2 : requestChanges
        InReview2 --> Draft2 : requestChanges
        Approved2 --> Published2 : publish [publisherRole]
        Published2 --> [*]
    }
```

A `WorkflowMachineFactory` returns the initial State, the permitted-Transition set, and the reconstruction function for a tenant's configured flow. Note the Guard on `FirstApproved --> Approved2` — `approver != firstApprover` — which is meaningless in the single-approver machine. Trying to serve both flows from one State set forces that Guard to be conditionally skipped, which is how four-eyes controls get accidentally disabled.

## Model / Design

```mermaid
classDiagram
    class TripStateFactory {
        <<interface>>
        +Status initialFor(TripCreationRequest) Status
        +TripState reconstruct(TripRow) TripState
    }
    class DefaultTripStateFactory {
        -SchedulingPolicy policy
        +initialFor()
        +reconstruct()
    }
    class TripRow {
        <<record>>
        +UUID id
        +String status
        +UUID driverId
        +Instant scheduledFor
        +BigDecimal fareTotal
        +long version
    }
    class TripState {
        <<sealed interface>>
    }
    TripStateFactory <|.. DefaultTripStateFactory
    DefaultTripStateFactory ..> TripRow : consumes
    DefaultTripStateFactory ..> TripState : produces
    note for DefaultTripStateFactory "The ONLY place a TripState\nis constructed from untrusted data"
```

The `TripRow` record is deliberately a flat, dumb projection of the table with `status` as a raw `String`, not an enum. Parsing the string into an enum is part of reconstruction and must be able to fail with a good message; a row mapper that parses it eagerly throws `IllegalArgumentException: No enum constant` with no Context id attached.

## Code

The initial-State decision, isolated:

```java
package com.handbook.statemachine.trip;

@Component
public class DefaultTripStateFactory implements TripStateFactory {

    private final SchedulingPolicy schedulingPolicy;
    private final RiderRiskService riskService;

    // constructor elided

    /**
     * The initial State is a decision, not a constant. Three distinct entry points
     * into the lifecycle, each with a different starting State.
     */
    @Override
    public TripState initialFor(TripCreationRequest req) {
        if (req.scheduledFor() != null && schedulingPolicy.isFutureBooking(req.scheduledFor())) {
            return new TripState.Scheduled(req.scheduledFor(), req.pickup(), req.dropoff());
        }
        if (riskService.requiresManualReview(req.riderId())) {
            return new TripState.PendingReview(req.riderId(), "RISK_FLAGGED");
        }
        return new TripState.Requested(req.pickup(), req.dropoff(), Instant.now());
    }
}
```

Reconstruction, with an exhaustive `switch` on a parsed enum and an explicit unknown-value path:

```java
    @Override
    public TripState reconstruct(TripRow row) {
        Status status = parseStatus(row);
        TripState state = switch (status) {
            case SCHEDULED       -> new TripState.Scheduled(row.scheduledFor(), row.pickup(), row.dropoff());
            case PENDING_REVIEW  -> new TripState.PendingReview(row.riderId(), row.reviewReason());
            case REQUESTED       -> new TripState.Requested(row.pickup(), row.dropoff(), row.createdAt());
            case DRIVER_ASSIGNED -> new TripState.DriverAssigned(
                                        require(row.driverId(), row, "driverId"),
                                        row.pickup(), row.assignedAt());
            case IN_PROGRESS     -> new TripState.InProgress(
                                        require(row.driverId(), row, "driverId"),
                                        require(row.startedAt(), row, "startedAt"));
            case COMPLETED       -> new TripState.Completed(
                                        require(row.fareTotal(), row, "fareTotal"),
                                        row.pricingStrategyKey(), row.endedAt());
            case CANCELLED       -> new TripState.Cancelled(row.cancelReason(), row.cancelledBy(), row.endedAt());
            case EXPIRED         -> new TripState.Expired(row.createdAt(), row.expiredAt());
        };
        return state;
    }

    /** Parsing is separated so the failure message carries the Context id and raw value. */
    private static Status parseStatus(TripRow row) {
        try {
            return Status.valueOf(row.status());
        } catch (IllegalArgumentException e) {
            throw new UnknownStatusException(row.id(), row.status(),
                    "trip %s has status '%s' which this service version cannot interpret; "
                    + "readers must be deployed before writers".formatted(row.id(), row.status()));
        }
    }

    /** A missing field for a Status is a data-integrity failure, not a nullable field. */
    private static <T> T require(T value, TripRow row, String field) {
        if (value == null) {
            throw new CorruptContextStateException(row.id(), row.status(),
                    "status %s requires %s but it is NULL".formatted(row.status(), field));
        }
        return value;
    }
```

Three deliberate choices. The `switch` has no `default`, so adding `AWAITING_REFUND` to the `Status` enum breaks the build until reconstruction is written for it. `parseStatus` catches the enum parse failure and rethrows with the Context id, turning an anonymous `IllegalArgumentException` into an actionable one. And `require` treats a null field that the Status implies as corruption — the in-memory counterpart of the `CHECK` constraint from [State Pattern](../01-state-pattern/README.md), which catches rows written before that constraint existed.

The exception hierarchy, rooted where the rest of the book roots it:

```java
public sealed class StateReconstructionException extends StateMachineException { /* ... */ }

public final class UnknownStatusException extends StateReconstructionException {
    private final UUID contextId;
    private final String rawStatus;
    // Carries both so the log line is self-sufficient for a support query.
}

public final class CorruptContextStateException extends StateReconstructionException { /* ... */ }
```

Wiring the Factory as the single entry point on the read path:

```java
@Repository
public class JdbcTripRepository implements TripRepository {

    private final JdbcTemplate jdbc;
    private final TripStateFactory stateFactory;

    @Override
    public Optional<Trip> findById(UUID id) {
        return jdbc.query("SELECT * FROM trips WHERE id = ?", this::mapRow, id)
                .stream().findFirst();
    }

    /** Maps to a dumb row record; the Factory owns all interpretation. */
    private TripRow mapRow(ResultSet rs, int n) throws SQLException { /* ... */ }

    private Trip toTrip(TripRow row) {
        return new Trip(row.id(), stateFactory.reconstruct(row), row.version());
    }
}
```

The Abstract Factory variant, for the workflow-family case:

```java
public interface WorkflowMachineFactory {
    String flowKey();
    DocumentState initialState(DocumentCreationRequest req);
    DocumentState reconstruct(DocumentRow row);
    Set<Status> permittedTargets(Status from);
}

@Component
class DualControlWorkflowFactory implements WorkflowMachineFactory {

    @Override public String flowKey() { return "DUAL_CONTROL"; }

    @Override public DocumentState initialState(DocumentCreationRequest req) {
        return new DocumentState.Draft(req.authorId());
    }

    @Override public Set<Status> permittedTargets(Status from) {
        return switch (from) {
            case DRAFT           -> Set.of(Status.IN_REVIEW);
            case IN_REVIEW       -> Set.of(Status.FIRST_APPROVED, Status.DRAFT);
            case FIRST_APPROVED  -> Set.of(Status.APPROVED, Status.DRAFT);
            case APPROVED        -> Set.of(Status.PUBLISHED);
            case PUBLISHED       -> Set.of(Status.ARCHIVED);
            case ARCHIVED        -> Set.of();                 // Terminal State
        };
    }

    @Override public DocumentState reconstruct(DocumentRow row) { /* ... */ }
}

@Component
class WorkflowMachineFactoryResolver {
    private final Map<String, WorkflowMachineFactory> byFlowKey;

    WorkflowMachineFactoryResolver(List<WorkflowMachineFactory> factories) {
        this.byFlowKey = factories.stream()
                .collect(toUnmodifiableMap(WorkflowMachineFactory::flowKey, identity()));
    }

    WorkflowMachineFactory forTenant(TenantId tenant) {
        String key = tenantConfig.flowKeyFor(tenant);
        WorkflowMachineFactory f = byFlowKey.get(key);
        if (f == null) throw new WorkflowConfigurationException("no machine for flow " + key);
        return f;
    }
}
```

The Context row must record which factory produced it. Without `flow_key` persisted on the document, a tenant switching flows makes every existing document unreconstructable — the row says `FIRST_APPROVED` and the newly-configured single-approver machine has no such State.

## Database

```sql
CREATE TABLE documents (
    id             UUID        PRIMARY KEY,
    tenant_id      UUID        NOT NULL,
    -- The machine variant this document was created under. Immutable for the
    -- document's life: reconfiguring the tenant must not orphan existing rows.
    flow_key       VARCHAR(32) NOT NULL,
    status         VARCHAR(32) NOT NULL,
    author_id      VARCHAR(64) NOT NULL,
    body_hash      CHAR(64)    NOT NULL,
    first_approver VARCHAR(64),
    approver       VARCHAR(64),
    version        BIGINT      NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT documents_flow_chk CHECK (flow_key IN ('SINGLE_APPROVER','DUAL_CONTROL')),

    -- Status values legal only in a specific flow are constrained per flow.
    CONSTRAINT documents_flow_status_chk CHECK (
        (flow_key = 'SINGLE_APPROVER' AND status IN ('DRAFT','IN_REVIEW','APPROVED','PUBLISHED','ARCHIVED'))
     OR (flow_key = 'DUAL_CONTROL'    AND status IN ('DRAFT','IN_REVIEW','FIRST_APPROVED','APPROVED','PUBLISHED','ARCHIVED'))
    ),

    -- Four-eyes enforced in the database, not only in the Guard.
    CONSTRAINT documents_dual_control_chk CHECK (
        approver IS NULL OR first_approver IS NULL OR approver <> first_approver
    )
);

CREATE INDEX idx_documents_tenant_status ON documents (tenant_id, status)
    WHERE status <> 'ARCHIVED';
```

The reconstruction-safety query worth running before any deploy that removes a Status from the enum:

```sql
-- Statuses present in data but absent from the deploying version's enum.
SELECT status, flow_key, count(*), min(created_at) AS oldest, max(updated_at) AS newest
FROM documents
WHERE status <> ALL (:knownStatuses::varchar[])
GROUP BY status, flow_key;
```

Running this in CI against a production replica turns "the new version cannot read 4,000 rows" from a rollback into a blocked deploy. Adding a Status is safe in either order only if readers ship first; removing one requires proving no rows carry it.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Initial State | Hardcoded in the constructor | `Factory.initialFor(request)` | Factory — the initial State is a decision that varies by entry point |
| Reconstruction dispatch | `Map<Status, Reconstructor>` registry | Exhaustive `switch` in one factory | `switch` — compile-time completeness beats a runtime `map.get` that can return `null` |
| Unknown status value | Return `null` or a default State | Throw `UnknownStatusException` with id and raw value | Throw; a silent default corrupts data with no trace |
| Factory form | Static method on the sealed interface | Spring `@Component` | Static until collaborators must be injected, then a component |
| Row mapping | Map straight into the State object | Map into a dumb row record, then reconstruct | Two steps; it keeps interpretation in exactly one place |
| Machine variants | One State set with conditional Guards | Abstract Factory per variant | Abstract Factory when node sets differ; conditional Guards silently disable controls |
| Variant identity | Read the tenant's current config at load | Persist `flow_key` on the row | Persist it; config changes must not orphan existing Contexts |
| Missing field for a Status | Tolerate `null` | Throw `CorruptContextStateException` | Throw; the in-memory mirror of the `CHECK` constraint |

### Where not to use it

- **A single-entry-point lifecycle with one initial State.** `new Trip()` starting in `REQUESTED`, always, needs no factory. Introduce one when the second entry point (scheduled bookings, imports) appears.
- **Flat enum machines with no per-State data.** If the State is only a `Status` enum and no State object carries fields, reconstruction is `Status.valueOf` plus a good error message. That is a two-line helper, not a Factory.
- **Where an ORM already owns hydration.** With JPA and a flat `@Enumerated` column, the entity manager is the factory. Adding a second construction path alongside it creates two entry points, which is exactly what this chapter argues against.
- **Registry-based factories for closed State sets.** A `Map<Status, ...>` populated by component scanning loses exhaustiveness checking and turns a missing State into a runtime `null`. Only worth it if States are genuinely pluggable.

## Interview Angle

- The question that separates candidates is "how do you load this from the database?" Most describe reading a `status` column and stop. The strong answer names reconstruction as a distinct, dangerous step: it is the one path where an unvalidated State enters the machine.
- Volunteer the rolling-deploy rule — readers deployed before writers — when asked how a new Status is added. It shows operational thinking, and it is the actual reason `default -> null` causes production incidents.
- Say that the initial State is a decision. Interviewers who add "what about scheduled rides?" are testing exactly this, and a constructor with a hardcoded `REQUESTED` has to be reopened.
- The `flow_key`-on-the-row point is a strong senior signal in any multi-tenant workflow question: a tenant reconfiguring their approval flow must not make existing documents unreadable.
- A common wrong answer is a bean registry keyed by status string, presented as more "extensible". Note that it converts a compile error into a `NullPointerException`, and that for a sealed State set extensibility is not wanted.

## Key Takeaways

- Factory owns two jobs: choosing the initial State for a new Context, and reconstructing a State object from a persisted row. The second is the risky one because the row is data the type system never checked.
- Reconstruction must be the single entry point from persistence into the State-object world; multiple row mappers each doing their own `switch` guarantees one of them is wrong.
- Use an exhaustive `switch` with no `default` so growing the State set breaks the build, and throw a typed exception carrying the Context id and the raw value for unknown Statuses.
- Deploy readers before writers when adding a Status; verify with a query that no live row carries a Status the deploying version cannot parse.
- Treat a null field that a Status implies as corruption, mirroring in code the `CHECK` constraint that guards the table.
- Use Abstract Factory only when whole State *sets* differ by configuration, and persist the variant key on the Context row so reconfiguration cannot orphan existing rows.
