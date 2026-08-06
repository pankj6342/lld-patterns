# Media Player Session

> The machine whose correctness the user can *see*: resuming at the wrong substate re-buffers a video, and losing three seconds of position is a support ticket.

**Depends on:** [State Models](../../part-1-foundations/04-state-models/README.md), [Guard](../../part-2-domain-model/05-guard/README.md), [Action](../../part-2-domain-model/07-action/README.md), [Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md), [Caching State](../../part-3-architecture/09-caching-state/README.md), [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md), [Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md), [Memento Pattern](../../part-5-design-patterns/05-memento-pattern/README.md)
**Used by:** [Generic State Machine Engine](../12-generic-state-machine-engine/README.md)

## Core Idea

[Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md) used a fragment of this machine to introduce history semantics: `Playing` is a composite containing `Buffering` and `Streaming`, and resuming from `Paused` must land on `Streaming` rather than restarting at `Buffering`. That fragment is correct and it is also about ten percent of a real playback session.

The full system is two machines with different clock rates and different owners. The **player machine** runs on the device, transitions dozens of times a minute, and owns decoder and buffer reality. The **session machine** runs on the server, transitions a handful of times per session, and owns the things that must outlive the device: the resume position, the concurrent-stream entitlement, and the billing-relevant record that a view occurred. Nearly every bug in this domain is a fact assigned to the wrong one of those two machines.

## Concept

### Two machines, two clock rates

| | Player machine (device) | Session machine (server) |
|---|---|---|
| Transitions per session | 50–500 | 5–15 |
| Authoritative for | buffer level, decoder, current frame | entitlement, resume position, view record |
| Persistence | none — rebuilt on app start | `playback_sessions` row + Transition Log |
| Failure mode | rebuffer, stall, decoder reset | lost resume point, over-limit streaming |
| Trigger sources | user input, buffer callbacks, network | client heartbeats, timers, entitlement changes |

The division is not arbitrary. The buffer level changes hundreds of times a second and no server needs to know it; the entitlement decision requires knowledge of the user's other devices and no client can be trusted with it. What crosses the boundary is a *heartbeat* carrying a compressed summary — current position, current player State, quality tier — at a rate the server can absorb.

The rule that follows: **a Guard evaluated on the server may never depend on a client-reported fact that the client benefits from lying about.** Position is safe (a lying client only harms itself). Concurrent-stream count is not, which is why it is derived server-side from live session rows rather than reported.

### The player machine

```mermaid
stateDiagram-v2
    [*] --> Idle : createSession

    Idle --> Loading : load [assetResolvable && licenseObtainable]
    Loading --> Playing : manifestReady [drmLicenseValid]
    Loading --> Failed : loadTimeout [status unchanged]
    Loading --> Failed : licenseDenied

    state Playing {
        [*] --> Buffering
        Buffering --> Streaming : bufferFilled [bufferedMs >= 2000]
        Streaming --> Buffering : bufferDrained [bufferedMs < 500]
        Streaming --> Streaming : qualitySwitch [nextTierDecodable]
        Buffering --> Buffering : seek [target within duration]
    }

    Playing --> Paused : pause / flushPositionToServer
    Paused --> Playing : resume [bufferedMs >= 2000]
    Paused --> Playing : resume [bufferedMs < 2000]
    Playing --> AdBreak : cuePointReached [adPodAvailable && !userIsAdFree]
    AdBreak --> Playing : adPodComplete
    AdBreak --> Playing : adPodFailed [failOpenOnAdError]

    state AdBreak {
        [*] --> AdLoading
        AdLoading --> AdPlaying : adManifestReady [creativeDecodable]
        AdLoading --> AdSkipped : adLoadTimeout [status unchanged]
        AdPlaying --> AdPlaying : adImpressionQuartile
        AdPlaying --> AdSkipped : skipAd [skippable && adElapsedMs >= 5000]
        AdPlaying --> AdCompleted : adEnded / reportCompletion
        AdCompleted --> AdLoading : nextAdInPod [podHasMore]
        AdSkipped --> AdLoading : nextAdInPod [podHasMore]
    }

    Playing --> Ended : playbackComplete [positionMs >= durationMs - 1000]
    Playing --> Stopped : stop / releaseDecoder, flushPositionToServer
    Paused --> Stopped : stop / releaseDecoder, flushPositionToServer
    Paused --> Interrupted : idleTimeout [status unchanged]
    Playing --> Interrupted : stallTimeout [substatus == BUFFERING]

    Interrupted --> Loading : resumeSession [sessionStillOwned]
    Stopped --> [*]
    Ended --> [*]
    Failed --> [*]
```

Six observations, each of which is a design decision someone gets wrong.

