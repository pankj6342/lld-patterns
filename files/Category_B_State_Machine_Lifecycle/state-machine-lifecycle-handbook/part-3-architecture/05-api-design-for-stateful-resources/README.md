# API Design for Stateful Resources

> Why `POST /trips/{id}/start` beats `PATCH {"status": "IN_PROGRESS"}`, and what a response must contain so a client never has to hardcode the lifecycle.

**Depends on:** [Part II — Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Part II — Guard](../../part-2-domain-model/05-guard/README.md), [Part II — Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Layered Architecture for Stateful Systems](../01-layered-architecture-for-stateful-systems/README.md), [State Pattern vs Transition Table vs Framework](../02-state-pattern-vs-transition-table-vs-framework/README.md), [Event-Driven State Transitions](../04-event-driven-state-transitions/README.md)
**Used by:** [Concurrency Control for Transitions](../06-concurrency-control-for-transitions/README.md), [Caching State](../09-caching-state/README.md), [Part VI — Ride and Trip Status Lifecycle](../../part-6-case-studies/04-ride-and-trip-status-lifecycle/README.md)

## Core Idea

An HTTP API over a state machine has one job: expose **Triggers**, not the `status` field. A client that sends a target Status is asserting the outcome of a Transition it cannot evaluate — it does not know the Guards, cannot supply their facts, and does not know which of two Transitions into the same State the operator intended. Exposing named Trigger endpoints puts the machine definition back in charge and makes idempotency, authorization, and error semantics per-Trigger rather than per-field.

## Concept

### The case against `PATCH {"status": ...}`

`PATCH /trips/42 {"status": "CANCELLED"}` is the intuitive REST-purist answer and it fails on six counts.

**It cannot carry Trigger-specific input.** Cancelling needs a reason code; completing needs a dropoff location and odometer reading; assigning needs a driver id. A `status` patch has nowhere to put them, so they get smuggled in as sibling fields whose validity depends on the requested status — a validation rule the framework cannot express.

**It collapses distinct Transitions that share a target State.** In the order machine from [Chapter 3](../03-explicit-vs-implicit-modeling/README.md), `REFUNDED` is reachable from `Paid` (customer cancelled pre-shipment) and from `Returned` (goods came back and were inspected). Same target, entirely different Guards and Actions. `{"status": "REFUNDED"}` is ambiguous, and the server has to guess from the current State — which works until a third route is added.

**Authorization becomes field-level.** "Riders may cancel; only drivers may start; only the settlement job may refund" is naturally expressed as three endpoint-level authorization rules. Expressed as a `PATCH` on one field, it becomes a table of (actor role × requested status) checks inside the handler, i.e. the transition table re-implemented in the security layer.

**Idempotency has no natural key.** A `POST` to a named Trigger endpoint carries an `Idempotency-Key` describing "this attempt to start trip 42." A `PATCH` that sets a field is *accidentally* idempotent in the trivial case (setting `IN_PROGRESS` twice) and dangerously non-idempotent when the Transition has an Action (charging a cancellation fee twice).

**It implies the field is writable, which invites clients to compute lifecycles.** Once a client can write `status`, some client will implement the state machine itself to decide the next value. Now the machine exists in two places and they will diverge.

**It cannot express Transitions that change no State.** Some Triggers are legal, do work, and leave the Status unchanged — `insertMoney` in `HasMoney`, `extendTimer`, `addTip` on a completed trip. A status-patch API literally has no way to request them.

The counter-argument for `PATCH` is uniformity: one endpoint, one schema, fewer routes. That argument is real for resources that are bags of attributes, and it is the reason `PATCH /trips/42 {"driverNotes": "..."}` remains the right way to edit non-lifecycle fields. **The rule is: attributes are patched, lifecycle is triggered.** Both endpoints can coexist on the same resource as long as `status` is read-only in the patch schema.

```mermaid
flowchart LR
    subgraph BAD["Status-as-field"]
        B1["PATCH /trips/42<br/>{status: CANCELLED, reason: ?}"]
        B2["Server guesses which<br/>Transition was meant"]
        B3["Authorization by field value"]
        B1 --> B2 --> B3
    end
    subgraph GOOD["Trigger-as-subresource"]
        G1["POST /trips/42/cancel<br/>{reason: RIDER_NO_SHOW}"]
        G2["Trigger CANCEL is unambiguous;<br/>engine picks the Transition"]
        G3["Authorization on the endpoint"]
        G1 --> G2 --> G3
    end
    BAD -.->|"replace with"| GOOD
```

