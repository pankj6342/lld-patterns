# Real-Time Chat Fan-out

> When Delivery must complete in tens of milliseconds to live connections spread across many nodes, what replaces the retry queue — and what happens to the client that cannot keep up?

**Depends on:** [Waitlist and Back-in-Stock Notifier](../05-waitlist-and-back-in-stock-notifier/README.md), [Part I — Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Part II — Topic and Channel](../../part-2-domain-model/03-topic-and-channel/README.md), [Part II — Subscriber and Consumer](../../part-2-domain-model/06-subscriber-and-consumer/README.md), [Part III — Push vs Pull Delivery](../../part-3-architecture/03-push-vs-pull-delivery/README.md), [Part III — Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md), [Part IV — Kafka, SQS, and Redis Pub-Sub Mechanics](../../part-4-distributed-systems/03-kafka-sqs-and-redis-pubsub-mechanics/README.md), [Part IV — Ordering Guarantees](../../part-4-distributed-systems/04-ordering-guarantees/README.md), [Part IV — Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md), [Part V — Mediator and Event Bus](../../part-5-design-patterns/09-mediator-and-event-bus/README.md)
**Used by:** [Social Feed and Activity Notifications](../08-social-feed-and-activity-notifications/README.md)

## Core Idea

Chat inverts the economics of every previous chapter. The Subscriber is a live socket rather than a durable row, the latency budget is 50 ms rather than four hours, and a retry queue is useless because a Message that arrives two seconds late has already been superseded on screen. What replaces retry is a *durable log plus a resumable cursor*: push is a latency optimization layered over a pull-based source of truth, and any client that falls behind is switched from push to pull rather than being retried. That hybrid, and the per-room sequence number that makes it possible, are the whole design.

## Concept

### Requirements

| Functional | Detail |
|---|---|
| Send / receive | A Message posted to a room appears for all connected members within ~100 ms p99 |
| Rooms | Direct messages (2 members) through large channels (100,000+ members) |
| Ordering | Total order within a room, identical for every Subscriber |
| History | Scrollback and catch-up after disconnect, no gaps and no duplicates on screen |
| Presence | Online/away/offline, plus typing indicators |
| Read state | Per-member read cursor; unread counts |
| Multi-device | One member with three devices sees identical state on all of them |
| Offline handoff | A member with no live connection gets a push Notification instead |
| Edits / deletions | Mutations propagate to everyone who already received the original |

Non-functional: a single node holds 100,000 concurrent connections; a slow or malicious client must not degrade anyone else; a gateway node restart must not lose Messages; and Message loss is unacceptable while Message duplication is merely a client-side inconvenience.

### Chain instantiation

| Chain link | Instantiation |
|---|---|
| **Event** | A chat Message: room id, sender, body, client-generated id, server-assigned sequence |
| **Topic** | The room — the natural ordering and Subscription scope |
| **Channel** | WebSocket for connected devices; push Notification for disconnected ones |
| **Subscription** | Two layers: durable room membership, and an ephemeral socket session with a cursor |
| **Delivery** | A frame written to a socket's outbound buffer |
| **Acknowledgment** | The client's cursor advance (`ack seq=N`), sent in batches rather than per Message |
| **Retry / DLQ** | No retry. A failed Delivery is repaired by the client resuming from its cursor |
| **Ordering** | Total order per room, guaranteed by a per-room monotonic sequence assigned at write |
| **Idempotency** | Client-generated `client_message_id` deduplicates sends; `sequence_number` deduplicates receives |

The retry row is the conceptual pivot. Retrying a socket write is meaningless — either the socket is alive, in which case the write succeeded into the buffer, or it is dead, in which case there is nothing to retry to. Recovery is not a retry policy but a *resume protocol*: the client reconnects, presents its last known sequence, and the server replays from the durable log. This makes the durable log mandatory, not optional, and it means the system is fundamentally pull-based with push as an accelerant. Designs that treat the socket as the source of truth lose Messages on every network blip.

### Architecture

```mermaid
flowchart TD
    C1["Client A (web)"] -.->|WebSocket| G1["Gateway node 1"]
    C2["Client B (mobile)"] -.->|WebSocket| G1
    C3["Client C (web)"] -.->|WebSocket| G2["Gateway node 2"]
    G1 --> API["Message service"]
    API --> SEQ["Per-room sequencer<br/>(monotonic seq assignment)"]
    SEQ --> LOG["messages table<br/>durable, partitioned by room"]
    LOG --> BUS["Room bus<br/>(Redis Pub/Sub or Kafka, keyed by room)"]
    BUS --> G1
    BUS --> G2
    BUS --> G3["Gateway node 3"]
    G1 --> SESS1["Local session registry:<br/>room -> sockets on THIS node"]
    G2 --> SESS2["Local session registry"]
    SESS1 -.->|frame| C1
    SESS1 -.->|frame| C2
    SESS2 -.->|frame| C3
    LOG --> OFF["Offline detector"]
    OFF --> PUSH["Push Notification<br/>(multi-channel service)"]
    G1 --> PRES["Presence store<br/>(Redis, TTL heartbeats)"]
    G2 --> PRES
    C1 -.->|"GET /rooms/{id}/messages?after=seq"| API
```