**`bufferedMs >= 2000` is a Guard, not a hope.** The Transition into `Streaming` is *rejected* while the buffer is thin; the player does not start decoding and then stutter. Making buffer health a Guard rather than a best-effort check is what converts a stuttering player into a player that honestly reports "still buffering". The asymmetric thresholds — 2000ms to enter `Streaming`, 500ms to fall back to `Buffering` — are deliberate hysteresis. Equal thresholds produce a machine that oscillates across the boundary several times a second, which is worse for the user than either State.

**Both `resume` edges exist and they differ in target.** This is the honest-history encoding from Part II Ch11: Mermaid has no `H` connector, so shallow history appears as two guarded edges whose targets are different substates. `resume [bufferedMs >= 2000]` lands on `Streaming`; `resume [bufferedMs < 2000]` lands on `Buffering`. Making the choice a Guard has a real benefit beyond notation — the decision is testable and it appears in the Transition Log, so "why did resume rebuffer" is answerable.

**`seek` is a Transition, not a data mutation.** It is tempting to treat seeking as "set `positionMs` and carry on", by analogy with the elevator's stop set in [Elevator Control System](../07-elevator-control-system/README.md). It is not analogous, because seeking invalidates the buffer: every seek beyond the buffered range forces `Streaming → Buffering`, discards decoded frames, and issues new segment requests. That is a change in what the decoder is doing, which is exactly the Transition test. A seek *within* the buffered window is the one case that is a pure data mutation, and distinguishing the two is why the Guard reads `target within buffered range` in the implementation.

**`AdBreak` is a Composite State, not a separate Context.** The ad pod has its own children and its own Triggers, but it shares the session's identity, its row, and its lock — the criterion from Part II Ch11 for nesting rather than splitting. Content playback is suspended, not stopped: returning from `AdBreak` to `Playing` uses **deep history**, resuming both the content position and the `Streaming` substate. Entering the ad break at a cue point without deep history is the bug that makes a mid-roll restart the episode.

**`skipAd` has a Guard with money behind it.** `skippable && adElapsedMs >= 5000` is a contractual term from the ad buy, not a UX preference. It is a Guard in the machine so that violating it is an Invalid Transition with a typed error, not a client-side button that can be reverse-engineered away. The server independently verifies quartile reports before counting the impression, because this is the one place in the machine where a client has an incentive to lie.

**`Interrupted` is not `Failed`.** A session that stalls or times out is resumable; a session whose DRM license was denied is not. Collapsing them loses the distinction between "offer resume" and "show an error", and per [Terminal State](../../part-2-domain-model/08-terminal-state/README.md) only `Stopped`, `Ended`, and `Failed` are Terminal States. `Interrupted` has an outgoing edge and so is not terminal, however long it sits there.

### The session machine

The server's view is deliberately coarser. It does not know about buffers.

```mermaid
stateDiagram-v2
    [*] --> Requested : POST /sessions [entitled && concurrentStreams < limit]
    Requested --> Active : firstHeartbeat [licenseIssued]
    Requested --> Abandoned : startTimeout [no heartbeat within 60s]
    Active --> Active : heartbeat [positionMs >= lastPositionMs - 5000]
    Active --> Stalled : heartbeatTimeout [no heartbeat within 90s]
    Stalled --> Active : heartbeat [sessionOwnedByThisDevice]
    Stalled --> Expired : stallTimeout [no heartbeat within 30m] / releaseStreamSlot
    Active --> Completed : reportComplete [positionMs >= 0.95 * durationMs] / recordView
    Active --> Closed : DELETE /sessions / releaseStreamSlot, flushPosition
    Active --> Revoked : entitlementLost [subscriptionNotActive] / releaseStreamSlot
    Completed --> [*]
    Closed --> [*]
    Expired --> [*]
    Abandoned --> [*]
    Revoked --> [*]
```

The `heartbeat` self-transition's Guard is the interesting one. `positionMs >= lastPositionMs - 5000` rejects heartbeats that move the position meaningfully backwards, because a backwards jump almost always means a delayed heartbeat arriving after a newer one — the out-of-order problem from [Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md). The 5-second tolerance admits legitimate small rewinds. Without the Guard, a network hiccup that reorders two heartbeats rewinds the user's resume point, and it happens often enough to be a recurring complaint with no reproducible cause.

`Revoked` exists because entitlement is not checked once. A subscription entering `PAST_DUE` mid-episode — see [Subscription and Billing Lifecycle](../09-subscription-and-billing-lifecycle/README.md) — must terminate active sessions, and the Trigger arrives from outside the session's own domain. Modelling it as an externally-triggered Transition, rather than a periodic re-check inside the heartbeat handler, keeps the entitlement rule in one place.