### Trigger endpoints: naming and shape

The endpoint is a verb subresource on the Context, named after the Trigger, always `POST` — never `PUT`, because the request is not the full representation of anything, and never `GET`, because it mutates.

```
POST /trips/{id}/assign-driver
POST /trips/{id}/start
POST /trips/{id}/complete
POST /trips/{id}/cancel
```

Two naming disciplines matter. The endpoint name is the **Trigger** name, not the target State name — `/start`, not `/in-progress` — because the Trigger is what the caller controls and the State is what the machine decides. And Trigger names are stable API surface: renaming `/start` because the internal State was renamed is a breaking change for no external reason, which is exactly the coupling the Trigger-name discipline avoids.

An alternative worth naming and rejecting: a single generic `POST /trips/{id}/transitions {"trigger": "START"}`. It preserves Trigger semantics and is attractive for generated clients or a configurable workflow engine ([Part VI — Generic State Machine Engine](../../part-6-case-studies/12-generic-state-machine-engine/README.md)). It loses per-Trigger request schemas and per-endpoint authorization, and gateway-level routing/rate-limiting can no longer distinguish a cancel storm from a start storm. Use it only for genuinely dynamic machines whose Trigger set is not known at compile time.

### Idempotency on transition endpoints

Every Trigger endpoint that fires an Action must accept an `Idempotency-Key` header, and the key becomes the `triggerId` from [Chapter 4](../04-event-driven-state-transitions/README.md). Mobile clients retry on timeouts; without a key, a retried `POST /trips/42/cancel` charges the cancellation fee twice.

The semantics, precisely: for a given `(context_id, idempotency_key)`, the **first** request is evaluated and its outcome recorded; every subsequent request with the same key returns the recorded outcome — including if that outcome was a rejection. Replaying a rejection matters as much as replaying a success, because otherwise a client that retries a `422` after the Guard's facts have changed gets a different answer for what it believes is the same request.

```mermaid
sequenceDiagram
    participant M as Mobile client
    participant A as API
    participant DB as DB

    M->>A: POST /trips/42/cancel  Idempotency-Key: c-9f3
    A->>DB: dedup lookup (42, c-9f3) -> miss
    A->>DB: TX: status=CANCELLED, version 4->5, log(trigger_id=c-9f3), outbox(CHARGE_FEE)
    A--xM: 200 response lost (client timeout)
    M->>A: POST /trips/42/cancel  Idempotency-Key: c-9f3  (retry)
    A->>DB: dedup lookup (42, c-9f3) -> hit
    A-->>M: 200 {status: CANCELLED, version: 5, idempotentReplay: true}
    Note over A,DB: fee charged once; no second outbox row
```

A distinct request that happens to target the same Transition — a *new* `Idempotency-Key` for `cancel` on an already-`CANCELLED` trip — is not a replay. That is a fresh Invalid Transition attempt, and it returns `409`. Conflating "same key" with "same intent" is the subtle bug: the key identifies the *attempt*, not the *desired outcome*.

Key scoping and retention: keys are scoped per Context, not globally, so two Trips may reuse a client-generated key without collision. Retention of 24–72 hours covers every realistic retry window; the enforcement mechanism is the unique index from [Chapter 4](../04-event-driven-state-transitions/README.md), and the archive of *responses* (needed to replay a rejection) lives in a small side table.

### Representing legal next Transitions in the response

A client that hardcodes "show the Cancel button when status is REQUESTED or DRIVER_ASSIGNED" has embedded a copy of the machine, and it will be wrong the day a Transition is added. Because the machine is inspectable data ([Chapter 2](../02-state-pattern-vs-transition-table-vs-framework/README.md)), the server can simply tell the client what is currently possible.

This is HATEOAS-lite: not a full hypermedia contract, just an `allowedTransitions` array carrying the Trigger name, its URL, and whether it is currently permitted for *this* actor on *this* Context.

