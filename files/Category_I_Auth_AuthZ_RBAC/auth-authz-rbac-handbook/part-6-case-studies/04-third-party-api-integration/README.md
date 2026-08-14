# Third-Party API Integration

> A payment processor in both directions: an organization-level Credential going out, and an unauthenticated write path from the public internet coming back in unless something verifies it.

**Depends on:** [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Credential](../../part-2-domain-model/03-credential/README.md), [Service-to-External-Service Auth Architecture](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [OAuth2/OIDC Flows Deep Dive](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md), [Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md)
**Used by:** [Public API Platform with API Keys](../09-public-api-platform-with-api-keys/README.md), [CI/CD Pipeline Service Accounts](../07-cicd-pipeline-service-accounts/README.md)
**Trust relationship:** service-to-external-service. An internally-owned workload authenticates as *the organization* to a service the organization does not operate — and the reverse leg, the processor's webhooks, is the same relationship with the external party as the caller.

## Core Idea

This boundary has two directions and teams design one of them. Outbound gets a client-credentials Token, a secret manager, and a code review. Inbound — the processor's webhooks announcing that a charge succeeded — frequently gets a public URL, a JSON parser, and a database write, which is an unauthenticated write path from the public internet into the ledger.

The invariant that organizes everything here comes from [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md): **nothing that authenticates inside the perimeter ever crosses this boundary outward, and nothing arriving from outside it is believed without verification.** The Credential going out identifies the organization, not a user. The claim coming in is verified by signature before a single field of it is parsed as meaningful.

## Concept

### The system

A subscription commerce platform integrating with a payment processor. Three interactions matter:

1. **Charge a card** — synchronous, triggered by a customer action, must be idempotent.
2. **Issue a refund** — synchronous, triggered by a support agent action, high-value and tightly authorized internally.
3. **Receive settlement and dispute events** — asynchronous webhooks from the processor, which drive ledger state.

The processor offers OAuth2 client credentials for API access, HMAC request signing on top of it, and signed webhooks with a timestamped signature header. This combination is representative of every serious payments, messaging, and cloud provider.

### What must not cross outward

| Artifact | May it go to the processor? | Why |
|---|---|---|
| Customer's Session cookie | **Never** | It authenticates against the organization's own systems. Handing it out exports internal access to a third party, its logs, and its subprocessors |
| Internal JWT (`aud: payment-service`) | **Never** | Same reason, plus the processor is not its audience — a Token accepted by anything internal must never leave |
| Workload mTLS certificate/key | **Never** | Its trust anchor is the mesh CA. It is meaningless outside and catastrophic if copied |
| Customer's email, name, address | Only what the processor genuinely requires | Data minimization. Every field sent is a field in someone else's breach |
| Opaque internal customer reference | Yes | `cust_88213` as a correlation key carries no capability |
| Idempotency key | Yes, and required | Makes retry-safety the processor's problem as well as ours |

The first three rows are the design error [Part III, Chapter 4](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md) names as unique to this boundary, and they are committed most often in the shape of "the processor's SDK accepts an `Authorization` header, so we passed through the one we had."

### Three mechanisms, stacked, each answering something different

The processor requires all three, and understanding *why* each exists prevents the common shortcut of implementing whichever one the SDK does automatically.

| Mechanism | Question it answers | What it does not do |
|---|---|---|
| **OAuth2 client credentials** ([Part III, Chapter 7](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md)) | Which organization is calling, and with what Scope | Nothing about *this specific request*. A stolen access Token is usable for its remaining lifetime |
| **HMAC request signing** ([Part I, Chapter 3](../../part-1-foundations/03-authentication-models/README.md)) | Was *this exact request* — method, path, body, timestamp — produced by a holder of the signing secret | Nothing about identity beyond "someone with the secret." It binds the request, not the caller's Role |
| **Idempotency key** | Is this a retry of a request already processed | Nothing about authentication. It is a correctness mechanism that happens to bound the damage of replay |

The stack matters because client-credentials Tokens are bearer artifacts: whoever holds one can use it. Signing each request means an intercepted Token alone cannot mint a valid new call, and — the property that matters most in payments — a proxy, a log aggregator, or a compromised egress path cannot silently alter the amount of a request in flight.

There is no Scope narrowing available *within* a client-credentials Token here, which is the honest limitation from [Part II, Chapter 9](../../part-2-domain-model/09-scope-and-claim/README.md): client credentials has no user Privilege to intersect with, so the Scope is exactly what the provider attached to the client. The narrowing therefore happens at *registration* time — two separate client registrations, one with charge-only scope for the customer-facing path, one with refund scope used solely by the refund path — rather than at request time. A single client with every scope enabled means an SSRF against the charge path can issue refunds.

### The reverse direction is a Trust Boundary crossing inward

A webhook is the external party calling the organization's API. Structurally it is identical to any other unauthenticated inbound request, and the causal chain applies unchanged:

- **Identity**: the processor, as an organization.
- **Credential**: an HMAC signature over `timestamp ‖ body`, computed with a shared secret established at configuration time.
- **Authentication**: constant-time comparison of the recomputed signature, *plus* a freshness check on the timestamp, *plus* a single-use check on the event id.
- **Principal**: a service Principal `processor:acme-payments` with a narrow Role — it may record payment events and nothing else. It cannot create users, cannot change prices, cannot issue refunds.
- **Authorization Decision**: does this Principal hold `payment_event:record` for the referenced tenant? Does the referenced charge exist and belong to that tenant?
- **Enforcement**: at the webhook handler, before the event reaches the ledger.
- **Audit**: recorded as an authenticated external write with the event id and signature key id.

The step most often skipped is the Principal. Once the signature verifies, the natural implementation writes to the ledger directly — which means the webhook path has no Authorization Decision at all, and any capability the handler happens to expose is reachable by anyone who obtains the webhook secret. Giving the processor a real, narrow Principal makes the blast radius of a leaked webhook secret "can forge payment events" rather than "can reach whatever that code path can reach."

### Verification order is the whole design

```mermaid
flowchart TD
    A["POST /webhooks/processor arrives<br/>🌐 from the public internet"] --> B{"Signature header present?"}
    B -->|no| R1["400 — do not parse the body"]
    B -->|yes| C["Read RAW body bytes<br/>⚠️ not the parsed object — re-serialization<br/>changes the bytes and breaks the signature"]
    C --> D{"Timestamp within ±5 min<br/>of our clock?"}
    D -->|no| R2["400 stale — replay window closed"]
    D -->|yes| E{"HMAC-SHA256 over<br/>timestamp ‖ raw body matches,<br/>constant-time compare,<br/>against EITHER active key?"}
    E -->|no| R3["401 + high-severity audit event —<br/>someone is probing this endpoint"]
    E -->|yes| F{"event_id seen before?<br/>(single-use store, 7-day TTL)"}
    F -->|yes| R4["200 OK, no side effects —<br/>idempotent by event id"]
    F -->|no| G["Authentication complete →<br/>Principal processor:acme-payments"]
    G --> H{"Authorization: does that Principal hold<br/>payment_event:record for this tenant?"}
    H -->|no| R5["403 + audit"]
    H -->|yes| I["Enqueue for processing.<br/>Handler returns 200 fast —<br/>processing is NOT done inline"]
    I --> J["Worker: treat the payload as a NOTIFICATION.<br/>For high-value events, RE-READ authoritative<br/>state from the processor's API before<br/>changing the ledger"]
```

Three ordering rules that diagram enforces:

**Verify before parsing.** The signature covers raw bytes. Deserializing first and re-serializing to verify is how signature checks silently start passing for anything — key ordering, whitespace, and numeric formatting all change the bytes. Frameworks that eagerly parse JSON bodies must be configured to retain the raw payload for exactly this reason.

**Timestamp before signature is a valid optimization, but the timestamp must be inside the signed material.** A tolerance check on an unsigned timestamp header is decorative; an attacker replaying a captured request would simply update it.

**The payload is a notification, not a decision.** "A third party's `verified: true` field is data, not a decision" is [Part III, Chapter 4](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md)'s rule, and in payments it has a concrete form: a `charge.succeeded` webhook triggers a *fetch* of the charge from the processor's API, and the ledger is updated from that authoritative read. This costs one API call per settlement event and removes the entire class of "forged or replayed webhook moved money."

### Rotation, in both directions

Two secrets, two rotation stories, both from [Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md):

- **Outbound client secret / signing secret.** The provider supports two simultaneously-active credentials. Rotation is: create the second, deploy configuration that prefers it, verify traffic on it, delete the first. Without dual support, rotation is an outage, so it never happens, so the secret is five years old and has been in three engineers' shell histories.
- **Inbound webhook secret.** The organization must accept signatures from **either** active secret during the overlap — the verification step above is deliberately written as "against either active key." A verifier that accepts only one secret makes inbound rotation a period of dropped events, which is worse than the risk it addresses.

Neither secret is in an environment variable baked into an image or in Terraform state. They are fetched at runtime from the secret manager by a workload authenticated with its mesh identity — which is [Microservices mTLS + JWT Mesh](../03-microservices-mtls-jwt-mesh/README.md)'s layer 1 doing useful work at this boundary.

## Architecture / Flow

### Components, three trust domains

```mermaid
flowchart TB
    subgraph INT["🏢 INTERNAL NETWORK"]
        CHK["checkout-service<br/>originates charges on a customer action"]
        SUP["support-service<br/>originates refunds on an agent action"]
        PAY["payment-service<br/>· the ONLY holder of processor Credentials<br/>· signs outbound requests<br/>· owns the idempotency ledger"]
        SM[("Secret manager<br/>client_id/secret per registration,<br/>HMAC signing secret, webhook secret<br/>— two active versions of each")]
        TOK[("Access-Token cache<br/>per registration, expiry minus 60s")]
        IDEM[("Idempotency + event-id store<br/>outbound keys and inbound event ids")]
        LED["ledger-service<br/>the only writer of money state"]
        AUD[("Audit store")]
    end

    subgraph EG["🛡️ EGRESS / DMZ — boundary crossed here"]
        PROX["Egress proxy<br/>· allow-list: api.processor.com ONLY<br/>· TLS pinning to the processor's CA<br/>· logs every outbound call, no bodies"]
        WHIN["Webhook ingress<br/>· public endpoint, no session, no cookie<br/>· raw body preserved for verification<br/>· aggressive rate limit + body-size cap"]
    end

    subgraph EXT["🏦 THIRD-PARTY INFRASTRUCTURE — not operated by us"]
        PAPI["Processor API<br/>verifies our client-credentials Token<br/>AND our HMAC signature<br/>— their authorization model, opaque to us"]
        PAS["Processor auth server<br/>/oauth/token, client_credentials grant"]
        PWH["Processor webhook sender<br/>signs with the shared secret we configured"]
    end

    CHK -->|"internal: mTLS + user JWT<br/>{sub: cust-88213, act: checkout-svc}"| PAY
    SUP -->|"internal: mTLS + user JWT<br/>{sub: agent-14, act: support-svc, amr [webauthn]}"| PAY
    PAY --> SM
    PAY --> TOK
    PAY --> IDEM
    PAY -->|"outbound"| PROX
    PROX -->|"③ POST /oauth/token grant_type=client_credentials<br/>Basic client_id:secret — organization Credential"| PAS
    PROX -->|"③ POST /v1/charges<br/>Authorization: Bearer access-token<br/>Signature: HMAC-SHA256(secret, canonical-request)<br/>Idempotency-Key: idem-9f2"| PAPI
    PWH -->|"③ inbound POST /webhooks/processor<br/>Signature: t=1755000000,v1=<hmac><br/>PUBLIC INTERNET — unauthenticated until verified"| WHIN
    WHIN --> PAY
    PAY -->|"re-read authoritative state<br/>before touching money"| PROX
    PAY --> LED
    PAY -.->|"external call attributed to the<br/>ORIGINATING end-user Principal"| AUD
    WHIN -.->|"signature failures — alertable"| AUD
```

Four placement decisions:

**One service holds the processor Credentials.** `checkout-service` and `support-service` never see them. That makes the Credential's custody a single review surface, gives the internal authorization for "may this user cause a refund" exactly one place to live, and means a compromise of the customer-facing service does not yield the payment Credential.

**Egress is allow-listed and pinned.** A compromised internal service with a stolen Token still cannot exfiltrate to an arbitrary endpoint, and cannot be redirected to a look-alike host. Egress allow-listing converts a compromised service from a general-purpose internet client into one with a small, monitorable reach.

**The webhook ingress is a distinct component with different properties from the API gateway.** No session resolution, no cookie handling, raw body retention, a hard body-size cap, and a rate limit tuned to the processor's actual event volume — because it is a public endpoint whose only defence is a signature check.

**The internal authorization for a refund happens before the boundary, not at it.** By the time `payment-service` calls the processor, the decision "agent-14 may refund up to £5,000 for tenant retail-uk, with a phishing-resistant `amr`" has already been made and audited. The processor has no idea who agent-14 is and should not: [Part II, Chapter 2](../../part-2-domain-model/02-principal/README.md)'s Principal is an internal construct.

### Outbound: a refund, end to end

```mermaid
sequenceDiagram
    autonumber
    participant AG as Support agent (browser)
    participant GW as Gateway
    participant SUP as support-service
    participant PAY as payment-service
    participant SM as Secret manager
    participant PROX as Egress proxy
    participant PAS as Processor auth server
    participant PAPI as Processor API
    participant AUD as Audit store

    Note over AG,GW: ══ boundary ① UI-to-service ══
    AG->>GW: POST /refunds {order: o-551, amount: 4200}<br/>Cookie: __Host-sid + CSRF
    GW->>SUP: ══ boundary ② internal ══ mTLS + JWT {sub: agent-14, amr [webauthn]}
    SUP->>SUP: authorize: agent-14 holds refund:issue,<br/>4200 ≤ limit, order tenant matches
    SUP->>AUD: authz.permit {sub: agent-14, refund:issue, o-551, decision d-77}
    SUP->>PAY: ══ boundary ② ══ mTLS + JWT {sub: agent-14, act: support-svc,<br/>aud: payment-service, scope: payment:refund}
    PAY->>PAY: verify both layers · re-check the amount limit<br/>(the receiving service authorizes too)

    PAY->>PAY: idempotency key = hash(order, amount, refund_intent_id)
    PAY->>SM: fetch refund-scoped client credentials (workload-authenticated)
    SM-->>PAY: client_id + secret + HMAC signing secret (active version)
    Note over PAY: cached access Token for THIS registration is expired
    Note over PAY,PAS: ══ boundary ③ third party — nothing internal crosses ══
    PAY->>PROX: POST /oauth/token grant_type=client_credentials&scope=refunds:write
    PROX->>PAS: forwarded — host on the allow-list, TLS pinned
    PAS-->>PROX: {access_token, expires_in: 3600, scope: refunds:write}
    PROX-->>PAY: access Token
    PAY->>PAY: cache until expires_in − 60s, keyed by registration
    PAY->>PROX: POST /v1/refunds {charge: ch_882, amount: 4200}<br/>Authorization: Bearer <access_token><br/>Signature: HMAC-SHA256(secret, ts ‖ method ‖ path ‖ sha256(body))<br/>Idempotency-Key: idem-9f2
    PROX->>PAPI: forwarded
    Note over PAPI: processor verifies OUR Token and OUR signature.<br/>Their authorization model applies — opaque to us
    PAPI-->>PAY: 200 {refund: re_401, status: pending}
    PAY->>AUD: external.call {provider: processor, op: refund,<br/>on_behalf_of: agent-14, decision d-77, idem-9f2, re_401}
    PAY-->>SUP: refund accepted (pending)
    SUP-->>AG: 202 — final state arrives by webhook
```

The Audit entry is the reason this walkthrough ends where it does. Without `on_behalf_of: agent-14` and the linking `decision_id`, the external call is attributable to "the payment service," which answers no question anyone will ask after the fact. With it, the chain reads: agent-14 authenticated with a passkey, was permitted `refund:issue` on order `o-551` by rule X, and that decision produced processor refund `re_401`.

### Inbound: the settlement webhook

```mermaid
sequenceDiagram
    autonumber
    participant PWH as Processor webhook sender
    participant WHIN as Webhook ingress (DMZ)
    participant PAY as payment-service
    participant EV as Event-id store
    participant PROX as Egress proxy
    participant PAPI as Processor API
    participant LED as ledger-service
    participant AUD as Audit store

    Note over PWH,WHIN: ══ boundary ③ inbound ══ public internet, no session, no cookie
    PWH->>WHIN: POST /webhooks/processor<br/>Signature: t=1755000000,v1=5a3c...<br/>body: {"id":"evt_77","type":"refund.settled","data":{...}}
    WHIN->>WHIN: retain RAW bytes · body-size cap · rate limit
    WHIN->>PAY: forward with raw body preserved
    PAY->>PAY: |now − t| ≤ 300s?  ✓ (t is inside the signed material)
    PAY->>PAY: HMAC-SHA256 over t ‖ "." ‖ raw body,<br/>constant-time compare against active key v2, then v1
    Note over PAY: ── Authentication complete → Principal processor:acme-payments,<br/>Role external_payment_reporter (record events, nothing else) ──
    PAY->>EV: has evt_77 been seen? (7-day TTL)
    EV-->>PAY: no → reserve it atomically
    PAY->>PAY: authorize: Principal holds payment_event:record<br/>for the tenant owning charge ch_882
    PAY->>AUD: authn.success {external: processor, key: v2, evt_77}<br/>+ authz.permit {payment_event:record}
    PAY-->>WHIN: 200 OK — fast, before any processing
    WHIN-->>PWH: 200

    Note over PAY,PAPI: ── asynchronous worker — the payload is a NOTIFICATION ──
    PAY->>PROX: GET /v1/refunds/re_401  (authoritative read)
    PROX->>PAPI: forwarded
    PAPI-->>PAY: {status: succeeded, amount: 4200, currency: GBP}
    Note over PAY: ledger is updated from the AUTHORITATIVE read,<br/>not from the webhook body. A forged or replayed<br/>webhook cannot move money — it can only cause a re-read
    PAY->>LED: settle refund re_401, amount 4200
    LED-->>PAY: ok
    PAY->>AUD: ledger.settled {re_401, source: processor_api_read, evt_77}

    Note over PWH,PAY: ── an attacker's forged event ──
    PWH->>WHIN: POST /webhooks/processor (attacker, no valid signature)
    WHIN->>PAY: forward
    PAY->>PAY: signature mismatch against both active keys
    PAY->>AUD: authn.failure {external webhook, ip, evt id claimed} — ALERTABLE
    PAY-->>WHIN: 401
```

Returning 200 before processing is not laziness — it is what keeps the processor's delivery retries from stacking up behind slow internal work, and it separates "we authenticated and accepted responsibility for this event" from "we have finished acting on it." The event-id reservation is what makes that separation safe: the processor's at-least-once delivery becomes effectively-once processing.

## Code

The webhook verification that looks right and is not.

```java
// ❌ WRONG on four counts, and this is the shape that ships.
@PostMapping("/webhooks/processor")
public void handle(@RequestBody WebhookEvent event) {      // 1. body already parsed
    if (event.signature().equals(expectedSignature(event))) {   // 2. == on a MAC:
        // 3. no timestamp check → a captured request replays forever            timing leak
        // 4. no event-id check → duplicate delivery double-credits
        ledger.credit(event.amount(), event.customerId());  // 5. TRUSTS the payload
    }
}

// ✅ RIGHT — raw bytes, timestamp inside the signed material, constant-time
// compare against every active key, single-use event id, and the payload
// treated as a notification rather than as authority.
@PostMapping("/webhooks/processor")
public ResponseEntity<Void> handle(@RequestHeader("Signature") String sigHeader,
                                   @RequestBody byte[] raw) {          // raw, not parsed
    var sig = SignatureHeader.parse(sigHeader);                        // t=..., v1=...
    if (Math.abs(now() - sig.timestamp()) > 300) return badRequest();
    byte[] signed = concat(sig.timestampBytes(), DOT, raw);
    if (!secrets.activeWebhookKeys().stream()                          // dual-key overlap
            .anyMatch(k -> MessageDigest.isEqual(hmacSha256(k, signed), sig.mac())))
        { audit.externalAuthnFailure(sigHeader); return unauthorized(); }
    var event = json.read(raw, WebhookEvent.class);                    // parse AFTER
    if (!eventIds.reserve(event.id())) return ok();                    // single-use
    // Principal = processor:acme-payments, Role external_payment_reporter
    authz.require(PROCESSOR_PRINCIPAL, "payment_event:record", event.tenantId());
    queue.enqueue(event.id());        // worker re-reads authoritative state
    return ok();
}
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| Webhook endpoint with no signature verification | "The URL is unguessable" | An unauthenticated write path from the internet into the ledger. URL obscurity is not a Credential |
| Forwarding the customer's Session cookie or internal JWT to the processor | The SDK takes an `Authorization` header and one was already in scope | Internal access exported to a third party, its logs, and its subprocessors. This is a design error, not a misconfiguration |
| Reusing a UI access Token for the M2M call | It is "already an OAuth2 token" | Wrong audience, wrong Identity — the call is on behalf of the *organization*, not a user — and it ties an outbound integration's availability to a human's session lifetime |
| `equals()` on a MAC | It compares strings | Timing side channel, and a byte-order or encoding mismatch reads as a mismatch rather than as a bug |
| Signature verified against the parsed-then-reserialized body | Frameworks parse eagerly | Verification starts passing or failing based on key ordering and whitespace. Signature must cover the bytes received |
| No timestamp tolerance | The signature "already proves authenticity" | A captured valid request replays indefinitely |
| Timestamp checked but not covered by the signature | It is in a header, so it feels part of the request | Attacker updates the header and replays |
| No event-id de-duplication | Delivery seems reliable | Providers guarantee at-least-once. A retried `refund.settled` double-credits |
| Ledger updated from the webhook body | The body has the amount right there | Any signature-verification weakness becomes a money-moving primitive. Re-reading authoritative state removes the class |
| One client registration with all scopes | Simpler configuration | An SSRF against the charge path can issue refunds. Registration *is* the scoping mechanism for client credentials |
| Access Token fetched per request | Simpler code | 3× the latency and the provider's rate limits hit on the token endpoint. Cache to `expires_in − 60s`, keyed per registration |
| Secret in an environment variable baked into the image | It works everywhere | It is in the registry, in CI logs, and in every developer's local shell. Fetch at runtime, authenticated by workload identity |
| Single-key verification on inbound | The provider only showed one secret | Inbound rotation becomes a window of dropped events, so rotation never happens |
| No idempotency key on outbound writes | Retries "rarely" happen | A timeout followed by a retry is a double refund. The key makes retry-safety the provider's problem too |
| No egress allow-list | Nobody thought of egress | A compromised service is a general-purpose internet client holding money-moving Credentials |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Outbound Credential | Long-lived API key / client-credentials Token / mTLS client cert | Client credentials, because the processor offers it. A long-lived key would need a secret manager, dual keys, source restrictions, and a rehearsed rotation to reach the same place |
| Request signing | Rely on TLS / HMAC-sign every request | Sign. TLS protects the channel; signing binds the request, so an intercepted bearer Token cannot be used to mint altered calls |
| Credential custody | Each service holds its own / one service holds all processor Credentials | One service. Custody becomes a single review surface and the internal authorization for money movement has one home |
| Scope narrowing | One client with all scopes / separate registrations per capability | Separate registrations. Client credentials cannot narrow at request time, so registration is the only lever |
| Token caching | Per request / cached to expiry minus margin | Cached, per registration, with a 60-second margin for skew. Fetching per request triples latency and burns the provider's rate limit |
| Webhook trust | Body is authoritative / body is a notification, re-read state | Notification plus authoritative read for anything touching money. One extra API call removes the entire forged-webhook class |
| Webhook processing | Inline in the request / enqueue and 200 fast | Enqueue. The 200 means "authenticated and accepted," not "finished," and the event-id reservation makes that safe |
| Webhook Principal | Implicit — verified means allowed / explicit narrow service Principal | Explicit. A leaked webhook secret should mean "can forge payment events," not "can reach whatever that handler touches" |
| Replay defence | Timestamp window only / event-id store only / both | Both. The window bounds the attack surface, the event-id store makes processing effectively-once even inside it |
| Key rotation | Single key, coordinated cutover / dual active keys | Dual active, both directions. A rotation that requires an outage is a rotation that is never performed |
| Egress | Direct from each service / allow-listed pinned proxy | Allow-listed proxy. It also gives one place to see every third-party call the organization makes |
| Failure when the processor is down | Queue and retry / fail the user action | Fail the charge to the user (they can retry with a fresh intent), queue the refund (it is not latency-sensitive and the intent is durable). Different answers for different operations, argued rather than defaulted |

## Interview Angle

- "How do you authenticate to a third-party API?" is half the question. The interviewer is usually waiting to see whether the candidate raises the inbound direction unprompted. Webhooks are the part production teams forget and the part interviewers use as a discriminator.
- Expect "can you just forward the user's token to the payment API?" The answer is no, and the reason is that the Token authenticates inside the perimeter and the outbound call is on behalf of the *organization*, not the user.
- "Walk me through verifying a webhook" has a specific correct order: raw bytes, timestamp inside the signed material, constant-time comparison against all active keys, single-use event id, then a narrow Principal and an Authorization Decision. Missing the raw-bytes or the constant-time detail is common.
- "Is a verified webhook enough to credit an account?" No — the payload is a notification, and money moves on an authoritative read. Volunteering this is a strong signal because it shows the third party is being treated as outside the compromise domain.
- "How do you rotate the webhook secret without dropping events?" Accept both active keys during overlap. Candidates who describe a coordinated cutover have described an outage.
- Naming the Audit requirement — the external call attributed to the *originating* internal Principal, not just to the calling service — separates people who have investigated a payments incident from people who have not.

## Key Takeaways

- This boundary has two directions. Outbound uses an organization-level Credential; inbound webhooks are the same relationship reversed and are an unauthenticated write path from the internet until something verifies a signature.
- Nothing that authenticates inside the perimeter crosses outward: not the Session cookie, not the internal JWT, not the workload certificate. The Credential going out identifies the organization and comes from a secret manager at runtime.
- Client credentials answer "which organization," HMAC signing answers "was this exact request produced by the secret holder," and an idempotency key answers "is this a retry." Three mechanisms, three questions, all three required in payments.
- Client-credentials Scope cannot be narrowed per request, so narrowing happens at registration: separate client registrations per capability, so a compromise of the charge path cannot issue refunds.
- Webhook verification order is the design: raw bytes, timestamp inside the signed material, constant-time compare against every active key, single-use event id, then an explicit narrow Principal and an Authorization Decision.
- A verified webhook is a notification. Anything touching money is applied from an authoritative read of the provider's API, which removes the whole forged-and-replayed-webhook class at the cost of one call.
- Dual active keys in both directions, or rotation never happens. Inbound verification must accept either key during overlap.
- The external call is audited against the originating internal Principal and the decision that authorized it, not against the calling service.
- Next: [Admin RBAC Console](../05-admin-rbac-console/README.md) — the internal surface that decides who holds `refund:issue` in the first place, and why it is the most privileged screen in the organization.
