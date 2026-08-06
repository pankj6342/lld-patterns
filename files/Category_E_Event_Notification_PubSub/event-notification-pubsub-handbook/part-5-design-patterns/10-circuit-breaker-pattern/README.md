# Circuit Breaker Pattern

> The SMS gateway has been timing out for four minutes and 80,000 Notifications are pending. What stops the Retry machinery from becoming the outage?

**Depends on:** [Strategy Pattern](../04-strategy-pattern/README.md), [Factory Pattern](../05-factory-pattern/README.md), [Decorator Pattern](../07-decorator-pattern/README.md), [Command Pattern](../08-command-pattern/README.md), [Part IV — Retries, Backoff, and Dead Letter Queues](../../part-4-distributed-systems/08-retries-backoff-and-dead-letter-queues/README.md), [Part IV — Backpressure and Load Shedding](../../part-4-distributed-systems/09-backpressure-and-load-shedding/README.md)

## Core Idea

A Circuit Breaker watches the failure rate of calls to one downstream provider and, past a threshold, stops making them — rejecting immediately instead of waiting for another timeout. It exists because Retry, which is correct for isolated failures, is actively harmful during a sustained provider outage: it multiplies load on a system that is already failing while consuming the worker capacity every other Channel needs. The breaker converts slow failures into fast ones, which is the only way to keep a Delivery pipeline responsive while a provider is down.

## Concept

### The amplification arithmetic

Consider a provider whose calls now time out after 30 seconds, a Retry policy of six attempts, 80,000 pending Notifications, and 64 Delivery worker threads.

| Quantity | Value | Consequence |
|---|---|---|
| Attempts generated | 480,000 | Six times the load the provider sees when healthy |
| Thread-seconds consumed | 14.4 million | 62 hours of worker time spent waiting to fail |
| Effective throughput per worker | 2 attempts/minute | Email and Push Deliveries queue behind SMS timeouts |
| Provider recovery prospects | Worse | The retry volume prolongs the outage it is reacting to |

Two distinct harms are visible. The provider is hammered, and — more damaging internally — the shared worker pool is saturated by a single sick Channel, so healthy Channels stop delivering. The breaker addresses the first; a bulkhead (separate pools or queues per Channel and provider) addresses the second. Both are needed, and shipping only one leaves the pipeline fragile.

### The state machine

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN : failure rate >= threshold<br/>over a window of >= minimumCalls
    OPEN --> HALF_OPEN : waitDuration elapsed
    HALF_OPEN --> CLOSED : permitted probe calls succeed
    HALF_OPEN --> OPEN : any probe call fails
    CLOSED --> CLOSED : failures below threshold
