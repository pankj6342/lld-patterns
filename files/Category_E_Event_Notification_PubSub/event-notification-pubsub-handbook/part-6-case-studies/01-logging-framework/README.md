# Logging Framework

> What does the causal chain look like when almost every link is deliberately removed — and why is that still the right design?

**Depends on:** [Part I — Universal Event Lifecycle](../../part-1-foundations/02-universal-event-lifecycle/README.md), [Part I — Channel Models](../../part-1-foundations/05-channel-models/README.md), [Part I — Delivery Guarantees](../../part-1-foundations/06-delivery-guarantees/README.md), [Part II — Event](../../part-2-domain-model/02-event/README.md), [Part II — Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Part V — Chain of Responsibility](../../part-5-design-patterns/03-chain-of-responsibility/README.md), [Part V — Decorator Pattern](../../part-5-design-patterns/07-decorator-pattern/README.md), [Part V — Template Method Pattern](../../part-5-design-patterns/06-template-method-pattern/README.md)
**Used by:** [In-Process Pub-Sub Library](../02-in-process-pubsub-library/README.md)

## Core Idea

A logging framework is the degenerate configuration of the book's chain: `Event → Channel → Delivery`, with Subscription, Acknowledgment, Retry, and DLQ all deleted on purpose. Every deletion buys latency in the caller's thread, and the whole design is an argument about how much correctness a system may trade for a sub-microsecond hot path. Studying it first is valuable precisely because it shows that the chain's links are optional — they are requirements-driven, not mandatory ceremony.

## Concept

### Requirements

| Functional | Detail |
|---|---|
| Severity filtering | Ordered levels `TRACE < DEBUG < INFO < WARN < ERROR < FATAL`; a call below the effective threshold costs almost nothing |
| Multiple destinations | One log call may reach console, rolling file, and a remote collector simultaneously |
| Pluggable formatting | Plain text and JSON, per destination, without touching call sites |
| Structured context | Key/value metadata plus ambient context (request id, tenant, user) attached automatically |
| Per-module overrides | `com.acme.payments` at `DEBUG` while the root stays at `INFO` |
| Sync and async modes | Async for hot paths, sync for tests and for crash-critical `FATAL` records |
| Runtime reconfiguration | Level changes without restart |

The non-functional requirements dominate the design and are worth stating as hard numbers, because they are the reason the chain collapses: a disabled call must cost under ~10 ns (an enum comparison and a branch); an enabled async call must not block the caller for more than the cost of an offer into a bounded queue; and the framework must never throw into application code, never deadlock, and never itself log through itself.

### Why the chain collapses here

Apply the [decision framework](../../part-1-foundations/09-glossary-and-decision-framework/README.md) link by link and watch most of it evaporate.

| Chain link | Instantiation in a logger | Why it degenerates |
|---|---|---|
| **Event** | `LogEvent` — level, message template, args, timestamp, thread, logger name, MDC snapshot, throwable | Full-strength. It is an immutable fact that something happened. |
| **Topic** | Logger name (`com.acme.payments.Refunder`) | Present but *hierarchical* rather than flat, and used for level resolution rather than routing to independent consumers |
| **Channel** | Appender: console, file, syslog, HTTP collector | Full-strength, and the plural is the point |
| **Subscription** | Static configuration binding logger-name prefixes to appenders | No durable registration, no runtime subscriber lifecycle, no per-subscriber cursor — appenders are wired at configuration load |
| **Delivery** | One `append()` call | Present, but not recorded. There is no `delivery_attempts` row per line |
| **Acknowledgment** | *Absent* | A `write()` returning is not an ack; the collector never confirms |
| **Retry / DLQ** | *Absent* (one bounded fallback sink) | Retrying a log line reorders the log and risks unbounded memory during the exact incident the log is needed for |
| **Ordering** | Per-thread, best-effort global | Guaranteed within a thread; across threads only by arrival timestamp |
| **Idempotency** | Not required | Writes are append-only text; a duplicated line is cosmetic, not corrupting |