Three properties of this topology matter.

The bus delivers each room Message **once per gateway node**, not once per Subscriber. A 100,000-member room spread across 50 nodes produces 50 bus Deliveries and 100,000 local socket writes, rather than 100,000 bus Deliveries. This is the difference between a bus that saturates and one that does not, and it is why the session registry is *node-local* — a global registry would have to be consulted per Message per Subscriber.

The durable write happens *before* the bus publish, and the bus carries the already-sequenced Message. Publishing first and persisting asynchronously would let a client see a Message that a subsequent database failure erases, and would make the sequence number unavailable at fan-out time. The cost is that the write latency is on the critical path, which is acceptable at single-digit milliseconds for an insert into a partitioned table.

The pull path (`GET /rooms/{id}/messages?after=seq`) is a first-class API, not a fallback bolted on. Every catch-up, every scrollback, every slow-client recovery, and every cold start uses it. It is the reason push can be lossy and the system still correct.

### Ordering: one sequencer per room

Total order within a room is a product requirement — two members must not see a question and its answer in different orders — and it is the hardest guarantee here because sends arrive concurrently at different gateway nodes.

Three mechanisms are available, and only one is correct.

| Mechanism | Result |
|---|---|
| Client timestamps | Broken. Clock skew reorders Messages, per [Clock Drift and Event Ordering](../../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md) |
| Server wall-clock timestamps | Still broken across nodes; also collides under load |
| Monotonic per-room sequence assigned at the single write point | Correct |

The sequence is assigned inside the same transaction as the Message insert, so the durable log *is* the order. Implementation options trade throughput for simplicity: a `next_sequence` column on the `rooms` row updated with `RETURNING` serializes writes per room and is correct and simple; a Postgres sequence per room does not guarantee gap-free ordering under rollback; and routing all writes for a room to a single partition consumer (Kafka keyed by room id) moves sequencing out of the database and scales further at the cost of an extra hop.

The row-update approach is the right default. Per-room write contention is bounded by human typing speed — even a very busy room sees tens of writes per second — and the serialization point is per room, so millions of rooms proceed in parallel. Gap-free sequences are worth the serialization, because gap-free is what lets a client detect loss: seeing 41 then 43 means 42 exists and is missing, whereas with a gappy sequence the client cannot distinguish loss from a rolled-back write.

```mermaid
sequenceDiagram
    participant A as Client A
    participant G1 as Gateway 1
    participant MS as Message service
    participant DB as Postgres
    participant BUS as Room bus
    participant G2 as Gateway 2
    participant C as Client C
    A->>G1: send {roomId, clientMessageId, body}
    G1->>MS: post(message)
    MS->>DB: BEGIN
    MS->>DB: UPDATE rooms SET next_sequence = next_sequence + 1<br/>WHERE id=$1 RETURNING next_sequence
    DB-->>MS: seq = 8842
    MS->>DB: INSERT messages (..., sequence_number=8842)<br/>ON CONFLICT (room_id, client_message_id) DO NOTHING
    MS->>DB: COMMIT
    MS-->>G1: ack {clientMessageId, seq: 8842, serverTime}
    G1-->>A: ack (optimistic bubble reconciled)
    MS->>BUS: publish room:{id} {seq: 8842, ...}
    BUS->>G1: frame
    BUS->>G2: frame
    G1->>A: deliver (already rendered; deduped on clientMessageId)
    G2->>C: deliver seq 8842
    C->>G2: ack cursor = 8842 (batched, every 500 ms)
```

`ON CONFLICT (room_id, client_message_id) DO NOTHING` is the send-side Deduplication guard. A mobile client that retries a send after a network timeout must not create two Messages, and the client-generated id makes the retry idempotent. Returning the existing sequence on conflict lets the client reconcile its optimistic bubble either way.

Batched Acknowledgment — a cursor advance every 500 ms rather than one ack per Message — is what keeps the upstream direction cheap. In a busy room, per-Message acks from 100,000 clients would exceed the Message volume itself by orders of magnitude.

### Backpressure: the slow consumer

This is the failure mode that defines chat infrastructure. A client on a train, a browser tab throttled in the background, or a client deliberately not reading its socket will not consume frames as fast as they arrive. The kernel's send buffer fills, the write becomes non-writable, and frames accumulate in the application's outbound queue. With an unbounded queue, one such client exhausts the node's heap and kills every other connection on it — a single slow client causing a 100,000-connection outage.

The queue must therefore be bounded, and the interesting question is what to do when it fills. In chat, dropping Messages is unacceptable and blocking the fan-out loop is worse.

```mermaid
stateDiagram-v2
    [*] --> STREAMING : socket connected, cursor synced
    STREAMING --> LAGGING : outbound queue > soft watermark
    LAGGING --> STREAMING : queue drains below watermark
    LAGGING --> RESYNC_REQUIRED : queue > hard watermark
    RESYNC_REQUIRED --> CATCHING_UP : client pulls from cursor via HTTP
    CATCHING_UP --> STREAMING : client cursor reaches head
    RESYNC_REQUIRED --> DISCONNECTED : client ignores the resync signal
    STREAMING --> DISCONNECTED : socket closed, heartbeat missed
    DISCONNECTED --> [*] : session reaped after grace period
```

