# IoT Sensor Event Pipeline

> Five million devices with unreliable clocks and intermittent connectivity publish into a pipeline that must never block them, must tolerate a device flushing six hours of buffered readings at once, and must shed load rather than fall over.

**Depends on:** [Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md), [Clock Drift and Event Ordering](../../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md), [Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), [Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md), [Distributed Event Bus](../07-distributed-event-bus/README.md), [Event Models](../../part-1-foundations/04-event-models/README.md)
**Used by:** [Stock Price Alert System](../11-stock-price-alert-system/README.md), [Generic Notification Engine](../12-generic-notification-engine/README.md)

## Core Idea

Telemetry inverts the Fan-out problem. Every other case study in this book multiplies one Event into many Deliveries; here millions of Publishers converge onto a handful of Subscribers — high Fan-in, narrow Fan-out. That inversion moves every hard problem to the ingestion edge: admission control, Deduplication of device-side retries, and reconciling event time against arrival time when a device's clock is wrong by hours and its network drops for a day.

## Concept

### Requirements

| # | Requirement |
|---|---|
| F1 | 5 000 000 devices publish readings for one or more metrics; nominal 1 reading per 10 s per device |
| F2 | Devices buffer locally when disconnected and flush on reconnect, out of order relative to live traffic |
| F3 | At-least-once ingestion with Deduplication, so a device-side retry does not double-count |
| F4 | Per-metric tumbling 1-minute aggregates (count, min, max, sum, p95) per device and per device group |
| F5 | Late readings within a bounded lateness window correct the affected aggregate; beyond it they are archived, not silently dropped |
| F6 | Alarm-class readings (`sensor_fault`, threshold breaches) are never shed, even under overload |
| F7 | Under sustained overload the pipeline sheds routine telemetry with an explicit, observable policy |
| F8 | Raw readings are queryable for 30 days; rollups retained for 2 years |

Non-functional: sustained 500 000 readings/s with 4× burst headroom for reconnect storms, ingest p99 acknowledgment under 50 ms, aggregate visible within 90 s of window close, zero loss of alarm-class Events.

### The shape of the traffic is the design constraint

Nominal load is 500 000 readings/s. But after a regional network partition heals, two million devices reconnect and flush their buffers simultaneously. The instantaneous rate can exceed nominal by an order of magnitude, and every one of those readings has an event time in the past.

```mermaid
flowchart LR
    subgraph EDGE[Edge - millions of publishers]
        D1[Device buffer]
        D2[Device buffer]
        D3[Device buffer]
    end
    D1 -->|MQTT QoS1 batch| GW[Ingest gateway<br/>auth, schema, admission control]
    D2 -->|HTTPS batch| GW
    D3 -->|MQTT QoS1| GW
    GW -->|shed / throttle| REJ["429 + Retry-After<br/>device keeps buffering"]
    GW --> BUS[(Topic telemetry.raw<br/>partition key = device_id)]
    BUS --> ARCH["Consumer group: archiver<br/>batched COPY to raw store"]
    BUS --> AGGR["Consumer group: aggregator<br/>windowed state per device"]
    BUS --> ALRM["Consumer group: alarm evaluator"]
    AGGR --> ROLL[(reading_windows)]
    ALRM --> NOTIF[Notification engine]
    AGGR -.->|beyond lateness| LATE[(late_arrivals)]
```

Three consumer groups with sharply different cost profiles share one Topic: the archiver is I/O-bound and batches aggressively, the aggregator is memory-bound and holds window state, the alarm evaluator is latency-critical and tiny. Separating them means a slow archiver cannot delay an alarm — the reason a single "process telemetry" consumer is the wrong first design.

Partitioning by `device_id` gives per-device Ordering, which is exactly the scope needed: readings from one sensor must be processed in sequence, readings from different sensors are independent.

### Three timestamps, none of which is optional

The single most common defect in telemetry systems is having one timestamp column.

