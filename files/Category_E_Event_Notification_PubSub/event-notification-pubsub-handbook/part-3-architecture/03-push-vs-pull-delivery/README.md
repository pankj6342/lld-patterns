# Push vs Pull Delivery

> Who initiates the Delivery — and therefore who absorbs the load when the other side cannot keep up?

**Depends on:** [Classification Framework](../../part-1-foundations/03-classification-framework/README.md), [Channel Models](../../part-1-foundations/05-channel-models/README.md), [Subscriber and Consumer](../../part-2-domain-model/06-subscriber-and-consumer/README.md), [Delivery Attempt](../../part-2-domain-model/07-delivery-attempt/README.md), [Broker Architectures](../02-broker-architectures/README.md)
**Used by:** [Fan-out Strategies](../04-fan-out-strategies/README.md), [API Design](../07-api-design/README.md), [Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)

## Core Idea

Push and pull are not two delivery mechanisms — they are two answers to one question: which side controls the rate. In push, the sender picks the rate and the receiver must cope; in pull, the receiver picks the rate and the sender must buffer. Every Backpressure problem, every retry policy, and every "why is the Subscriber melting" incident traces back to this single choice.

## Concept

### The rate-control asymmetry

```mermaid
flowchart LR
    subgraph Push
      B1[(Broker)] -->|"initiates,<br/>controls rate"| S1[Subscriber]
      S1 -.->|"only signal:<br/>slow response / 429"| B1
    end
    subgraph Pull
      S2[Consumer] -->|"initiates,<br/>controls rate"| B2[(Broker)]
      B2 -.->|"Messages up to<br/>requested batch"| S2
    end
```

In push, the Subscriber's only lever is to respond slowly or reject — an implicit, lossy Backpressure channel that the sender must interpret correctly. In pull, Backpressure is intrinsic: a Consumer that stops asking simply stops receiving, and the pressure materialises as queue depth or consumer lag on the broker, where it is measurable.

This is why pull-based brokers dominate for machine-to-machine Consumers and push dominates for Recipients whose devices cannot poll cheaply.

### Three concrete shapes

| Shape | Initiator | Typical use | Delivery Guarantee reachable | Where state lives |
|---|---|---|---|---|
| Webhook (push) | Broker/delivery worker | Third-party integrations, Stripe-style events | At-least-once | Sender's delivery ledger |
| Polling (pull) | Consumer | Batch pipelines, SQS/Kafka Consumers, low-priority sync | At-least-once | Broker offset / visibility timeout |
| Long-lived connection (push over an open socket) | Server, over a connection the client opened | Chat, live feeds, in-app Notifications | At-most-once by default | Neither — connection is ephemeral |

### Webhook push

A webhook is an HTTP POST to a URL the Subscriber registered on its [Subscription](../../part-2-domain-model/04-subscription/README.md). It is the only model where the *sender* owns the entire retry lifecycle, which makes it the most operationally demanding.

```mermaid
sequenceDiagram
    participant W as Delivery worker
    participant E as Subscriber endpoint
    W->>E: POST /hooks (Message + signature + delivery id)
    alt 2xx within timeout
        E-->>W: 200
        Note over W: Delivery ACKED
    else 5xx / timeout
        E-->>W: 503
        Note over W: FAILED, schedule retry with backoff
    else 4xx (not 408/429)
        E-->>W: 400
        Note over W: PermanentFailure, no retry
    end
```

Design requirements that are not optional:

- **A hard timeout, short.** 5-10 seconds. The receiving endpoint must acknowledge receipt, not completion — a Subscriber that does 30 seconds of work inline turns the sender's worker pool into a hostage.
- **A signed payload.** HMAC over body plus timestamp, so the Subscriber can verify origin and reject replays.
- **A stable delivery ID header** so the Subscriber can deduplicate. The sender guarantees at-least-once; [Deduplication](../../part-4-distributed-systems/07-failure-recovery-and-idempotency/README.md) is the Subscriber's responsibility, and the header is what makes it possible.
- **Per-endpoint concurrency caps and a circuit breaker.** One dead customer endpoint must not consume the pool that serves the other ten thousand.
- **A [Dead Letter](../../part-2-domain-model/11-dead-letter/README.md) destination plus a manual replay API**, because a Subscriber that was down for six hours needs its backlog, not an apology.

Response-status semantics deserve care: `2xx` is an Acknowledgment, `408`/`429`/`5xx` are retryable, other `4xx` are permanent. Treating every non-2xx as retryable is the most common webhook bug — it burns the retry budget on requests that will never succeed and delays the Messages that would.

### Polling pull

The Consumer asks for a batch, processes it, and acknowledges. Its two knobs are batch size and poll interval, and they trade latency against overhead.