The `RESYNC_REQUIRED` transition is the key move. When a client crosses the hard watermark, the server **discards its queued frames**, sends a single small control frame `{type: "resync", fromSeq: <client's last acked>}`, and stops streaming to it. The client then pulls the gap over HTTP and resumes streaming. Memory is reclaimed immediately, no Message is lost because the durable log still holds everything, and the recovery cost is borne by the slow client alone.

This is strictly better than the alternatives. Dropping individual frames loses Messages permanently. Blocking the fan-out loop lets one slow client stall an entire room. Growing the queue kills the node. Disconnecting the client works but is heavier than necessary and produces a visible reconnect. The resync signal is small, targeted, and idempotent — sending it twice is harmless.

Watermarks should be tuned so the soft mark is a few hundred frames and the hard mark is a small number of megabytes per connection, which for 100,000 connections bounds worst-case outbound memory to a figure that can be reasoned about rather than discovered in production.

```mermaid
sequenceDiagram
    participant BUS as Room bus
    participant G as Gateway node
    participant SB as Session B (slow)
    participant SC as Session C (healthy)
    participant DB as Postgres
    participant B as Client B
    BUS->>G: room:42 seq 9001..9400 (burst)
    G->>SC: 400 frames written, buffer drains normally
    G->>SB: frames queue up — socket not writable
    G->>G: SB queue = 512 -> LAGGING (metric emitted)
    BUS->>G: seq 9401..9900
    G->>G: SB queue > hard watermark -> RESYNC_REQUIRED
    G->>SB: discard queued frames, free memory
    G->>B: {"type":"resync","fromSeq":8987}
    Note over G,SC: Session C is entirely unaffected —<br/>isolation is per session, not per room
    B->>DB: GET /rooms/42/messages?after=8987&limit=200
    DB-->>B: 200 messages + hasMore=true
    B->>DB: GET /rooms/42/messages?after=9187&limit=200
    DB-->>B: remaining messages, hasMore=false
    B->>G: resume {fromSeq: 9900}
    G->>G: SB -> STREAMING
```

### Presence and typing: deliberately unreliable

Presence has the opposite requirements to Messages, and treating it the same way is a common and expensive mistake.

| Aspect | Messages | Presence / typing |
|---|---|---|
| Durability | Mandatory | None — never persisted |
| Guarantee | At-least-once with client Deduplication | At-most-once, best effort |
| Staleness tolerance | Zero | Seconds |
| Volume | Human typing speed | 10–100× Message volume |
| Fan-out scope | Every member | Only members currently viewing the room |

Presence lives in Redis as `session:{userId}:{deviceId}` keys with a 45-second TTL refreshed by a 15-second client heartbeat. Absence of a key means offline; no explicit offline Event is needed, which conveniently handles the case where a client vanishes without closing its socket. Typing indicators are pure fire-and-forget with a 3–5 second client-side expiry and are never persisted, never retried, and never delivered to members who are not currently looking at the room.

The volume asymmetry drives two optimizations. Presence changes are coalesced and flushed on a 1–2 second tick rather than published per change, and typing Events are rate-limited per user per room to roughly one per two seconds. Without both, a large active room spends most of its bandwidth on ephemera. In a 100,000-member channel, presence fan-out should be suppressed entirely and replaced with an on-demand query for the visible member list — pushing 100,000 presence updates to 100,000 clients is a quadratic amount of work for information nobody reads.

### Large rooms and the fan-out ceiling

Room size changes the correct strategy qualitatively, which is the same lesson as [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md) applied to a latency-critical Channel.

| Room size | Strategy |
|---|---|
| 2–100 (DMs, small groups) | Push everything to every connected session; presence and typing fully enabled |
| 100–10,000 | Push Messages; coalesce presence; rate-limit typing |
| 10,000–1,000,000 | Push Messages to *active viewers* only; others get an unread-count update; presence on demand; typing disabled |
| Broadcast (1 sender, millions) | Push a lightweight "new content" signal; clients pull. Effectively a live feed, not chat |

The 10,000+ tier introduces the *active viewer* concept, which is the single most valuable optimization for large channels. A member with a socket open but the room not on screen does not need the Message body — they need an unread count. Sending a 2 KB Message body to 100,000 sockets when 800 people are actually looking at the room wastes 99 % of the bandwidth. Clients declare which room they are viewing via a `focus` control frame, and the gateway maintains `viewers` as a subset of `sessions`.

Write amplification is also worth naming: this design fans out on *read* (one Message row, computed unread counts) rather than on write (one row per member per Message). Fan-out-on-write for a 100,000-member channel would mean 100,000 inserts per Message, which is untenable at chat volumes. The consequence is that unread counts are derived from `head_sequence - read_cursor` rather than stored, which is exactly why the per-room sequence is the load-bearing abstraction of the whole design.

### API surface

The WebSocket protocol carries the real-time path; HTTP carries everything durable.

