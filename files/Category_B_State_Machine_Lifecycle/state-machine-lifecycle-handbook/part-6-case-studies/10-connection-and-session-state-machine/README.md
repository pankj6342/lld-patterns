# Connection and Session State Machine

> The most-deployed state machine in history, and the one lesson it teaches that no single-process machine can: when two machines share a fiction with no shared memory, only a timer can detect that they have diverged.

**Depends on:** [Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Transition Models](../../part-1-foundations/05-transition-models/README.md), [Trigger and Event](../../part-2-domain-model/06-trigger-and-event/README.md), [Terminal State](../../part-2-domain-model/08-terminal-state/README.md), [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md), [Composite and Hierarchical State](../../part-2-domain-model/11-composite-and-hierarchical-state/README.md), [Scaling Stateful Services](../../part-3-architecture/10-scaling-stateful-services/README.md), [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md), [Out-of-Order and Duplicate Event Handling](../../part-4-distributed-systems/09-out-of-order-and-duplicate-event-handling/README.md), [Clock-Driven Transitions and Drift](../../part-4-distributed-systems/10-clock-driven-transitions-and-drift/README.md)
**Used by:** [Generic State Machine Engine](../12-generic-state-machine-engine/README.md)

## Core Idea

A TCP connection is not an object. It is two independent state machines, on two hosts, with no shared memory, each maintaining a *belief* about a shared entity, synchronised only by messages that can be lost, duplicated, delayed, and reordered. Everything strange about the TCP machine — `TIME_WAIT`, the four-way close, the existence of `CLOSE_WAIT` as a State that lingers — is a consequence of that structure rather than a historical accident.

This makes it the most valuable machine in Part VI to study, because every application-level session manager rediscovers the same three problems: how a session ends cleanly when either side can initiate, how late messages from a dead session are prevented from corrupting a new one, and how a side learns that its peer is gone when the peer cannot tell it. TCP's answers are timers, and there is no other answer available.

## Concept

### The canonical machine

```mermaid
stateDiagram-v2
    [*] --> Closed

    Closed --> Listen : passiveOpen [port bindable]
    Closed --> SynSent : activeOpen / send SYN, arm connectTimeout(75s)

    Listen --> SynReceived : recv SYN [backlog not full] / send SYN+ACK, arm synAckTimeout
    Listen --> Closed : close

    SynSent --> Established : recv SYN+ACK [ack matches sent seq] / send ACK, cancel connectTimeout
    SynSent --> SynReceived : recv SYN [simultaneous open] / send SYN+ACK
    SynSent --> Closed : connectTimeout [status unchanged]
    SynSent --> Closed : recv RST

    SynReceived --> Established : recv ACK [ack matches sent seq] / cancel synAckTimeout
    SynReceived --> FinWait1 : close / send FIN
    SynReceived --> Closed : recv RST
    SynReceived --> Closed : synAckTimeout [status unchanged]

    Established --> Established : recv data [seq in window] / send ACK
    Established --> Established : keepaliveTimer [idle > keepaliveIdle] / send probe
    Established --> FinWait1 : close / send FIN
    Established --> CloseWait : recv FIN / send ACK, notify application
    Established --> Closed : keepaliveExhausted [probes unanswered >= 9] / send RST

    FinWait1 --> FinWait2 : recv ACK of FIN
    FinWait1 --> TimeWait : recv FIN+ACK / send ACK, arm 2MSL(60s)
    FinWait1 --> Closing : recv FIN [simultaneous close] / send ACK

    FinWait2 --> TimeWait : recv FIN / send ACK, arm 2MSL(60s)
    FinWait2 --> Closed : finWait2Timeout [peer never sent FIN]

    Closing --> TimeWait : recv ACK of FIN / arm 2MSL(60s)

    CloseWait --> LastAck : close [application called close] / send FIN
    LastAck --> Closed : recv ACK of FIN

    TimeWait --> TimeWait : recv duplicate FIN / re-send ACK, restart 2MSL
    TimeWait --> Closed : timeWaitTimer [2MSL elapsed]

    Closed --> [*]
```

Eleven States, and the reader should resist the urge to simplify them. Each one exists to absorb a specific class of message that can still arrive.

**`SYN_SENT` and `SYN_RECEIVED` are separate because the handshake is asymmetric in one direction only.** The initiator knows the connection is up after two messages; the responder needs three. That one-message asymmetry is why the third ACK exists and why `SYN_RECEIVED` is where SYN-flood attacks land: a half-open queue of `SYN_RECEIVED` entries costs memory on the responder and nothing on the attacker. The mitigation (SYN cookies) works by *eliminating the State* — encoding the necessary information in the sequence number so no server-side entry is needed. That is a genuinely instructive move: the strongest defence against a State-exhaustion attack is to make the State derivable rather than stored.

