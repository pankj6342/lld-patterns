# Category E — Event / Notification / Pub-Sub (Enriched)

**Analogy:** A newsroom — a reporter files a story without knowing who reads it; each desk (channel) independently formats and delivers it, retrying on its own if needed.

**Common skeleton:** see the main Problem Bank doc — `Observer`/`Subscriber` interface + `Publisher`, or `ChannelSender` + `Factory` for multi-channel delivery.

---

## 1. Logging Framework — Easy

**Problem Statement**
Design a logging library: callers log messages with a severity level (DEBUG/INFO/WARN/ERROR); a message is only actually processed if it meets a configured minimum level; processed messages can be formatted differently (plain text, JSON) and sent to one or more destinations (console, file, network).

**Entities / Classes**
- `LogLevel` — enum, ordered
- `LogMessage` — level, text, timestamp, metadata
- `LogHandler` (interface, chainable) — `handle(message)`, holds a reference to the `next` handler
- `Formatter` (interface) — `format(message)`
- `Logger` (orchestrator) — configuredLevel, handlerChain

**Sample Solution (Pseudocode)**
```
abstract class LogHandler:
    next: LogHandler
    abstract shouldHandle(message) -> boolean
    abstract process(message)

    method handle(message):
        if shouldHandle(message): process(message)
        if next != null: next.handle(message)

class ConsoleHandler extends LogHandler:
    shouldHandle(message): return message.level >= WARN
    process(message): print(formatter.format(message))

class Logger:
    configuredLevel: LogLevel
    handlerChain: LogHandler

    method log(level, text):
        if level < configuredLevel: return       // filtered out entirely, cheap early exit
        message = new LogMessage(level, text, now())
        handlerChain.handle(message)
```

**Common Follow-Up Questions**
- How would you route the same log call to multiple destinations simultaneously (console + file) cleanly?
- How would you make logging asynchronous so it never blocks the calling thread?
- How would you add structured (JSON + metadata) logging without touching every existing call site?
- How would you support per-module or per-package log-level overrides?

---

## 2. Generic Pub-Sub System — Medium

**Problem Statement**
Design an in-process publish-subscribe system: publishers publish messages to named topics without knowing who's listening; subscribers register interest in a topic and get notified when a message is published; support multiple subscribers per topic and unsubscribing.

**Entities / Classes**
- `Topic` — name
- `Subscriber` (interface) — `onMessage(message)`
- `PubSubBroker` (orchestrator) — `Map<Topic, List<Subscriber>>`

**Sample Solution (Pseudocode)**
```
class PubSubBroker:
    subscribersByTopic: Map<Topic, List<Subscriber>>

    method subscribe(topic, subscriber):
        subscribersByTopic.getOrCreate(topic, []).add(subscriber)

    method unsubscribe(topic, subscriber):
        subscribersByTopic[topic].remove(subscriber)

    method publish(topic, message):
        for subscriber in subscribersByTopic.getOrDefault(topic, []):
            try: subscriber.onMessage(message)
            catch e: logDeliveryFailure(subscriber, message, e)   // isolate failures
```

**Common Follow-Up Questions**
- How would you guarantee at-least-once delivery if a subscriber is temporarily unavailable?
- How would you support ordering guarantees for messages within a single topic?
- How would you prevent one slow subscriber from blocking delivery to the rest (async dispatch via a thread pool)?
- At the system-design level, how would this evolve into a distributed message queue like Kafka?

---

## 3. Reservation / Feed-Update Notifier — Medium

**Problem Statement**
Design a mechanism where, when a previously-unavailable item becomes available (e.g., a reserved library book, a waitlisted seat), all interested users are notified in the order they originally requested it — without any client having to poll.

**Entities / Classes**
- `WaitlistEntry` — user, item, timestamp
- `Notifier` (interface) — `notify(user, item)`
- `NotificationDispatcher` (orchestrator)

**Sample Solution (Pseudocode)**
```
class NotificationDispatcher:
    waitlists: Map<itemId, Queue<WaitlistEntry>>   // FIFO per item

    method joinWaitlist(item, user):
        waitlists.getOrCreate(item.id, Queue()).enqueue(new WaitlistEntry(user, item, now()))

    method onItemAvailable(item):
        queue = waitlists[item.id]
        if queue.isEmpty(): return
        entry = queue.dequeue()
        notifier.notify(entry.user, item)
        startResponseTimer(entry, item)     // if user doesn't act in time, move to next

    method onResponseTimeout(entry, item):
        onItemAvailable(item)               // re-trigger for the next person in line
```

**Common Follow-Up Questions**
- How would you handle a notified user who doesn't respond within a time window — advancing to the next person in line?
- How would you support priority waitlists (e.g., premium members notified first)?
- How would you make the "item available" event idempotent if it accidentally fires twice?
- How would you scale this if thousands of items change availability per second?

---

## 4. Notification Service (Multi-Channel) — Hard

**Problem Statement**
Design a notification service that sends alerts to users through Email, SMS, and Push based on each user's channel preferences, retries failed deliveries with exponential backoff, and rate-limits per user/channel to avoid over-notifying someone.

**Entities / Classes**
- `Notification` — payload, type
- `ChannelSender` (interface) — `send(message) -> Result`
- Concrete senders: `EmailSender`, `SMSSender`, `PushSender`
- `SenderFactory` — `create(channelType)`
- `RetryQueue` — holds failed sends with backoff schedule
- `NotificationService` (orchestrator) — uses a `RateLimiter` per user/channel (reuse Category D's rate limiter)

**Sample Solution (Pseudocode)**
```
class NotificationService:
    method notify(user, event):
        for channel in user.preferredChannels:
            if not rateLimiter.allowRequest(user.id + ":" + channel): continue
            sender = senderFactory.create(channel)
            message = templateEngine.format(event, channel)
            result = sender.send(message)
            if result.failed:
                retryQueue.schedule(user, channel, message, backoff=computeBackoff(attempt=1))

class RetryQueue:
    method schedule(user, channel, message, backoff):
        // stored with a due-time; a background worker re-attempts sender.send() at due-time,
        // increasing backoff exponentially, up to a max retry count, then gives up and logs

class SenderFactory:
    method create(channelType):
        match channelType:
            case EMAIL: return new EmailSender()
            case SMS:   return new SMSSender()
            case PUSH:  return new PushSender()
```

**Common Follow-Up Questions**
- How would you decide which channel to try first when a user has several enabled?
- How would you avoid sending duplicate notifications for the same logical event across retries (idempotency key per event+channel)?
- How would you handle an entire channel provider (e.g., the SMS gateway) being down for an extended period?
- How would you let users configure "quiet hours" that defer non-urgent notifications?