Naive fixed-interval polling wastes requests when idle and adds up to a full interval of latency when busy. **Long polling** fixes both: the Consumer's request blocks server-side for up to N seconds until Messages arrive or the wait expires. SQS's `WaitTimeSeconds` and Kafka's `fetch.max.wait.ms` are the same idea. Long polling is push-like in latency and pull-like in rate control, which is why it is the default for well-designed pull systems.

Pull's structural advantages: the Consumer can pause during a garbage-collection pause or a downstream outage; the broker needs no knowledge of Consumer addresses or health; and adding Consumers is a scaling operation, not a registration operation. Its cost is latency floor and the operational need to monitor lag — a Consumer that silently stops pulling looks identical to an idle Topic unless lag is alarmed on.

### Long-lived connections

WebSocket and Server-Sent Events invert the connection direction: the client dials out (traversing NAT and firewalls), then the server pushes over the open socket. This is the only model that delivers to a browser or mobile app in under a second without the client polling.

| | WebSocket | SSE |
|---|---|---|
| Direction | Bidirectional | Server → client only |
| Transport | Upgraded HTTP, own framing | Plain HTTP streaming |
| Reconnect + resume | Hand-built | Built in (`Last-Event-ID`) |
| Proxy friendliness | Sometimes blocked | Behaves like HTTP |
| Right for | Chat, collaborative editing | Live feeds, progress, in-app Notification badges |

The hard part is not the protocol; it is that a connection is **stateful and pinned to one server**. That produces three requirements: a connection registry mapping Recipient → server so a fan-out can find where to push ([Fan-out Strategies](../04-fan-out-strategies/README.md)); a resume protocol using a cursor so Messages produced during a 30-second disconnect are not lost; and a durable fallback, because a connection is at-most-once by nature. Every serious real-time system persists the Message first and treats the socket as an accelerator over a durable store, never as the store itself.

### Backpressure implications

This is where the three shapes genuinely diverge.

| Model | Backpressure signal | What happens when ignored |
|---|---|---|
| Webhook push | Latency increase, then `429`/`503` | Sender's worker pool saturates; unrelated Subscribers starve |
| Polling pull | Queue depth / consumer lag grows | Bounded by broker retention; oldest Messages eventually expire |
| Long-lived connection | Per-connection send buffer fills | Server heap grows per slow client, then OOM or forced disconnect |

Pull degrades most gracefully because pressure accumulates in one designed place. Push requires the sender to actively implement adaptive concurrency — reduce in-flight requests per endpoint when latency rises — which is a control loop, not a config value. Long-lived connections degrade worst: a slow consumer's unflushed buffer is server memory, so the only sane policy is a bounded per-connection buffer and a disconnect-on-overflow rule that forces the client to reconnect and resume from its cursor.

## Model / Design

### One Subscription, three transports

The transport is a property of the Subscription, not of the system. The routing layer produces the same planned Delivery either way; only the executing adapter differs.

```java
public sealed interface DeliveryTransport {
    record Webhook(URI endpoint, String signingSecret, Duration timeout) implements DeliveryTransport {}
    record Pull(String queueName, int maxInFlight) implements DeliveryTransport {}
    record Socket(String connectionRegistryKey) implements DeliveryTransport {}
}
```

For `Pull`, the "delivery" is not an outbound call at all — the worker only makes the Message visible in the Consumer's queue and the Acknowledgment arrives later. Modelling all three under one Delivery Attempt lifecycle keeps the delivery ledger uniform, which is what makes a single "why didn't this arrive" query possible across transports.

### Hybrid: notify-then-pull

The most robust pattern for large payloads or untrusted Subscribers is a thin push carrying only an identifier, followed by a pull for content:

```mermaid
sequenceDiagram
    participant B as Broker
    participant S as Subscriber
    B->>S: POST /hooks {eventId, type} (tiny, fast)
    S->>B: GET /events/{eventId}
    B-->>S: full Message payload
    S->>B: POST /events/{eventId}/ack
```

This gives push latency with pull rate control: the Subscriber decides when to fetch, the payload never sits in a retry queue, and the sender's timeout budget covers only a few hundred bytes. It is how large-payload webhook systems avoid re-sending megabytes on every retry.

## Code

An adaptive push worker — the control loop that push requires and polling gets for free:

```java
@Component
public class WebhookDeliveryWorker {

    private final Map<UUID, AdaptiveLimiter> perEndpoint = new ConcurrentHashMap<>();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    public DeliveryOutcome deliver(PlannedDelivery d, Webhook transport) {
        AdaptiveLimiter limiter = perEndpoint.computeIfAbsent(d.recipientId(), k -> new AdaptiveLimiter(32));
        if (!limiter.tryAcquire()) {
            return new RetryableFailure(d.deliveryAttemptId(), "endpoint at concurrency limit", Duration.ofSeconds(5));
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(transport.endpoint())
                    .timeout(transport.timeout())
                    .header("X-Delivery-Id", d.deliveryAttemptId().toString())
                    .header("X-Signature", sign(d, transport.signingSecret()))
                    .POST(HttpRequest.BodyPublishers.ofString(d.content().body()))
                    .build();
            HttpResponse<Void> res = http.send(req, HttpResponse.BodyHandlers.discarding());
            limiter.onSuccess();
            return classify(d, res.statusCode());
        } catch (HttpTimeoutException e) {
            limiter.onTimeout();      // shrinks the in-flight window: real backpressure
            return new RetryableFailure(d.deliveryAttemptId(), "timeout", Duration.ofSeconds(30));
        } catch (IOException | InterruptedException e) {
            return new RetryableFailure(d.deliveryAttemptId(), e.getMessage(), Duration.ofSeconds(30));
        } finally {
            limiter.release();
        }
    }

    private static DeliveryOutcome classify(PlannedDelivery d, int status) {
        if (status >= 200 && status < 300) return new Acknowledged(d.deliveryAttemptId(), null);
        if (status == 408 || status == 429 || status >= 500)
            return new RetryableFailure(d.deliveryAttemptId(), "HTTP " + status, null);
        return new PermanentFailure(d.deliveryAttemptId(), "HTTP " + status);
    }
}
```

`limiter.onTimeout()` shrinking the in-flight window is the entire point: without it, a slow endpoint is answered with *more* concurrency, which is how one customer's outage becomes everyone's.

## Database

Pull Consumers need a cursor; sockets need a resume cursor. Both are the same table.

```sql
CREATE TABLE subscription_cursors (
    subscription_id UUID PRIMARY KEY REFERENCES subscriptions(id),
    last_event_seq  BIGINT NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Pull: fetch the next batch after the cursor, ordered by sequence.
SELECT id, payload, seq
  FROM events
 WHERE topic = :topic AND seq > :lastSeq
 ORDER BY seq
 LIMIT :batch;
```

A monotonic `seq` per Topic (or per partition) is what makes both pull and socket-resume possible. Without it, "give me everything since I disconnected" has no answer that survives clock skew — see [Clock Drift and Event Ordering](../../part-4-distributed-systems/10-clock-drift-and-event-ordering/README.md).

## Tradeoffs

| Concern | Push (webhook) | Pull (polling) | Long-lived connection |
|---|---|---|---|
| Latency | Low | Interval-bound (near-zero with long polling) | Lowest |
| Rate control | Sender's problem | Receiver's, intrinsically | Server buffers, badly |
| Subscriber must be reachable | Yes (public endpoint) | No | Client dials out, so no |
| Retry ownership | Sender | Broker (visibility timeout) | Nobody — needs durable fallback |
| Scaling cost of idle Subscribers | Zero | Wasted polls | One socket + heap per Subscriber |
| Fits | Third-party integrations | Internal Consumers, batch | End-user real-time UI |

Positions: use pull for anything machine-to-machine that can poll; use webhooks only across organisational boundaries, and only with signing, dedup headers, per-endpoint limits, and a DLQ; treat sockets as a latency optimisation over a durable store, never as delivery of record.

## Interview Angle

- The signal is naming *who controls the rate* before listing protocols. Candidates who say "webhooks are faster, polling is simpler" have missed the actual axis.
- Expect "one customer's webhook endpoint is timing out — what happens?" The complete answer is per-endpoint concurrency isolation, a circuit breaker, exponential backoff, and a DLQ with replay. Simply saying "retry with backoff" leaves the pool-saturation failure unaddressed.
- For real-time UI, the strong answer is "persist first, push over the socket as an accelerator, resume from a cursor on reconnect." Designing a chat system where the socket is the only delivery path is the classic mistake.
- Mentioning long polling as the resolution of the latency-vs-overhead tension shows familiarity with how SQS and Kafka Consumers actually behave.

## Key Takeaways

- Push vs pull is a question of who controls rate; Backpressure semantics follow directly from the answer.
- Pull accumulates pressure as measurable queue depth or lag; push requires an explicit adaptive-concurrency control loop to avoid pool saturation.
- Webhooks need short timeouts, HMAC signatures, a delivery-ID header for Deduplication, per-endpoint isolation, and a DLQ with replay.
- Long-lived connections are pinned, stateful, and at-most-once; they need a connection registry, a resume cursor, and a durable store behind them.
- Notify-then-pull combines push latency with pull rate control and avoids re-sending large payloads on retry.