| Timestamp | Source | Trustworthy for | Failure mode |
|---|---|---|---|
| `device_time` | Device RTC | Nothing on its own | Drifts, resets to epoch on battery loss, may be years off |
| `device_seq` | Device monotonic counter | Per-device Ordering and Deduplication | Resets on firmware reflash |
| `received_at` | Gateway clock (NTP-synced) | Partitioning, retention, SLAs | Not the time the phenomenon occurred |

`device_seq` is the load-bearing field. It is monotonic per device by construction, survives clock resets, and is regenerated identically on a device-side retry — which makes `(device_id, device_seq)` a natural idempotency key requiring no coordination with the device and no server-assigned id. This is the "deterministic business identity" option from [Failure Recovery and Idempotency](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md), and here it is strictly better than a UUID, because a device that reboots mid-transmission cannot remember a UUID it generated but can remember its counter.

Clock correction happens once, at the gateway: the device reports `device_time` and the gateway computes a per-device `clock_offset` from the observed relationship between `device_seq` progression and `received_at`, storing corrected event time as `event_time = device_time + clock_offset`. The reasoning for correcting at a single trusted boundary rather than downstream is in [Clock Drift and Event Ordering](../../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md); the practical consequence is that every consumer downstream can treat `event_time` as comparable across devices.

### Backpressure as a layered contract

Backpressure in this pipeline is not one mechanism but a chain, and each layer's job is to make the layer above it slow down rather than to absorb the excess.

```mermaid
flowchart TD
    A["Layer 1 - Device<br/>local buffer + exponential backoff on 429"] --> B
    B["Layer 2 - Gateway<br/>per-device token bucket, global admission control"] --> C
    C["Layer 3 - Broker<br/>lag grows, no Publisher blocking"] --> D
    D["Layer 4 - Consumer<br/>bounded queues, batch size, pause partition"]
    D -->|lag over threshold| B
    B -->|429 Retry-After| A
```

The critical property is that Layer 1 has durable storage. A device with a 24-hour flash buffer means the gateway can reject aggressively and lose nothing — the Backpressure signal propagates all the way to a component that can hold the data. Systems without device-side buffering have no honest Backpressure option and must either over-provision permanently or drop.

Layer 4 pushing a signal back to Layer 2 closes the loop: when aggregator lag exceeds a threshold, the gateway tightens admission before the broker's retention window becomes the thing that deletes unread data.

### Load shedding with priority classes

When admission control must reject, *what* it rejects is a product decision encoded in the schema:

| Class | Examples | Shed policy |
|---|---|---|
| `ALARM` | `sensor_fault`, threshold breach, tamper | Never shed. Admitted even at 100% of budget |
| `STATE_CHANGE` | `door_opened`, `pump_started` | Shed only above 95% budget; each Event is semantically unique |
| `TELEMETRY` | Periodic temperature, humidity | Downsample first (accept 1 in N), then shed |
| `DIAGNOSTIC` | Debug traces, signal strength | Shed first |

Downsampling before shedding is the key refinement. A 1-in-10 sample of temperature readings still produces a usable minute-aggregate with a wider confidence interval, whereas rejecting the batch outright leaves a hole. Load shedding for telemetry is a graceful degradation of *resolution*, not of coverage — the distinction that separates a designed policy from a queue overflow, as argued in [Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md).

Shedding decisions are themselves recorded as counters per device group, because "the graph flatlined" must be distinguishable from "we shed 90% of that device group's readings for 4 minutes."

### Windowed aggregation with watermarks

Aggregation is per `(device_id, metric, window_start)` over tumbling 1-minute windows keyed on corrected `event_time`. The question is when a window may be closed and emitted, given that a late reading might still arrive.

```mermaid
stateDiagram-v2
    [*] --> OPEN : first reading in window
    OPEN --> OPEN : reading accumulated
    OPEN --> CLOSED : watermark passes window_end
    CLOSED --> CORRECTING : late reading within allowed lateness
    CORRECTING --> CLOSED : aggregate recomputed and re-emitted
    CLOSED --> SEALED : allowed lateness elapsed
    SEALED --> [*] : rolled up, state evicted
    OPEN --> SEALED : window abandoned, device offline past lateness
```