The delivery guarantee is therefore **at-most-once**, and this is a deliberate choice rather than an oversight. The alternative — durable, acknowledged, retried log delivery — is a different product: that product is the [Distributed Event Bus](../07-distributed-event-bus/README.md), and its per-record cost is three to five orders of magnitude higher. A logger that guarantees delivery must block the caller until the record is durable, which means an application's request latency becomes a function of its log collector's availability. That trade is unacceptable for telemetry and mandatory for payments; recognizing which side of that line a given stream sits on is the actual skill.

One nuance saves the design from being cavalier: at-most-once applies to *transport*, not to *decision*. The framework guarantees that the level decision is made deterministically and that a failure in one Channel never suppresses the others. Losing the last 4 KB of a buffered file on `kill -9` is acceptable; silently dropping every `ERROR` because a network appender's socket is wedged is not.

### Level resolution over a name hierarchy

Logger names form a dotted hierarchy, and the effective level of a logger is the nearest configured ancestor's level. This is the only interesting piece of "routing" logic in the whole system.

```mermaid
flowchart TD
    R["root = INFO"] --> A["com = (inherit)"]
    A --> B["com.acme = (inherit)"]
    B --> C["com.acme.payments = DEBUG"]
    B --> D["com.acme.web = (inherit)"]
    C --> E["com.acme.payments.Refunder<br/>effective = DEBUG"]
    D --> F["com.acme.web.AuthFilter<br/>effective = INFO"]
```

Walking the hierarchy on every call would be catastrophic for the hot path, so resolution is computed once per logger instance and cached in a field. Reconfiguration bumps a global `configVersion`; each logger compares its cached version on entry and re-resolves only when stale. That comparison is a plain `int` read against a `volatile` field — the cost the hot path can afford, and the mechanism that makes runtime reconfiguration free in the steady state.

### The write path

```mermaid
flowchart TD
    CALL["log.debug(&quot;refund {} failed&quot;, id)"] --> GATE{"level >= effectiveLevel?"}
    GATE -- no --> EXIT["return — no LogEvent allocated,<br/>no string formatting, no timestamp"]
    GATE -- yes --> CTX["Capture timestamp, thread,<br/>MDC snapshot"]
    CTX --> EV["Construct immutable LogEvent"]
    EV --> MODE{"async?"}
    MODE -- no --> CHAIN["Appender chain, caller thread"]
    MODE -- yes --> Q["Offer to bounded ring buffer"]
    Q --> FULL{"queue full?"}
    FULL -- no --> ACK["return to caller"]
    FULL -- yes --> POL["OverflowPolicy:<br/>DROP / BLOCK / DROP_LOWEST"]
    Q --> W["Consumer thread drains batch"]
    W --> CHAIN
    CHAIN --> C1["ConsoleAppender ≥ WARN"]
    C1 --> C2["FileAppender ≥ INFO"]
    C2 --> C3["HttpAppender ≥ ERROR"]
```

Two filter tiers appear, and both are load-bearing for different reasons — the logger-level gate exists to avoid *allocation*, the per-appender gate exists to decide *destination*. [Chain of Responsibility](../../part-5-design-patterns/03-chain-of-responsibility/README.md) establishes this as a pipeline chain, not a dispatch chain: every appender is visited, and a non-matching appender must still forward.

The gate must be checked before argument evaluation, which is why the API takes a template plus varargs rather than a pre-concatenated `String`. `log.debug("state=" + expensiveDump())` pays full cost even when disabled; `log.debug("state={}", supplier)` does not.

The happy path, in the async configuration, shows how little the caller pays and where the actual work happens:

```mermaid
sequenceDiagram
    participant App as Caller thread
    participant L as Logger
    participant Q as Ring buffer
    participant W as Consumer thread
    participant C as ConsoleAppender
    participant F as FileAppender
    participant H as HttpAppender
    App->>L: error("refund {} failed", id)
    L->>L: isEnabled(ERROR) — cached level, one compare
    L->>L: construct LogEvent (timestamp, thread, MDC copy)
    L->>Q: offer(event)
    Q-->>L: accepted
    L-->>App: return (caller resumes; no I/O performed)
    W->>Q: poll + drainTo(batch, 512)
    Q-->>W: 128 events
    W->>C: handle(event) — threshold WARN, passes
    C->>C: TextFormatter.format, write stdout
    C->>F: next.handle(event) — threshold INFO, passes
    F->>F: JsonFormatter.format, append to rolling file
    F->>H: next.handle(event) — threshold ERROR, passes
    H->>H: JsonFormatter.format, buffer into batch
    Note over H: batch flushed to the collector<br/>on size (1 MB) or age (200 ms)
    W->>Q: drain next batch
```

Rendering happens three times, once per appender, because each appender has its own `Formatter` — the console writes colorized text while the file and collector receive JSON. This is intentional duplication: caching a single rendered string would force all destinations to share one format, which is exactly the coupling `Formatter` exists to remove.

### Overflow: the only honest choices

An async logger's bounded queue is a [backpressure](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md) problem in miniature, and the answer must be picked per stream rather than globally.

| Policy | Behaviour when full | Correct for |
|---|---|---|
| `DROP_NEWEST` | Discard the incoming record, increment a dropped counter | High-volume `DEBUG`/`INFO` telemetry |
| `DROP_LOWEST` | Evict the lowest-severity queued record to make room | Mixed streams where `ERROR` must survive a `DEBUG` flood |
| `BLOCK` | Park the caller until space frees | `FATAL`, audit records, anything with a compliance obligation |
| `SYNC_FALLBACK` | Caller writes directly, bypassing the queue | Crash paths, where the queue's consumer may never run again |

An unbounded queue is not on this list. It converts a logging burst into an `OutOfMemoryError`, which kills the process during the incident that produced the burst — the worst possible failure mode for an observability tool. The dropped-record counter is not optional either: an at-most-once system that cannot report how much it lost is unfalsifiable.

### Failure isolation and self-logging

Three failure classes matter, and each has a distinct answer.

```mermaid
sequenceDiagram
    participant App as Caller thread
    participant Q as Ring buffer
    participant W as Consumer thread
    participant F as FileAppender
    participant H as HttpAppender
    participant S as StatusLogger
    App->>Q: offer(LogEvent ERROR)
    App-->>App: returns immediately
    W->>Q: drain batch
    W->>F: append(event)
    F--xF: IOException — disk full
    F->>S: record once per 60s (rate-limited)
    Note over F,W: exception caught inside the appender;<br/>chain continues
    W->>H: append(event)
    H->>H: buffered, POST batch to collector
    H--xH: collector returns 503
    Note over H: circuit opens, records dropped,<br/>drop counter incremented
    W->>Q: drain next batch
```

Appender failure is caught inside the appender and never propagates: `handle()` is `final` and wraps `process()` in a try/catch, per the hardened [Template Method](../../part-5-design-patterns/06-template-method-pattern/README.md) shape. A framework that lets a full disk throw into a caller's `catch` block has turned telemetry into a source of outages.

Framework-internal errors go to a `StatusLogger` that writes to `stderr` and is *not* itself part of the appender chain. Logging the logging framework's failures through the logging framework is a guaranteed stack overflow or deadlock, and it is a real bug that ships regularly.

A wedged remote collector is handled with a [circuit breaker](../../part-5-design-patterns/10-circuit-breaker-pattern/README.md) plus a hard socket timeout. Retry is explicitly *not* used per record. Retrying reorders the stream, multiplies memory pressure exactly when the collector is struggling, and delays fresher records behind stale ones. The `HttpAppender` batches, tries once, and drops with a counter on failure — the collector-side gap is then visible as a metric rather than as a mystery.