```
WS   /v1/ws                                  Authorization: Bearer <token>
  -> {"type":"subscribe","roomIds":[...],"cursors":{"42":8987}}
  -> {"type":"focus","roomId":42}             declares an active viewer
  -> {"type":"send","roomId":42,"clientMessageId":"...","body":"..."}
  -> {"type":"ack","roomId":42,"seq":9900}    batched cursor advance
  -> {"type":"typing","roomId":42}            best-effort, rate-limited
  -> {"type":"heartbeat"}                     every 15s
  <- {"type":"message","roomId":42,"seq":8842,...}
  <- {"type":"ack","clientMessageId":"...","seq":8842}
  <- {"type":"resync","roomId":42,"fromSeq":8987}
  <- {"type":"presence","roomId":42,"changes":[...]}
  <- {"type":"unread","roomId":77,"count":12,"headSeq":4410}

GET  /v1/rooms/{id}/messages?after={seq}&limit=200      -> 200 {messages[], hasMore}
GET  /v1/rooms/{id}/messages?before={seq}&limit=50      -> 200 (scrollback)
POST /v1/rooms/{id}/messages   {clientMessageId, body}  -> 201 {seq}   (HTTP send fallback)
POST /v1/rooms/{id}/read       {seq}                    -> 204
GET  /v1/rooms?cursor=                                  -> 200 {rooms[], unreadCounts}
GET  /v1/rooms/{id}/presence                            -> 200 (on demand for large rooms)
PATCH /v1/messages/{id}        {body}                   -> 200 (edit; new seq for the mutation)
DELETE /v1/messages/{id}                                -> 204 (tombstone, not a hard delete)
```

Sequence-based pagination rather than offset or timestamp pagination is required, not stylistic: it is stable under concurrent inserts, it is the same cursor the WebSocket path uses, and it makes gap detection trivial on the client.

Edits and deletions propagate as *new sequenced Events* rather than as in-place mutations. A client that received Message 8842 and is now offline must learn about the edit when it resumes, and the only way that happens is if the edit itself occupies a sequence number in the room's log. In-place mutation is invisible to the resume protocol, so edits silently fail to propagate to anyone who was disconnected — a bug that appears only for offline clients and is therefore found late.

## Model / Design

```mermaid
classDiagram
    class ChatMessage {
        +UUID id
        +UUID roomId
        +long sequenceNumber
        +UUID senderId
        +String clientMessageId
        +MessageType type
        +String body
        +UUID replyToId
        +Instant createdAt
        +Instant editedAt
        +boolean deleted
    }
    class Room {
        +UUID id
        +RoomType type
        +long nextSequence
        +long headSequence
        +int memberCount
        +FanoutStrategy strategy
    }
    class RoomMembership {
        +UUID roomId
        +UUID userId
        +long readCursor
        +MemberRole role
        +boolean muted
        +Instant joinedAt
    }
    class Session {
        <<ephemeral, node-local>>
        +String sessionId
        +UUID userId
        +String deviceId
        +Set~UUID~ subscribedRooms
        +UUID focusedRoom
        +Map~UUID,Long~ cursors
        +ArrayDeque~Frame~ outbound
        +SessionState state
        +int queueDepth
    }
    class SessionRegistry {
        <<node-local>>
        +register(Session)
        +sessionsFor(UUID roomId) List~Session~
        +viewersFor(UUID roomId) List~Session~
        +unregister(String)
    }
    class RoomBus {
        <<interface>>
        +publish(UUID, Frame)
        +subscribeNode(Consumer~Frame~)
    }
    class FanoutDispatcher {
        +dispatch(UUID roomId, Frame)
    }
    Room "1" --> "*" ChatMessage
    Room "1" --> "*" RoomMembership
    SessionRegistry "1" --> "*" Session
    FanoutDispatcher --> SessionRegistry
    FanoutDispatcher --> RoomBus
```

The two-layer Subscription is explicit in this model: `RoomMembership` is the durable Subscription with a read cursor that survives everything, while `Session` is the ephemeral Subscription that exists only while a socket is open and is never persisted. Conflating them — storing socket state in Postgres — produces a write per connection event and a node crash that leaves phantom sessions behind.

### Concurrency model

| Concern | Mechanism |
|---|---|
| Sequence assignment | `UPDATE rooms SET next_sequence = next_sequence + 1 RETURNING` — serialized per room, gap-free |
| Send Deduplication | `UNIQUE (room_id, client_message_id)` |
| Session registry | `ConcurrentHashMap<UUID, CopyOnWriteArrayList<Session>>` — the same reasoning as the [in-process bus](../02-in-process-pubsub-library/README.md) |
| Per-socket writes | Single-threaded per session; only the session's own writer touches its outbound queue |
| Outbound queue | Bounded `ArrayDeque` with soft/hard watermarks; never blocks the dispatcher |
| Fan-out loop | Iterates a COW snapshot; a disconnect mid-fan-out is invisible to the current pass |
| Cursor advance | Monotonic `GREATEST(read_cursor, $1)` — out-of-order acks cannot move it backwards |
| Presence | Redis TTL keys; no locking, last write wins |
| Node failure | Sessions are ephemeral; clients reconnect and resume from their cursor |
| Cross-node ordering | Guaranteed by the sequence, not by bus delivery order — clients reorder by `seq` |
| Multi-device | One `Session` per device; cursor is per membership, so read state converges across devices |