The watermark is the aggregator's belief about how far event time has progressed: `watermark = max(event_time seen on this partition) - allowedOutOfOrderness`. When the watermark passes `window_end`, the window closes and emits.

Allowed lateness is a separate, much larger bound — 15 minutes here — during which a late reading reopens the window, recomputes, and re-emits a *correction*. Because the emitted aggregate is an idempotent upsert keyed on `(device_id, metric, window_start)` with a version counter, a correction is a normal write, not a special path. Downstream consumers see the newest version and are told, via the version, that the value changed.

Beyond allowed lateness, state has been evicted and the reading is written to `late_arrivals` and counted. It is never silently discarded: an unexplained gap in a metric is an operational incident, and a nonzero `late_arrivals` rate is the evidence that resolves it.

The reconnect flush interacts with watermarks in a way worth stating explicitly. A device flushing six hours of buffered readings emits event times far *behind* the partition watermark, so those readings are late for hundreds of windows at once. Handling them by reopening state is impossible — the state does not exist. They are instead routed to a **backfill path**: written to the raw store, then aggregated by a batch job that recomputes affected windows directly from raw data. Two aggregation paths, streaming and backfill, converging on the same idempotent upsert. This is a lambda-architecture split, adopted here not for fashion but because a six-hour-late batch genuinely cannot be handled by a streaming operator with bounded memory.

### Happy path

```mermaid
sequenceDiagram
    participant D as Device 88291
    participant GW as Ingest gateway
    participant BUS as Topic telemetry.raw
    participant AG as Aggregator (partition 12)
    participant RS as reading_windows
    participant AR as Archiver

    D->>GW: PUBLISH batch [seq 4401..4410] QoS1
    GW->>GW: authenticate device cert, validate schema
    GW->>GW: admission check: class TELEMETRY, 62% budget - accept
    GW->>GW: event_time = device_time + clock_offset(88291)
    GW->>BUS: append batch (key = 88291)
    GW-->>D: PUBACK (device clears its buffer)
    BUS->>AG: deliver in seq order
    AG->>AG: dedup (device_id, device_seq) against window set
    AG->>AG: accumulate into window 10:23:00
    AG->>AG: watermark passes 10:24:00
    AG->>RS: upsert aggregate (device, metric, 10:23:00) version=1
    BUS->>AR: deliver same batch (independent group)
    AR->>AR: buffer 10k rows, then COPY
```

`PUBACK` is sent after the append to the bus, not after aggregation. The device's contract is durability at the boundary, and making the device wait for aggregation would couple 5 million device connections to the slowest consumer.

### Failure paths

The reconnect storm is the failure that defines the system:

```mermaid
sequenceDiagram
    participant D as 2M devices reconnecting
    participant GW as Ingest gateway
    participant AC as Admission controller
    participant BUS as Topic
    participant AG as Aggregator
    participant BF as Backfill job

    D->>GW: flush 6h buffers - 4M readings/s offered
    GW->>AC: admission check
    AC->>AC: global budget exceeded; ALARM pass, TELEMETRY downsample 1:5
    AC-->>GW: partial accept
    GW-->>D: 429 Retry-After 30s for rejected batches
    Note over D: devices keep buffering, retry with jitter
    GW->>BUS: append accepted readings
    BUS->>AG: deliver - event_time 6h behind watermark
    AG->>AG: beyond allowed lateness - no window state
    AG->>BF: emit backfill marker (device, affected window range)
    BF->>BF: recompute windows from raw store
    BF->>BF: idempotent upsert, version++
```

Everything here is a designed path, not an incident: devices retry with jitter, alarms bypass shedding, telemetry loses resolution temporarily, and the historical windows are corrected by the backfill job. What is *not* acceptable and does not happen: the gateway accepting everything and running out of memory, or the broker's retention silently deleting unread data.