### API surface

The public API is a library API, not REST — but a production framework also exposes a small management surface, and it must be authenticated because it can be used to change what an audited system records.

```
GET  /actuator/loggers                       -> { levels: [...], loggers: { name: {configured, effective} } }
GET  /actuator/loggers/{name}                -> { configuredLevel, effectiveLevel }
POST /actuator/loggers/{name}                { "configuredLevel": "DEBUG" }   -> 204
POST /actuator/loggers/{name}                { "configuredLevel": null }      -> 204  (revert to inherited)
GET  /actuator/logging/stats                 -> { queueDepth, dropped: {byPolicy}, appenders: [...] }
```

`POST` is idempotent — setting `DEBUG` twice yields one state — so no idempotency key is needed, consistent with the rules in [API Design](../../part-3-architecture/07-api-design/README.md). These endpoints must sit behind admin authorization: an unauthenticated level endpoint lets an attacker silence audit logging before acting, or flip the root logger to `TRACE` to induce a denial of service through log volume.

## Model / Design

```mermaid
classDiagram
    class Logger {
        -String name
        -LogLevel effectiveLevel
        -int configVersion
        -Appender chainHead
        +debug(String, Object...)
        +error(String, Throwable)
        +isEnabled(LogLevel) boolean
    }
    class LogEvent {
        <<record, immutable>>
        +Instant timestamp
        +LogLevel level
        +String loggerName
        +String threadName
        +String messageTemplate
        +Object[] args
        +Map~String,String~ context
        +Throwable throwable
    }
    class Appender {
        <<abstract>>
        -Appender next
        -LogLevel threshold
        -Formatter formatter
        +handle(LogEvent) final
        #shouldHandle(LogEvent) boolean
        #process(LogEvent) abstract
    }
    class Formatter {
        <<interface>>
        +format(LogEvent) String
    }
    class LoggerContext {
        -Map~String,Logger~ loggers
        -LevelResolver resolver
        -volatile int configVersion
        +getLogger(String) Logger
        +setLevel(String, LogLevel)
    }
    class AsyncDispatcher {
        -BlockingQueue~LogEvent~ queue
        -OverflowPolicy policy
        +offer(LogEvent)
    }
    LoggerContext "1" --> "*" Logger
    Logger --> LogEvent : creates
    Logger --> AsyncDispatcher : optional
    AsyncDispatcher --> Appender : drains to
    Appender --> Appender : next
    Appender --> Formatter
    Appender <|-- ConsoleAppender
    Appender <|-- FileAppender
    Appender <|-- HttpAppender
```

`Formatter` is where [Decorator](../../part-5-design-patterns/07-decorator-pattern/README.md) earns its place: `new GzipFormatter(new JsonFormatter(new ContextEnrichingFormatter(base)))` composes concerns without an inheritance explosion, and each appender holds its own composition — the file appender writes JSON while the console writes colorized text, from the same `LogEvent`.

### Concurrency model

| Element | Strategy |
|---|---|
| `LogEvent` | Immutable record; safely publishable across threads with no copying |
| Logger registry | `ConcurrentHashMap<String, Logger>` with `computeIfAbsent` |
| Level reads | Plain field read, validated against a `volatile int configVersion` |
| Level writes | Under a single reconfiguration lock, then a `configVersion` increment publishes it |
| Async handoff | `ArrayBlockingQueue` with `offer` (never `put`) except under `BLOCK` policy |
| Consumer | One daemon thread draining in batches with `drainTo(list, 512)` |
| `FileAppender` | Single-threaded by construction — only the consumer touches it, so no lock is needed at all |
| Rotation | Performed by the consumer thread between batches, never mid-record |
| MDC | `ThreadLocal<Map>` snapshotted (copied) at event creation |