```json
{
  "id": "8f14e45f-ea0b-4c4b-9a6a-1c2d3e4f5a6b",
  "status": "DRIVER_ASSIGNED",
  "version": 3,
  "statusChangedAt": "2026-08-05T17:42:11Z",
  "driverId": "b21c...",
  "allowedTransitions": [
    { "trigger": "START",  "href": "/trips/8f14.../start",  "method": "POST",
      "permitted": true },
    { "trigger": "CANCEL", "href": "/trips/8f14.../cancel", "method": "POST",
      "permitted": true, "warning": "CANCELLATION_FEE_APPLIES" },
    { "trigger": "DRIVER_CANCEL", "href": "/trips/8f14.../driver-cancel", "method": "POST",
      "permitted": false, "blockedBy": "ACTOR_NOT_DRIVER" }
  ],
  "terminal": false
}
```

Three deliberate choices. Blocked Transitions are **included with a reason** rather than omitted, because a UI that must grey out a button with an explanation ("cancellation window closed") needs the reason, and omitting the entry forces the client to guess why it vanished. `permitted` reflects Guards whose facts are cheaply available — actor identity, timestamps, fields on the Context — and deliberately *not* Guards requiring a remote call, since rendering a list must not fan out to three services. And `terminal` is stated explicitly so a client can stop polling without knowing which States are Terminal.

The honest caveat: `allowedTransitions` is advisory. It is computed at read time, and by the time the client acts, the Context may have moved. The server still evaluates every Guard on the actual attempt. The array reduces impossible requests; it never replaces server-side evaluation.

### Error taxonomy

The most common API mistake in stateful systems is returning `400 Bad Request` for an Invalid Transition. The request was syntactically perfect; what failed was the *state of the resource*, which is precisely what `409 Conflict` means. Getting this right is not pedantry: clients and gateways retry on `5xx`, may retry on `429`, and must not retry on `409` — the status code is a machine-readable retry instruction.

| Situation | Code | Retryable by client? | Notes |
|---|---|---|---|
| Malformed body, bad enum value, missing field | `400` | No | Never reaches the evaluation layer |
| Caller not authenticated | `401` | No | — |
| Actor may not fire this Trigger at all | `403` | No | Endpoint-level authorization, before evaluation |
| Context id does not exist | `404` | No | Distinguish from a Terminal Context, which is `200` |
| **No Transition defined from current State for this Trigger** | `409` | No | The core Invalid Transition case. Body names current State and allowed Triggers. |
| **Transition exists but its Guard failed** | `422` | Sometimes | Business precondition unmet; body names the Guard and whether it may later succeed |
| `If-Match` / expected version mismatch | `412` | Yes, after re-reading | Client's view of the Context is stale |
| Concurrent Transition lost the optimistic-lock race | `409` + `Retry-After: 0` | Yes, immediately | See [Concurrency Control for Transitions](../06-concurrency-control-for-transitions/README.md) |
| Idempotency-Key reused with a *different* body | `422` | No | Key reuse with divergent payload is a client bug |
| Rate limited | `429` | Yes, with backoff | — |
| Action dispatch failed after commit | `200`/`202` | No | The Transition committed; Actions retry server-side |

Splitting `409` from `422` is the distinction worth defending. `409` means *the move does not exist from here* — the machine's topology forbids it, and no amount of waiting changes that. `422` means *the move exists but a precondition is unmet* — and some of those preconditions become true later (driver arrives at pickup), while others never will (actor is not the trip's rider). Because the client cannot infer which, the body must say so.

```json
{
  "type": "https://api.example.com/problems/invalid-transition",
  "title": "Transition not permitted from current state",
  "status": 409,
  "detail": "Trigger CANCEL is not defined from status COMPLETED.",
  "currentStatus": "COMPLETED",
  "requestedTrigger": "CANCEL",
  "allowedTriggers": ["ADD_TIP", "RATE_DRIVER"],
  "terminal": true,
  "retryable": false
}
```

```json
{
  "type": "https://api.example.com/problems/guard-failed",
  "title": "Precondition for this transition is not satisfied",
  "status": 422,
  "detail": "Guard DriverNearPickup failed: driver is 640m from pickup (limit 100m).",
  "currentStatus": "DRIVER_ASSIGNED",
  "requestedTrigger": "START",
  "guard": "DriverNearPickup",
  "retryable": true,
  "retryHint": "Driver may satisfy this guard shortly; retry after movement."
}
```

