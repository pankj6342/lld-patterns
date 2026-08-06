# Chain of Responsibility

> How does an Event pass through an ordered set of independent processing steps, any of which may filter it, enrich it, or stop it entirely?

**Depends on:** [Part II — Event](../../part-2-domain-model/02-event/README.md), [Part II — Subscription](../../part-2-domain-model/04-subscription/README.md), [Publish-Subscribe Pattern](../02-publish-subscribe-pattern/README.md), [Part IV — Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)
**Used by:** [Decorator Pattern](../07-decorator-pattern/README.md), [Template Method Pattern](../06-template-method-pattern/README.md)

## Core Idea

Chain of Responsibility composes independent handlers into an ordered sequence, each deciding whether to process an Event, pass it along, or terminate the chain. It exists to keep cross-cutting concerns — level filtering, validation, Deduplication, PII redaction, rate checks, routing — out of a single monolithic `process()` method, and to make the *order* of those concerns an explicit, configurable property of the system rather than a sequence of `if` statements buried in code.

## Concept

### Two chain semantics, frequently conflated

The GoF description says the first capable handler processes the request and the chain stops. Event systems use both that form and a second form where every handler runs and the chain is a pipeline. Choosing without noticing is the source of most bugs in hand-rolled chains.

| Semantics | Behaviour | Use in this domain |
|---|---|---|
| **Dispatch chain** (classic CoR) | First matching handler handles it; chain stops | Routing an Event to exactly one destination; escalation policies (try in-app, else push, else SMS) |
| **Pipeline chain** (filter chain) | Every handler runs in order; any may short-circuit | Log handler chains, ingestion filters, interceptor stacks |

The Logging Framework uses a pipeline: a WARN line should reach the console handler *and* the file handler *and* the network handler. A multi-Channel escalation policy uses a dispatch chain: the point is to notify once, through the first Channel that works. Mixing them yields either duplicate Notifications or silently dropped log lines.

### The log handler chain

The seed design is instructive precisely because it has two distinct filters at two distinct levels:

```mermaid
flowchart TD
    C[Logger.log DEBUG, msg] --> G{level >= configuredLevel?}
    G -- no --> X[Return immediately, no allocation]
    G -- yes --> M[Construct LogMessage]
    M --> H1[ConsoleHandler<br/>shouldHandle: level >= WARN]
    H1 --> H2[FileHandler<br/>shouldHandle: level >= INFO]
    H2 --> H3[NetworkHandler<br/>shouldHandle: level >= ERROR]
    H3 --> D[Chain end]
```

The `configuredLevel` gate on `Logger` is a *global* cheap exit that avoids constructing the message object at all — the difference between a disabled DEBUG call costing one enum comparison versus costing a string concatenation, a timestamp, and a map allocation on every request. Each handler then applies its *own* threshold. Keeping both is not redundancy: the global gate is a performance decision, the per-handler gate is a routing decision.

The critical structural property: each handler decides `shouldHandle` independently but *always* forwards to `next`. A handler that returns early on a non-match starves every downstream handler — the same failure mode as an unisolated Observer loop, and equally easy to introduce.

### Failure isolation within the chain

If `FileHandler` throws because the disk is full, `NetworkHandler` must still receive the message. A logging framework that loses error telemetry because a local disk filled up has failed at exactly the moment it was most needed.

```mermaid
sequenceDiagram
    participant L as Logger
    participant C as ConsoleHandler
    participant F as FileHandler
    participant N as NetworkHandler
    L->>C: handle(message)
    C->>C: process (writes stdout)
    C->>F: next.handle(message)
    F--xF: IOException (disk full)
    Note over F: caught locally, chain continues
    F->>N: next.handle(message)
    N->>N: process (ships to collector)
    N-->>L: unwinds
```

### The event ingestion filter chain

The same structure carries far more weight on the ingestion path of a notification or pub-sub service, where each concern is genuinely independent and genuinely reorderable:

```mermaid
flowchart LR
    IN[Inbound Event] --> V[SchemaValidationFilter]
    V --> D[DeduplicationFilter]
    D --> E[EnrichmentFilter]
    E --> P[PreferenceFilter]
    P --> R[RateLimitFilter]
    R --> Q[QuietHoursFilter]
    Q --> OUT[Routing / Delivery]
    V -.->|invalid| REJ[Reject 400]
    D -.->|duplicate| DROP[Discard, ack]
    P -.->|opted out| DROP
    R -.->|over limit| SHED[Defer or shed]
```

Order carries real semantics. Deduplication before enrichment avoids paying enrichment cost for duplicates. Preference checks before rate-limit checks avoid consuming a user's rate budget on a Notification they opted out of. Quiet-hours deferral last, because it needs the fully resolved Channel to know whether the Notification is deferrable. These are engineering decisions the chain makes visible and adjustable; inside one procedural method they would be invisible.

Note that short-circuit dispositions differ. An invalid Event is rejected to the caller. A duplicate is discarded *and acknowledged* — it is not a failure, and treating it as one produces infinite Retry loops ([Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md)). An over-limit Event is deferred, not dropped, unless load shedding policy says otherwise.

## Model / Design

Two implementation shapes exist, and the choice matters:

| Shape | Structure | Tradeoff |
|---|---|---|
| **Linked handlers** | Each handler holds `next` and calls it | Handler controls whether/when to continue; recursion depth equals chain length |
| **Chain object** | An orchestrator iterates a `List<Filter>`, passing an index-advancing `chain` | Handlers stay unaware of each other; supports around-advice (before *and* after `proceed`) |

The chain-object form is what Spring's `HandlerInterceptor`, servlet filters, and OkHttp interceptors use, and it is the better default: handlers are independently testable without stubbing a `next`, and reordering is a list permutation rather than a re-linking exercise.

## Code

```java
package com.handbook.events.chain;

public interface EventFilter {
    void filter(EventContext context, FilterChain chain);
}

public interface FilterChain {
    void proceed(EventContext context);
}
```

```java
package com.handbook.events.chain;

public final class DefaultFilterChain implements FilterChain {

    private final List<EventFilter> filters;
    private int index = 0;

    public DefaultFilterChain(List<EventFilter> filters) {
        this.filters = List.copyOf(filters);
    }

    @Override
    public void proceed(EventContext context) {
        if (index < filters.size()) {
            filters.get(index++).filter(context, this);
        }
    }
}
```

A filter short-circuits simply by not calling `proceed`:

```java
package com.handbook.events.chain;

@Component
@Order(20)
public class DeduplicationFilter implements EventFilter {

    private final DeduplicationStore store;

    public DeduplicationFilter(DeduplicationStore store) {
        this.store = store;
    }

    @Override
    public void filter(EventContext context, FilterChain chain) {
        if (!store.markSeen(context.event().idempotencyKey())) {
            // Duplicate: terminate the chain, but treat as success so no Retry is triggered.
            context.complete(Disposition.DISCARDED_DUPLICATE);
            return;
        }
        chain.proceed(context);
    }
}
```

Spring's `@Order` supplies chain ordering declaratively; injecting `List<EventFilter>` yields them pre-sorted, so the chain's composition is configuration rather than a hard-coded constructor sequence.

The log handler chain in the linked form, where per-handler isolation is the point:

```java
package com.handbook.events.chain;

public abstract class LogHandler {

    private LogHandler next;

    public LogHandler setNext(LogHandler next) {
        this.next = next;
        return next;
    }

    protected abstract boolean shouldHandle(LogMessage message);

    protected abstract void process(LogMessage message);

    public final void handle(LogMessage message) {
        if (shouldHandle(message)) {
            try {
                process(message);
            } catch (RuntimeException ex) {
                // Never let one destination's failure suppress the others.
                FallbackSink.record(message, ex);
            }
        }
        if (next != null) {
            next.handle(message);
        }
    }
}
```