```

Each parameter encodes a real decision:

| Parameter | Typical value | What it controls |
|---|---|---|
| `failureRateThreshold` | 50% | How much failure is tolerated before fail-fast |
| `minimumNumberOfCalls` | 20 | Prevents a breaker tripping on two unlucky calls |
| `slidingWindow` | 100 calls or 60 s | Whether the breaker reacts to rate or to recent history |
| `waitDurationInOpenState` | 30 s | How long the provider gets to recover undisturbed |
| `permittedCallsInHalfOpen` | 5 | Size of the probe — small enough not to re-break the provider |
| `slowCallDurationThreshold` | 2 s | Treats slow-but-successful calls as failures, which is what saves the thread pool |

The slow-call threshold is the parameter most often omitted and the one that matters most in Delivery. A provider that answers every call successfully in 25 seconds will never trip a failure-rate breaker, yet it is destroying throughput exactly as effectively as one that times out.

### A breaker without a timeout is decoration

The breaker measures outcomes; it cannot produce one. If the HTTP client has no connect and read timeout, a hung provider produces calls that neither succeed nor fail, and the breaker's window never fills. Every provider client needs an aggressive read timeout — comfortably shorter than the worker's lease duration from [Command](../08-command-pattern/README.md), or the lease expires and the command is redelivered while the first attempt is still in flight, producing a duplicate Delivery.

### Not every failure should count

This is the domain-specific judgement the pattern's generic descriptions omit. A `PermanentFailure` is not evidence that the provider is unhealthy:

| Outcome | Counts toward tripping? | Reasoning |
|---|---|---|
| Timeout | Yes | The provider is unresponsive |
| HTTP 5xx | Yes | The provider is failing |
| HTTP 429 (throttled) | Yes, or handled by a rate limiter instead | The provider is refusing load |
| Slow success beyond threshold | Yes | Consumes capacity like a failure |
| Invalid destination / bad phone number | **No** | The provider is working perfectly; the data is wrong |
| Template rendering failure | **No** | Never reached the provider |
| Recipient opted out | **No** | A business decision, not a fault |

A bulk import of 5,000 malformed phone numbers will trip a naively configured breaker and halt SMS Delivery for every legitimate Recipient. Counting only transient, provider-attributable outcomes is what prevents that, and it is why the sealed `DeliveryResult` from [Strategy](../04-strategy-pattern/README.md) — which already separates transient from permanent — is the right foundation for breaker integration.

### What a rejection means for the Notification

The most consequential integration decision: a breaker-open rejection must **not** consume Retry budget and must **not** dead-letter.

```mermaid
flowchart TD
    W[Delivery worker claims command] --> B{breaker state?}
    B -- CLOSED / HALF_OPEN --> S[Attempt provider call]
    B -- OPEN --> ALT{fallback provider<br/>available and closed?}
    ALT -- yes --> S2[Attempt via fallback provider]
    ALT -- no --> D[Reschedule command at<br/>now + waitDuration + jitter<br/>attempt_number unchanged]
    S --> R{result}
    R -- Sent --> OK[Record success]
    R -- TransientFailure --> RT[Backoff, attempt_number + 1]
    R -- PermanentFailure --> DLQ[Dead letter, no retry]
    D --> Q[(command queue)]
    RT --> Q
```

If a breaker-open rejection incremented the attempt counter, a five-minute outage would exhaust every pending Notification's budget and mass-dead-letter the entire backlog — turning a recoverable provider incident into permanent data loss requiring manual replay of tens of thousands of commands. Deferring without counting is correct: the work was never attempted, so nothing was consumed. Adding jitter to the reschedule matters for the same reason it matters in backoff — 80,000 commands rescheduled to the identical instant will hit the half-open probe simultaneously and re-open the breaker.

### Breaker granularity

One breaker per `(ChannelType, providerId)`. A global breaker means a Twilio outage stops Email; a per-Notification breaker never accumulates enough calls to make a decision. Where a provider is sharded by region or account, include that in the key — an APNs certificate problem affecting one app bundle should not stop Push to the others.

## Model / Design

The breaker belongs as a decorator immediately around the base provider sender, and this placement follows directly from [Decorator](../07-decorator-pattern/README.md)'s ordering rule: the breaker must observe provider outcomes and nothing else. Placed further out, it would count validation failures and rendering errors as provider faults — exactly the misattribution described above.

```mermaid
flowchart LR
    O[DeliveryOrchestrator] --> M[MetricsSender]
    M --> R[RedactingAuditSender]
    R --> CB[CircuitBreakerSender]
    CB --> T[TwilioSmsSender base]
    CB -.->|OPEN| REJ[ProviderUnavailableException]
```

## Code

Resilience4j is the standard implementation on Spring Boot 3, and configuring it correctly matters more than wrapping it:

```java
package com.handbook.events.resilience;

@Configuration
public class BreakerConfig {

    @Bean
    CircuitBreakerRegistry breakerRegistry() {
        var config = CircuitBreakerConfig.custom()
                .slidingWindowType(SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(100)
                .minimumNumberOfCalls(20)              // do not trip on a handful of calls
                .failureRateThreshold(50.0f)
                .slowCallRateThreshold(50.0f)
                .slowCallDurationThreshold(Duration.ofSeconds(2))   // slow == failed, for capacity
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(5)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                // Only provider-attributable faults count.
                .recordException(ex -> ex instanceof ProviderTransientException
                        || ex instanceof TimeoutException)
                .ignoreExceptions(InvalidDestinationException.class,
                        TemplateNotFoundException.class)
                .build();
        return CircuitBreakerRegistry.of(config);
    }
}
```

The breaker decorator, translating the sealed result type into something the breaker can count:

```java
package com.handbook.events.resilience;

public final class CircuitBreakerSender extends ChannelSenderDecorator {