### The resume point is a Memento, and it is not the session

The single most common modelling error here is storing the resume position only on the session row. Sessions end. The resume point must outlive every session for the asset, be shared across devices, and survive a device being wiped.

```mermaid
flowchart TD
    A["Heartbeat: positionMs = 1,842,000"] --> B["Session row: last_position_ms<br/>(ephemeral, per-device)"]
    A --> C{"Advance the durable<br/>resume point?"}
    C -->|"position moved forward > 10s"| D["playback_progress upsert<br/>(user, asset) -> position"]
    C -->|"position within 95% of end"| E["Mark asset watched;<br/>clear resume point"]
    C -->|"backwards or trivial delta"| F["ignore"]
    D --> G["Any device reads this on load"]
```

`playback_progress` is a [Memento](../../part-5-design-patterns/05-memento-pattern/README.md) in the precise sense: an opaque-to-the-player snapshot of enough State to restore the experience, owned by a caretaker (the server) that never interprets it. It holds position, audio track, subtitle track, and quality preference — restorable settings, not machine States. Keeping States out of the Memento is what stops a resume from restoring `Buffering`, which would be meaningless on a different device with a different network.

### Heartbeat volume is the real scaling problem

A million concurrent viewers heartbeating every ten seconds is 100,000 writes per second, and every one of them is an `UPDATE` to the same table by primary key. Postgres will not do this, and it does not need to.

The write path per [Caching State](../../part-3-architecture/09-caching-state/README.md): heartbeats land in Redis keyed by session id with a TTL slightly longer than the stall timeout. The session row in Postgres is written only on **State-changing** events — `Requested → Active`, `Active → Stalled`, and the terminal Transitions — plus a periodic flush every 60 seconds for sessions whose position advanced. The stall detector becomes Redis key expiry rather than a table scan for stale `last_heartbeat_at`.

The tradeoff being accepted, stated honestly: a Redis failure loses up to 60 seconds of position for in-flight sessions and may spuriously mark sessions `Stalled`. Both are recoverable — the client re-heartbeats and its own reported position wins — and neither loses a `Completed` record, because completion goes straight to Postgres inside a transaction. The invariant is that **Transitions are durable and positions are best-effort**, which is exactly the right split for this domain and exactly the wrong one for billing.

## Model / Design

```mermaid
classDiagram
    class PlaybackSession {
        UUID id
        UUID userId
        UUID assetId
        UUID deviceId
        String status
        String substatus
        long lastPositionMs
        Instant lastHeartbeatAt
        long version
    }
    class PlaybackProgress {
        UUID userId
        UUID assetId
        long positionMs
        String audioTrack
        String subtitleTrack
        boolean completed
        Instant updatedAt
    }
    class Asset {
        UUID id
        long durationMs
        List~long~ cuePointsMs
        String drmScheme
    }
    class AdBreakRecord {
        UUID id
        UUID sessionId
        long cuePointMs
        String status
        int adsPlanned
        int adsCompleted
    }
    class StreamEntitlement {
        UUID userId
        int concurrentLimit
        String tier
    }
    PlaybackSession "0..*" --> "1" Asset
    PlaybackSession "0..*" --> "1" StreamEntitlement : constrained by
    PlaybackSession "1" --> "0..*" AdBreakRecord
    PlaybackProgress "1" --> "1" Asset
```

Note that `PlaybackProgress` has no link to `PlaybackSession`. That absence is load-bearing: progress is keyed by `(user, asset)` and survives every session, so a foreign key to a session would force retention of sessions forever.

### Happy path

```mermaid
sequenceDiagram
    participant D as Device
    participant API as PlaybackController
    participant SS as SessionService
    participant EN as EntitlementService
    participant DRM as License server
    participant R as Redis
    participant PG as PostgreSQL

    D->>API: POST /playback-sessions {assetId, deviceId}
    API->>SS: create(user, asset, device)
    SS->>EN: liveSessionCount(user)
    EN->>PG: SELECT count(*) WHERE user_id=? AND status IN ('REQUESTED','ACTIVE','STALLED')
    EN-->>SS: 1 of 2 allowed
    SS->>PG: INSERT session REQUESTED, log Transition (seq 1)
    SS->>PG: SELECT position FROM playback_progress WHERE (user, asset)
    SS-->>API: 201 {sessionId, resumePositionMs: 1842000, licenseUrl}
    D->>DRM: license request {sessionId}
    DRM->>SS: validate session is REQUESTED or ACTIVE
    DRM-->>D: license (TTL 4h)
    Note over D: player: Idle -> Loading -> Playing.Buffering
    D->>D: bufferedMs = 2400 -> Buffering -> Streaming
    D->>API: PUT /playback-sessions/{id}/heartbeat {positionMs: 1842000, playerStatus: STREAMING}
    API->>SS: heartbeat(...)
    SS->>PG: REQUESTED -> ACTIVE, log Transition (seq 2)
    SS->>R: SETEX session:{id} 120 {position, playerStatus}
    loop every 10s
        D->>API: heartbeat {positionMs advancing}
        API->>R: SETEX (no Postgres write)
    end
    Note over D: cuePointReached -> AdBreak.AdLoading -> AdPlaying -> AdCompleted -> Playing (deep history)
    D->>API: heartbeat {positionMs: 2650000} (>= 95% of duration)
    SS->>PG: ACTIVE -> COMPLETED, recordView, clear resume point, release slot
```