`handle` is `final` and `process`/`shouldHandle` are abstract — the traversal contract cannot be broken by a subclass forgetting to forward. That is Chain of Responsibility hardened with [Template Method](../06-template-method-pattern/README.md), and it is how a production logging framework prevents an entire class of subtle misconfiguration.

## Database

Chain composition is often operator-configurable, which means it is data:

```sql
CREATE TABLE filter_chain_config (
    id           UUID PRIMARY KEY,
    chain_name   TEXT NOT NULL,
    filter_name  TEXT NOT NULL,
    position     INT  NOT NULL,
    enabled      BOOLEAN NOT NULL DEFAULT true,
    config       JSONB NOT NULL DEFAULT '{}'::jsonb,
    UNIQUE (chain_name, position),
    UNIQUE (chain_name, filter_name)
);
```

Both uniqueness constraints matter: duplicate positions make ordering nondeterministic, and a filter appearing twice in one chain double-applies its effect — harmless for validation, corrupting for a rate-limit filter that would then consume two tokens per Event.

## Where not to use Chain of Responsibility

- **For Fan-out to independent Subscribers.** A chain is sequential and order-dependent; Subscribers are parallel and mutually independent. Use [Pub-Sub](../02-publish-subscribe-pattern/README.md). A chain used for Fan-out makes Subscriber #3's Delivery latency depend on Subscriber #1's.
- **When exactly one handler always applies and the mapping is known.** A `Map<ChannelType, Handler>` lookup is O(1), explicit, and cheaper than walking a chain; see [Factory Pattern](../05-factory-pattern/README.md).
- **When handlers must share mutable state.** Chains work because handlers are independent. Handlers that coordinate through a shared mutable context become order-fragile in ways no test suite reliably catches.
- **For two steps.** Two sequential calls in a method are clearer than a chain abstraction. Introduce the chain at the point where order becomes configurable or the step count is genuinely open-ended.

## Tradeoffs

| Concern | Chain | Single procedural method |
|---|---|---|
| Adding a concern | New class, one config row | Edit and redeploy the method |
| Order visibility | Explicit and inspectable | Implicit in code layout |
| Debuggability | Stack traces deepen; needs per-filter tracing | One readable stack frame |
| Testability | Each filter tested in isolation | Whole method must be exercised |
| Performance | One virtual call per filter, negligible | Marginally faster, irrelevant at I/O scale |
| Misuse risk | A filter that forgets to `proceed` silently drops Events | No such failure mode |

The silent-drop risk is real enough to design against: assert in tests that every filter either calls `proceed` or records an explicit `Disposition`, and emit a metric per disposition so drops are observable rather than inferred.

## Interview Angle

- State which chain semantics apply before writing code. "Every handler runs" versus "first match wins" changes the interface, and candidates who pick silently usually pick wrong for the stated requirement.
- The cheap early exit in `Logger.log` before message construction is the detail that separates someone who has profiled a logging hot path from someone reciting the pattern.
- Per-handler failure isolation, and the reasoning that error telemetry must survive a full disk, is a strong point to volunteer.
- For the ingestion chain, justify the ordering: dedupe before enrich, preference before rate limit. Reordering rationale demonstrates that the chain is understood as a design surface, not boilerplate.
- Discarding a duplicate must acknowledge, not fail. Failing a duplicate is how a system builds an infinite Retry loop against itself.

## Key Takeaways

- Chain of Responsibility separates dispatch chains (first match wins) from pipeline chains (all handlers run); the choice is a requirement, not a style preference.
- A logging framework needs a global level gate for cost and per-handler gates for routing; both, not one.
- Isolate every handler's failure — a chain that aborts on the first exception loses the destinations that mattered most.
- Filter order encodes real policy: deduplicate before enriching, check Preference before consuming rate budget.
- Short-circuit dispositions are not all failures; a discarded duplicate must be acknowledged, or Retry logic will loop forever.
- Prefer a chain object over linked handlers: independently testable filters, order as configuration.
