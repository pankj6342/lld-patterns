# Template

> Content is data, not code: the entity that lets copy, locale, and Channel-specific formatting change without a deployment — and the versioning that keeps that safe.

**Depends on:** [Notification](../08-notification/README.md), [Topic and Channel](../03-topic-and-channel/README.md)
**Used by:** [Preference](../10-preference/README.md), [Part III — Caching](../../part-3-architecture/09-caching/README.md), [Part V — Template Method Pattern](../../part-5-design-patterns/06-template-method-pattern/README.md)

## Core Idea

A Template turns a [Notification's](../08-notification/README.md) structured variables into the exact bytes a [Channel](../03-topic-and-channel/README.md) sends. It exists as a persisted, versioned entity rather than a string in code for one reason: the people who own the wording — product, marketing, legal, localization — are not the people who own deployments. Every system that starts with `"Hi " + user.name + ", your order shipped!"` inline ends up building this entity, usually after a translation request or a legal correction that could not wait for a release.

## Concept

### Identity: key, Channel, locale, version

A Template is not identified by a single id from the caller's perspective. The notifier asks for a *logical* template (`order.shipped`) and the system resolves a *concrete* one using three more dimensions.

```mermaid
flowchart TD
    R["Request: key=order.shipped<br/>channel=SMS, locale=fr-CA"] --> L1{"exact match<br/>fr-CA?"}
    L1 -->|yes| M1["order.shipped / SMS / fr-CA / v4"]
    L1 -->|no| L2{"language only<br/>fr?"}
    L2 -->|yes| M2["order.shipped / SMS / fr / v2"]
    L2 -->|no| L3{"default locale<br/>en?"}
    L3 -->|yes| M3["order.shipped / SMS / en / v7"]
    L3 -->|no| E["TemplateNotFoundException"]
```

The fallback chain is the important part. Translations arrive incrementally: a new template ships in English and is translated over the following weeks. Without a fallback, adding a locale means every template must be translated before any of them can be used, and a missing translation becomes a hard failure at send time. With a fallback, the worst case is a Recipient seeing English — degraded, not broken.

Falling back on *Channel*, by contrast, is a mistake. Rendering an email body into an SMS produces a 4 KB message split across 25 segments, at 25× the cost. A missing Channel variant is a genuine configuration error and must fail loudly.

### Per-Channel rendering is not per-Channel formatting

The naive model has one body per template and a formatter per Channel. It does not survive contact with reality, because the Channels differ in *structure*, not just presentation:

| Channel | Required parts | Constraints |
|---|---|---|
| `EMAIL` | Subject, HTML body, plain-text body, optional pre-header | Inline CSS only; images must be absolute URLs; both body forms required for deliverability |
| `SMS` | Single body | 160 GSM-7 chars per segment; no markup; links must be shortened; sender-id rules vary by country |
| `PUSH` | Title, body, optional deep link, optional badge/sound | ~4 KB total; title truncated at ~40 chars on most launchers |
| `WEBHOOK` | JSON body | Schema-validated; not human-readable at all |
| `IN_APP` | Title, body, icon, action URL | Rich markup allowed; stored not sent |

An email has three or four distinct fields; an SMS has one; a push has a deep link that no other Channel has. This is why the Template's content is a `JSONB` map of named parts rather than a fixed `subject`/`body` pair — the part names are Channel-specific, and a Channel's required parts are validated on Template save, not at send.

The webhook row is the reason "Template" is the right name rather than "MessageCopy." A webhook payload is also a rendering of an Event into a Channel-specific shape; treating it as a Template gives it versioning, validation, and per-Subscriber variants for free.

### Versioning: immutable versions, mutable pointers

A Template must never be edited in place, for the same reason an [Event](../02-event/README.md) must not: the [Notification](../08-notification/README.md) records `templateVersion`, and that reference must stay meaningful. If version 3 can be edited, then "this Notification was rendered from v3" no longer identifies any specific content.

The model is two entities:

- **`Template`** — the logical entity: `key`, `channel`, `locale`, plus a pointer to the currently active version.
- **`TemplateVersion`** — immutable content, numbered, with a lifecycle of `DRAFT` → `ACTIVE` → `ARCHIVED`.

Publishing a change means creating a new version and moving the pointer. Rollback means moving the pointer back — an instantaneous, zero-deployment operation, which is exactly what is needed at 2am when a template ships with a broken merge field.

```mermaid
stateDiagram-v2
    [*] --> DRAFT : author creates version n
    DRAFT --> DRAFT : edit (still unpublished)
    DRAFT --> ACTIVE : publish (pointer moves)
    ACTIVE --> ARCHIVED : superseded by version n+1
    ARCHIVED --> ACTIVE : rollback (pointer moves back)
    DRAFT --> [*] : discarded
```

Only `DRAFT` versions are editable. Once `ACTIVE`, content is frozen forever, which makes `(templateId, version)` on a Notification a permanent, resolvable reference.

### Variables and the strict/lenient decision

A Template declares the variables it requires. Rendering with a missing variable has three possible behaviours, and the choice is not obvious:

| Behaviour | Result of a missing `orderId` | Verdict |
|---|---|---|
| Lenient — render empty | "Your order  has shipped" | Never acceptable; ships broken copy to real users |
| Lenient — leave placeholder | "Your order {{orderId}} has shipped" | Worse; visibly broken and looks like a security leak |
| Strict — fail the render | Notification → `FAILED`, alert raised | Correct |

Strict rendering, with the failure surfaced as a `PAYLOAD_REJECTED` permanent failure per [Delivery Attempt](../07-delivery-attempt/README.md). The corollary is that a declared variable schema must be validated when a version is *published*, not discovered at send time: publishing a version that references `{{trackingUrl}}` when the calling code never supplies it should be rejected at publish, in a UI, in front of the person who made the mistake.

### Template injection is a real vulnerability

Templates are attacker-adjacent by design: they are edited by non-engineers through a UI, they are stored as data, and they are evaluated at runtime. Two rules are non-negotiable.

**Use a logic-less or logic-limited engine.** A full expression language (Velocity, unrestricted Freemarker, JSP EL) executing in the notification service is remote code execution one careless template away. Mustache-style engines, or Freemarker with a restricted object wrapper, confine templates to substitution and simple conditionals.

**Escape per Channel, contextually.** A variable interpolated into an HTML email body needs HTML escaping; the same variable in a JSON webhook payload needs JSON escaping; in SMS it needs neither but must be length-checked. Escaping is a property of the *target Channel and part*, not of the variable, so it belongs in the renderer rather than in the calling code. A user-supplied display name of `<script>…</script>` reaching an HTML email body unescaped is stored XSS delivered by the notification system.

### Localization beyond translation

Locale affects more than words. A correct rendering pipeline resolves, per Recipient: language, date and time format, number and currency format, the Recipient's timezone for any rendered timestamp, and text direction for RTL languages. A template that hardcodes `MM/dd/yyyy` is wrong for most of the world, and one that renders a timestamp in UTC is wrong for everyone.

The practical rule is that Templates receive *pre-formatted* strings for anything locale-sensitive, or the engine is given locale-aware helpers. Passing a raw `Instant` into a template and letting the engine call `toString()` is how "your appointment is at 2026-08-05T18:30:00Z" reaches a customer.

## Model / Design

```mermaid
classDiagram
    class Template {
        +UUID id
        +String key
        +Channel channel
        +String locale
        +int activeVersion
        +String ownerTeam
        +boolean enabled
    }
    class TemplateVersion {
        <<immutable once ACTIVE>>
        +UUID id
        +UUID templateId
        +int version
        +VersionStatus status
        +Map~String,String~ parts
        +Set~String~ requiredVariables
        +String engine
        +String createdBy
        +Instant publishedAt
    }
    class TemplateRenderer {
        <<interface>>
        +render(key, channel, locale, variables) RenderedMessage
    }
    class RenderedMessage {
        +Channel channel
        +Map~String,String~ parts
        +int templateVersion
    }
    Template "1" *-- "many" TemplateVersion
    TemplateRenderer --> RenderedMessage
```

### Fields

| Entity | Field | Notes |
|---|---|---|
| `Template` | `key` | Logical name, e.g. `order.shipped`; stable across versions and locales |
| | `channel` | Part of identity — no cross-Channel fallback |
| | `locale` | BCP 47 tag; fallback chain applies |
| | `activeVersion` | The mutable pointer; rollback moves this |
| | `ownerTeam` | Who to ask when copy is wrong; unglamorous and constantly needed |
| | `enabled` | Kill switch — disables a template without deleting versions |
| `TemplateVersion` | `version` | Monotonic per Template |
| | `status` | `DRAFT`, `ACTIVE`, `ARCHIVED` |
| | `parts` | Channel-specific named parts (`subject`, `html`, `text`, `title`, `deepLink`) |
| | `requiredVariables` | Validated at publish; enforced at render |
| | `engine` | `MUSTACHE`, `HANDLEBARS` — recorded so old versions keep rendering identically |
| | `createdBy` / `publishedAt` | Audit; content changes are frequently investigated |

Recording `engine` per version looks pedantic until an engine upgrade changes escaping behaviour and three-year-old templates must still render as they did.

## Code

```java
package com.handbook.events.template;

public interface TemplateRenderer {
    RenderedMessage render(String templateKey, Channel channel, String locale,
                           Map<String, Object> variables);
}

public record RenderedMessage(Channel channel, Map<String, String> parts, int templateVersion) {
    public String part(String name) {
        String value = parts.get(name);
        if (value == null) throw new IllegalStateException("Missing rendered part: " + name);
        return value;
    }
}
```

```java
@Service
public class CachingTemplateRenderer implements TemplateRenderer {

    private final TemplateRepository repository;
    private final Map<Channel, ChannelContentSpec> specs;
    private final Cache<TemplateCoordinate, CompiledTemplate> cache;

    @Override
    public RenderedMessage render(String key, Channel channel, String locale,
                                 Map<String, Object> variables) {
        CompiledTemplate compiled = resolve(key, channel, locale);
        Set<String> missing = new HashSet<>(compiled.requiredVariables());
        missing.removeAll(variables.keySet());
        if (!missing.isEmpty()) {
            throw new TemplateRenderException(key, "missing variables: " + missing);  // strict
        }

        ChannelContentSpec spec = specs.get(channel);
        Map<String, String> parts = compiled.parts().entrySet().stream()
                .collect(toMap(Map.Entry::getKey,
                        e -> spec.postProcess(e.getKey(),
                                 compiled.engine().apply(e.getValue(), variables, spec.escaper()))));

        return new RenderedMessage(channel, parts, compiled.version());
    }

    /** Locale fallback: exact tag, then language, then default. Never falls back across Channels. */
    private CompiledTemplate resolve(String key, Channel channel, String locale) {
        for (String candidate : localeChain(locale)) {
            var hit = cache.get(new TemplateCoordinate(key, channel, candidate),
                                this::loadAndCompile);
            if (hit != null) return hit;
        }
        throw new TemplateNotFoundException(key, channel, locale);
    }

    private static List<String> localeChain(String locale) {
        int dash = locale.indexOf('-');
        return dash > 0 ? List.of(locale, locale.substring(0, dash), "en") : List.of(locale, "en");
    }
}
```

Two design points. The escaper comes from the `ChannelContentSpec`, so escaping is decided by the target Channel and part rather than by the caller. And `postProcess` is where Channel constraints are applied — SMS length checking and link shortening, push title truncation, email plain-text derivation — so those rules live once per Channel rather than being scattered through templates.

```java
public interface ChannelContentSpec {
    Set<String> requiredParts();
    Escaper escaper();
    String postProcess(String partName, String rendered);
}

@Component
class SmsContentSpec implements ChannelContentSpec {
    public Set<String> requiredParts() { return Set.of("body"); }
    public Escaper escaper() { return Escaper.NONE; }
    public String postProcess(String part, String rendered) {
        if (GsmCharset.segments(rendered) > 3) {
            throw new TemplateRenderException("sms", "exceeds 3 segments: " + rendered.length());
        }
        return rendered;
    }
}
```

Failing at three segments is a deliberate cost control: a template that quietly grows to five segments triples the per-message price across every send, and nobody notices until the invoice arrives.

## Database

```sql
CREATE TABLE templates (
    id             UUID PRIMARY KEY,
    key            VARCHAR(128) NOT NULL,
    channel        VARCHAR(32)  NOT NULL REFERENCES channels(channel),
    locale         VARCHAR(16)  NOT NULL DEFAULT 'en',
    active_version INT,
    owner_team     VARCHAR(64)  NOT NULL,
    enabled        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (key, channel, locale)
);

CREATE TABLE template_versions (
    id                 UUID PRIMARY KEY,
    template_id        UUID NOT NULL REFERENCES templates(id),
    version            INT  NOT NULL,
    status             VARCHAR(16) NOT NULL DEFAULT 'DRAFT'
                           CHECK (status IN ('DRAFT','ACTIVE','ARCHIVED')),
    engine             VARCHAR(32) NOT NULL DEFAULT 'MUSTACHE',
    parts              JSONB NOT NULL,
    required_variables TEXT[] NOT NULL DEFAULT '{}',
    created_by         VARCHAR(128) NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at       TIMESTAMPTZ,
    UNIQUE (template_id, version)
);

-- Exactly one ACTIVE version per Template, enforced by the database.
CREATE UNIQUE INDEX uq_template_active ON template_versions (template_id)
    WHERE status = 'ACTIVE';

-- Published versions are immutable.
CREATE RULE template_versions_no_update_published AS
    ON UPDATE TO template_versions
    WHERE OLD.status = 'ARCHIVED' DO INSTEAD NOTHING;

-- Resolution path: key + channel + locale, enabled only.
CREATE INDEX idx_templates_lookup ON templates (key, channel, locale) WHERE enabled;
```

`uq_template_active` is the most valuable line here. Publishing is a two-step change (archive the old, activate the new) and without this partial unique index a failed or concurrent publish can leave two `ACTIVE` versions, at which point rendering becomes nondeterministic — different pods cache different versions and Recipients get different copy. The constraint makes that state unreachable.

`parts` is `JSONB` because its keys are Channel-dependent, exactly as argued above. A `CHECK` constraint validating required parts per Channel is possible but better placed in the application, where the error message can name the missing part.

Templates are small, change rarely, and are read on every render — the canonical caching profile. Cache them aggressively with the `(key, channel, locale)` coordinate as the cache key and invalidate on pointer moves; [Part III](../../part-3-architecture/09-caching/README.md) covers the invalidation mechanics.

## Tradeoffs

| Decision | Option A | Option B | Position |
|---|---|---|---|
| Storage | In code / resource files | Database entity | Database — copy changes must not require a deploy |
| Versioning | Edit in place | Immutable versions + pointer | Immutable; Notifications reference a version permanently |
| Content shape | Fixed `subject`/`body` | `JSONB` named parts per Channel | Named parts — Channels differ structurally, not just cosmetically |
| Locale miss | Hard failure | Fallback chain to default | Fallback — translations arrive incrementally |
| Channel miss | Fallback to another Channel | Hard failure | Hard failure — an email body sent as SMS costs 25× |
| Missing variable | Render empty or placeholder | Fail the render | Fail; broken copy reaching users is worse than a failed Notification |
| Engine power | Full expression language | Logic-less (Mustache) | Logic-less — a full engine in the notifier is an RCE surface |
| Escaping | Caller's responsibility | Renderer, per Channel and part | Renderer — escaping depends on the target, not the source |
| Rendering time | At send | At Notification creation | At creation, per [Notification](../08-notification/README.md) |

## Interview Angle

- Hardcoding copy in code is the default answer; proposing a versioned Template entity and justifying it with *who owns the wording* is the differentiator.
- "How do you roll back a bad template at 2am?" — the pointer-move answer (instant, no deploy) demonstrates why immutable versions matter operationally rather than theoretically.
- Locale fallback yes, Channel fallback no. Being able to say why the asymmetry exists shows the Channel abstraction is understood.
- Template injection is a security dimension almost nobody raises. Naming a logic-less engine and per-Channel contextual escaping is a strong signal.
- Strict rendering is worth arguing for explicitly: a `FAILED` Notification is recoverable, but "Hi , your order  shipped" is already in someone's inbox.
- Mentioning that Templates are the ideal cache candidate (small, read-hot, rarely written) connects this chapter to the architecture discussion without being prompted.

## Key Takeaways

- Template identity is `(key, Channel, locale)` plus a version — four dimensions, not one id.
- Versions are immutable once published; a mutable pointer selects the active one, making rollback a pointer move rather than a deployment.
- Content is a map of Channel-specific named parts, because Channels differ structurally (email has subject + HTML + text; SMS has one body; push has a deep link).
- Fall back across locales, never across Channels.
- Render strictly: a missing variable fails the Notification rather than shipping broken copy.
- Use a logic-less engine and escape contextually per Channel and part — Templates are edited by non-engineers and evaluated at runtime.
- Next: [Preference](../10-preference/README.md) decides whether a Notification should be created at all.