The only Postgres writes on that path are three Transitions, two progress flushes, and the view record. Everything else is Redis.

### Failure path: the two-device race

Concurrent-stream limits are where this system's races live, because the check and the commit are naturally separated by a license round trip.

```mermaid
sequenceDiagram
    participant D1 as Phone
    participant D2 as TV
    participant SS as SessionService
    participant PG as PostgreSQL (limit = 1)

    D1->>SS: POST /playback-sessions
    D2->>SS: POST /playback-sessions
    SS->>PG: count live sessions for user -> 0 (for phone's request)
    SS->>PG: count live sessions for user -> 0 (for TV's request)
    Note over SS,PG: both Guards passed against the same snapshot
    SS->>PG: INSERT phone session (slot_no = 1)
    SS->>PG: INSERT tv session (slot_no = 1)
    PG-->>SS: unique violation on (user_id, slot_no) where live
    SS-->>D2: 409 CONCURRENT_STREAM_LIMIT {activeDevices: [phone]}
```

The fix is not a longer transaction or a distributed lock; it is giving the scarce thing a uniquely-constrained identity. Each live session claims a numbered slot from `1..limit`, and a partial unique index on `(user_id, slot_no) WHERE status IN ('REQUESTED','ACTIVE','STALLED')` makes over-subscription impossible at the storage layer. The Guard becomes an optimisation that produces a good error message quickly; the index is the guarantee. This is the same lesson as the elevator's hall call: *count-based Guards are advisory, uniquely-constrained claims are authoritative.*

The other failure worth tracing is a network drop mid-stream, which shows the two machines diverging and reconverging:

```mermaid
stateDiagram-v2
    state Player {
        [*] --> Streaming
        Streaming --> Buffering : bufferDrained [bufferedMs < 500]
        Buffering --> Interrupted : stallTimeout [30s in BUFFERING]
        Interrupted --> Loading : resumeSession [network restored]
        Loading --> Buffering : manifestReady [licenseStillValid]
        Buffering --> Streaming : bufferFilled [bufferedMs >= 2000]
    }
    state Server {
        [*] --> Active
        Active --> Stalled : heartbeatTimeout [no heartbeat 90s]
        Stalled --> Active : heartbeat [sessionOwnedByThisDevice]
        Stalled --> Expired : stallTimeout [30m] / releaseStreamSlot
    }
```

The server's timeouts are deliberately much longer than the player's. A 90-second server stall threshold against a 30-second client stall threshold means the client always notices first and gets a chance to recover without losing its stream slot. Inverting these — a server that expires sessions faster than a client can reconnect — produces the failure mode where a brief tunnel outage costs the user their slot and they are told they are watching on too many devices. Timeout ordering across two machines is a design obligation, not an operational tuning detail.

## Code

```java
package com.handbook.statemachine.playback;

public sealed interface PlayerState {

    String name();
    default String substatus() { return null; }
    default boolean terminal() { return false; }

    record Idle() implements PlayerState { public String name() { return "IDLE"; } }
    record Loading(long targetPositionMs) implements PlayerState {
        public String name() { return "LOADING"; }
    }

    /** Playing composite: children carry buffer + position, the parent carries neither. */
    sealed interface PlayingChild extends PlayerState {
        long positionMs();
        long bufferedMs();
        default String name() { return "PLAYING"; }
    }
    record Buffering(long positionMs, long bufferedMs, Instant since) implements PlayingChild {
        public String substatus() { return "BUFFERING"; }
    }
    record Streaming(long positionMs, long bufferedMs, QualityTier tier) implements PlayingChild {
        public String substatus() { return "STREAMING"; }
    }

    /** Shallow history for Playing is carried explicitly on Paused. */
    record Paused(long positionMs, long bufferedMs, String resumeSubstatus) implements PlayerState {
        public String name() { return "PAUSED"; }
    }

    /** AdBreak composite: deep history of the content position lives on every child. */
    sealed interface AdChild extends PlayerState {
        long contentPositionMs();
        String contentSubstatus();
        default String name() { return "AD_BREAK"; }
    }
    record AdLoading(long contentPositionMs, String contentSubstatus, AdPod pod, int index)
            implements AdChild { public String substatus() { return "AD_LOADING"; } }
    record AdPlaying(long contentPositionMs, String contentSubstatus, AdPod pod, int index,
                     long adElapsedMs) implements AdChild {
        public String substatus() { return "AD_PLAYING"; }
    }

    record Interrupted(long positionMs, String reason) implements PlayerState {
        public String name() { return "INTERRUPTED"; }
    }
    record Stopped(long positionMs) implements PlayerState {
        public String name() { return "STOPPED"; }
        public boolean terminal() { return true; }
    }
    record Ended() implements PlayerState {
        public String name() { return "ENDED"; }
        public boolean terminal() { return true; }
    }
    record Failed(String errorCode) implements PlayerState {
        public String name() { return "FAILED"; }
        public boolean terminal() { return true; }
    }
}
```