**`CLOSE_WAIT` is a State the machine cannot leave on its own.** Its only outgoing Transition is triggered by the local application calling `close()`. A process that reads EOF and never closes the socket leaves the connection in `CLOSE_WAIT` forever, and `netstat` showing thousands of `CLOSE_WAIT` sockets is a file-descriptor leak in application code, not a network problem. This is a general property worth naming: **a State whose only exit Trigger is a COMMAND from a component outside the machine is a State that can leak.** Every such State needs either a timeout edge or an operational alert, and TCP deliberately provides neither for `CLOSE_WAIT` — the kernel refuses to guess that the application is done.

**`TIME_WAIT` exists only to absorb late Triggers, and it is the most misunderstood State in networking.** It does two jobs. It guarantees the final ACK can be retransmitted if the peer's FIN is duplicated — hence the `TIME_WAIT → TIME_WAIT` edge that restarts the timer. And it prevents a *new* connection on the same four-tuple from receiving segments belonging to the old one, by holding the tuple hostage for twice the maximum segment lifetime.

That second job is the important one for this book, because it is the general solution to a general problem: **when an identity can be reused, a delayed message addressed to the old occupant can corrupt the new one, and the fix is to make the identity unavailable for longer than a message can survive.** Every session manager that reuses session ids, every job queue that reuses task ids, and every state machine that recreates a Context under the same key faces this. TCP's answer — a quarantine State with a timer — is the correct one, and the common alternative of "never reuse the identity" is the same answer implemented with an unbounded counter.

### Simultaneous close: the path nobody tests

`CLOSING` exists for exactly one scenario: both sides call `close()` before either receives the other's FIN.

```mermaid
sequenceDiagram
    participant A as Host A
    participant B as Host B

    Note over A,B: both ESTABLISHED
    A->>A: close() -> FIN_WAIT_1
    B->>B: close() -> FIN_WAIT_1
    A->>B: FIN (seq 1000)
    B->>A: FIN (seq 5000)
    Note over A: recv FIN while in FIN_WAIT_1 -> CLOSING
    Note over B: recv FIN while in FIN_WAIT_1 -> CLOSING
    A->>B: ACK 5001
    B->>A: ACK 1001
    Note over A: recv ACK of own FIN -> TIME_WAIT (2MSL)
    Note over B: recv ACK of own FIN -> TIME_WAIT (2MSL)
    Note over A,B: both sides hold TIME_WAIT — neither is the "server"
```

Two things follow. Both sides end in `TIME_WAIT`, which contradicts the usual rule of thumb that only the active closer pays the `TIME_WAIT` cost. And a machine that models close as "client closes, server responds" simply cannot represent this path — it will silently mishandle it, and the failure appears as rare connection-reset errors under load with no reproducible cause.

The general lesson for application-level session machines: **if both parties can initiate the same Transition, the machine needs a State for the collision.** Application session designs almost always omit it, then discover it as a rare bug when a client disconnects at the same moment a server drains for deploy.

### Half-open connections: only a timer can find them

A half-open connection is a divergence between the two machines: A believes `ESTABLISHED`, B has no record of the connection at all — its host rebooted, its process was killed with unsent RSTs, or a stateful middlebox dropped the flow entry.

```mermaid
sequenceDiagram
    participant A as Host A (ESTABLISHED)
    participant NW as Network / NAT
    participant B as Host B

    Note over A,B: both ESTABLISHED, idle
    B->>B: process killed; kernel state gone
    Note over NW: NAT drops the idle flow entry after 5 minutes
    Note over A: still ESTABLISHED — no message ever arrived to say otherwise
    A->>NW: keepaliveTimer fires after 7200s idle -> probe
    NW--xA: no route / no response
    A->>NW: probe 2 of 9 (every 75s)
    NW--xA: silence
    A->>A: keepaliveExhausted [9 probes unanswered] -> CLOSED / send RST
```

There is no way to shorten that first arrow. A machine holding a belief about a peer that has stopped speaking has exactly one detection mechanism available: send something and time out. This is why every session protocol above TCP re-implements keepalives — WebSocket ping/pong, gRPC HTTP/2 pings, MQTT keepalive, database connection validation queries. They are not redundant with TCP keepalive; they detect a different divergence (the *application* on the peer is wedged while its kernel still ACKs), and they use shorter intervals because they can afford to.

The default Linux TCP keepalive is 7200 seconds of idle before the first probe, and then roughly 11 more minutes of probing. Two hours of a socket believing it has a peer is unacceptable for an application session, which is why the application-level machine below uses a 30-second ping with a 90-second miss budget. The general principle from [Timeout and Timer-Driven Transitions](../../part-2-domain-model/10-timeout-and-timer-driven-transitions/README.md): **the detection interval is a product decision, and defaults are set for the wrong product.**

### The application session machine

TCP's machine is the transport. An application session — a WebSocket for a chat client, a long-lived gRPC stream, a device connection to an IoT gateway — has its own machine layered on top, with authentication, idleness, and draining that TCP knows nothing about.