The most important line in that table is the file appender's. In the async configuration the appender chain is confined to one thread, which eliminates the write lock that dominates a synchronous logger's cost under contention. Choosing async is therefore not only about removing I/O from the caller — it converts a contended resource into an uncontended one.

The MDC snapshot deserves emphasis: capturing the `ThreadLocal` map *by reference* means the appender reads it minutes later, on a different thread, after the request has moved on and mutated or cleared it. This produces log lines attributed to the wrong request id, which is a data-integrity bug in the observability system, not a cosmetic one. Copy at creation.

### Shutdown

Async logging introduces an ordering obligation at process exit: pending records must be flushed before the JVM dies, and a shutdown hook must run *after* application shutdown hooks so it captures their output. `AsyncDispatcher.close()` stops accepting, drains the remainder with a bounded deadline (typically a few seconds), flushes each appender, and reports on `stderr` how many records were abandoned. A logger that silently discards its buffer during shutdown loses exactly the records explaining why the process shut down.

## Code

```java
package com.handbook.events.logging;

public record LogEvent(
        Instant timestamp,
        LogLevel level,
        String loggerName,
        String threadName,
        String messageTemplate,
        Object[] args,
        Map<String, String> context,
        Throwable throwable
) {
    public String renderMessage() {
        return MessageFormatter.interpolate(messageTemplate, args);
    }
}

public enum LogLevel {
    TRACE, DEBUG, INFO, WARN, ERROR, FATAL;

    public boolean isAtLeast(LogLevel threshold) {
        return ordinal() >= threshold.ordinal();
    }
}
```

Rendering is deferred to the appender, not done at call time. If no appender passes its threshold, the interpolation never happens.

```java
public interface Formatter {
    String format(LogEvent event);
}

public abstract class Appender {

    private Appender next;
    protected final LogLevel threshold;
    protected final Formatter formatter;

    protected Appender(LogLevel threshold, Formatter formatter) {
        this.threshold = threshold;
        this.formatter = formatter;
    }

    public final Appender setNext(Appender next) {
        this.next = next;
        return next;
    }

    protected boolean shouldHandle(LogEvent event) {
        return event.level().isAtLeast(threshold);
    }

    protected abstract void process(LogEvent event);

    /** Traversal is final: a subclass cannot break the chain or leak an exception. */
    public final void handle(LogEvent event) {
        if (shouldHandle(event)) {
            try {
                process(event);
            } catch (Throwable t) {
                StatusLogger.appenderFailed(getClass().getSimpleName(), t);
            }
        }
        if (next != null) {
            next.handle(event);
        }
    }
}
```

```java
public final class Logger {

    private final String name;
    private final LoggerContext context;
    private final AsyncDispatcher dispatcher;   // null in sync mode
    private LogLevel effectiveLevel;
    private int seenConfigVersion;

    public boolean isEnabled(LogLevel level) {
        int current = context.configVersion();          // volatile read
        if (current != seenConfigVersion) {
            this.effectiveLevel = context.resolveLevel(name);
            this.seenConfigVersion = current;
        }
        return level.isAtLeast(effectiveLevel);
    }

    public void debug(String template, Object... args) {
        log(LogLevel.DEBUG, template, args, null);
    }

    public void error(String template, Throwable t, Object... args) {
        log(LogLevel.ERROR, template, args, t);
    }

    private void log(LogLevel level, String template, Object[] args, Throwable t) {
        if (!isEnabled(level)) {
            return;                                     // the hot path: one compare, one branch
        }
        LogEvent event = new LogEvent(
                Instant.now(), level, name, Thread.currentThread().getName(),
                template, args, Mdc.snapshot(), t);

        if (dispatcher == null || level == LogLevel.FATAL) {
            context.chainHead().handle(event);          // FATAL is always synchronous
        } else {
            dispatcher.offer(event);
        }
    }
}
```