The last row on cross-node ordering matters and is easy to miss. Redis Pub/Sub does not guarantee ordering across nodes, and Kafka guarantees it only per partition. Because every Message carries a gap-free per-room sequence, the client can buffer briefly and reorder, so bus reordering is harmless. This is what allows a cheap, fast, unordered bus to be used for a Channel that requires total order — the ordering guarantee lives in the data, not in the transport.

Writing to a socket from exactly one thread is a correctness requirement, not an optimization: interleaved writes from two threads corrupt WebSocket framing. The dispatcher therefore only ever *enqueues*, and a per-session writer drains. With virtual threads a writer per session is affordable; with a reactive stack (Netty, Spring WebFlux) the event loop provides the same single-threaded guarantee per channel.

## Code

```java
package com.handbook.events.chat;

public record ChatMessage(
        UUID id, UUID roomId, long sequenceNumber, UUID senderId,
        String clientMessageId, MessageType type, String body,
        UUID replyToId, Instant createdAt, Instant editedAt, boolean deleted
) { }

public enum SessionState { STREAMING, LAGGING, RESYNC_REQUIRED, CATCHING_UP, DISCONNECTED }

public sealed interface Frame {
    record MessageFrame(UUID roomId, long seq, ChatMessage message) implements Frame { }
    record AckFrame(String clientMessageId, long seq) implements Frame { }
    record ResyncFrame(UUID roomId, long fromSeq) implements Frame { }
    record PresenceFrame(UUID roomId, List<PresenceChange> changes) implements Frame { }
    record UnreadFrame(UUID roomId, int count, long headSeq) implements Frame { }
}
```

```java
@Service
public class MessageService {

    private final RoomRepository rooms;
    private final ChatMessageRepository messages;
    private final RoomBus bus;

    /** Sequence assignment and durable write in one transaction: the log IS the order. */
    @Transactional
    public ChatMessage post(UUID roomId, UUID senderId, String clientMessageId, String body) {
        Optional<ChatMessage> existing = messages.findByClientMessageId(roomId, clientMessageId);
        if (existing.isPresent()) {
            return existing.get();                       // idempotent send retry
        }
        long seq = rooms.incrementAndGetSequence(roomId); // UPDATE ... RETURNING, serialized per room
        ChatMessage message = messages.insert(new ChatMessage(
                UUID.randomUUID(), roomId, seq, senderId, clientMessageId,
                MessageType.TEXT, body, null, Instant.now(), null, false));
        // Published after the durable write so no client can see an unpersisted Message.
        bus.publish(roomId, new Frame.MessageFrame(roomId, seq, message));
        return message;
    }
}
```

```java
/** Node-local. A global registry would be consulted once per Subscriber per Message. */
@Component
public class SessionRegistry {

    private final ConcurrentMap<UUID, CopyOnWriteArrayList<Session>> byRoom = new ConcurrentHashMap<>();

    public void register(Session session) {
        session.subscribedRooms().forEach(room ->
                byRoom.computeIfAbsent(room, k -> new CopyOnWriteArrayList<>()).add(session));
    }

    public List<Session> sessionsFor(UUID roomId) {
        return byRoom.getOrDefault(roomId, EMPTY);       // COW snapshot: disconnect-safe iteration
    }

    /** Large rooms only push bodies to members actually looking at the room. */
    public List<Session> viewersFor(UUID roomId) {
        return sessionsFor(roomId).stream()
                .filter(s -> roomId.equals(s.focusedRoom()))
                .toList();
    }
}
```

```java
@Component
public class FanoutDispatcher {

    private static final int SOFT_WATERMARK = 512;
    private static final int HARD_WATERMARK = 4096;

    private final SessionRegistry registry;
    private final RoomSizeCache roomSizes;
    private final ChatMetrics metrics;

    public void dispatch(UUID roomId, Frame.MessageFrame frame) {
        boolean large = roomSizes.memberCount(roomId) > 10_000;
        List<Session> bodyTargets = large ? registry.viewersFor(roomId) : registry.sessionsFor(roomId);

        for (Session session : bodyTargets) {
            offer(session, frame);
        }
        if (large) {
            // Everyone else gets a cheap unread signal rather than a 2 KB body.
            for (Session session : registry.sessionsFor(roomId)) {
                if (!roomId.equals(session.focusedRoom())) {
                    offer(session, new Frame.UnreadFrame(roomId, -1, frame.seq()));
                }
            }
        }
    }

    private void offer(Session session, Frame frame) {
        if (session.state() == SessionState.RESYNC_REQUIRED
                || session.state() == SessionState.CATCHING_UP) {
            return;                                      // it will pull; queueing more is waste
        }
        int depth = session.enqueue(frame);               // never blocks the dispatcher
        if (depth > HARD_WATERMARK) {
            requestResync(session, frame.roomId());
        } else if (depth > SOFT_WATERMARK && session.state() == SessionState.STREAMING) {
            session.state(SessionState.LAGGING);
            metrics.sessionLagging(session.sessionId());
        }
    }

    /** Reclaim memory immediately; correctness is preserved by the durable log. */
    private void requestResync(Session session, UUID roomId) {
        session.discardQueued();
        session.state(SessionState.RESYNC_REQUIRED);
        long from = session.cursors().getOrDefault(roomId, 0L);
        session.enqueueControl(new Frame.ResyncFrame(roomId, from));
        metrics.resyncRequested(session.sessionId());
    }
}
```

