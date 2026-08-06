# API Checklist

The review list for an HTTP API over a state machine: expose Triggers rather than the `status` field, make every money-moving Trigger idempotent, tell clients what is currently legal, and pick status codes that are correct retry instructions.

The chapter that owns the reasoning is [III.5 — API Design for Stateful Resources](../part-3-architecture/05-api-design-for-stateful-resources/README.md). The one rule underneath every item here: **attributes are patched, lifecycle is triggered.**

---

## Section 1 — Endpoint shape

- [ ] Lifecycle changes are **`POST /resource/{id}/{trigger}`** — a verb subresource named after the Trigger. Never `PUT` (the request is not a full representation) and never `GET` (it mutates). → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)

```
POST /trips/{id}/assign-driver
POST /trips/{id}/start
POST /trips/{id}/complete
POST /trips/{id}/cancel
POST /trips/{id}/driver-cancel
```

- [ ] **`PATCH {"status": ...}` is not used for lifecycle.** It cannot carry Trigger-specific input, it collapses distinct Transitions that share a target State, it pushes authorization down to field values, it has no natural idempotency key, it invites clients to compute lifecycles, and it cannot express a Trigger that changes no State. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **`status` is read-only in every patch and put schema.** A `PATCH /trips/{id} {"driverNotes": "..."}` remains the right way to edit non-lifecycle attributes; the two endpoint families coexist on the same resource. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] Endpoints are named after the **Trigger, not the target State** — `/start`, not `/in-progress`. Triggers are the stable external contract; States are internal and get renamed. → [II.6](../part-2-domain-model/06-trigger-and-event/README.md)
- [ ] Each endpoint maps to **exactly one Trigger**, and each externally-exposed Trigger to exactly one endpoint. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] Trigger-specific input has a **typed request body per endpoint** — a cancellation reason, a dropoff location, a driver id — validated by Bean Validation before the Trigger is built.
- [ ] A generic **`POST /{id}/transitions {"trigger": "..."}`** endpoint is used only when the machine's Trigger set is genuinely not known at compile time. It loses per-Trigger request schemas, per-endpoint authorization, and gateway-level ability to distinguish a cancel storm from a start storm. → [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)
- [ ] The **exposed Trigger set is a deliberate subset** of the machine's Trigger set. Timer-driven Triggers (`noDriverTimeout`, `sessionExpiry`, `reaperTimeout`) are never externally invokable, because that would let a client force a Transition only the passage of time may cause. A separate authenticated internal route may exist for tests. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] Creation is `POST /resource`, which fires the **initial Transition** and therefore runs the initial State's entry Actions (including arming its timers). → [I.2](../part-1-foundations/02-universal-lifecycle-pattern/README.md)

### Controller shape

The controller is a translator: it builds a Trigger and renders an outcome. No Guard logic, no `status` assignment. → [III.1](../part-3-architecture/01-layered-architecture-for-stateful-systems/README.md)

```java
@RestController
@RequestMapping("/trips/{id}")
class TripTransitionController {

    private final TripService service;
    private final TripViewAssembler assembler;

    TripTransitionController(TripService service, TripViewAssembler assembler) {
        this.service = service;
        this.assembler = assembler;
    }

    @PostMapping("/start")
    @PreAuthorize("@tripAuth.isAssignedDriver(#id, principal)")
    ResponseEntity<TripView> start(@PathVariable UUID id,
                                   @RequestHeader("Idempotency-Key") @NotBlank String key,
                                   @RequestBody @Valid StartTripRequest body,
                                   @AuthenticationPrincipal Actor actor) {
        Trigger trigger = new Trigger(TriggerType.START_TRIP, key, body.observedAt(), actor,
                                      Map.of("driverLocation", body.driverLocation()));
        return ResponseEntity.ok(assembler.toView(service.handle(id, trigger), actor));
    }
}

record StartTripRequest(@NotNull LatLng driverLocation, @NotNull Instant observedAt) {}
```