`FATAL` bypassing the async path is a small detail with outsized value: the records describing a process's death must be written by the dying thread, because the consumer thread may never be scheduled again.

```java
public final class AsyncDispatcher implements AutoCloseable {

    private final BlockingQueue<LogEvent> queue;
    private final OverflowPolicy policy;
    private final Appender chainHead;
    private final AtomicLong dropped = new AtomicLong();
    private final Thread consumer;

    public void offer(LogEvent event) {
        if (queue.offer(event)) {
            return;
        }
        switch (policy) {
            case DROP_NEWEST -> dropped.incrementAndGet();
            case DROP_LOWEST -> {
                if (!evictLowerSeverityThan(event.level()) || !queue.offer(event)) {
                    dropped.incrementAndGet();
                }
            }
            case BLOCK -> {
                try {
                    queue.put(event);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    dropped.incrementAndGet();
                }
            }
            case SYNC_FALLBACK -> chainHead.handle(event);
        }
    }

    private void drainLoop() {
        List<LogEvent> batch = new ArrayList<>(512);
        while (running) {
            try {
                LogEvent first = queue.poll(200, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                batch.add(first);
                queue.drainTo(batch, 511);
                batch.forEach(chainHead::handle);       // per-appender isolation inside handle()
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } finally {
                batch.clear();
            }
        }
    }
}
```

Spring wiring keeps configuration declarative and lets the management endpoint mutate levels at runtime:

```java
@Configuration
public class LoggingConfig {

    @Bean
    LoggerContext loggerContext(LoggingProperties props) {
        Appender console = new ConsoleAppender(LogLevel.WARN, new TextFormatter());
        Appender file = new FileAppender(LogLevel.INFO, new JsonFormatter(), props.file());
        Appender http = new HttpAppender(LogLevel.ERROR, new JsonFormatter(), props.collector());
        console.setNext(file).setNext(http);
        return new LoggerContext(console, props.levels(), props.overflowPolicy());
    }
}

@RestController
@RequestMapping("/actuator/loggers")
@PreAuthorize("hasRole('ADMIN')")
class LoggerAdminController {

    private final LoggerContext context;

    LoggerAdminController(LoggerContext context) { this.context = context; }

    @PostMapping("/{name}")
    ResponseEntity<Void> setLevel(@PathVariable String name,
                                  @RequestBody @Valid LevelChangeRequest body) {
        context.setLevel(name, body.configuredLevel());   // null reverts to inherited
        return ResponseEntity.noContent().build();
    }
}

record LevelChangeRequest(LogLevel configuredLevel) { }
```

## Database

A logging framework does not persist per-record state — that is the whole point, and adding a row per log line would make the logger slower than the code it observes. Two things *are* durably stored: the configuration that drives level resolution, and an audit trail of who changed it.

```sql
CREATE TABLE logger_level_config (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    logger_name       TEXT NOT NULL,                  -- '' denotes root
    configured_level  VARCHAR(8) NOT NULL
                          CHECK (configured_level IN ('TRACE','DEBUG','INFO','WARN','ERROR','FATAL')),
    environment       VARCHAR(32) NOT NULL,
    version           INT NOT NULL DEFAULT 1,         -- optimistic locking
    deleted_at        TIMESTAMPTZ,                    -- soft delete = revert to inherited
    updated_by        TEXT NOT NULL,
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (environment, logger_name)
);

-- Prefix scan for hierarchy resolution: 'com.acme.payments.Refunder' must find
-- the longest configured ancestor, so ordering by name and scanning is enough.
CREATE INDEX idx_logger_config_lookup
    ON logger_level_config (environment, logger_name)
    WHERE deleted_at IS NULL;

CREATE TABLE appender_config (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    environment    VARCHAR(32) NOT NULL,
    appender_name  TEXT NOT NULL,
    appender_type  VARCHAR(32) NOT NULL
                       CHECK (appender_type IN ('CONSOLE','FILE','SYSLOG','HTTP')),
    threshold      VARCHAR(8) NOT NULL,
    formatter      VARCHAR(32) NOT NULL,
    position       INT NOT NULL,                      -- chain order
    enabled        BOOLEAN NOT NULL DEFAULT true,
    settings       JSONB NOT NULL DEFAULT '{}'::jsonb,
    UNIQUE (environment, appender_name),
    UNIQUE (environment, position)
);

CREATE TABLE logger_config_audit (
    id            BIGSERIAL PRIMARY KEY,
    logger_name   TEXT NOT NULL,
    environment   VARCHAR(32) NOT NULL,
    old_level     VARCHAR(8),
    new_level     VARCHAR(8),
    changed_by    TEXT NOT NULL,
    changed_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    reason        TEXT
);

CREATE INDEX idx_logger_audit_recent ON logger_config_audit (changed_at DESC);
```