Skipping sessions already in `RESYNC_REQUIRED` is important: continuing to enqueue for a client that has been told to pull re-fills the queue that was just freed, which turns one slow client into a permanent memory pressure source.

```java
@Component
class ChatWebSocketHandler extends TextWebSocketHandler {

    @Override
    protected void handleTextMessage(WebSocketSession ws, TextMessage raw) {
        ClientCommand command = json.read(raw.getPayload(), ClientCommand.class);
        Session session = sessions.bySocket(ws.getId());
        switch (command) {
            case ClientCommand.Subscribe s -> {
                session.subscribe(s.roomIds(), s.cursors());
                registry.register(session);
                // Close the gap between the client's cursor and the room head before streaming.
                catchUp.replayFrom(session, s.cursors());
            }
            case ClientCommand.Focus f -> session.focusedRoom(f.roomId());
            case ClientCommand.Send s -> messageService.post(
                    s.roomId(), session.userId(), s.clientMessageId(), s.body());
            case ClientCommand.Ack a -> memberships.advanceCursor(
                    a.roomId(), session.userId(), a.seq());   // GREATEST(): monotonic
            case ClientCommand.Typing t -> typing.publishRateLimited(t.roomId(), session.userId());
            case ClientCommand.Heartbeat h -> presence.refresh(session.userId(), session.deviceId());
            case ClientCommand.Resume r -> {
                catchUp.replayFrom(session, Map.of(r.roomId(), r.fromSeq()));
                session.state(SessionState.STREAMING);
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
        registry.unregister(ws.getId());     // ephemeral: nothing is persisted, nothing to clean in the DB
    }
}
```

```java
@Service
class CatchUpService {

    private static final int MAX_INLINE_REPLAY = 500;

    /**
     * Bridges the gap between a client's cursor and the room head.
     * A very stale client is told to pull over HTTP rather than being replayed inline.
     */
    void replayFrom(Session session, Map<UUID, Long> cursors) {
        cursors.forEach((roomId, cursor) -> {
            long head = rooms.headSequence(roomId);
            if (head - cursor > MAX_INLINE_REPLAY) {
                session.enqueueControl(new Frame.ResyncFrame(roomId, cursor));
                return;
            }
            messages.findAfter(roomId, cursor, MAX_INLINE_REPLAY)
                    .forEach(m -> session.enqueue(new Frame.MessageFrame(roomId, m.sequenceNumber(), m)));
        });
    }
}
```

```java
@Component
class OfflineHandoff {

    /** No live session anywhere in the fleet means the Channel switches from WebSocket to Push. */
    @EventListener
    void onMessagePosted(MessagePostedEvent event) {
        List<UUID> members = memberships.activeMemberIds(event.roomId());
        List<UUID> offline = presence.filterOffline(members);   // Redis TTL keys, one round trip
        offline.stream()
               .filter(id -> !memberships.isMuted(event.roomId(), id))
               .forEach(id -> notifications.publishChatPush(id, event));
    }
}
```

The offline handoff is where this chapter connects to the [multi-channel notification service](../04-multi-channel-notification-service/README.md): presence decides the Channel, and everything downstream — Preference, quiet hours, rate limiting, retry, DLQ — is that system's job. Rebuilding push delivery inside the chat gateway would duplicate all of it.

## Database

```sql
CREATE TYPE room_type AS ENUM ('DIRECT','GROUP','CHANNEL','BROADCAST');
CREATE TYPE message_type AS ENUM ('TEXT','IMAGE','FILE','SYSTEM','EDIT','TOMBSTONE');

CREATE TABLE rooms (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    type           room_type NOT NULL,
    name           TEXT,
    next_sequence  BIGINT NOT NULL DEFAULT 1,     -- the per-room sequencer
    head_sequence  BIGINT NOT NULL DEFAULT 0,     -- last assigned; drives unread counts
    member_count   INT NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    archived_at    TIMESTAMPTZ
);

CREATE TABLE room_memberships (
    room_id      UUID NOT NULL REFERENCES rooms(id),
    user_id      UUID NOT NULL,
    role         VARCHAR(16) NOT NULL DEFAULT 'MEMBER',
    read_cursor  BIGINT NOT NULL DEFAULT 0,       -- durable Acknowledgment
    muted        BOOLEAN NOT NULL DEFAULT false,
    joined_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    left_at      TIMESTAMPTZ,
    PRIMARY KEY (room_id, user_id)
);

-- "List my rooms with unread counts" — the app's opening screen.
CREATE INDEX idx_membership_user ON room_memberships (user_id)
    WHERE left_at IS NULL;

CREATE TABLE messages (
    id                UUID NOT NULL DEFAULT gen_random_uuid(),
    room_id           UUID NOT NULL,
    sequence_number   BIGINT NOT NULL,
    sender_id         UUID NOT NULL,
    client_message_id TEXT NOT NULL,
    type              message_type NOT NULL DEFAULT 'TEXT',
    body              TEXT,
    reply_to_id       UUID,
    edited_at         TIMESTAMPTZ,
    deleted           BOOLEAN NOT NULL DEFAULT false,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (id, created_at),
    -- Total order per room: gap-free, so clients can detect loss.
    UNIQUE (room_id, sequence_number, created_at),
    -- Send-side Deduplication for client retries.
    UNIQUE (room_id, client_message_id, created_at)
) PARTITION BY RANGE (created_at);

CREATE TABLE messages_2026_08 PARTITION OF messages
    FOR VALUES FROM ('2026-08-01') TO ('2026-09-01');

-- THE query: catch-up and scrollback, both sequence-ranged.
CREATE INDEX idx_messages_room_seq ON messages (room_id, sequence_number DESC);

CREATE TABLE message_reactions (
    message_id UUID NOT NULL,
    user_id    UUID NOT NULL,
    emoji      TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (message_id, user_id, emoji)
);

-- Attachments referenced by messages; kept separate so the hot table stays narrow.
CREATE TABLE message_attachments (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    message_id  UUID NOT NULL,
    storage_key TEXT NOT NULL,
    mime_type   TEXT NOT NULL,
    size_bytes  BIGINT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_attachment_message ON message_attachments (message_id);
```