`resumeSubstatus` on `Paused` and `contentSubstatus` on every `AdChild` are history made explicit in the type system. There is no hidden framework feature restoring a substate; the substate to restore is carried in the State that must restore it. This is what makes history survive serialisation, and per Part II Ch11 it is the difference between working history and history that breaks on restart.

Transition resolution for the parts where the Guards matter:

```java
@Component
public class PlayerTransitions {

    private static final long ENTER_STREAMING_MS = 2_000;
    private static final long DRAIN_TO_BUFFER_MS = 500;

    public PlayerState next(PlayerState current, PlayerTrigger trigger, Asset asset) {
        return switch (current) {
            case PlayerState.Buffering s -> switch (trigger) {
                case PlayerTrigger.BufferSample b when b.bufferedMs() >= ENTER_STREAMING_MS ->
                        new PlayerState.Streaming(s.positionMs(), b.bufferedMs(), QualityTier.AUTO);
                case PlayerTrigger.BufferSample b ->
                        new PlayerState.Buffering(s.positionMs(), b.bufferedMs(), s.since());
                case PlayerTrigger.Seek k when k.targetMs() <= asset.durationMs() ->
                        new PlayerState.Buffering(k.targetMs(), 0, Instant.now());
                case PlayerTrigger.StallTimeout t ->
                        new PlayerState.Interrupted(s.positionMs(), "BUFFER_STALL");
                case PlayerTrigger.Pause p ->
                        new PlayerState.Paused(s.positionMs(), s.bufferedMs(), "BUFFERING");
                default -> throw new InvalidTransitionException("PLAYING.BUFFERING", trigger);
            };

            case PlayerState.Streaming s -> switch (trigger) {
                case PlayerTrigger.BufferSample b when b.bufferedMs() < DRAIN_TO_BUFFER_MS ->
                        new PlayerState.Buffering(s.positionMs(), b.bufferedMs(), Instant.now());
                case PlayerTrigger.BufferSample b ->
                        new PlayerState.Streaming(b.positionMs(), b.bufferedMs(), s.tier());
                // A seek inside the buffered window is a data change, not a Transition.
                case PlayerTrigger.Seek k when withinBuffer(s, k) ->
                        new PlayerState.Streaming(k.targetMs(), s.bufferedMs() - delta(s, k), s.tier());
                case PlayerTrigger.Seek k -> new PlayerState.Buffering(k.targetMs(), 0, Instant.now());
                case PlayerTrigger.Pause p ->
                        new PlayerState.Paused(s.positionMs(), s.bufferedMs(), "STREAMING");
                case PlayerTrigger.CuePointReached c when !asset.adFree() ->
                        new PlayerState.AdLoading(s.positionMs(), "STREAMING", c.pod(), 0);
                case PlayerTrigger.PlaybackComplete pc
                        when s.positionMs() >= asset.durationMs() - 1_000 -> new PlayerState.Ended();
                default -> throw new InvalidTransitionException("PLAYING.STREAMING", trigger);
            };

            // Shallow history: the substate to resume was recorded on entry to Paused.
            case PlayerState.Paused s -> switch (trigger) {
                case PlayerTrigger.Resume r when s.bufferedMs() >= ENTER_STREAMING_MS
                        && "STREAMING".equals(s.resumeSubstatus()) ->
                        new PlayerState.Streaming(s.positionMs(), s.bufferedMs(), QualityTier.AUTO);
                case PlayerTrigger.Resume r ->
                        new PlayerState.Buffering(s.positionMs(), s.bufferedMs(), Instant.now());
                case PlayerTrigger.Stop st -> new PlayerState.Stopped(s.positionMs());
                case PlayerTrigger.IdleTimeout it ->
                        new PlayerState.Interrupted(s.positionMs(), "IDLE");
                default -> throw new InvalidTransitionException("PAUSED", trigger);
            };

            // Deep history: content position and substate ride along through the whole pod.
            case PlayerState.AdPlaying s -> switch (trigger) {
                case PlayerTrigger.SkipAd k when s.pod().skippableAt(s.index())
                        && s.adElapsedMs() >= 5_000 -> advancePod(s);
                case PlayerTrigger.SkipAd k ->
                        throw new GuardFailedException("AD_NOT_YET_SKIPPABLE");
                case PlayerTrigger.AdEnded e -> advancePod(s);
                case PlayerTrigger.AdQuartile q ->
                        new PlayerState.AdPlaying(s.contentPositionMs(), s.contentSubstatus(),
                                s.pod(), s.index(), q.elapsedMs());
                default -> throw new InvalidTransitionException("AD_BREAK.AD_PLAYING", trigger);
            };

            default -> throw new InvalidTransitionException(current.name(), trigger);
        };
    }

    /** Pod exhausted: return to content at the remembered substate — deep history. */
    private PlayerState advancePod(PlayerState.AdChild s) {
        AdPod pod = ((PlayerState.AdPlaying) s).pod();
        int next = ((PlayerState.AdPlaying) s).index() + 1;
        if (next < pod.size()) {
            return new PlayerState.AdLoading(s.contentPositionMs(), s.contentSubstatus(), pod, next);
        }
        return "STREAMING".equals(s.contentSubstatus())
                ? new PlayerState.Streaming(s.contentPositionMs(), 0, QualityTier.AUTO)
                : new PlayerState.Buffering(s.contentPositionMs(), 0, Instant.now());
    }
}
```