Returning `currentStatus`, `allowedTriggers`, and `terminal` in the *error* body is the detail that separates a usable API from one that generates support tickets: a client that fired a stale Trigger gets, in the rejection itself, everything it needs to correct itself without a second round trip.

### The final API concern: reading history

The Transition Log is a first-class read resource, not an internal table. `GET /trips/{id}/transitions` returns the ordered history, and it is the endpoint support engineers actually live in.

```
GET /trips/{id}/transitions?limit=50&after=7    -> keyset pagination on sequence_no
GET /trips?status=IN_PROGRESS&stuckSince=2026-08-05T00:00:00Z   -> operational filtering
```

Pagination is keyset on `sequence_no`, never offset: the log is append-only and monotonic, so keyset is both cheaper and immune to shifting pages.

## Model / Design

Endpoint-to-Transition mapping for the Trip machine. Every edge in the diagram has exactly one endpoint, and every endpoint maps to exactly one Trigger.

```mermaid
stateDiagram-v2
    [*] --> Requested : POST /trips (requestTrip)
    Requested --> DriverAssigned : POST /trips/{id}/assign-driver [driverAvailable]
    Requested --> Cancelled : POST /trips/{id}/cancel [actor == rider]
    Requested --> Expired : noDriverTimeout (no endpoint - timer only)
    DriverAssigned --> InProgress : POST /trips/{id}/start [driverNearPickup]
    DriverAssigned --> Requested : POST /trips/{id}/driver-cancel [reassignAttempts < 3]
    DriverAssigned --> Cancelled : POST /trips/{id}/cancel [feeAcknowledged]
    InProgress --> Completed : POST /trips/{id}/complete [dropoffConfirmed]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
```

Note the Trigger with no endpoint. `noDriverTimeout` is fired by the timer subsystem ([Timers and Scheduled Transitions](../08-timers-and-scheduled-transitions/README.md)) and must **not** be exposed as `POST /trips/{id}/expire`, because that would let a client force a Transition that only the passage of time may cause. The set of externally exposed Triggers is a *subset* of the machine's Trigger set, and choosing that subset is an API design decision with security consequences.

| Endpoint | Trigger | Authorized actor | Idempotency-Key | Has Action with external effect |
|---|---|---|---|---|
| `POST /trips` | `requestTrip` | rider | required | yes (matching request) |
| `POST /trips/{id}/assign-driver` | `assignDriver` | matching service | required | yes (push to driver) |
| `POST /trips/{id}/start` | `startTrip` | driver | required | yes (start meter) |
| `POST /trips/{id}/complete` | `completeTrip` | driver | **required** | yes (price + charge card) |
| `POST /trips/{id}/cancel` | `cancel` | rider or support | **required** | yes (may charge fee) |
| `POST /trips/{id}/driver-cancel` | `driverCancel` | driver | required | yes (re-match) |
| `GET /trips/{id}` | — | rider, driver, support | n/a | no |
| `GET /trips/{id}/transitions` | — | support, rider (redacted) | n/a | no |

The two bolded rows are the ones where a missing idempotency key costs money. That is the practical rule for prioritizing the work: **any Trigger whose Action moves money or hardware requires an idempotency key before launch.**

## Code

The controller stays a translator, exactly as in [Chapter 1](../01-layered-architecture-for-stateful-systems/README.md). What is new is the key, the actor, and the response assembly.

```java
@RestController
@RequestMapping("/trips/{id}")
class TripTransitionController {

    private final TripService service;
    private final TripViewAssembler assembler;

    @PostMapping("/start")
    @PreAuthorize("@tripAuth.isAssignedDriver(#id, principal)")
    ResponseEntity<TripView> start(@PathVariable UUID id,
                                   @RequestHeader("Idempotency-Key") @NotBlank String key,
                                   @RequestBody @Valid StartTripRequest body,
                                   @AuthenticationPrincipal Actor actor) {
        Trigger trigger = new Trigger(TriggerType.START_TRIP, key, body.observedAt(), actor,
                                      Map.of("driverLocation", body.driverLocation()));
        TransitionOutcome outcome = service.handle(id, trigger);
        return ResponseEntity.ok(assembler.toView(outcome, actor));
    }

    @PostMapping("/cancel")
    @PreAuthorize("@tripAuth.isRiderOrSupport(#id, principal)")
    ResponseEntity<TripView> cancel(@PathVariable UUID id,
                                    @RequestHeader("Idempotency-Key") @NotBlank String key,
                                    @RequestBody @Valid CancelTripRequest body,
                                    @AuthenticationPrincipal Actor actor) {
        Trigger trigger = new Trigger(TriggerType.CANCEL, key, Instant.now(), actor,
                                      Map.of("reason", body.reason()));
        return ResponseEntity.ok(assembler.toView(service.handle(id, trigger), actor));
    }
}

record StartTripRequest(@NotNull LatLng driverLocation, @NotNull Instant observedAt) {}
record CancelTripRequest(@NotNull CancellationReason reason, boolean feeAcknowledged) {}
```