- [ ] **Guard facts arrive in the request body**, not fetched inside the transaction — `observedAt` and `driverLocation` here — which is what keeps the Guard pure. → [II.5](../part-2-domain-model/05-guard/README.md), [III.6](../part-3-architecture/06-concurrency-control-for-transitions/README.md)

---

## Section 2 — Authorization

- [ ] Authorization is **endpoint-level, evaluated before the Guard** — "riders may cancel, drivers may start, only the settlement job may refund" is three endpoint rules, not a table of (role × requested status) checks inside one handler. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **`403` for "this actor may never fire this Trigger"** is distinguished from `422` for "this actor may fire it but a Guard about actor identity failed for this Context" (`requesterIsRider` on someone else's Trip).
- [ ] The **actor is carried on the Trigger** and recorded on the Transition Log row, so "who cancelled this?" is answerable without correlating access logs. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] Authorization rules that duplicate Guard logic are collapsed into one place. If the security layer has re-implemented the transition table, the transition table is not being used. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)

---

## Section 3 — Idempotency

- [ ] **`Idempotency-Key` is required** — not optional — on every Trigger whose Action has an external effect. The practical prioritization rule: **any Trigger whose Action moves money or hardware requires a key before launch.** → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] The header value becomes the **`triggerId`**, stored on the Transition Log row under a partial unique index. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] Semantics are exact: for a given `(context_id, idempotency_key)`, the **first** request is evaluated and its outcome recorded; every subsequent request with the same key returns the **recorded outcome, including a recorded rejection**. A client that retries a `422` after the Guard's facts changed must not get a different answer for what it believes is the same request. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **A duplicate key is a replay; a new key requesting an already-applied Transition is a fresh `409`.** The key identifies the *attempt*, not the desired outcome. Conflating these is the subtle bug. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] Keys are **scoped per Context**, so two Trips may reuse a client-generated key without collision. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] A **request fingerprint** (SHA-256 of the canonical body) is stored, and key reuse with a divergent body returns `422` rather than silently replaying the first result. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] The response says whether it was a replay: **`"idempotentReplay": true`**. Clients doing reconciliation need to know.
- [ ] A concurrent second request with the same key while the first is still in flight returns **`409` with `Retry-After: 0`** rather than blocking indefinitely. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] Retention of stored responses is **24–72 hours** — long enough for every realistic client retry window — and is a partition-drop rather than a row-delete. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)

```mermaid
sequenceDiagram
    participant M as Mobile client
    participant A as API
    participant DB as Database

    M->>A: POST /trips/42/cancel  Idempotency-Key: c-9f3
    A->>DB: dedup lookup (42, c-9f3) -> miss
    A->>DB: TX: status=CANCELLED, version 4->5, log(trigger_id=c-9f3), outbox(CHARGE_FEE)
    A--xM: 200 lost (client timeout)
    M->>A: POST /trips/42/cancel  Idempotency-Key: c-9f3  (retry)
    A->>DB: dedup lookup (42, c-9f3) -> hit
    A-->>M: 200 {status: CANCELLED, version: 5, idempotentReplay: true}
    Note over A,DB: fee charged once; no second outbox row
```

---

## Section 4 — Response body

- [ ] Every transition response returns the **current `status`, the new `version`, and `statusChangedAt`.** The `version` is the client's freshness token, its `If-Match` value, and its read-your-own-writes hint. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] **`terminal: true|false`** is stated explicitly so a client can stop polling without knowing which Statuses are Terminal. → [II.8](../part-2-domain-model/08-terminal-state/README.md)
- [ ] **`allowedTransitions` is returned, derived from the machine definition** — never a hardcoded list. A client that decides "show Cancel when status is REQUESTED or DRIVER_ASSIGNED" has embedded a copy of the machine that will be wrong the day an edge is added. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)