The `UNIQUE (environment, position)` constraint mirrors the reasoning in [Chain of Responsibility](../../part-5-design-patterns/03-chain-of-responsibility/README.md): duplicate positions make chain order nondeterministic across restarts, producing an intermittent "logs appear in the wrong file" bug that is nearly impossible to reproduce.

Sample queries:

```sql
-- Resolve the effective level for a logger name (longest configured prefix wins).
SELECT logger_name, configured_level
FROM   logger_level_config
WHERE  environment = 'prod'
  AND  deleted_at IS NULL
  AND  ($1 = logger_name OR $1 LIKE logger_name || '.%' OR logger_name = '')
ORDER BY length(logger_name) DESC
LIMIT 1;

-- Debug levels left enabled in production for more than a day — a common cost leak.
SELECT logger_name, updated_by, updated_at
FROM   logger_level_config
WHERE  environment = 'prod'
  AND  deleted_at IS NULL
  AND  configured_level IN ('TRACE','DEBUG')
  AND  updated_at < now() - interval '1 day';
```

Audit is a separate append-only table rather than a `version` history on the config row because the questions differ: the config table answers "what is the level now" on every startup, while the audit table answers "who silenced the payments logger last Tuesday" during an incident review. Mixing them makes the hot lookup scan dead rows.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Delivery guarantee | At-least-once with acks | At-most-once, fire-and-forget | At-most-once. Acked logging couples request latency to collector availability |
| Sync vs async | Caller writes | Bounded queue + consumer thread | Async by default, sync for `FATAL` and tests |
| Queue bound | Unbounded | Bounded with an overflow policy | Bounded. Unbounded turns a log burst into an OOM during an incident |
| Chain semantics | First match wins | All appenders visited | All visited — a WARN belongs in console *and* file |
| Appender failure | Propagate | Catch, count, continue | Catch. Telemetry must never break the application |
| Retry on collector failure | Per-record retry with backoff | Batch once, drop, count | Drop and count. Retry reorders the stream and inflates memory when the collector is weakest |
| Level lookup | Walk hierarchy per call | Cache + `configVersion` invalidation | Cache. Hierarchy walking on the hot path is unaffordable |
| Message assembly | Concatenate at call site | Template + deferred interpolation | Template. Concatenation defeats the disabled-call optimization |
| MDC capture | Reference the `ThreadLocal` map | Copy at event creation | Copy. Otherwise records are attributed to the wrong request |
| Structured output | Text only | JSON per appender via `Formatter` | JSON to machine sinks, text to console; one `LogEvent`, two formatters |

### Scaling

Scaling a logger is scaling a *write path*, not a fleet. The bottlenecks appear in a predictable order.

The first is allocation. At a million events per second, per-event garbage dominates, and the answer is object reuse — a pre-allocated ring of mutable event slots (the Log4j2/LMAX approach) rather than a fresh record per call. This trades immutability for throughput and should only be taken when profiling demands it, because a reused event that escapes the consumer thread is a genuinely nasty bug.