Response assembly derives `allowedTransitions` from the engine — no hardcoded list anywhere:

```java
@Component
class TripViewAssembler {

    private final TransitionEngine<TripStatus> engine;
    private final CheapGuardEvaluator cheapGuards;   // only Guards needing no remote calls

    TripView toView(TransitionOutcome outcome, Actor actor) {
        Trip trip = outcome.trip();
        List<AllowedTransition> allowed = engine.permittedTriggers(trip.status()).stream()
                .filter(TriggerType::externallyExposed)          // timers are not exposed
                .map(t -> {
                    var check = cheapGuards.check(trip, t, actor);
                    return new AllowedTransition(
                            t.name(), hrefFor(trip.id(), t), "POST",
                            check.permitted(), check.blockedBy(), check.warning());
                })
                .toList();

        return new TripView(trip.id(), trip.status(), trip.version(), trip.statusChangedAt(),
                            allowed, engine.isTerminal(trip.status()), outcome.idempotentReplay());
    }
}
```

Error mapping — one advice class, RFC 7807 `ProblemDetail`, and the code choice driven by the typed exception:

```java
@RestControllerAdvice
class TransitionProblemHandler {

    private final TransitionEngine<TripStatus> engine;

    @ExceptionHandler(InvalidTransitionException.class)
    ProblemDetail invalidTransition(InvalidTransitionException e) {
        var pd = ProblemDetail.forStatus(HttpStatus.CONFLICT);          // 409, not 400
        pd.setType(URI.create("https://api.example.com/problems/invalid-transition"));
        pd.setTitle("Transition not permitted from current state");
        pd.setDetail("Trigger %s is not defined from status %s.".formatted(e.trigger(), e.from()));
        pd.setProperty("currentStatus", e.from());
        pd.setProperty("requestedTrigger", e.trigger());
        pd.setProperty("allowedTriggers", engine.permittedTriggers(e.from()));
        pd.setProperty("terminal", engine.isTerminal(e.from()));
        pd.setProperty("retryable", false);
        return pd;
    }

    @ExceptionHandler(GuardFailedException.class)
    ProblemDetail guardFailed(GuardFailedException e) {
        var pd = ProblemDetail.forStatus(HttpStatus.UNPROCESSABLE_ENTITY);   // 422
        pd.setType(URI.create("https://api.example.com/problems/guard-failed"));
        pd.setTitle("Precondition for this transition is not satisfied");
        pd.setDetail(e.getMessage());
        pd.setProperty("guard", e.guardName());
        pd.setProperty("retryable", e.mayLaterSucceed());
        return pd;
    }

    @ExceptionHandler(ConcurrentTransitionException.class)
    ProblemDetail concurrent(ConcurrentTransitionException e) {
        var pd = ProblemDetail.forStatus(HttpStatus.CONFLICT);
        pd.setProperty("retryable", true);
        pd.setProperty("retryAfterMillis", 0);
        return pd;
    }
}
```

## Database

Idempotent replay of a *rejection* requires storing the response, which the Transition Log cannot do because rejections produce no log row.

```sql
CREATE TABLE idempotency_record (
    context_id      UUID         NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    trigger         VARCHAR(64)  NOT NULL,
    request_hash    CHAR(64)     NOT NULL,      -- SHA-256 of the canonical body
    http_status     SMALLINT     NOT NULL,
    response_body   JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (context_id, idempotency_key)
);

-- Purge job: retention just needs to exceed the longest client retry window.
CREATE INDEX idx_idempotency_purge ON idempotency_record (created_at);
```