```mermaid
stateDiagram-v2
    [*] --> Connecting : openSocket [rateLimitOk && tlsHandshakeOk]

    Connecting --> Authenticating : socketOpen / arm authTimeout(10s)
    Connecting --> Failed : tlsError
    Connecting --> Failed : connectTimeout [status unchanged]

    Authenticating --> Established : authenticate [tokenValid && !tokenExpired] / cancel authTimeout, claimOwnership
    Authenticating --> Rejected : authenticate [!tokenValid] / send close(4001)
    Authenticating --> Rejected : authTimeout [status unchanged] / send close(4008)

    state Established {
        [*] --> Active
        Active --> Idle : idleTimer [noFrames for 60s]
        Idle --> Active : recv frame
        Idle --> Idle : pingTimer [missedPongs < 3] / send ping, missedPongs++
        Active --> Active : recv pong / missedPongs = 0
    }

    Established --> Draining : serverShutdown / send close(1001) with reconnect hint
    Established --> Zombie : pongMissed [missedPongs >= 3] / releaseOwnership
    Established --> Closed : recv close frame / send close, releaseOwnership
    Established --> Closed : closeSession [clientInitiated] / releaseOwnership
    Established --> Rejected : sessionRevoked [entitlementLost] / send close(4003)

    Draining --> Closed : drainComplete [inFlightRequests == 0] / releaseOwnership
    Draining --> Closed : drainTimeout [15s elapsed] / forceClose, releaseOwnership

    Zombie --> Closed : reaperSweep [zombieFor > 5m] / archiveSession
    Zombie --> Established : reconnect [sameSessionToken && withinResumeWindow] / reclaimOwnership

    Closed --> [*]
    Failed --> [*]
    Rejected --> [*]
```

Four design choices are visible.

**`Established` is a Composite State with `Active` and `Idle` children.** The children share the parent's outgoing edges — close, revocation, drain, and zombie detection apply identically from both — and the parent owns the ownership claim released on every exit. That is the Part II Ch11 test satisfied twice over. The distinction between the children matters because idle sessions are the ones eligible for resource reduction: dropped from a hot in-memory index, downgraded to a cheaper heartbeat cadence.

**`Zombie` is the half-open State made explicit.** TCP has no name for "I believe we are connected and I am probably wrong"; the application machine should, because the correct behaviour there differs from both `Established` and `Closed`. A zombie session's ownership is released immediately — so another node may accept a reconnect — but its session data is retained for a resume window. Collapsing `Zombie` into `Closed` means every transient network blip forces a full re-authentication and loses in-session context, which on a mobile network is a constant.

**`Draining` is the deploy path, and omitting it is why deploys drop connections.** A server shutting down sends a close frame with a reconnect hint, stops accepting new work, waits for in-flight requests, then closes. The `drainTimeout` edge is mandatory: a client that ignores the close frame must not hold the deploy open forever.

**Authentication is a State, not a Guard on `Established`.** The connection is physically open before the token is validated, and that interval is real and attackable — it needs its own timeout, its own rate limit, and its own metric. A machine that goes straight from `Connecting` to `Established` has no place to put the 10-second auth budget.

### Session ownership under a load balancer

An application session's State lives in the memory of one node — the socket is physically there. This makes it the clearest instance of single-owner state in this book, per [Distributed State Ownership](../../part-4-distributed-systems/03-distributed-state-ownership/README.md).

```mermaid
flowchart TD
    C["Client"] --> LB["Load balancer"]
    LB -->|"new connection: least-conn"| N1["Node A"]
    LB -->|"reconnect: session token routes here if alive"| N2["Node B"]
    N1 --> REG[("session_registry<br/>owner_node, epoch, last_seen_at")]
    N2 --> REG
    REG --> RP["Router / presence service:<br/>which node holds session S?"]
    RP -->|"outbound message for session S"| N1
    N3["Node C (crashed)"] -.->|"heartbeat stopped"| REG
    REG -->|"owner heartbeat stale > 30s"| RE["Reaper: mark sessions ZOMBIE,<br/>release ownership"]
```

The registry is the only shared State, and it holds the minimum: which node owns the session, an ownership `epoch`, and a liveness timestamp. Everything else — the socket, the buffers, the in-session context — stays on the owning node, because replicating it would cost more than re-establishing it.

The `epoch` is the fencing token, and it is what makes reconnect-during-partition safe:

```mermaid
sequenceDiagram
    participant CL as Client
    participant NA as Node A (original owner)
    participant REG as session_registry
    participant NB as Node B
    participant RT as Router

    Note over CL,NA: session S ESTABLISHED on Node A, epoch 1
    Note over NA: network partition — A is alive but unreachable from the client
    CL->>NB: reconnect(sessionToken S)
    NB->>REG: claim(S, node=B, expectedEpoch=1) -> UPDATE ... SET owner='B', epoch=2 WHERE epoch=1
    REG-->>NB: 1 row — ownership acquired, epoch 2
    NB->>CL: resumed (ZOMBIE -> ESTABLISHED)
    Note over NA: partition heals; A still thinks it owns S
    NA->>REG: heartbeat(S, node=A, epoch=1)
    REG-->>NA: 0 rows — epoch is 2
    NA->>NA: ownership lost -> close local socket, discard buffers
    RT->>REG: where is S? -> node B, epoch 2
    RT->>NB: deliver message
```