Server-side heartbeat handling, with the monotonic-position Guard and the write-behind split:

```java
@Service
@RequiredArgsConstructor
public class SessionService {

    private final PlaybackSessionRepository sessions;
    private final ProgressRepository progress;
    private final StringRedisTemplate redis;
    private final TransitionLogger log;

    private static final long POSITION_REGRESSION_TOLERANCE_MS = 5_000;
    private static final long PROGRESS_FLUSH_THRESHOLD_MS = 10_000;

    public HeartbeatResult heartbeat(UUID sessionId, HeartbeatRequest req) {
        var cached = redis.opsForValue().get("session:" + sessionId);
        long lastPosition = cached != null ? SessionCache.parse(cached).positionMs()
                                          : sessions.lastPositionMs(sessionId);

        if (req.positionMs() < lastPosition - POSITION_REGRESSION_TOLERANCE_MS) {
            // Out-of-order heartbeat: acknowledge, change nothing.
            return HeartbeatResult.stale(lastPosition);
        }

        redis.opsForValue().set("session:" + sessionId,
                SessionCache.of(req).serialize(), Duration.ofSeconds(120));

        if (req.positionMs() - lastPosition >= PROGRESS_FLUSH_THRESHOLD_MS) {
            progress.upsertIfAhead(req.userId(), req.assetId(), req.positionMs());
        }
        return activateIfNeeded(sessionId, req);
    }

    /** Only genuine Transitions touch Postgres. */
    @Transactional
    HeartbeatResult activateIfNeeded(UUID sessionId, HeartbeatRequest req) {
        var session = sessions.findByIdForUpdate(sessionId).orElseThrow();
        return switch (session.getStatus()) {
            case "ACTIVE" -> HeartbeatResult.ok(req.positionMs());
            case "REQUESTED", "STALLED" -> {
                int rows = sessions.transition(sessionId, session.getStatus(), "ACTIVE",
                        session.getVersion());
                if (rows == 0) throw new ConcurrentTransitionException(sessionId, session.getVersion());
                log.append("PLAYBACK_SESSION", sessionId, session.getStatus(), "ACTIVE",
                        "HEARTBEAT", TriggerMode.EVENT);
                yield HeartbeatResult.ok(req.positionMs());
            }
            case "EXPIRED", "CLOSED", "COMPLETED", "REVOKED", "ABANDONED" ->
                    throw new InvalidTransitionException(session.getStatus(), "HEARTBEAT");
            default -> throw new IllegalStateException(session.getStatus());
        };
    }
}
```

## Database