`request_hash` is what detects key reuse with a different body — the `422` row in the error table. Without it, a client that reuses a key across two genuinely different cancellations silently gets the first one's result.

```sql
-- Support's most-used query: full history of one Context, keyset-paginated.
SELECT sequence_no, from_status, to_status, trigger, actor, occurred_at, metadata
  FROM transition_log
 WHERE context_id = $1 AND sequence_no > $2
 ORDER BY sequence_no
 LIMIT 50;

-- Ops query behind GET /trips?status=...&stuckSince=...
SELECT id, status, status_changed_at
  FROM trips
 WHERE status = $1 AND status_changed_at < $2
 ORDER BY status_changed_at
 LIMIT 100;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Transition invocation | `PATCH {"status": ...}` | `POST /{id}/{trigger}` | `POST` per Trigger. Triggers carry input, disambiguate same-target Transitions, and localize authorization. |
| Endpoint naming | after the target State (`/in-progress`) | after the Trigger (`/start`) | After the Trigger. States are internal and get renamed; Triggers are the contract. |
| Route granularity | one route per Trigger | generic `/transitions {trigger}` | Per-Trigger, unless the machine is runtime-configurable. |
| Non-lifecycle fields | also via Trigger endpoints | `PATCH` with `status` read-only | `PATCH` for attributes. Only lifecycle goes through Triggers. |
| Idempotency key | optional | required on every Action-bearing Trigger | Required. Mobile clients retry; Actions move money. |
| Replaying a rejection | re-evaluate | return the stored response | Return the stored response — same key must mean same answer. |
| `allowedTransitions` | omit blocked Transitions | include with `blockedBy` reason | Include with reason; a greyed-out button needs an explanation. |
| Guards evaluated for `allowedTransitions` | all, including remote | cheap/local only | Cheap only. A read must not fan out to three services. |
| Invalid Transition code | `400` | `409` | `409`. The request was valid; the resource's State was not. |
| Guard failure code | `409` | `422` | `422`, with a `retryable` flag — some Guards become true later. |
| Exposing timer Triggers | expose for testability | never expose in production | Never. Use a separate, authenticated internal route if tests need it. |
| History pagination | offset | keyset on `sequence_no` | Keyset. The log is monotonic and append-only. |

## Interview Angle

- "How do you model the cancel operation in REST?" is the whole chapter in one question. `PATCH status` is the common answer; the follow-up that exposes it is "where does the cancellation reason go, and how do you stop a driver from cancelling as if they were the rider?"
- Ask for the status code of an invalid Transition. `400` is the frequent wrong answer. `409` with `currentStatus` and `allowedTriggers` in the body is the strong one, and splitting `422` for Guard failures is a senior-level distinction.
- Ask what happens when a mobile client retries `POST /complete` after a timeout. If idempotency keys do not appear unprompted for a money-moving Trigger, that is a significant gap.
- Ask how the mobile app knows whether to show the Cancel button. "It checks if status is REQUESTED or DRIVER_ASSIGNED" means the machine now lives in the client too; `allowedTransitions` from the server is the answer, with the honest caveat that it is advisory.
- Probe whether every Trigger should be an endpoint. Strong candidates notice that timer-driven Triggers must not be externally callable, and that the exposed Trigger set is a security-relevant subset.

## Key Takeaways

- Expose Triggers as `POST` subresources; keep `status` read-only. A client sending a target Status is asserting a decision only the machine can make.
- Name endpoints after Triggers, not target States — Triggers are the stable contract, States are internal and get renamed.
- Require an `Idempotency-Key` on every Trigger whose Action has an external effect, store the response, and replay rejections as faithfully as successes.
- A duplicate key is a replay; a *new* key requesting an already-applied Transition is a fresh `409`. The key identifies the attempt, not the desired outcome.
- Return `allowedTransitions` derived from the machine definition, including blocked entries with reasons, so no client hardcodes the lifecycle. It is advisory; the server still evaluates every Guard.
- `409` for a Transition that does not exist from the current State, `422` for a Guard failure with a `retryable` hint, `412` for a stale `If-Match`, never `400` — the status code is a retry instruction to clients and gateways.
- Not every Trigger deserves an endpoint: timer-driven Triggers must remain uninvokable from outside.