```json
{
  "id": "8f14e45f-ea0b-4c4b-9a6a-1c2d3e4f5a6b",
  "status": "DRIVER_ASSIGNED",
  "version": 3,
  "statusChangedAt": "2026-08-06T07:12:11Z",
  "terminal": false,
  "idempotentReplay": false,
  "allowedTransitions": [
    { "trigger": "START",  "href": "/trips/8f14.../start",  "method": "POST",
      "permitted": true },
    { "trigger": "CANCEL", "href": "/trips/8f14.../cancel", "method": "POST",
      "permitted": true, "warning": "CANCELLATION_FEE_APPLIES" },
    { "trigger": "DRIVER_CANCEL", "href": "/trips/8f14.../driver-cancel", "method": "POST",
      "permitted": false, "blockedBy": "ACTOR_NOT_DRIVER" }
  ]
}
```

- [ ] **Blocked Transitions are included with a `blockedBy` reason**, not omitted. A UI greying out a button needs the explanation; omitting the entry forces the client to guess why it vanished. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] `permitted` reflects only **cheap, local Guards** — actor identity, timestamps, fields on the Context. Rendering a list must not fan out to three services. → [III.9](../part-3-architecture/09-caching-state/README.md)
- [ ] The advisory nature is documented: **`allowedTransitions` is computed at read time and the server still evaluates every Guard on the actual attempt.** It reduces impossible requests; it never replaces server-side evaluation. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] A **`warning`** field carries consequences the caller should know before firing (a fee applies, a resource will be released), distinct from `blockedBy`.
- [ ] Internal Statuses are projected to a **customer-visible Status** where they differ, and the mapping is documented rather than accidental. → [I.4](../part-1-foundations/04-state-models/README.md)

### Assembling it from the engine

```java
@Component
class TripViewAssembler {

    private final TransitionEngine<TripStatus> engine;
    private final CheapGuardEvaluator cheapGuards;   // no remote calls permitted

    TripView toView(TransitionOutcome outcome, Actor actor) {
        Trip trip = outcome.trip();
        List<AllowedTransition> allowed = engine.permittedTriggers(trip.status()).stream()
                .filter(TriggerType::externallyExposed)      // timers are not exposed
                .map(t -> {
                    var check = cheapGuards.check(trip, t, actor);
                    return new AllowedTransition(t.name(), hrefFor(trip.id(), t), "POST",
                            check.permitted(), check.blockedBy(), check.warning());
                })
                .toList();

        return new TripView(trip.id(), trip.status(), trip.version(), trip.statusChangedAt(),
                            allowed, engine.isTerminal(trip.status()), outcome.idempotentReplay());
    }
}
```

---

## Section 5 — Error taxonomy

The status code is a **machine-readable retry instruction**: gateways and clients retry on `5xx`, may retry on `429`, and must not retry on `409`. Getting this wrong is not pedantry.

| Situation | Code | Client retry | Notes |
|---|---|---|---|
| Malformed body, bad enum value, missing field | `400` | No | Never reaches the evaluation layer |
| Not authenticated | `401` | No | — |
| Actor may not fire this Trigger at all | `403` | No | Endpoint authorization, before evaluation |
| Context id does not exist | `404` | No | Distinguish from a Terminal Context, which is `200` |
| **No Transition defined from current State for this Trigger** | `409` | No | The core Invalid Transition case |
| **Transition exists but its Guard failed** | `422` | Sometimes | Body names the Guard and whether it may later succeed |
| `If-Match` / expected version mismatch | `412` | Yes, after re-reading | The client's view is stale |
| Lost the optimistic-lock race | `409` + `Retry-After: 0` | Yes, immediately | → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md) |
| Idempotency-Key reused with a different body | `422` | No | Client bug |
| First request with this key still in flight | `409` + `Retry-After: 0` | Yes | → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md) |
| Rate limited | `429` | Yes, with backoff | — |
| Partition: the authoritative store is unreachable | `503` | Yes, with backoff | Distinct from `409` illegality → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md) |
| Action dispatch failed after commit | `200` / `202` | No | The Transition committed; Actions retry server-side → [II.7](../part-2-domain-model/07-action/README.md) |