Other failures:

- **Device firmware reflash resets `device_seq` to 0.** The dedup key `(device_id, device_seq)` would collide with historical readings. The schema therefore includes a `boot_id` — incremented on every boot and persisted — making the real key `(device_id, boot_id, device_seq)`. A missing `boot_id` is a rejected schema at the gateway, not a downstream mystery.
- **Device clock reports year 1970.** The gateway's clock-correction step detects an offset beyond a sanity bound and flags the device, using `received_at` as the event time with a `clock_untrusted` marker. Aggregates over flagged devices are still produced; consumers can filter them. Rejecting the reading would lose real sensor data because of a battery fault.
- **Duplicate batch after a lost `PUBACK`.** MQTT QoS 1 is at-least-once by definition. The dedup set in the aggregator absorbs it, and the archiver's `ON CONFLICT DO NOTHING` on the unique key absorbs it independently — each consumer group deduplicates on its own, because the dedup scope is `(key, consumerGroup)`, never global.
- **Aggregator crash with in-memory window state.** Windows are rebuilt by replaying from the last committed offset; because the bus is a replayable log and the aggregate upsert is idempotent, the recomputed windows converge on identical values. This is the concrete reason a log-based broker rather than a destructive queue is required for this workload.
- **Schema violation from a bad firmware release.** Rejected at the gateway with a `400` and counted per firmware version, so a rollout is caught in minutes. Malformed Events reaching the bus would poison the aggregator; validating at the edge keeps the invariant in one place.
- **A single device emitting 10 000 readings/s.** A per-device token bucket caps it. Without one, a malfunctioning device saturates its partition and delays every other device hashed to it — the noisy-neighbour failure that partition-level isolation alone does not prevent.

### APIs

| Endpoint / topic | Behaviour |
|---|---|
| `MQTT publish telemetry/{deviceId}` | QoS 1, batched payload. Mutual-TLS device certificate identity |
| `POST /v1/telemetry/batch` | HTTPS fallback for constrained devices. Body is an array of readings; `202` with per-reading accept/reject; `429` with `Retry-After` when shed |
| `GET /v1/devices/{id}/readings?from=&to=&metric=` | Raw readings, cursor-paginated on `(received_at, device_seq)` |
| `GET /v1/devices/{id}/windows?metric=&from=&to=&resolution=1m\|1h\|1d` | Aggregates; `resolution` selects the rollup tier |
| `GET /v1/devices/{id}/health` | Last seen, clock offset, shed rate, late-arrival count — the per-device debugging view |
| `POST /v1/admin/backfill` | Recompute windows for a device and range; idempotent, returns a job id |

The batch endpoint returning per-reading outcomes rather than a single status is deliberate: partial acceptance is the normal case under shedding, and a device needs to know exactly which readings to retain in its buffer.

## Model / Design

```mermaid
classDiagram
    class Reading {
        +String deviceId
        +int bootId
        +long deviceSeq
        +String metric
        +double value
        +Instant deviceTime
        +Instant eventTime
        +Instant receivedAt
        +PriorityClass priorityClass
        +String dedupKey()
    }
    class AdmissionController {
        +AdmissionDecision admit(Reading, LoadState)
    }
    class ClockCorrector {
        +Instant correct(String deviceId, Instant deviceTime, Instant receivedAt)
    }
    class WindowKey {
        +String deviceId
        +String metric
        +Instant windowStart
    }
    class WindowState {
        +long count
        +double min
        +double max
        +double sum
        +TDigest sketch
        +LongOpenHashSet seenSeqs
        +int version
        +accumulate(Reading)
    }
    class WindowedAggregator {
        +onReading(Reading)
        +onWatermark(Instant)
        +emit(WindowKey, WindowState)
    }
    class BackfillCoordinator {
        +recompute(String deviceId, Instant from, Instant to)
    }
    Reading --> AdmissionController
    Reading --> ClockCorrector
    WindowKey --> WindowState
    WindowedAggregator --> WindowState
    WindowedAggregator --> BackfillCoordinator : beyond lateness
```