Sessions and presence are deliberately absent from this schema. They are ephemeral, per-node, high-churn state and belong in memory plus Redis; persisting them would add a write per connection event and leave phantom rows behind after every node restart.

`head_sequence` is denormalized onto `rooms` so unread counts are `head_sequence - read_cursor` — a two-column arithmetic operation rather than a `COUNT(*)` over a partitioned table. This is the payoff of fan-out-on-read: no per-member Message rows, and unread counts still O(1).

Edits and deletions are new rows of type `EDIT` and `TOMBSTONE` carrying their own sequence numbers, plus a flag update on the original. The flag serves clients loading fresh history; the sequenced row serves clients resuming from a cursor. Both are needed, and having only the flag is the bug described earlier.

```sql
-- Catch-up: the single most frequent query in the system.
SELECT id, sequence_number, sender_id, type, body, reply_to_id, edited_at, deleted, created_at
FROM   messages
WHERE  room_id = $1 AND sequence_number > $2
ORDER  BY sequence_number
LIMIT  200;

-- Scrollback.
SELECT * FROM messages
WHERE  room_id = $1 AND sequence_number < $2
ORDER  BY sequence_number DESC
LIMIT  50;

-- Sequence assignment: serialized per room, gap-free by construction.
UPDATE rooms
SET    next_sequence = next_sequence + 1,
       head_sequence = next_sequence
WHERE  id = $1
RETURNING next_sequence - 1 AS assigned_sequence;

-- Room list with unread counts: O(1) per room, no scan of messages.
SELECT r.id, r.type, r.name, r.head_sequence,
       GREATEST(r.head_sequence - m.read_cursor, 0) AS unread
FROM   room_memberships m
JOIN   rooms r ON r.id = m.room_id
WHERE  m.user_id = $1 AND m.left_at IS NULL AND r.archived_at IS NULL
ORDER  BY r.head_sequence DESC
LIMIT  50;

-- Monotonic cursor advance: an out-of-order ack cannot move read state backwards.
UPDATE room_memberships
SET    read_cursor = GREATEST(read_cursor, $3)
WHERE  room_id = $1 AND user_id = $2;
```

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Transport | Long polling / SSE | WebSocket | WebSocket. Bidirectional, low per-Message overhead; SSE is a reasonable fallback for restrictive networks |
| Source of truth | The socket stream | Durable log + cursor | Durable log. Push is a latency optimization over a pull-based system |
| Recovery | Retry the socket write | Client resumes from its cursor | Resume. Retrying a socket write is meaningless |
| Ordering | Client or server timestamps | Per-room monotonic sequence | Sequence. Clocks reorder; sequences do not, and gap-free enables loss detection |
| Sequencer | Postgres sequence per room | `UPDATE ... RETURNING` on the room row | Row update. Gap-free matters more than the contention costs, and contention is per room |
| Bus delivery | Once per Subscriber | Once per gateway node, then local fan-out | Per node. Per-Subscriber bus traffic is what saturates the bus |
| Session registry | Global (Redis) | Node-local in memory | Node-local. A global lookup per Subscriber per Message is the wrong shape |
| Slow client | Drop frames | Discard queue and send `resync` | Resync. Dropping loses Messages; the log makes discarding safe |
| Outbound queue | Unbounded | Bounded with watermarks | Bounded. One slow client otherwise kills 100,000 connections on the node |
| Fan-out model | On write (row per member) | On read (one row, computed unread) | On read. 100,000 inserts per Message in a large channel is untenable |
| Large-room bodies | Push to every session | Push to focused viewers, unread signal to the rest | Viewers only. Most connected members are not looking at the room |
| Presence | Durable with explicit offline Events | Redis TTL heartbeats | TTL. Absence means offline, which handles ungraceful disconnects for free |
| Typing indicators | Same pipeline as Messages | Fire-and-forget, rate-limited, never persisted | Separate. Volume is 10–100× and staleness is harmless |
| Edits | Mutate in place | New sequenced Event plus a flag | Both. In-place-only edits never reach clients that were offline |
| Ack granularity | Per Message | Batched cursor advance | Batched. Per-Message acks exceed the Message volume itself |
| Session state | Persisted | Ephemeral, rebuilt on reconnect | Ephemeral. Persisting produces a write per connection event and phantom rows |