The second is queue handoff. `ArrayBlockingQueue` uses a single lock; under heavy multi-producer contention a `Disruptor`-style ring buffer with per-producer sequence claims removes it. This is the single largest structural win available and the reason async frameworks converge on ring buffers.

The third is the sink. A local file absorbs on the order of hundreds of megabytes per second; a remote collector will not, so `HttpAppender` must batch (typically 1–5 MB or 200 ms, whichever comes first), compress, and shed under pressure. Sampling belongs here too: keeping 1 % of `INFO` while keeping 100 % of `ERROR` cuts volume by orders of magnitude with almost no diagnostic loss, and it is the correct lever to reach for before scaling the collector.

Across a fleet, per-node volume matters more than node count, and the aggregate ingestion tier is the [Distributed Event Bus](../07-distributed-event-bus/README.md) problem, not this one.

### Extensions

Sampling and rate limiting per logger name (`ERROR` storms from a single hot line are the dominant cost anomaly) is the highest-value addition, and it composes as one more appender in the chain. Dynamic per-request `TRACE` — a debug flag propagated in a trace header that raises the effective level for one request — is the second: it gives near-zero steady-state cost with full detail on demand, and it requires level resolution to consult a request-scoped override before the cached field.

Beyond that: tail sampling driven by outcome (keep all records for requests that errored or exceeded a latency threshold, discard the rest) requires buffering per trace id and is where a logging framework starts to become a tracing system; and a durable spillover appender that writes to a local segment file when the collector circuit is open, replayed on recovery, is the one place where a limited form of Retry is justified — it is bounded on disk rather than in memory, so a burst cannot kill the process.

## Interview Angle

- Volunteering that this is at-most-once *by design*, and naming what would change if the requirement were at-least-once (durable buffer, acks, ordering loss on retry, caller latency coupling), is the answer that separates a candidate who understands delivery guarantees from one who has memorized them.
- The disabled-call cost argument — template plus varargs so nothing is evaluated, level cached rather than resolved — is a concrete performance insight most candidates miss entirely.
- Expect "what if the log destination is down?" The wrong answers are retry-forever and unbounded buffering. The right answer names a bounded queue, an explicit overflow policy, a circuit breaker, and a dropped-record counter.
- Per-appender failure isolation, justified with "a full local disk must not stop error telemetry from reaching the collector," is a short, high-signal point.
- If asked to make logging asynchronous, mention the two non-obvious consequences: a shutdown flush hook, and copying the MDC at event creation because the consumer reads it on another thread later.
- Recognizing the logger-name hierarchy as a Topic hierarchy — not a flat Topic namespace — connects this chapter to [Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md) and shows the chain is being applied rather than recited.

## Key Takeaways

- A logging framework instantiates only `Event → Channel → Delivery`. Subscription is static configuration, Acknowledgment and DLQ are absent, and the resulting guarantee is at-most-once by deliberate choice.
- Two filter tiers exist for two different reasons: the logger-level gate avoids allocation, the per-appender threshold selects destinations.
- The appender chain is a pipeline (all visited), each appender's failure is caught locally, and framework-internal errors go to a separate `StatusLogger` — never back through the chain.
- Async logging requires a *bounded* queue with an explicit overflow policy, a dropped-record counter, a shutdown flush, and a copied MDC snapshot.
- Retrying individual log records is the wrong instinct: it reorders the stream and grows memory precisely when the sink is weakest. Batch, try once, drop, and count.
- Level resolution walks a name hierarchy but is cached per logger and invalidated by a `configVersion` bump, so runtime reconfiguration costs nothing in steady state.
- Nothing per-record is persisted; the database holds level configuration, appender chain order, and an audit trail of level changes.
- Next: [In-Process Pub-Sub Library](../02-in-process-pubsub-library/README.md) adds the Subscription link back — dynamic, runtime-managed Subscribers — while still living inside a single process.