    private final CircuitBreaker breaker;

    public CircuitBreakerSender(ChannelSender delegate, CircuitBreakerRegistry registry) {
        super(delegate);
        // One breaker per (channel, provider) — never a global one.
        this.breaker = registry.circuitBreaker(
                delegate.supports() + ":" + delegate.providerId());
    }

    @Override
    public DeliveryResult send(OutboundMessage message) {
        if (breaker.getState() == CircuitBreaker.State.OPEN) {
            // Distinct result kind: the call never happened, so no retry budget is consumed.
            return new DeliveryResult.NotAttempted(
                    "breaker_open:" + breaker.getName(), openStateRemaining());
        }
        try {
            return breaker.executeCallable(() -> {
                var result = delegate.send(message);
                if (result instanceof DeliveryResult.TransientFailure f) {
                    // Surface transient failures as exceptions so the breaker records them;
                    // permanent failures return normally and are correctly ignored.
                    throw new ProviderTransientException(f.reason(), f.providerRetryAfter());
                }
                return result;
            });
        } catch (ProviderTransientException ex) {
            return new DeliveryResult.TransientFailure(ex.getMessage(), ex.retryAfter());
        } catch (CallNotPermittedException ex) {
            return new DeliveryResult.NotAttempted("breaker_open", openStateRemaining());
        } catch (Exception ex) {
            return new DeliveryResult.TransientFailure(ex.getClass().getSimpleName(), null);
        }
    }

    private Duration openStateRemaining() {
        return Duration.ofSeconds(30);   // mirrors waitDurationInOpenState
    }
}
```

Adding `NotAttempted` to the sealed hierarchy is the change that makes the whole integration correct, because the exhaustive switch in the orchestrator then *cannot* compile until the deferral case is handled:

```java
package com.handbook.events.channel;

public sealed interface DeliveryResult {
    record Sent(String providerMessageId, Duration latency) implements DeliveryResult {}
    record TransientFailure(String reason, Duration providerRetryAfter) implements DeliveryResult {}
    record PermanentFailure(String reason, String code) implements DeliveryResult {}
    /** The provider was never called — breaker open, or load shed. Consumes no retry budget. */
    record NotAttempted(String reason, Duration retryAfter) implements DeliveryResult {}
}
```

```java
// in DeliverNotificationHandler
case DeliveryResult.NotAttempted na -> new CommandOutcome.Retry(
        jitter(na.retryAfter()));   // attempt_number deliberately not incremented
```

Reacting to state transitions gives operators the signal they need without reading dashboards:

```java
package com.handbook.events.resilience;

@Component
public class BreakerObserver {

    private final ProviderHealthRepository health;