Concurrency model. Each aggregator instance owns a set of partitions and processes each partition on a single thread, so all window state for a `device_id` is touched by exactly one thread and needs no synchronisation. That is the reason to partition by `device_id`: it converts a concurrency problem into a partitioning problem. The archiver is the opposite — it is deliberately multi-threaded with bounded batch buffers, since inserts into a time-partitioned table have no cross-row dependencies and throughput comes from batch size. `p95` is computed from a t-digest sketch rather than retained samples because exact percentiles would require storing every value in window state, multiplying memory by the reading rate.

## Code

```java
package com.handbook.events.telemetry;

public record Reading(String deviceId, int bootId, long deviceSeq, String metric,
                      double value, Instant deviceTime, Instant eventTime,
                      Instant receivedAt, PriorityClass priorityClass, boolean clockUntrusted) {

    /** Natural idempotency key: regenerated identically by a device retry. */
    public String dedupKey() {
        return deviceId + ':' + bootId + ':' + deviceSeq;
    }

    public Instant windowStart(Duration size) {
        long millis = size.toMillis();
        return Instant.ofEpochMilli(eventTime.toEpochMilli() / millis * millis);
    }
}

public enum PriorityClass { ALARM, STATE_CHANGE, TELEMETRY, DIAGNOSTIC }
```

Admission control, where shedding policy lives as data rather than as scattered conditionals:

```java
@Component
public class AdmissionController {

    private final Map<PriorityClass, Double> shedThreshold = Map.of(
            PriorityClass.ALARM,        1.01,   // above 100%: never shed
            PriorityClass.STATE_CHANGE, 0.95,
            PriorityClass.TELEMETRY,    0.80,
            PriorityClass.DIAGNOSTIC,   0.60);

    private final RateLimiter perDevice;        // token bucket keyed by deviceId
    private final LoadStateSupplier load;       // global utilisation + consumer lag

    public AdmissionDecision admit(Reading reading) {
        if (!perDevice.tryAcquire(reading.deviceId())) {
            return AdmissionDecision.throttled(Duration.ofSeconds(10));   // noisy neighbour
        }
        double utilisation = load.utilisation();
        if (utilisation < shedThreshold.get(reading.priorityClass())) {
            return AdmissionDecision.accept();
        }
        // Degrade resolution before dropping coverage.
        if (reading.priorityClass() == PriorityClass.TELEMETRY
                && sampler.keep(reading.deviceId(), sampleRateFor(utilisation))) {
            return AdmissionDecision.accept();
        }
        metrics.shed(reading.priorityClass(), reading.deviceId());
        return AdmissionDecision.shed(Duration.ofSeconds(30));
    }
}
```

The windowed aggregator, single-threaded per partition:

```java
@Component
public class WindowedAggregator {

    private static final Duration WINDOW = Duration.ofMinutes(1);
    private static final Duration OUT_OF_ORDERNESS = Duration.ofSeconds(20);
    private static final Duration ALLOWED_LATENESS = Duration.ofMinutes(15);

    private final Map<WindowKey, WindowState> open = new HashMap<>();   // no locking: one thread
    private final WindowRepository windows;
    private final BackfillCoordinator backfill;
    private Instant watermark = Instant.MIN;

    public void onReading(Reading reading) {
        WindowKey key = new WindowKey(reading.deviceId(), reading.metric(), reading.windowStart(WINDOW));
        Instant windowEnd = key.windowStart().plus(WINDOW);

        if (windowEnd.plus(ALLOWED_LATENESS).isBefore(watermark)) {
            backfill.enqueue(reading);                  // reconnect flush: batch path
            windows.recordLateArrival(reading);
            return;
        }
        WindowState state = open.computeIfAbsent(key, k -> windows.loadOrNew(k));
        if (!state.accept(reading.deviceSeq())) {
            return;                                     // duplicate absorbed
        }
        state.accumulate(reading);
        advanceWatermark(reading.eventTime());
    }

    private void advanceWatermark(Instant eventTime) {
        Instant candidate = eventTime.minus(OUT_OF_ORDERNESS);
        if (candidate.isAfter(watermark)) {
            watermark = candidate;
            closeWindowsBefore(watermark);
        }
    }

    private void closeWindowsBefore(Instant bound) {
        open.entrySet().removeIf(entry -> {
            Instant end = entry.getKey().windowStart().plus(WINDOW);
            if (end.isAfter(bound)) return false;
            windows.upsert(entry.getKey(), entry.getValue());   // idempotent, version++
            return end.plus(ALLOWED_LATENESS).isBefore(bound);  // keep for corrections
        });
    }
}
```

