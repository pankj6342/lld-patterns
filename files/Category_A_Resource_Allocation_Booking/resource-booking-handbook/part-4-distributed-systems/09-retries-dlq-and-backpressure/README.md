# Retries, DLQ, and Backpressure

> Idempotency makes retries safe. This chapter covers when to retry, when to stop retrying, and what to do when the system is receiving more work than it can handle.

**Depends on:** [Failure Recovery and Idempotency](../08-failure-recovery-and-idempotency/README.md)
**Used by:** [Clock Drift and Time](../10-clock-drift-and-time/README.md)

## Core Idea

Retrying a failed operation is only half the story — retrying too aggressively can turn a transient blip into a cascading outage (the retry storm), and an operation that fails permanently needs a place to go besides an infinite retry loop. Backpressure is the complementary concern: when incoming work exceeds processing capacity, the system must shed or slow load deliberately, rather than let queues grow unbounded until something crashes.

## Concept

### Exponential backoff with jitter

A naive retry-immediately policy amplifies exactly the kind of load spike that caused the original failure — if a downstream payment gateway is struggling under load, every failed request retrying instantly makes the problem worse, not better. Exponential backoff (wait `base * 2^attempt`, capped) spaces retries out; adding random jitter prevents many clients that failed at the same instant from all retrying at the same instant again (the "retry synchronization" problem, a specific failure mode of naive exponential backoff without jitter).

```java
public Duration backoffDelay(int attempt) {
    long base = 100;  // ms
    long capped = Math.min(base * (1L << attempt), 30_000);
    return Duration.ofMillis(capped / 2 + ThreadLocalRandom.current().nextLong(capped / 2));
}
```

### Retry budgets and circuit breakers

Unbounded retries against a genuinely failing downstream (not transient, but actually down) waste resources and delay the eventual failure signal the caller needs to act on. A circuit breaker tracks recent failure rate for a given dependency and, past a threshold, "opens" — failing fast without even attempting the call — for a cooldown period, then allows a small number of trial requests through to detect recovery ("half-open" state). This protects both the caller (fails fast instead of piling up blocked threads/connections) and the struggling downstream (stops adding load to a system that's already failing).

```mermaid
stateDiagram-v2
    [*] --> Closed
    Closed --> Open: failure rate exceeds threshold
    Open --> HalfOpen: cooldown period elapses
    HalfOpen --> Closed: trial request succeeds
    HalfOpen --> Open: trial request fails
```

### Dead letter queues

After exhausting a bounded number of retries, a message/event must go somewhere other than being silently dropped or retried forever — a dead letter queue (DLQ) is that destination. Landing in the DLQ means the message needs human or automated investigation; it's the explicit acknowledgment that automated recovery has failed, not a data-loss mechanism.

```mermaid
flowchart LR
    Msg[Message/Event] --> Process{Processing attempt}
    Process -->|success| Done[Done]
    Process -->|failure, retries remain| Retry[Retry with backoff]
    Retry --> Process
    Process -->|failure, retries exhausted| DLQ[Dead Letter Queue]
    DLQ --> Investigate[Alert / manual review / replay after fix]
```

For a booking system specifically, a `PaymentSucceeded` event that repeatedly fails to be processed by the Reservation service (e.g., due to a bug) landing in a DLQ, rather than being silently dropped, is what prevents a customer being charged with no corresponding confirmed reservation — a DLQ entry here should page someone, not just log quietly.

### Backpressure

When incoming request/event volume exceeds what the system can process (a flash sale, a traffic spike), the system needs an explicit strategy rather than allowing queues to grow unbounded (which eventually exhausts memory and causes a much larger outage than a controlled degradation would have). Standard strategies: reject new work past a queue-depth threshold (fail fast, connecting to the `429` status from Part III, Chapter 6), shed lower-priority work first (e.g., defer non-urgent reminder notifications during a spike, prioritizing the booking-confirmation path), or apply the rate limiting from Chapter 3 upstream, at the API gateway, before load even reaches internal services.

## Model / Design

```java
@CircuitBreaker(name = "paymentGateway", fallbackMethod = "fallbackCharge")
@Retry(name = "paymentGateway")
public PaymentResult charge(Money amount, String idempotencyKey) {
    return paymentGatewayClient.charge(amount, idempotencyKey);
}

public PaymentResult fallbackCharge(Money amount, String idempotencyKey, Exception e) {
    // circuit is open — fail fast, queue for later, or return a clear "try again shortly" error
    throw new PaymentTemporarilyUnavailableException();
}
```

```java
public class DlqPublisher {
    public void handleExhausted(Message message, int attemptCount) {
        dlq.publish(message.withMetadata("attempts", attemptCount, "lastFailure", Instant.now()));
        alerting.page("DLQ entry: " + message.type());  // human visibility, not silent
    }
}
```

## Tradeoffs

| Strategy | Pros | Cons |
|---|---|---|
| Fixed-delay retry | Simple | Can synchronize retries across many failed clients, worsening load spikes |
| Exponential backoff + jitter | Spreads load, standard best practice | Slightly more complex, slower eventual success in pure transient cases |
| Circuit breaker | Protects both caller and downstream from pile-up | Adds a failure mode of its own (false trip on a brief blip) if thresholds are tuned poorly |
| Unbounded queue (no backpressure) | Never rejects work | Risks total outage under sustained overload — never acceptable in production |

## Interview Angle

- "What happens if the payment gateway is down for 10 minutes?" — a complete answer covers backoff, a circuit breaker to stop hammering it, and a DLQ/alerting path for anything that ultimately can't be processed — not just "retry it."
- Backpressure is frequently under-discussed relative to retries; proactively raising "what happens when more requests arrive than we can handle" during a flash-sale scenario is a strong, senior-level addition to a design discussion.

## Key Takeaways

- Exponential backoff with jitter prevents retries from synchronizing into new load spikes; a bare fixed-delay retry doesn't.
- Circuit breakers stop a failing dependency from being hammered further and let callers fail fast instead of piling up.
- A dead letter queue with alerting is the explicit, visible endpoint for messages that exhaust retries — never silently drop or retry forever.
- Backpressure (rejecting or shedding load deliberately) is what prevents an overload from becoming a full outage; it must be designed in, not left as an emergent behavior of unbounded queues.
- Next: [Clock Drift and Time](../10-clock-drift-and-time/README.md) closes Part IV with the subtle correctness hazards introduced by relying on wall-clock time across distributed nodes.