- [ ] **`400` is never used for an Invalid Transition.** The request was syntactically perfect; what failed was the state of the resource, which is exactly what `409` means. This is the most common API mistake in stateful systems. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **`409` and `422` are split.** `409` means *the move does not exist from here* and no amount of waiting changes that. `422` means *the move exists but a precondition is unmet*, and some preconditions become true later. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **`503` (partition, store unreachable) is distinguished from `409` (illegal).** A client that treats them alike either retries forever or gives up wrongly. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] A **request that committed the Transition but failed to dispatch its Action still returns success.** The State advanced; the effect retries server-side. Failing the caller after commit misinforms them. → [II.7](../part-2-domain-model/07-action/README.md)

### Error bodies

RFC 7807 `ProblemDetail`, and the body carries everything the client needs to self-correct without a second round trip.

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

- [ ] Every rejection body carries **`currentStatus`, `allowedTriggers`, `terminal`, and `retryable`.** A client that fired a stale Trigger gets, in the rejection itself, everything it needs to correct itself. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] Guard failures **name the Guard** and quote the failing values. `"validation failed"` generates a support ticket; `"driver is 640m from pickup (limit 100m)"` does not. → [II.5](../part-2-domain-model/05-guard/README.md)
- [ ] `retryable` is set from the Guard's own declaration of whether its facts can change, not guessed by the error handler. → [I.6](../part-1-foundations/06-guards-and-invariants/README.md)
- [ ] Mapping lives in **one `@RestControllerAdvice`** driven by the typed exception hierarchy, so no controller invents its own codes:

```java
@RestControllerAdvice
class TransitionProblemHandler {

    private final TransitionEngine<TripStatus> engine;

    @ExceptionHandler(InvalidTransitionException.class)
    ProblemDetail invalidTransition(InvalidTransitionException e) {
        var pd = ProblemDetail.forStatus(HttpStatus.CONFLICT);            // 409, not 400
        pd.setType(URI.create("https://api.example.com/problems/invalid-transition"));
        pd.setTitle("Transition not permitted from current state");
        pd.setDetail("Trigger %s is not defined from status %s.".formatted(e.trigger(), e.from()));
        pd.setProperty("currentStatus", e.from());
        pd.setProperty("allowedTriggers", engine.permittedTriggers(e.from()));
        pd.setProperty("terminal", engine.isTerminal(e.from()));
        pd.setProperty("retryable", false);
        return pd;
    }

    @ExceptionHandler(GuardFailedException.class)
    ProblemDetail guardFailed(GuardFailedException e) {
        var pd = ProblemDetail.forStatus(HttpStatus.UNPROCESSABLE_ENTITY);   // 422
        pd.setType(URI.create("https://api.example.com/problems/guard-failed"));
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

---

## Section 6 — Concurrency at the API boundary

- [ ] **`ETag` is derived from `version`**, and `If-None-Match` makes conditional `GET`s cheap. Terminal Contexts may be served with `immutable` cache headers. → [III.9](../part-3-architecture/09-caching-state/README.md)
- [ ] **`If-Match` is supported on transition endpoints** for clients that want to assert "I am acting on version 3", answered with `412` on mismatch. It is optional; the server's own claim predicate is the actual protection. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] A lost optimistic-lock race returns **`409` with `Retry-After: 0`** and a distinct problem type, so clients can retry immediately rather than treating it as a permanent conflict. → [IV.2](../part-4-distributed-systems/02-optimistic-locking-with-version-columns/README.md)
- [ ] The **new `version` is returned from every mutation**, so a client can pass it as a freshness hint on the following read and get read-your-own-writes without the API being globally linearizable. → [IV.7](../part-4-distributed-systems/07-cap-theorem-and-consistency-for-stateful-resources/README.md)
- [ ] **Display reads may be served from replicas; the decision path may not.** Enforced by distinct repository types, not by a comment. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)

---

## Section 7 — Reading Status and history

- [ ] **`GET /resource/{id}`** returns the current Status, `version`, `terminal`, and `allowedTransitions`.
- [ ] **`GET /resource/{id}/transitions`** exposes the Transition Log as a first-class read resource. This is the endpoint support engineers actually live in, and its absence means every investigation becomes a database session. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] History pagination is **keyset on `sequence_no`**, never `OFFSET`. The log is append-only and monotonic, so keyset is both cheaper and immune to shifting pages. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)

```
GET /trips/{id}/transitions?limit=50&after=7
GET /trips?status=IN_PROGRESS&stuckSince=2026-08-06T00:00:00Z
```

- [ ] **Operational filtering exists**: by Status, by `statusChangedAt` age (the stuck query), by terminal kind. Support cannot use an API that only fetches one Context at a time. → [IV.8](../part-4-distributed-systems/08-recovery-after-crash-mid-transition/README.md)
- [ ] Collection listing filters on `status` are backed by the **partial index on non-Terminal rows**, and the API does not offer a filter that has no index behind it. → [Database Checklist](database-checklist.md)
- [ ] History responses are **redacted per actor**: a rider sees their own Trip's Transitions, support sees the actor and Guard columns. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)
- [ ] For a Terminal Context that has been **archived**, the read path is defined — a union view, a separate endpoint, or an explicit `404` with a hint — never a silent "not found". → [II.8](../part-2-domain-model/08-terminal-state/README.md)

---

## Section 8 — Versioning and evolution

- [ ] The API is **versioned in the path** (`/v1/trips/...`), and Trigger names are treated as **stable contract**: renaming `/start` because the internal State was renamed is a breaking change for no external reason. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **Adding a State is not a breaking change** *if* clients consume `allowedTransitions` and `terminal` rather than switching on `status`. That is the payoff of returning them. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
- [ ] **Adding a Status value is documented as an expected event**, and clients are required to tolerate unknown values (treat as non-terminal, render the label, disable nothing).
- [ ] **Removing a Trigger endpoint** goes through deprecation: `Deprecation` and `Sunset` headers, then `410 Gone`, never a silent `404`.
- [ ] Machine changes during a rolling deploy are **additive**, because two definitions run at once. → [III.10](../part-3-architecture/10-scaling-stateful-services/README.md)
- [ ] A **`GET /trips/machine`** style endpoint exposing the transition table is offered only if a client genuinely needs to render the whole lifecycle (an admin console). For ordinary clients, `allowedTransitions` per Context is the right granularity. → [III.2](../part-3-architecture/02-state-pattern-vs-transition-table-vs-framework/README.md)

---

## Section 9 — Event-driven inputs

Triggers arriving from a message broker rather than an HTTP caller need a different checklist, because there is nobody to return a status code to. → [III.4](../part-3-architecture/04-event-driven-state-transitions/README.md)

- [ ] Each consumer maps the message to a **Trigger with a deterministic `triggerId`** derived from the message's identity, so redelivery is recognized as a duplicate. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
- [ ] An Invalid Transition from an event is **dead-lettered with the source Status recorded**, not retried forever and not silently dropped. → [III.4](../part-3-architecture/04-event-driven-state-transitions/README.md)
- [ ] A **timer-fired Trigger whose fence no longer matches is absorbed silently** — it is not an error, it is a superseded intention. → [II.10](../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md)
- [ ] Guards are **idempotence-aware**: "already in the target State with the same `triggerId`" is a replay to absorb, while "already in the target State with a different `triggerId`" is a rejection. → [III.4](../part-3-architecture/04-event-driven-state-transitions/README.md)
- [ ] A **poison Trigger** — one failing identically on every attempt because of its own content — is diverted rather than allowed to block the partition. → [III.4](../part-3-architecture/04-event-driven-state-transitions/README.md)
- [ ] Outbound events published *by* a Transition are the Action, dispatched from the outbox — **not a substitute for the Transition**. → [V.4](../part-5-design-patterns/04-observer-pattern/README.md), [II.7](../part-2-domain-model/07-action/README.md)
- [ ] Where the outbound side is a full pub/sub surface, its own design questions (topic granularity, ordering scope, subscriber fan-out) belong to the sibling handbook: [Category E, III.4](../../../Category_E_Event_Notification_PubSub/event-notification-pubsub-handbook/part-3-architecture/04-fan-out-strategies/README.md).

---

## The API as a diagram

Every edge labelled with the endpoint that fires it and the Guard that permits it. The two edges with no endpoint are the point of the diagram.

```mermaid
stateDiagram-v2
    [*] --> Requested : POST /trips [noActiveTripForRider]
    Requested --> DriverAssigned : POST /trips/{id}/assign-driver [driverAvailable]
    Requested --> Expired : noDriverTimeout [no endpoint - timer only]
    Requested --> Cancelled : POST /trips/{id}/cancel [actor == rider]
    DriverAssigned --> InProgress : POST /trips/{id}/start [driverWithin100mOfPickup]
    DriverAssigned --> Requested : POST /trips/{id}/driver-cancel [reassignAttempts < 3]
    DriverAssigned --> Cancelled : POST /trips/{id}/cancel [feeAcknowledged]
    InProgress --> Settling : POST /trips/{id}/complete [dropoffConfirmed]
    Settling --> Completed : fareCaptured [no endpoint - gateway callback]
    Settling --> ManualReview : reaperTimeout [no endpoint - recovery only]
    Completed --> [*]
    Cancelled --> [*]
    Expired --> [*]
    ManualReview --> [*]