`state.accept(deviceSeq)` is the Deduplication step, held in a per-window integer set rather than a database round trip. Bounding it to the window's own sequence range is what keeps memory proportional to the reading rate times the window size, instead of growing forever.

## Database

```sql
CREATE TABLE devices (
    id             VARCHAR(64) PRIMARY KEY,
    group_id       UUID        NOT NULL,
    firmware       VARCHAR(32) NOT NULL,
    boot_id        INT         NOT NULL DEFAULT 0,
    clock_offset_ms BIGINT     NOT NULL DEFAULT 0,
    clock_untrusted BOOLEAN    NOT NULL DEFAULT false,
    rate_limit_rps  INT        NOT NULL DEFAULT 5,
    last_seen_at    TIMESTAMPTZ,
    status          VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',   -- ACTIVE | QUARANTINED | RETIRED
    deleted_at      TIMESTAMPTZ
);
CREATE INDEX idx_devices_group    ON devices(group_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_devices_firmware ON devices(firmware);

-- Raw readings: append-only, range-partitioned daily, dropped after 30 days.
CREATE TABLE device_readings (
    device_id   VARCHAR(64) NOT NULL,
    boot_id     INT         NOT NULL,
    device_seq  BIGINT      NOT NULL,
    metric      VARCHAR(48) NOT NULL,
    value       DOUBLE PRECISION NOT NULL,
    event_time  TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    priority    VARCHAR(16) NOT NULL DEFAULT 'TELEMETRY',
    PRIMARY KEY (device_id, boot_id, device_seq, metric, received_at)
) PARTITION BY RANGE (received_at);

CREATE TABLE device_readings_2026_08_05 PARTITION OF device_readings
    FOR VALUES FROM ('2026-08-05') TO ('2026-08-06');

CREATE INDEX idx_readings_device_time ON device_readings(device_id, metric, event_time DESC);

-- Aggregates: idempotent upsert target for both streaming and backfill paths.
CREATE TABLE reading_windows (
    device_id    VARCHAR(64) NOT NULL,
    metric       VARCHAR(48) NOT NULL,
    window_start TIMESTAMPTZ NOT NULL,
    resolution   VARCHAR(8)  NOT NULL DEFAULT '1m',   -- 1m | 1h | 1d
    sample_count BIGINT      NOT NULL,
    min_value    DOUBLE PRECISION NOT NULL,
    max_value    DOUBLE PRECISION NOT NULL,
    sum_value    DOUBLE PRECISION NOT NULL,
    p95_value    DOUBLE PRECISION,
    shed_count   BIGINT      NOT NULL DEFAULT 0,
    version      INT         NOT NULL DEFAULT 1,
    source       VARCHAR(16) NOT NULL DEFAULT 'STREAM',  -- STREAM | BACKFILL
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (device_id, metric, resolution, window_start)
) PARTITION BY RANGE (window_start);

CREATE TABLE late_arrivals (
    id          UUID PRIMARY KEY,
    device_id   VARCHAR(64) NOT NULL,
    metric      VARCHAR(48) NOT NULL,
    event_time  TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lateness_ms BIGINT      NOT NULL,
    handled_by  VARCHAR(16) NOT NULL          -- BACKFILL | ARCHIVED_ONLY
);
CREATE INDEX idx_late_device ON late_arrivals(device_id, received_at DESC);

CREATE TABLE shed_counters (
    group_id     UUID        NOT NULL,
    priority     VARCHAR(16) NOT NULL,
    minute       TIMESTAMPTZ NOT NULL,
    shed_count   BIGINT      NOT NULL DEFAULT 0,
    accept_count BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (group_id, priority, minute)
);
```