Without the epoch, both nodes report themselves as owners, the router picks one, and messages are delivered to a socket the client is no longer reading. This is the identical mechanism to the elevator's hall-call `version` in [Elevator Control System](../07-elevator-control-system/README.md) and the playback slot claim in [Media Player Session](../08-media-player-session/README.md): a compare-and-set on a single row is how mutually exclusive claims are resolved, and a distributed lock is not needed for any of them.

Note also what happened to Node A. It did not learn it was replaced from a message; it learned by *failing to renew*. Renewal-based ownership discovery is the same timer-only detection principle as TCP keepalive, applied to ownership rather than liveness.

### Sticky routing is a Guard, not a hash

The load balancer's job here is more subtle than consistent hashing. A new connection should go to the least-loaded node; a *reconnect* carrying a session token should go to the node that still owns that session, if it is alive, and to any node otherwise. That is a Guard evaluated against the registry, not a hash function — a hash cannot express "unless the owner is dead."

Cookie-based or IP-hash stickiness gets this wrong in the expensive direction: it pins the client to a dead node and produces a connection loop. The registry lookup costs one Redis read per reconnect, which is affordable precisely because reconnects are rare compared to frames.

## Model / Design

```mermaid
classDiagram
    class AppSession {
        UUID id
        String sessionToken
        UUID userId
        UUID deviceId
        String status
        String substatus
        String ownerNode
        long epoch
        int missedPongs
        Instant lastSeenAt
        Instant resumeDeadline
        long version
    }
    class NodeRegistration {
        String nodeId
        String zone
        int sessionCount
        Instant heartbeatAt
        String status
    }
    class SessionState {
        <<sealed interface>>
    }
    class TransitionLogEntry {
        UUID contextId
        String fromStatus
        String toStatus
        String trigger
    }
    AppSession "0..*" --> "1" NodeRegistration : ownedBy
    AppSession "1" --> "1" SessionState : current
    AppSession "1" --> "0..*" TransitionLogEntry
```

### Happy path

```mermaid
sequenceDiagram
    participant CL as Client
    participant LB as Load balancer
    participant N as Node B
    participant REG as session_registry (Redis + Postgres)
    participant AU as AuthService

    CL->>LB: WSS /connect (no session token)
    LB->>N: least-connections
    N->>N: CONNECTING (TLS complete) -> AUTHENTICATING / arm authTimeout(10s)
    CL->>N: {type: AUTH, token: eyJ...}
    N->>AU: verify(token)
    AU-->>N: valid, userId U, exp in 3600s
    N->>REG: INSERT session S owner=B epoch=1 status=ESTABLISHED substatus=ACTIVE
    N->>N: cancel authTimeout; arm pingTimer(30s), idleTimer(60s)
    N-->>CL: {type: READY, sessionToken: S, resumeWindowSec: 300}
    loop every 30s idle
        N->>CL: ping
        CL-->>N: pong
        N->>N: missedPongs = 0; refresh last_seen_at in Redis
    end
    CL->>N: application frames
    N->>N: Idle -> Active (intra-composite; ownership untouched)
    CL->>N: close frame (1000 normal)
    N->>REG: release ownership, status CLOSED
    N->>N: append Transition Log: ESTABLISHED -> CLOSED, trigger RECV_CLOSE
```

### Failure path: half-open detection and resume

```mermaid
sequenceDiagram
    participant CL as Client (mobile, entering tunnel)
    participant N as Node B
    participant REG as session_registry
    participant RP as Reaper

    Note over CL,N: ESTABLISHED.ACTIVE, epoch 1
    Note over CL: radio drops; no FIN, no close frame, no RST
    N->>CL: ping (t+30s)
    Note over N: no pong; missedPongs = 1
    N->>CL: ping (t+60s)
    Note over N: missedPongs = 2
    N->>CL: ping (t+90s)
    N->>N: missedPongs = 3 -> ESTABLISHED -> ZOMBIE / releaseOwnership
    N->>REG: owner_node = NULL, status = ZOMBIE, resume_deadline = now()+5m
    Note over CL: t+120s, radio returns
    CL->>REG: reconnect(sessionToken S) routed by the LB to any node
    REG-->>CL: session S is ZOMBIE, within resume window
    CL->>N: (may land on a different node) claim(S, expectedEpoch=1) -> epoch 2
    Note over CL: ZOMBIE -> ESTABLISHED, in-session context preserved
    Note over RP: had the client not returned, reaperSweep at t+5m -> CLOSED
```

Three properties make that path correct. Ownership is released on entry to `Zombie`, not on entry to `Closed` — otherwise the reconnect cannot be accepted by any node until the reaper runs. The resume window is bounded, so zombie rows do not accumulate. And the reconnect is an ownership CAS, so two simultaneous reconnect attempts (a retrying client that sent two) resolve to one winner.