```

| Endpoint | Trigger | Authorized actor | `Idempotency-Key` | Action moves money or hardware |
|---|---|---|---|---|
| `POST /trips` | `requestTrip` | rider | required | yes (matching request) |
| `POST /trips/{id}/assign-driver` | `assignDriver` | matching service | required | yes (push to driver) |
| `POST /trips/{id}/start` | `startTrip` | driver | required | yes (start meter) |
| `POST /trips/{id}/complete` | `completeTrip` | driver | **required** | **yes (price + charge card)** |
| `POST /trips/{id}/cancel` | `cancel` | rider or support | **required** | **yes (may charge fee)** |
| `POST /trips/{id}/driver-cancel` | `driverCancel` | driver | required | yes (re-match) |
| `GET /trips/{id}` | — | rider, driver, support | n/a | no |
| `GET /trips/{id}/transitions` | — | support, rider (redacted) | n/a | no |
| — | `noDriverTimeout` | timer subsystem | derived | no |
| — | `reaperTimeout` | reaper | derived | no |

The two bolded rows are where a missing idempotency key costs money.

## The five-item version

For a quick review of someone else's stateful API:

1. Can a client write `status` directly? If yes, the machine now lives in the client too. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
2. What does an Invalid Transition return? If `400`, the taxonomy is wrong. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
3. What happens when a mobile client retries `POST /complete` after a timeout? If nothing prevents a double charge, that is the highest-priority gap. → [IV.4](../part-4-distributed-systems/04-idempotent-transition-handling/README.md)
4. How does the UI know whether to show the Cancel button? If it switches on `status`, add `allowedTransitions`. → [III.5](../part-3-architecture/05-api-design-for-stateful-resources/README.md)
5. Is there an endpoint that returns the Transition history? If not, every investigation is a database session. → [II.9](../part-2-domain-model/09-transition-log-and-history/README.md)

## Related lists

- Terminology: [Glossary](glossary.md)
- The design questions behind these endpoints: [Design Checklist](design-checklist.md)
- The schema they read and write: [Database Checklist](database-checklist.md)
- Claim predicates, retries, and reapers: [Concurrency Checklist](concurrency-checklist.md)
- Branching choices: [Decision Trees](decision-trees.md)