Normalization notes. `device_readings` includes `received_at` in the primary key purely so the partition key is part of it, a PostgreSQL requirement for partitioned unique constraints; Deduplication correctness still comes from `(device_id, boot_id, device_seq, metric)` being unique within a day, which is guaranteed because a duplicate arrives within seconds of the original. `reading_windows` stores pre-aggregated `sum` and `count` rather than an average, so rollups from 1-minute to 1-hour to 1-day are exact recomputations rather than averages-of-averages. `shed_count` lives on the window itself so a consumer reading an aggregate can see it was computed from a shed sample — the aggregate is self-describing rather than silently misleading.

```sql
-- Idempotent aggregate upsert used by both the streaming and backfill paths.
INSERT INTO reading_windows (device_id, metric, window_start, resolution,
                             sample_count, min_value, max_value, sum_value, p95_value, source)
VALUES (:device, :metric, :windowStart, '1m', :count, :min, :max, :sum, :p95, :source)
ON CONFLICT (device_id, metric, resolution, window_start) DO UPDATE
   SET sample_count = EXCLUDED.sample_count,
       min_value    = EXCLUDED.min_value,
       max_value    = EXCLUDED.max_value,
       sum_value    = EXCLUDED.sum_value,
       p95_value    = EXCLUDED.p95_value,
       source       = EXCLUDED.source,
       version      = reading_windows.version + 1,
       updated_at   = now()
 WHERE EXCLUDED.sample_count >= reading_windows.sample_count;   -- corrections only add data

-- Hourly rollup: exact, because sum and count are stored.
INSERT INTO reading_windows (device_id, metric, window_start, resolution,
                             sample_count, min_value, max_value, sum_value)
SELECT device_id, metric, date_trunc('hour', window_start), '1h',
       sum(sample_count), min(min_value), max(max_value), sum(sum_value)
  FROM reading_windows
 WHERE resolution = '1m' AND window_start >= :from AND window_start < :to
 GROUP BY device_id, metric, date_trunc('hour', window_start)
ON CONFLICT (device_id, metric, resolution, window_start) DO UPDATE
   SET sample_count = EXCLUDED.sample_count, sum_value = EXCLUDED.sum_value,
       min_value = EXCLUDED.min_value, max_value = EXCLUDED.max_value,
       version = reading_windows.version + 1;

-- Retention: drop, never delete.
DROP TABLE device_readings_2026_07_06;

-- Per-device health view backing the debugging endpoint.
SELECT d.id, d.last_seen_at, d.clock_offset_ms, d.clock_untrusted,
       (SELECT count(*) FROM late_arrivals l
         WHERE l.device_id = d.id AND l.received_at > now() - INTERVAL '1 hour') AS late_last_hour
  FROM devices d WHERE d.id = :deviceId;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Delivery Guarantee | At-most-once (cheap) | At-least-once + Deduplication | At-least-once; alarm-class Events cannot be lost, and dedup by `device_seq` is nearly free |
| Idempotency key | Server-assigned UUID | `(device_id, boot_id, device_seq)` | Device-derived; a rebooting device cannot remember a UUID but can persist a counter |
| Event time source | Device clock | Device clock corrected at the gateway | Corrected at the gateway; raw device clocks are not comparable across devices |
| Untrusted clock | Reject the reading | Accept, flag, use `received_at` | Accept and flag; a dead RTC is not a reason to lose sensor data |
| Backpressure | Buffer in the gateway | Reject with `Retry-After` to a buffering device | Reject; the device has durable flash and is the only layer that can hold hours of data |
| Load shedding | Uniform drop | Priority classes plus downsampling | Priority classes; degrade resolution before coverage, and never shed alarms |
| Late data | Drop after window close | Bounded lateness with corrections, then backfill | Corrections plus backfill; silent gaps become production mysteries |
| Aggregation topology | Streaming only | Streaming plus batch backfill | Both; a six-hour-late flush cannot be handled by bounded streaming state |
| Storage | Raw only | Raw with tiered rollups | Rollups; 500k readings/s is 43 billion rows/day, and 2-year retention is only viable aggregated |
| Percentiles | Exact from samples | t-digest sketch | Sketch; exact percentiles make window memory proportional to the reading rate |
| Partition key | Device group | `device_id` | `device_id`; group keys create hot partitions and force locking in the aggregator |

Scaling. Partition count is sized to aggregator thread count with 3× headroom, since adding partitions later rehashes devices and temporarily splits window state — safe here only because the aggregate upsert is idempotent and backfill can repair the seam. The archiver scales with batch size and partition count on `device_readings`, not with more connections; `COPY` into a daily partition is an order of magnitude cheaper than row-wise inserts. Rollups collapse storage by roughly 60× per tier, which is what makes 2-year retention affordable. The gateway scales horizontally and statelessly except for the per-device token bucket, which lives in Redis keyed by `device_id`.

Extensions with a clean fit: edge aggregation, where the device sends 1-minute summaries instead of raw readings and the same window upsert accepts them with `source = 'EDGE'`; a reverse Channel for device commands, which is a Fan-out-of-one Notification problem and reuses the [multi-channel routing](../../part-3-architecture/06-multi-channel-routing/README.md) machinery; schema evolution enforced at the gateway with a registry so a bad firmware rollout is rejected at the edge; and anomaly detection as one more consumer group comparing live readings against the rollup baseline, publishing `anomaly_detected` Events that the [Stock Price Alert System](../11-stock-price-alert-system/README.md) threshold-matching design handles directly.

## Interview Angle

- Name the inversion first: high Fan-in, narrow Fan-out. Candidates who reach for Fan-out machinery here are solving the previous problem.
- The three-timestamp answer (`device_time`, `device_seq`, `received_at`) plus gateway clock correction is the single highest-signal contribution. One timestamp column is the tell of an inexperienced design.
- Expect "what happens when a million devices reconnect?" A complete answer covers priority-class shedding, downsampling before dropping, `429` to a device that buffers durably, and the backfill path for readings past allowed lateness.
- Deduplication by `(device_id, boot_id, device_seq)` — including why `boot_id` exists — demonstrates having thought about firmware reality rather than the happy path.
- Common wrong answer: dropping late data at window close. Bounded lateness with idempotent corrections, plus counting what falls beyond it, is what makes the dashboards trustworthy.

## Key Takeaways

- Telemetry is high Fan-in and narrow Fan-out; the hard problems live at the ingestion edge, not in Delivery multiplication.
- Carry three time-related fields — device clock, device monotonic sequence, gateway arrival — and correct the device clock once, at the gateway.
- `(device_id, boot_id, device_seq)` is a better idempotency key than any server-assigned id, because a rebooting device can reproduce it.
- Backpressure is a chain that terminates at the device's durable buffer; rejecting with `Retry-After` loses nothing and is the only honest option under overload.
- Shed by priority class and degrade resolution through downsampling before dropping coverage; never shed alarm-class Events, and always count what was shed.
- Windows close on a watermark, accept corrections within a bounded lateness, and hand anything later to a batch backfill path converging on the same idempotent upsert.
- Store `sum` and `count` rather than averages so rollups are exact recomputations, and implement retention with partition drops.