The subtle bug this design avoids: releasing ownership without incrementing the epoch. If Node B's socket later revives — the radio returns and the old TCP connection is still alive, which happens — B would still believe it owns the session and would keep writing frames to it. Incrementing the epoch on every claim, and rejecting heartbeats with a stale epoch, is what forces the old owner to discover it has been replaced.

## Code

```java
package com.handbook.statemachine.session;

public sealed interface SessionState {

    String name();
    default String substatus() { return null; }
    default boolean terminal() { return false; }
    default boolean holdsOwnership() { return false; }

    record Connecting(Instant openedAt) implements SessionState {
        public String name() { return "CONNECTING"; }
    }
    record Authenticating(Instant deadline) implements SessionState {
        public String name() { return "AUTHENTICATING"; }
    }

    /** Established composite: both children hold ownership, both share every exit edge. */
    sealed interface EstablishedChild extends SessionState {
        UUID userId();
        long epoch();
        int missedPongs();
        default String name() { return "ESTABLISHED"; }
        default boolean holdsOwnership() { return true; }
    }
    record Active(UUID userId, long epoch, int missedPongs, Instant lastFrameAt)
            implements EstablishedChild { public String substatus() { return "ACTIVE"; } }
    record Idle(UUID userId, long epoch, int missedPongs, Instant idleSince)
            implements EstablishedChild { public String substatus() { return "IDLE"; } }

    record Draining(UUID userId, long epoch, int inFlight, Instant deadline)
            implements SessionState {
        public String name() { return "DRAINING"; }
        public boolean holdsOwnership() { return true; }
    }
    /** The half-open State: ownership already released, data retained until the deadline. */
    record Zombie(UUID userId, long epoch, Instant resumeDeadline) implements SessionState {
        public String name() { return "ZOMBIE"; }
    }
    record Closed(String closeCode, Instant at) implements SessionState {
        public String name() { return "CLOSED"; }
        public boolean terminal() { return true; }
    }
    record Rejected(int wsCloseCode, String reason) implements SessionState {
        public String name() { return "REJECTED"; }
        public boolean terminal() { return true; }
    }
    record Failed(String cause) implements SessionState {
        public String name() { return "FAILED"; }
        public boolean terminal() { return true; }
    }
}
```

`holdsOwnership()` on the State is the invariant made mechanical: the reaper and the router both ask the State whether a registry claim should exist, rather than each maintaining its own list of "connected-ish" States. Adding a State later cannot silently omit itself from ownership accounting.

Transition resolution, with the composite-level edges handled before the per-child switch — the innermost-first resolution from Part II Ch11 inverted for readability, since here the parent edges are unconditional:

```java
@Component
public class SessionTransitions {

    private static final int PONG_BUDGET = 3;

    public SessionState next(SessionState current, SessionTrigger trigger, SessionPolicy policy) {
        // Composite-level edges: legal from Active and Idle alike.
        if (current instanceof SessionState.EstablishedChild e) {
            switch (trigger) {
                case SessionTrigger.RecvClose c ->
                        { return new SessionState.Closed(c.code(), Instant.now()); }
                case SessionTrigger.SessionRevoked r ->
                        { return new SessionState.Rejected(4003, r.reason()); }
                case SessionTrigger.ServerShutdown s ->
                        { return new SessionState.Draining(e.userId(), e.epoch(),
                                  s.inFlight(), Instant.now().plusSeconds(15)); }
                case SessionTrigger.OwnershipLost o ->
                        { return new SessionState.Closed("EPOCH_FENCED", Instant.now()); }
                default -> { /* fall through to the child edges */ }
            }
        }

        return switch (current) {
            case SessionState.Connecting s -> switch (trigger) {
                case SessionTrigger.SocketOpen o ->
                        new SessionState.Authenticating(Instant.now().plusSeconds(10));
                case SessionTrigger.TlsError t -> new SessionState.Failed(t.detail());
                case SessionTrigger.ConnectTimeout t -> new SessionState.Failed("CONNECT_TIMEOUT");
                default -> throw new InvalidTransitionException("CONNECTING", trigger);
            };

            case SessionState.Authenticating s -> switch (trigger) {
                case SessionTrigger.Authenticate a when a.tokenValid() && !a.tokenExpired() ->
                        new SessionState.Active(a.userId(), a.claimedEpoch(), 0, Instant.now());
                case SessionTrigger.Authenticate a -> new SessionState.Rejected(4001, "BAD_TOKEN");
                case SessionTrigger.AuthTimeout t -> new SessionState.Rejected(4008, "AUTH_TIMEOUT");
                default -> throw new InvalidTransitionException("AUTHENTICATING", trigger);
            };

            case SessionState.Active s -> switch (trigger) {
                case SessionTrigger.RecvFrame f ->
                        new SessionState.Active(s.userId(), s.epoch(), 0, Instant.now());
                case SessionTrigger.RecvPong p ->
                        new SessionState.Active(s.userId(), s.epoch(), 0, s.lastFrameAt());
                case SessionTrigger.IdleTimer t ->
                        new SessionState.Idle(s.userId(), s.epoch(), s.missedPongs(), Instant.now());
                case SessionTrigger.CloseSession c ->
                        new SessionState.Closed("CLIENT_CLOSE", Instant.now());
                default -> throw new InvalidTransitionException("ESTABLISHED.ACTIVE", trigger);
            };

            case SessionState.Idle s -> switch (trigger) {
                case SessionTrigger.RecvFrame f ->
                        new SessionState.Active(s.userId(), s.epoch(), 0, Instant.now());
                case SessionTrigger.RecvPong p ->
                        new SessionState.Idle(s.userId(), s.epoch(), 0, s.idleSince());
                case SessionTrigger.PingTimer t when s.missedPongs() + 1 < PONG_BUDGET ->
                        new SessionState.Idle(s.userId(), s.epoch(), s.missedPongs() + 1, s.idleSince());
                // The half-open detection Transition — the only one a timer can make.
                case SessionTrigger.PingTimer t ->
                        new SessionState.Zombie(s.userId(), s.epoch(),
                                Instant.now().plus(policy.resumeWindow()));
                default -> throw new InvalidTransitionException("ESTABLISHED.IDLE", trigger);
            };

            case SessionState.Draining s -> switch (trigger) {
                case SessionTrigger.RequestCompleted r when s.inFlight() - 1 == 0 ->
                        new SessionState.Closed("DRAINED", Instant.now());
                case SessionTrigger.RequestCompleted r ->
                        new SessionState.Draining(s.userId(), s.epoch(), s.inFlight() - 1, s.deadline());
                case SessionTrigger.DrainTimeout t ->
                        new SessionState.Closed("DRAIN_TIMEOUT", Instant.now());
                default -> throw new InvalidTransitionException("DRAINING", trigger);
            };

            case SessionState.Zombie s -> switch (trigger) {
                case SessionTrigger.Reconnect r when Instant.now().isBefore(s.resumeDeadline()) ->
                        new SessionState.Active(s.userId(), s.epoch() + 1, 0, Instant.now());
                case SessionTrigger.Reconnect r ->
                        throw new GuardFailedException("RESUME_WINDOW_EXPIRED");
                case SessionTrigger.ReaperSweep w ->
                        new SessionState.Closed("ZOMBIE_REAPED", Instant.now());
                default -> throw new InvalidTransitionException("ZOMBIE", trigger);
            };

            case SessionState.Closed s, SessionState.Rejected s2, SessionState.Failed s3 ->
                    throw new InvalidTransitionException(current.name(), trigger);
        };
    }
}
```

Ownership claim and fenced heartbeat — the two statements the whole distributed design rests on:

```java
@Service
@RequiredArgsConstructor
public class SessionOwnershipService {

    private final SessionRegistryRepository registry;
    private final String nodeId;

    /** Compare-and-set on the epoch. Exactly one concurrent claimant wins. */
    public long claim(String sessionToken, long expectedEpoch) {
        int rows = registry.claimOwnership(sessionToken, nodeId, expectedEpoch);
        if (rows == 0) throw new ConcurrentTransitionException(sessionToken, expectedEpoch);
        return expectedEpoch + 1;
    }

    /** A heartbeat that fails is how a partitioned owner discovers it was replaced. */
    @Scheduled(fixedDelay = 5_000)
    public void heartbeatOwnedSessions() {
        for (LiveSession s : localSessions.values()) {
            int rows = registry.touch(s.token(), nodeId, s.epoch());
            if (rows == 0) {
                // Fenced: another node owns this session now. Stop writing to the socket.
                s.applyTrigger(new SessionTrigger.OwnershipLost());
            }
        }
    }
}
```

## Database

Session State is hot, short-lived, and read on every routing decision, so the live copy belongs in Redis. Postgres holds the durable registry for routing correctness and the Transition Log for post-incident analysis. Both, not one — the split follows [Persistence Strategies](../../part-3-architecture/07-persistence-strategies/README.md): the authoritative claim must survive a Redis flush, while `last_seen_at` must not cost a disk write every 30 seconds per session.