    @EventListener
    public void on(CircuitBreakerOnStateTransitionEvent event) {
        var transition = event.getStateTransition();
        health.recordTransition(event.getCircuitBreakerName(),
                transition.getFromState().name(), transition.getToState().name(), Instant.now());
        if (transition.getToState() == CircuitBreaker.State.OPEN) {
            // Page: a provider is down and Deliveries are being deferred.
        }
    }
}
```

## Database

```sql
CREATE TABLE provider_health_transitions (
    id            UUID PRIMARY KEY,
    breaker_name  TEXT NOT NULL,          -- 'SMS:twilio'
    from_status   VARCHAR(16) NOT NULL,
    to_status     VARCHAR(16) NOT NULL,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_provider_health_recent
    ON provider_health_transitions(breaker_name, occurred_at DESC);

-- Deferred volume during an outage: the number every incident review asks for.
SELECT channel_type, count(*) AS deferred
  FROM commands
 WHERE status = 'PENDING'
   AND last_error LIKE 'breaker_open%'
   AND due_at > now()
 GROUP BY channel_type;
```

Persisting transitions rather than relying on in-memory metrics is what allows a post-incident question — "when exactly did SMS start deferring, and for how long?" — to be answered from the database after the process has restarted.

## Where not to use a Circuit Breaker

- **In-process calls.** A method call has no network failure mode worth breaking on. The failure it would catch is a bug, and hiding a bug behind fail-fast is worse than crashing.
- **Low-volume Channels.** With three Deliveries per hour, `minimumNumberOfCalls` is never reached and the breaker never trips. Use a timeout plus Retry, and monitor rather than break.
- **For expected business failures.** Opted-out Recipients and invalid destinations must be ignored by the breaker; counting them makes bad data an availability incident.
- **When there is no fallback and no deferral.** If a rejection just fails the request outright with nothing to defer to, the breaker has converted a slow error into a fast error and saved only capacity. That is often still worth it — but if capacity is not the constraint, the breaker is adding a failure mode for no gain.
- **As a substitute for a rate limiter.** A breaker reacts to failure after the fact; a rate limiter prevents exceeding a known quota in the first place. Provider quotas are a rate-limiting problem ([Rate Limiting and Throttling](../../part-3-architecture/08-rate-limiting-and-throttling/README.md)).

## Tradeoffs

| Mechanism | Protects against | Cost | Fails at |
|---|---|---|---|
| Retry with backoff | Isolated, transient failures | Multiplies load during sustained outages | Long outages |
| Circuit Breaker | Sustained provider failure | May reject calls that would have succeeded | Low call volume; misconfigured failure classification |
| Bulkhead (per-Channel pools) | One sick Channel starving others | Lower peak utilisation of each pool | Does nothing about provider load |
| Rate limiter | Exceeding a known provider quota | Requires knowing the quota | Unannounced provider degradation |
| Fallback provider | Single-provider outage | Duplicate integration and cost | Correlated outages |
| Load shedding | Total system overload | Drops work deliberately | Requires a priority policy |

These are complements, not alternatives. A production Delivery pipeline runs Retry with jittered backoff, a per-provider breaker, per-Channel bulkheads, and a rate limiter, and each covers a failure mode the others do not.

## Interview Angle

- Do the amplification arithmetic aloud. "Six retries × 80,000 pending × a 30-second timeout on 64 workers" makes the case for fail-fast far more convincingly than naming the pattern.
- The highest-signal point: a breaker-open rejection must not consume Retry budget or dead-letter. Candidates who miss this design a system that mass-dead-letters its backlog during a five-minute outage.
- Excluding permanent failures from the breaker's failure count is the second-best point. A bulk import of bad phone numbers must not stop SMS for everyone.
- Slow-call rate, not just failure rate, and a hard read timeout below the worker lease duration — otherwise the breaker cannot observe anything and lease expiry produces duplicate Deliveries.
- Per-`(channel, provider)` granularity plus bulkheads is the right answer to "how do you stop the SMS outage from delaying Email?" — the breaker alone does not solve it.
- Expect the follow-up on half-open: a small probe with jittered rescheduling, or the entire deferred backlog arrives at once and immediately re-opens the breaker.

## Key Takeaways

- Retry is right for isolated failures and harmful during sustained outages; the breaker is what distinguishes the two cases automatically.
- Count only provider-attributable outcomes — timeouts, 5xx, throttling, slow calls. Never count invalid destinations or opt-outs.
- Breaker-open means the call never happened: defer the Command with jitter, leave the attempt counter untouched, and never dead-letter.
- Slow calls must count as failures, and every provider client needs a read timeout shorter than the worker's lease, or the breaker is blind and leases expire mid-flight.
- One breaker per `(ChannelType, providerId)`, placed as the innermost decorator around the base sender.
- The breaker protects the provider; bulkheads protect the workers. Ship both, plus jittered backoff and a rate limiter.

## Further Reading

- Michael Nygard, *Release It!* — the original articulation of Circuit Breaker alongside Bulkhead and Timeout as a single stability toolkit.
- Resilience4j documentation on sliding-window configuration and the distinction between count-based and time-based windows.