### Scaling

Connection capacity is the first axis. A JVM node holding 100,000 WebSocket connections is achievable but demands attention to per-connection memory: buffers, not threads, are the constraint once virtual threads or an event loop removes the thread-per-connection cost. Bounding the outbound queue per connection is what makes the total predictable, and it is why the watermarks are a capacity-planning parameter rather than a tuning detail.

Bus throughput is the second. Redis Pub/Sub is simple and fast but offers no durability, no replay, and no ordering across nodes — acceptable precisely because the durable log and the sequence number supply all three. Kafka keyed by room id offers durability and per-partition ordering at the cost of higher latency per hop; it becomes the better choice when the same stream must feed search indexing, moderation, and analytics, since those consumers want replay. Sharding rooms across bus clusters by `hash(room_id)` scales either option horizontally, and routing a room's traffic consistently keeps its ordering intact.

Database write throughput is the third, and per-room serialization keeps it manageable: a room's write rate is bounded by humans typing, so the aggregate rate scales with active rooms rather than with members. Partitioning `messages` by time keeps indexes small and lets old partitions move to cheaper storage; very large deployments shard by `hash(room_id)` across clusters, which works cleanly because no query in this design spans rooms.

Geography is the fourth and is where chat gets genuinely hard. A globally distributed room needs a single sequencing authority per room to preserve total order, so the room's sequencer is pinned to a home region and remote members pay a cross-region round trip on *send* while still receiving locally. Trading total order for causal order per sender would remove that penalty, and is the right trade only if the product can tolerate two members seeing a question and its answer in different orders — which for most chat products it cannot.

### Extensions

Threaded replies are the natural next feature and are additive: a `reply_to_id` (already in the schema) plus a per-thread sequence gives threads their own ordering without disturbing the room's. Read receipts follow directly from the existing cursor — "who has read up to sequence N" is a query over `room_memberships` — though in large rooms it must be aggregated to a count rather than a member list.

Beyond that: end-to-end encryption changes the fan-out surprisingly little (the server routes opaque ciphertext by sequence) but eliminates server-side search and moderation, which is the real cost; message retention and legal hold operate on time partitions and are cheap given the partitioning above; and moderation is a consumer of the same durable log, which is the argument for Kafka as the bus once the log has more than one reader.

## Interview Angle

- Lead with the hybrid: durable log plus cursor as the source of truth, WebSocket push as a latency optimization. Candidates who treat the socket as the delivery mechanism cannot answer "what happens when the connection drops mid-Message" and will invent a retry queue that does not help.
- The slow-consumer question is the core of this interview. "Bounded outbound queue, discard on the hard watermark, send a `resync` control frame, client pulls from its cursor" is the complete answer, and it should be volunteered rather than extracted.
- Per-room monotonic sequence assigned at the single write point, gap-free, and the reason gap-free matters (loss detection versus ambiguity) is the ordering answer. Timestamps are wrong and saying so quickly is a positive signal.
- Fan-out once per gateway node rather than once per Subscriber is the scaling insight that distinguishes someone who has built this. Follow it with the active-viewer optimization for large rooms.
- Presence must be described as a different system with different guarantees: at-most-once, never persisted, TTL-based, coalesced, higher volume than Messages. Treating presence like Messages is the most expensive mistake available here.
- Fan-out-on-read with `head_sequence - read_cursor` for unread counts, and the explicit rejection of fan-out-on-write for large channels, connects this design to [Fan-out Strategies](../../part-3-architecture/04-fan-out-strategies/README.md) concretely.
- Mention that edits must occupy their own sequence number, or clients that were offline never see them. It is a small point that demonstrates the resume protocol was reasoned through rather than sketched.

## Key Takeaways

- Chat is a pull-based system with push layered on for latency. The durable log plus a per-member cursor is the source of truth; a socket is a cache of recent Deliveries.
- Retry does not exist here. Recovery is a resume protocol: reconnect, present the cursor, replay from the log.
- Total order per room comes from a gap-free monotonic sequence assigned in the same transaction as the write. Gap-free is what lets clients detect loss rather than merely suspect it.
- Fan out once per gateway node and then locally to sockets; per-Subscriber bus traffic is what makes large rooms impossible.
- Bound every outbound queue. On the hard watermark, discard the queue and send a `resync` frame — the log makes discarding safe, and it isolates the slow client's cost to the slow client.
- In rooms above roughly ten thousand members, push bodies only to focused viewers and send everyone else an unread signal.
- Fan out on read, not on write: one Message row per Message, with unread counts derived as `head_sequence - read_cursor`.
- Presence and typing are a separate at-most-once, never-persisted, coalesced pipeline. Their volume dwarfs Messages and their staleness tolerance is seconds.
- Edits and deletions must be new sequenced Events, or clients that were offline during the edit never learn about it.
- When no session exists anywhere in the fleet, the Channel switches from WebSocket to Push and the [multi-channel notification service](../04-multi-channel-notification-service/README.md) takes over — Preference, quiet hours, retry, and DLQ are its concerns, not the gateway's.