```sql
CREATE TABLE playback_sessions (
    id                UUID PRIMARY KEY,
    user_id           UUID         NOT NULL,
    asset_id          UUID         NOT NULL REFERENCES assets(id),
    device_id         UUID         NOT NULL,
    status            VARCHAR(16)  NOT NULL DEFAULT 'REQUESTED',
    substatus         VARCHAR(24),                     -- last reported player substate
    slot_no           SMALLINT     NOT NULL,           -- the claimed concurrency slot
    last_position_ms  BIGINT       NOT NULL DEFAULT 0,
    quality_tier      VARCHAR(16),
    last_heartbeat_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    started_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    ended_at          TIMESTAMPTZ,
    version           BIGINT       NOT NULL DEFAULT 0,

    CONSTRAINT session_status_valid CHECK (status IN
        ('REQUESTED','ACTIVE','STALLED','COMPLETED','CLOSED','EXPIRED','ABANDONED','REVOKED')),
    CONSTRAINT session_terminal_has_end CHECK (
        (status IN ('COMPLETED','CLOSED','EXPIRED','ABANDONED','REVOKED')) = (ended_at IS NOT NULL)),
    CONSTRAINT session_position_nonneg CHECK (last_position_ms >= 0)
);

-- The concurrency guarantee: a numbered slot cannot be double-claimed while live.
-- This, not the count Guard in application code, is what enforces the stream limit.
CREATE UNIQUE INDEX idx_session_live_slot
    ON playback_sessions (user_id, slot_no)
    WHERE status IN ('REQUESTED','ACTIVE','STALLED');

-- Stall sweeper: find sessions whose heartbeats stopped. Partial index stays small.
CREATE INDEX idx_session_stale ON playback_sessions (last_heartbeat_at)
    WHERE status IN ('REQUESTED','ACTIVE','STALLED');

-- "What is this user watching right now" for the devices screen.
CREATE INDEX idx_session_user_live ON playback_sessions (user_id, started_at DESC)
    WHERE status IN ('REQUESTED','ACTIVE','STALLED');

-- The durable resume point. Deliberately not tied to any session.
CREATE TABLE playback_progress (
    user_id        UUID         NOT NULL,
    asset_id       UUID         NOT NULL REFERENCES assets(id),
    position_ms    BIGINT       NOT NULL,
    audio_track    VARCHAR(16),
    subtitle_track VARCHAR(16),
    completed      BOOLEAN      NOT NULL DEFAULT FALSE,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, asset_id)
);

-- "Continue watching" row, newest first, completed titles excluded.
CREATE INDEX idx_progress_continue ON playback_progress (user_id, updated_at DESC)
    WHERE completed = FALSE;

CREATE TABLE ad_breaks (
    id            UUID PRIMARY KEY,
    session_id    UUID        NOT NULL REFERENCES playback_sessions(id),
    cue_point_ms  BIGINT      NOT NULL,
    status        VARCHAR(16) NOT NULL DEFAULT 'PLANNED',
    ads_planned   SMALLINT    NOT NULL,
    ads_completed SMALLINT    NOT NULL DEFAULT 0,
    entered_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    exited_at     TIMESTAMPTZ,
    CONSTRAINT ad_break_status_valid CHECK (status IN
        ('PLANNED','LOADING','PLAYING','COMPLETED','SKIPPED','FAILED')),
    CONSTRAINT ad_break_counts CHECK (ads_completed <= ads_planned),
    -- One break per cue point per session: a replayed cue Trigger cannot double-bill.
    UNIQUE (session_id, cue_point_ms)
);
```

The monotonic upsert that makes resume-point advancement idempotent and reorder-proof in one statement:

```sql
INSERT INTO playback_progress (user_id, asset_id, position_ms, updated_at)
VALUES ($1, $2, $3, now())
ON CONFLICT (user_id, asset_id) DO UPDATE
   SET position_ms = GREATEST(playback_progress.position_ms, EXCLUDED.position_ms),
       updated_at  = now()
 WHERE EXCLUDED.position_ms > playback_progress.position_ms;
```

`GREATEST` plus the `WHERE` clause means a late heartbeat is a no-op rather than a rewind. Deliberate seek-backwards is handled on a different path that writes the position unconditionally, because a user rewinding is a Trigger, not a stale message — and distinguishing them requires knowing which one it is, which is precisely why the seek Transition is modelled explicitly.

Analytics the Transition Log answers without extra tables:

```sql
-- Rebuffer ratio per asset: the quality metric that drives CDN decisions.
SELECT metadata->>'assetId' AS asset_id,
       count(*) FILTER (WHERE to_status = 'PLAYING' AND metadata->>'substatus' = 'BUFFERING')::NUMERIC
     / NULLIF(count(DISTINCT context_id), 0) AS rebuffers_per_session
  FROM transition_log
 WHERE context_type = 'PLAYBACK_SESSION' AND recorded_at >= now() - INTERVAL '1 day'
 GROUP BY 1 ORDER BY 2 DESC;

-- Where viewers abandon: distribution of last position on non-completed sessions.
SELECT width_bucket(s.last_position_ms, 0, a.duration_ms, 20) AS decile,
       count(*) AS abandons
  FROM playback_sessions s JOIN assets a ON a.id = s.asset_id
 WHERE s.status IN ('CLOSED','EXPIRED','ABANDONED') AND s.asset_id = $1
 GROUP BY 1 ORDER BY 1;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Machine placement | one machine spanning device and server | two machines with a heartbeat contract | Two. A machine transitioning 300 times a session cannot be server-authoritative. |
| Buffer health | best-effort check then play | Guard on entering `Streaming` | Guard. The player must report buffering honestly rather than stutter. |
| Buffer thresholds | one threshold | 2000ms in / 500ms out | Hysteresis. Equal thresholds oscillate several times a second. |
| `Playing` internals | flat `Buffering`/`Streaming` States | composite with shallow history | Composite. Resume must not restart at `Buffering`. |
| History mechanism | framework history connector | explicit `resumeSubstatus` field on `Paused` | Explicit. It survives serialisation and appears in the log. |
| Ad break | separate Context | Composite State with deep history | Composite. It shares the session's identity, row, and lock. |
| Ad skip rule | client-side button logic | Guard with a typed rejection | Guard. It is a contractual term, and the client has an incentive to lie. |
| Resume point storage | on the session row | separate `(user, asset)` Memento | Separate. Sessions end; resume points must not. |
| Heartbeat persistence | Postgres per heartbeat | Redis with write-behind on Transitions | Redis. 100k writes/s to one row per session is not a database workload. |
| Position semantics | durable | best-effort, with Transitions durable | Best-effort. Losing 30s of position is recoverable; losing a `Completed` is not. |
| Out-of-order heartbeats | last-write-wins | monotonic Guard + `GREATEST` upsert | Monotonic. Last-write-wins silently rewinds users' progress. |
| Concurrency limit | count-based Guard | uniquely-constrained slot claim | Slot claim. Count Guards race; unique indexes do not. |
| Stall thresholds | same on client and server | client 30s, server 90s, expiry 30m | Client first. A server that expires faster than a client reconnects costs users their slot. |
| `Interrupted` vs `Failed` | one error State | resumable vs Terminal State | Two. They drive different UI and different retention. |
| Entitlement re-check | inside every heartbeat | external `entitlementLost` Trigger | External Trigger. It keeps the billing rule in the billing domain. |

## Interview Angle

- The fast way to show depth is naming the two machines and their clock rates before drawing anything. Candidates who draw one machine end up with a server that thinks it knows the buffer level.
- Buffer hysteresis is a small detail that signals real experience. A single threshold is the obvious answer and it produces a player that flickers between States, which anyone who has shipped a player has been paged about.
- Expect "how does resume-across-devices work". The answer is a Memento keyed by `(user, asset)` that outlives sessions and stores restorable settings but no States — a resume that restores `Buffering` is meaningless on another network.
- The concurrent-stream limit is the concurrency question in disguise. Count-based Guards lose the race; a numbered slot with a partial unique index wins it. Saying "I'd put it in a transaction" invites a follow-up about two application instances.
- Ad insertion probes composite-versus-Context judgment. Nesting with deep history is right because the ad shares the session's row and lock, and the content position must be preserved through the whole pod.
- A sharp closing question is which facts may be lost on a Redis failure. "Positions, up to 60 seconds; never a Transition and never a completion" is the answer, and it demonstrates that the persistence split was a decision rather than an accident.

## Key Takeaways

- Playback is two machines: a high-frequency device machine owning buffer and decoder reality, and a low-frequency server machine owning entitlement, resume position, and the view record.
- Buffer health is a Guard on entering `Streaming`, with asymmetric enter/exit thresholds so the machine does not oscillate.
- Shallow history on `Playing` is carried explicitly in the `Paused` State's data, not delegated to a hidden framework feature, so it survives serialisation and shows up in the Transition Log.
- The ad pod is a Composite State with deep history — it shares the session's identity and lock, and returning to content must restore both position and substate.
- A seek that leaves the buffered window is a Transition because it invalidates the decoder's work; a seek inside it is a data mutation.
- The resume point is a Memento keyed by `(user, asset)`, deliberately independent of any session, advanced through a monotonic `GREATEST` upsert that makes reordered heartbeats harmless.
- Transitions are durable in Postgres; positions are best-effort in Redis with write-behind. Choosing which facts may be lost is the core persistence decision of this design.
- Concurrency limits are enforced by a uniquely-constrained slot claim, not a count Guard, and client stall timeouts must always fire before server ones.
- Next: [Subscription and Billing Lifecycle](../09-subscription-and-billing-lifecycle/README.md) takes the entitlement this chapter consumed and makes it the Context, where every Transition moves money.