```sql
CREATE TABLE session_registry (
    session_token    VARCHAR(64) PRIMARY KEY,
    id               UUID         NOT NULL UNIQUE,
    user_id          UUID         NOT NULL,
    device_id        UUID         NOT NULL,
    status           VARCHAR(16)  NOT NULL DEFAULT 'CONNECTING',
    substatus        VARCHAR(16),
    owner_node       VARCHAR(64),                       -- NULL exactly when ownership is released
    epoch            BIGINT       NOT NULL DEFAULT 1,   -- the fencing token
    missed_pongs     SMALLINT     NOT NULL DEFAULT 0,
    protocol         VARCHAR(16)  NOT NULL DEFAULT 'WSS',
    remote_ip        INET,
    connected_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_seen_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resume_deadline  TIMESTAMPTZ,
    closed_at        TIMESTAMPTZ,
    close_code       VARCHAR(32),
    version          BIGINT       NOT NULL DEFAULT 0,

    CONSTRAINT sess_status_valid CHECK (status IN
        ('CONNECTING','AUTHENTICATING','ESTABLISHED','DRAINING','ZOMBIE',
         'CLOSED','REJECTED','FAILED')),
    CONSTRAINT sess_substatus_pairing CHECK ((status = 'ESTABLISHED') = (substatus IS NOT NULL)),
    CONSTRAINT sess_substatus_valid CHECK (substatus IS NULL OR substatus IN ('ACTIVE','IDLE')),
    -- States that hold ownership must name an owner; States that do not must not.
    CONSTRAINT sess_ownership_pairing CHECK (
        (status IN ('ESTABLISHED','DRAINING','AUTHENTICATING')) = (owner_node IS NOT NULL)),
    -- A zombie without a deadline never gets reaped.
    CONSTRAINT sess_zombie_has_deadline CHECK ((status = 'ZOMBIE') = (resume_deadline IS NOT NULL)),
    CONSTRAINT sess_terminal_has_close CHECK (
        (status IN ('CLOSED','REJECTED','FAILED')) = (closed_at IS NOT NULL))
);

-- The router's query: which node holds this user's live sessions?
CREATE INDEX idx_sess_user_live ON session_registry (user_id, owner_node)
    WHERE status IN ('ESTABLISHED','DRAINING');

-- The reaper's query: zombies past their resume window.
CREATE INDEX idx_sess_zombie_due ON session_registry (resume_deadline)
    WHERE status = 'ZOMBIE';

-- Node-failure sweep: everything a dead node claimed.
CREATE INDEX idx_sess_by_owner ON session_registry (owner_node, last_seen_at)
    WHERE owner_node IS NOT NULL;

-- Optional per-device session cap, enforced by the schema rather than by a count Guard.
CREATE UNIQUE INDEX idx_sess_one_live_per_device
    ON session_registry (user_id, device_id)
    WHERE status IN ('AUTHENTICATING','ESTABLISHED','DRAINING','ZOMBIE');

CREATE TABLE node_registrations (
    node_id       VARCHAR(64) PRIMARY KEY,
    zone          VARCHAR(32) NOT NULL,
    session_count INT         NOT NULL DEFAULT 0,
    status        VARCHAR(16) NOT NULL DEFAULT 'READY',
    heartbeat_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT node_status_valid CHECK (status IN ('STARTING','READY','DRAINING','DOWN'))
);
```

The ownership CAS and the fenced heartbeat:

```sql
-- Claim: succeeds for exactly one concurrent claimant.
UPDATE session_registry
   SET owner_node   = $2,
       epoch        = epoch + 1,
       status       = 'ESTABLISHED',
       substatus    = 'ACTIVE',
       missed_pongs = 0,
       resume_deadline = NULL,
       last_seen_at = now(),
       version      = version + 1
 WHERE session_token = $1
   AND epoch = $3
   AND status IN ('ZOMBIE','AUTHENTICATING');

-- Fenced heartbeat: 0 rows means this node has been replaced and must stop writing.
UPDATE session_registry
   SET last_seen_at = now()
 WHERE session_token = $1 AND owner_node = $2 AND epoch = $3;

-- Node-failure sweep: sessions whose owner stopped heartbeating become zombies,
-- releasing ownership so a reconnect can land anywhere.
UPDATE session_registry s
   SET status = 'ZOMBIE',
       substatus = NULL,
       owner_node = NULL,
       resume_deadline = now() + INTERVAL '5 minutes',
       version = version + 1
  FROM node_registrations n
 WHERE s.owner_node = n.node_id
   AND s.status IN ('ESTABLISHED','DRAINING','AUTHENTICATING')
   AND n.heartbeat_at < now() - INTERVAL '30 seconds';
```

Diagnostics that mirror the TCP lessons above:

```sql
-- The CLOSE_WAIT analogue: sessions stuck in a State whose only exit is an external command.
SELECT status, count(*), min(last_seen_at) AS oldest
  FROM session_registry
 WHERE status IN ('AUTHENTICATING','DRAINING')
   AND last_seen_at < now() - INTERVAL '2 minutes'
 GROUP BY status;

-- Half-open rate by client platform: is the ping budget right for mobile?
SELECT metadata->>'platform' AS platform,
       count(*) FILTER (WHERE to_status = 'ZOMBIE')::NUMERIC
     / NULLIF(count(*) FILTER (WHERE to_status = 'ESTABLISHED'), 0) AS zombie_ratio
  FROM transition_log
 WHERE context_type = 'APP_SESSION' AND recorded_at >= now() - INTERVAL '1 day'
 GROUP BY 1 ORDER BY 2 DESC;

-- Resume success: of sessions that became zombies, how many came back?
SELECT count(*) FILTER (WHERE to_status = 'ESTABLISHED' AND from_status = 'ZOMBIE')::NUMERIC
     / NULLIF(count(*) FILTER (WHERE to_status = 'ZOMBIE'), 0) AS resume_rate
  FROM transition_log
 WHERE context_type = 'APP_SESSION' AND recorded_at >= now() - INTERVAL '7 days';
```

`zombie_ratio` split by platform is the metric that tells whether the 3-ping budget is tuned correctly. A mobile zombie ratio far above the desktop one means the budget is too tight for cellular latency, and the fix is a per-platform `SessionPolicy` rather than a global change — the same "defaults are set for the wrong product" point, made measurable.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Half-open detection | rely on TCP keepalive | application ping with a short budget | Application ping. A 7200-second default means two hours of a wrong belief. |
| Half-open representation | collapse into `Closed` | explicit `Zombie` with a resume window | Explicit. Every mobile blip would otherwise force re-authentication. |
| Ownership release | on entry to `Closed` | on entry to `Zombie` | On `Zombie`. Otherwise no node can accept the reconnect until the reaper runs. |
| Ownership fencing | `owner_node` alone | `owner_node` + monotonic `epoch` | Epoch. Without it a healed partition leaves two nodes believing they own the session. |
| Owner failure discovery | notify the old owner | old owner's heartbeat fails | Failed renewal. A partitioned node cannot be notified, by definition. |
| Sticky routing | cookie or IP hash | registry lookup on reconnect | Registry. A hash pins clients to dead nodes and produces reconnect loops. |
| Authentication | Guard on entering `Established` | its own `Authenticating` State | Own State. The open-but-unauthenticated interval needs a timeout, a rate limit, and a metric. |
| `Established` internals | one flat State | composite with `Active`/`Idle` | Composite. Idleness drives resource decisions and shares every exit edge. |
| Deploy behaviour | close sockets on shutdown | `Draining` with a bounded timeout | Draining. And the timeout is mandatory, or a stubborn client blocks the deploy. |
| Simultaneous close | assume one initiator | a State for the collision | Model it. Both-sides-close happens under load and is otherwise mishandled silently. |
| Identity reuse | reuse session tokens immediately | quarantine, as `TIME_WAIT` does | Quarantine or never reuse. A delayed frame for a dead session must not reach a new one. |
| Live State storage | Postgres | Redis for liveness, Postgres for claims and log | Both. `last_seen_at` per 30s per session is not a disk workload; the ownership claim must survive a flush. |
| Per-device session cap | count Guard in code | partial unique index | Index. Count Guards race; this is the third time in Part VI. |
| Ping budget | one global value | per-platform `SessionPolicy` | Per-platform. Cellular and desktop have different loss profiles, and the metric proves it. |

## Interview Angle

- Being able to draw TCP's machine including `CLOSE_WAIT`, `TIME_WAIT`, and `CLOSING` is worth less than being able to say what each one absorbs. `TIME_WAIT` prevents a delayed segment from reaching a new connection on a reused four-tuple; that sentence is the answer.
- "Thousands of sockets in `CLOSE_WAIT`" is a common debugging question with a state-machine answer: it is the only State whose exit Trigger comes from application code, so the application is not calling `close()`. Generalising it — any State exited only by an external command can leak — is the strong version.
- Half-open detection is the conceptual core. The answer that "there is no mechanism other than send-and-timeout, because the peer cannot tell you it is gone" demonstrates understanding of why every layer re-implements keepalive.
- Expect a load-balancer follow-up. Naming the epoch as a fencing token, and describing the old owner discovering its replacement through a failed heartbeat rather than a notification, is what separates this from "use sticky sessions."
- Ask about deploys. A candidate who adds a `Draining` State with a bounded timeout has operated a real WebSocket fleet; one who closes all sockets has not.
- Simultaneous close is a good trap. Most session designs cannot represent it, and noticing that both sides end up in the quarantine State shows the machine is being reasoned about as two machines rather than one.

## Key Takeaways

- A connection is two independent machines maintaining a shared fiction with no shared memory; every peculiarity of TCP's eleven States follows from that, not from history.
- `TIME_WAIT` is a quarantine State that exists to absorb late Triggers and to prevent a reused identity from inheriting the previous occupant's messages — a pattern any system that recycles identifiers must copy.
- `CLOSE_WAIT` is the general hazard of a State whose only exit Trigger is a command from outside the machine: such States leak and need either a timeout edge or an alert.
- Divergence between two machines with no shared memory is detectable only by sending something and timing out, which is why every protocol layer re-implements keepalives with its own interval.
- `Zombie` makes half-open explicit: ownership is released immediately so a reconnect can land anywhere, while session data is retained for a bounded resume window.
- Session ownership in a load-balanced fleet is a compare-and-set on a monotonic `epoch`; the displaced owner learns it was replaced by a failed heartbeat, never by a message.
- Authentication and draining deserve their own States because each owns a distinct timeout budget that has nowhere else to live.
- If both parties can initiate the same Transition, the machine needs a State for the collision — the lesson `CLOSING` teaches and most application session designs omit.
- Next: [Game Character State Machine](../11-game-character-state-machine/README.md) inverts nearly every assumption in this chapter: thousands of Triggers per second, no durable Transition Log, and correctness measured in frames.
