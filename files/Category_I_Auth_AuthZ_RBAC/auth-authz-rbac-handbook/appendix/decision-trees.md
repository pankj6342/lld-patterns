# Decision Trees

The recurring point-decisions in authentication and authorization design, each reduced to a tree that can be walked in under a minute.

These complement — and deliberately do not duplicate — the live decision tree in [Part VII, Chapter 1](../part-7-interview-guide/01-decision-tree/README.md). That one is **procedural and temporal**: what order to address things in, under time pressure, so a design emerges in a sensible sequence. These are **independent point-decisions**, each referenceable on its own, for the moment a specific choice has to be made and the prose that argues it is three chapters away. Every leaf names the choice and the chapter that justifies it.

The trees are ordered by when they arise in a design. Tree 0 constrains all the others, because in this book the trust relationship determines the answer more than any other input.

**Reference labels:** `I.7` = Part I, Chapter 7. `IV.10` = Part IV, Chapter 10. `VI.9` = Part VI, Case Study 9. And so on.

| # | Decision | Owning chapter |
|---|---|---|
| 0 | Which of the three trust relationships? | [I.7](../part-1-foundations/07-trust-boundaries/README.md) |
| 1 | Session or Token? | [I.6](../part-1-foundations/06-sessions-vs-tokens/README.md) |
| 2 | RBAC, ABAC, ReBAC, or ACL? | [I.4](../part-1-foundations/04-authorization-models/README.md) |
| 3 | mTLS, JWT, or both, for service-to-service? | [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md) |
| 4 | API key, OAuth2 client-credentials, or HMAC signing? | [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md) |
| 5 | Fail-open or fail-closed? | [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md) |
| 6 | Centralized PDP or embedded authorization? | [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md) |
| 7 | How is the end-user Principal propagated inward? | [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md) |
| 8 | Does this permission change need a fast path? | [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md) |

---

## Tree 0: Which of the three trust relationships is this?

The entry point, and the tree that constrains every other one. A design that answers "our auth" once has silently picked UI-to-service, which is the single most common source of the mistakes this book catalogs. A real system has all three, and each one gets its own pass. → [I.7](../part-1-foundations/07-trust-boundaries/README.md)

```mermaid
flowchart TD
    A["A boundary crossing needs<br/>authentication and authorization"] --> B{"Is there a HUMAN<br/>on the far side, able to be<br/>interactively challenged?"}
    B -->|yes| UI["<b>UI-to-service.</b><br/>Client is untrusted — browser, mobile, SPA.<br/>The ONLY relationship where MFA and<br/>step-up are expressible at all.<br/>Default: Session cookie, or OIDC producing<br/>a short access Token + tracked refresh"]
    B -->|no| C{"Do WE operate the workload<br/>on the other side?"}
    C -->|yes| INT["<b>Service-to-service (internal).</b><br/>Two layers, two questions:<br/>mTLS workload identity for WHICH workload,<br/>signed aud-scoped Token for ON WHOSE BEHALF.<br/>Neither substitutes for the other"]
    C -->|no| EXT{"Which direction<br/>does the call go?"}
    EXT -->|"we call them"| OUT["<b>Service-to-external-service, outbound.</b><br/>The Credential identifies the ORGANIZATION.<br/>Their authorization model is opaque and<br/>non-negotiable — our controls are Scope at<br/>issuance, custody, and an egress allowlist"]
    EXT -->|"they call us"| IN["<b>Service-to-external-service, inbound.</b><br/>Webhooks and callbacks — the half teams forget.<br/>An unauthenticated write path from the internet<br/>until a signature is verified over raw bytes"]
    UI --> Q["Now run the seven questions<br/>for THIS relationship only.<br/>Then repeat for the next crossing."]
    INT --> Q
    OUT --> Q
    IN --> Q
```

Three things the tree encodes deliberately.

**MFA and step-up exist only in the first branch.** There is nobody to challenge in the other two, so any design that reaches for "we'll require MFA" on an internal or external service call has mislabelled the relationship. → [I.3](../part-1-foundations/03-authentication-models/README.md)

**The internal branch always needs two layers.** mTLS answers which workload and says nothing about on whose behalf; a propagated Token answers on whose behalf and says nothing about which workload minted the connection. Collapsing them is how a confused deputy grows. → [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md), [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md)

**The inbound external leaf is a separate design, not a footnote on the outbound one.** Teams design the outbound call carefully and then accept whatever POSTs to `/webhooks/*`. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)

Reference: [I.7](../part-1-foundations/07-trust-boundaries/README.md), [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md), [III.2](../part-3-architecture/02-ui-to-service-auth-architecture/README.md)–[III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md).

---

## Tree 1: Session or Token?

Not a style choice and not a statelessness preference. The question is what revocation latency the design owes, and whether verification must happen where the Session store cannot be reached. → [I.6](../part-1-foundations/06-sessions-vs-tokens/README.md), [III.8](../part-3-architecture/08-session-vs-token-architecture/README.md)

```mermaid
flowchart TD
    A{"Must a verifier that CANNOT reach<br/>our Session store accept this<br/>credential? (another org, an edge PoP,<br/>a partner, an offline device)"}
    A -->|yes| T1["<b>Token.</b> Portability is the requirement.<br/>Accept frozen claims and design revocation<br/>explicitly"]
    A -->|no| B{"What revocation latency<br/>does the design owe?<br/>State it as a NUMBER"}
    B -->|"one request —<br/>admin, financial, PII access"| S1["<b>Session</b>, or Token + a per-request<br/>privilege-version check.<br/>Both are a keyed read per request —<br/>which is the honest framing"]
    B -->|"seconds to minutes<br/>is acceptable"| C{"Is the verification hot path<br/>latency-critical at high fan-out?<br/>(many services, many hops per request)"}
    C -->|yes| T2["<b>Token</b>, short-lived, aud-scoped.<br/>Signature check is local — no network<br/>on the hot path"]
    C -->|no| S2["<b>Session.</b> One store read per request<br/>buys fresh claims and revocation by<br/>one write. Simpler, and correct"]
    T1 --> H{"Is there a long-lived<br/>client relationship — a browser,<br/>an app, a partner integration?"}
    T2 --> H
    H -->|yes| HY["<b>The hybrid, and the usual answer.</b><br/>Stateless short-lived access Token +<br/>SERVER-TRACKED refresh family with<br/>rotation and reuse detection.<br/>The refresh tracking is the state a<br/>'stateless' design actually keeps"]
    H -->|"no — one-shot<br/>machine call"| CC["<b>Client-credentials Token only.</b><br/>No refresh, no Session, re-request on expiry"]
    S1 --> BR{"Browser client?"}
    S2 --> BR
    BR -->|yes| CK["Carrier: HttpOnly + Secure + SameSite cookie<br/>+ CSRF defense. Never localStorage"]
    BR -->|"native app"| KS["Carrier: platform keystore.<br/>Biometric unlock gates LOCAL use and<br/>asserts nothing to the server"]
```

The hybrid leaf is the destination for most real UI-to-service systems, and the reason is worth stating outright: **a stateless architecture that tracks refresh families is not a contradiction, it is the design.** The Access Token is verified without a lookup on every request, and the one place state is unavoidable — knowing whether a refresh Token has already been used — is also the one place it buys a detection signal (reuse detection) that a purely stateless design cannot have. → [I.6](../part-1-foundations/06-sessions-vs-tokens/README.md), [VI.2](../part-6-case-studies/02-mobile-app-oauth2-oidc/README.md)

Two leaves that look like different answers and are the same cost: **a Session** and **a Token plus a mandatory per-request revocation lookup**. If the design has arrived at the second, the honest sentence is "this is a Session store with extra cryptography" — which is sometimes exactly right, and should be said rather than presented as statelessness. → [III.8](../part-3-architecture/08-session-vs-token-architecture/README.md), [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)

Reference: [I.6](../part-1-foundations/06-sessions-vs-tokens/README.md), [II.7](../part-2-domain-model/07-session/README.md), [II.8](../part-2-domain-model/08-token/README.md), [III.8](../part-3-architecture/08-session-vs-token-architecture/README.md), [VII.4](../part-7-interview-guide/04-optimization-and-tradeoffs/README.md).

---

## Tree 2: RBAC, ABAC, ReBAC, or ACL?

These are four Policy *evaluation strategies*, not four systems. The realistic answer is a spine plus conditions, and the second half of the question — where the resource-level check lives — is not optional in any branch. → [I.4](../part-1-foundations/04-authorization-models/README.md), [II.6](../part-2-domain-model/06-policy/README.md)

```mermaid
flowchart TD
    A{"Is access driven by WHO SHARED<br/>a specific item, per item,<br/>flat, and user-driven?"}
    A -->|yes| ACL["<b>ACL on the resource.</b><br/>Documents, buckets, calendars.<br/>Accept that 'what can this Principal do'<br/>requires scanning every resource"]
    A -->|no| B{"Does access follow RELATIONSHIPS<br/>and containment?<br/>doc → folder → team → member"}
    B -->|"yes, and hierarchy depth<br/>is unbounded"| RB["<b>ReBAC.</b> Relationship tuples +<br/>reachability. Budget for graph latency,<br/>write-path invalidation, and a<br/>consistency token (zookie) for<br/>read-your-writes"]
    B -->|no| C{"Are there stable JOB FUNCTIONS<br/>that bundle capabilities?"}
    C -->|no| D{"Then what DOES drive it?"}
    D -->|"attributes of the resource,<br/>the actor, or the environment"| AB["<b>ABAC, but check first:</b> is there really<br/>no role spine, or was it just never named?<br/>Pure ABAC is rare and expensive to review"]
    C -->|yes| RBAC["<b>RBAC spine.</b> The default.<br/>Roles bundle Permissions,<br/>Grants assign Roles"]
    RBAC --> E{"Do any decisions depend on<br/>VALUES — amount, state, time,<br/>ownership, device, tenant?"}
    E -->|yes| HY["<b>RBAC spine + ABAC conditions.</b><br/>This is what almost every mature<br/>system actually is"]
    E -->|no| PURE["Pure RBAC — rare in practice.<br/>Re-check: is the ownership rule<br/>hiding in the handler already?"]
    HY --> F["<b>MANDATORY in every branch:</b><br/>the resource-level ownership/tenancy check,<br/>run AFTER the resource loads.<br/>Role membership cannot express ownership,<br/>so a Role-only design is IDOR by construction"]
    PURE --> F
    AB --> F
    RB --> F
    ACL --> F
    F --> G{"Are there LIST endpoints?"}
    G -->|yes| L["The check IS the query predicate.<br/>Structural: a data layer that fails closed<br/>without a tenant context, or partial<br/>evaluation compiled to a filter"]
    G -->|no| DONE["Per-resource checks suffice"]
```

The node this tree exists for is the mandatory one near the bottom. **Every branch converges on the resource-level check**, because none of the four strategies can express "this invoice belongs to this customer" from Role membership alone. A design that names its Policy model and stops has answered half of question 4 of the seven-question framework. → [I.9](../part-1-foundations/09-glossary-and-decision-framework/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

The ABAC branch has a check built into it on purpose. Pure ABAC is usually a role spine that nobody wrote down, and its cost is that "what can this Principal do" becomes unanswerable without evaluating every rule against every resource. → [I.4](../part-1-foundations/04-authorization-models/README.md), [VII.4](../part-7-interview-guide/04-optimization-and-tradeoffs/README.md)

Reference: [I.4](../part-1-foundations/04-authorization-models/README.md), [II.4](../part-2-domain-model/04-role/README.md), [II.6](../part-2-domain-model/06-policy/README.md), [V.1](../part-5-design-patterns/01-rbac-engine-pattern/README.md), [V.8](../part-5-design-patterns/08-specification-pattern-for-policy-rules/README.md).

---

## Tree 3: mTLS, JWT, or both, for service-to-service?

The short answer is both, and the tree exists to show what each one is *for*, so the two are not treated as alternatives. → [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md), [IV.2](../part-4-distributed-systems/02-mtls-and-service-identity/README.md)

```mermaid
flowchart TD
    A["An internal call needs<br/>authentication"] --> B{"Question 1: WHICH WORKLOAD<br/>is calling?"}
    B --> M["<b>mTLS with workload identity.</b><br/>Short-lived cert from the mesh CA,<br/>issued on platform attestation.<br/>Certificate LIFETIME is the revocation<br/>mechanism — not CRL, not OCSP"]
    A --> C{"Question 2: ON WHOSE BEHALF<br/>is the call being made?"}
    C -->|"an end user is behind it"| J["<b>Signed, aud-scoped, ~60 s internal JWT</b><br/>carrying the end-user Principal.<br/>Verified independently at every hop"]
    C -->|"nobody — a scheduled job,<br/>a batch, a reconciliation"| J2["<b>Still a Token</b>, but its subject is the<br/>workload itself. Say so explicitly —<br/>an absent user is a design statement,<br/>not a missing field"]
    M --> D{"Is the answer to question 2<br/>ALSO the answer to question 1?"}
    D -->|"we think so"| WRONG["❌ Then a confused deputy is being built.<br/>The callee will authorize the CALLER's<br/>authority rather than the USER's"]
    D -->|no| BOTH["<b>Both layers. Verified independently<br/>at every hop.</b><br/>Sidecar checks peer identity —<br/>process checks the Token and the Permission"]
    J --> BOTH
    J2 --> BOTH
    BOTH --> E{"Is the hop asynchronous —<br/>a queue, a stream, a scheduled retry?"}
    E -->|yes| ASY["Token propagation STOPS WORKING here.<br/>A 60 s Token does not survive a retry window.<br/>Carry a verifiable identity assertion in the<br/>message envelope, or re-mint at consumption<br/>from a durable authorization record"]
    E -->|no| F{"Would a stolen Token be<br/>usable at another hop?"}
    F -->|"yes — one broad audience"| NARROW["Narrow the audience per hop:<br/>token exchange, or per-callee minting"]
    F -->|no| OK["Correct. Each hop's Token is<br/>useless one hop over"]
    NARROW --> G{"Is Token theft high-value<br/>enough to eliminate as a class?"}
    OK --> G
    G -->|yes| SC["<b>Sender-constrain it</b> — bind the Token<br/>to the mTLS certificate or a DPoP key.<br/>Possession alone stops being sufficient"]
    G -->|no| BEAR["Bearer semantics, bounded by<br/>short lifetime + aud scoping.<br/>A decision, not a default"]
```

The `WRONG` leaf is the whole point of the tree. "The caller was authenticated and it is a trusted service" is the sentence that produces a confused deputy, and the flaw is invisible in a code review of either service because each is individually correct. → [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

The asynchronous leaf is the one most designs discover in production. A Token's lifetime is chosen to bound theft, and a queue's retention plus retry budget is chosen to bound loss — they are unrelated numbers, and the first is always smaller. → [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md), [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md)

Reference: [III.3](../part-3-architecture/03-service-to-service-auth-architecture/README.md), [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md), [IV.2](../part-4-distributed-systems/02-mtls-and-service-identity/README.md), [IV.3](../part-4-distributed-systems/03-zero-trust-architecture/README.md), [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md).

---

## Tree 4: API key, OAuth2 client-credentials, or HMAC signing?

For calls to a service the organization does not operate — and, read in the other direction, for what to offer callers of a public API. Frequently the answer is more than one, stacked, because each answers a different question. → [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)

```mermaid
flowchart TD
    A{"Are we the CALLER or<br/>the PROVIDER?"}
    A -->|caller| B{"What does the provider<br/>actually offer?"}
    B -->|"only an API key"| K["<b>API key</b>, with every compensation:<br/>secret manager at runtime, narrowest scope,<br/>one key per integration and environment,<br/>source restriction, TWO active keys,<br/>egress allowlist, single calling identity"]
    B -->|"client-credentials"| CC["<b>OAuth2 client-credentials.</b> Preferred:<br/>the long-lived secret is exchanged for a<br/>short-lived Token, so what travels on<br/>every call is not the durable secret"]
    B -->|"request signing"| HM["<b>HMAC signing.</b> Also fine — the secret<br/>never travels at all, and the signature<br/>covers method, path, timestamp, and body"]
    A -->|provider| C{"Who is the intended caller?"}
    C -->|"a server-side integration,<br/>one organization, simple onboarding"| PK["<b>API key</b> — typed, machine-detectable format:<br/>type + environment + key id + secret.<br/>Store a FAST keyed digest with a KMS pepper,<br/>never a slow password hash"]
    C -->|"many third-party apps<br/>acting for THEIR users"| OA["<b>OAuth2.</b> A key cannot express<br/>'this app, for this user, with these Scopes'.<br/>Consent and per-user narrowing require it"]
    C -->|"we PUSH events to them<br/>(webhooks)"| WH["<b>HMAC-signed webhooks</b> with two active<br/>secrets, a timestamp in the signed material,<br/>and a single-use event id"]
    K --> D{"Does the call move money,<br/>or is the body integrity-critical?"}
    CC --> D
    D -->|yes| STACK["<b>Stack them.</b> Token or key answers WHO.<br/>HMAC over the body answers WHAT — that<br/>this exact payload was not altered.<br/>Idempotency key answers HOW MANY TIMES"]
    D -->|no| ONE["One mechanism is enough"]
    HM --> STACK
    STACK --> E{"Is there an INBOUND<br/>direction too?"}
    ONE --> E
    E -->|yes| IN["Design it separately:<br/>signature over RAW BYTES → timestamp →<br/>replay id → Principal → AuthZ decision.<br/>In that order. A verified webhook is a<br/>NOTIFICATION, not an authoritative fact"]
    E -->|no| F["Egress allowlist + secret manager +<br/>rehearsed rotation, whichever branch"]
```

The `STACK` leaf is the case-study answer and it is worth internalizing as a shape rather than a rule: three mechanisms, each answering a different question. **Who** is calling (the Token or key), **what** exactly they sent (the signature over the body), and **how many times** it should take effect (the idempotency key). Designs that pick one and assume it covers the others are the ones that double-charge. → [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md)

Two storage notes the tree encodes. As a provider, **an API key is stored with a fast keyed digest, not a password hash** — the input is 128 bits of CSPRNG output, so offline brute force is not the threat and a slow hash costs 50–100 ms on every call. As a caller, **the credential is fetched at runtime from a secret manager**, never baked into an image or Terraform state. → [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

Reference: [I.3](../part-1-foundations/03-authentication-models/README.md), [III.4](../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [III.7](../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md), [VI.4](../part-6-case-studies/04-third-party-api-integration/README.md), [VI.9](../part-6-case-studies/09-public-api-platform-with-api-keys/README.md).

---

## Tree 5: Fail-open or fail-closed?

The tree has one leaf on the fail-open side and it is an error state, because fail-open is not a tradeoff. The real decision is *which input may be degraded, and how stale it may be*. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)

```mermaid
flowchart TD
    A["An authorization dependency<br/>is unavailable"] --> B{"Was a DECISION COMPUTED?"}
    B -->|"no — the check was skipped<br/>and the request proceeded"| FO["❌ <b>Fail-open.</b> Not a tradeoff.<br/>Every check is now conditional on every<br/>dependency, an attacker who degrades one<br/>has disabled them all, and NO DENIAL<br/>METRIC MOVES. Remove it"]
    B -->|"yes — computed against a<br/>degraded or unknown input,<br/>and still enforced"| DEG["✅ <b>Degrading an input.</b> Defensible.<br/>Now decide the degradation per input"]
    DEG --> C{"Which dependency failed?"}
    C -->|"PDP unreachable"| C1{"Endpoint value?"}
    C1 -->|"low-value read"| L1["Serve from bounded-stale cached inputs<br/>with an ABSOLUTE age cap.<br/>Past the cap: refuse"]
    C1 -->|"write, money, or<br/>privilege-minting"| L2["<b>Refuse.</b> 503 with<br/>dependency_unavailable"]
    C -->|"Grant cache cold,<br/>store unreachable"| C2["Same split as above.<br/>The age cap is the security parameter"]
    C -->|"PIP attribute missing"| C3["Decision is <b>Indeterminate</b>, not Deny.<br/>Caller decides deliberately —<br/>this is what four outcomes are FOR"]
    C -->|"JWKS unreachable"| C4["Serve from cache. A cached JWKS is<br/>correct until rotation, so this one<br/>degrades gracefully by construction"]
    C -->|"denylist store<br/>unreachable"| C5["Answer this in the DESIGN, not at 3am:<br/>reject (fail closed, availability cost) or<br/>accept (fail open, and now the revocation<br/>promise is fiction). Prefer reject, with a<br/>short-TTL local copy underneath"]
    C -->|"IdP unreachable"| C6["Existing Sessions and unexpired Tokens<br/>keep working — do NOT invalidate them.<br/>New logins fail. Break-glass covers the<br/>privileged path"]
    L1 --> D["Every degraded decision gets its own<br/>reason code and metric, so a denial flood<br/>is distinguishable from a Policy change"]
    L2 --> D
    C2 --> D
    C3 --> D
    C5 --> D
    C6 --> D
    D --> E{"Is the system<br/>OVERLOADED rather than broken?"}
    E -->|yes| OL["Fail closed, and make the denial LEGIBLE:<br/>503 + Retry-After, not a 403 that clients<br/>and dashboards read as an authorization change"]
    E -->|no| OK["Degraded mode as designed"]
```

The distinction at the top is the one that demonstrates precision in a review or an interview: **failing open** means no decision was computed and the action proceeded, while **degrading an input** means the decision *was* computed against an explicit unknown or a bounded-stale value and was still enforced. Everything defensible is the second thing. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

The IdP leaf deserves its own attention because it is the incident that locks out an entire organization: the correct behaviour is that **existing authority keeps working while new authority cannot be minted**. A design that invalidates sessions when the IdP is unreachable has converted a login outage into a total outage. → [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)

Reference: [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [II.6](../part-2-domain-model/06-policy/README.md), [VII.4](../part-7-interview-guide/04-optimization-and-tradeoffs/README.md).

---

## Tree 6: Centralized PDP or embedded authorization logic?

The framing that resolves this is that "centralized" and "embedded" describe two different things — where the *rules* live and where the *evaluation* happens — and the good answer is usually centralized rules with embedded evaluation. → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md), [VII.4](../part-7-interview-guide/04-optimization-and-tradeoffs/README.md)

```mermaid
flowchart TD
    A{"Do several services need the<br/>SAME authorization rules?"}
    A -->|"no — one service,<br/>rules are its own domain logic"| EMB["<b>Embedded, in-process.</b><br/>A shared library at most.<br/>A network hop for one service's own<br/>rules is indirection with an SLO"]
    A -->|yes| B{"Must rules be EDITABLE<br/>without redeploying services?"}
    B -->|no| LIB["<b>Shared library + versioned bundle</b> in the<br/>build. Simplest thing that centralizes<br/>the RULES without centralizing the<br/>REQUEST PATH"]
    B -->|yes| C{"How many decisions<br/>per request, and what is the<br/>P99 latency budget?"}
    C -->|"several per request,<br/>single-digit ms budget"| SIDE["<b>Central rules, LOCAL evaluation.</b><br/>Distribute a versioned policy bundle to a<br/>sidecar or in-process engine.<br/>Rules are central — the hot path is memory.<br/>This is the answer for most systems"]
    C -->|"one per request,<br/>tens of ms available"| SVC{"Can the PDP's failure be<br/>tolerated on every request path?"}
    SVC -->|"no — it would be a<br/>correlated failure domain<br/>for the whole system"| SIDE
    SVC -->|"yes, with caching and a<br/>designed degraded mode"| CEN["<b>Central PDP service.</b> Acceptable when<br/>decisions are few, rules change often, and<br/>an audited decision log in one place is<br/>itself a requirement"]
    SIDE --> D{"Do LIST endpoints need<br/>authorization?"}
    CEN --> D
    LIB --> D
    D -->|yes| PE["The decision API needs a THIRD shape<br/>beyond single and batch: filter /<br/>partial evaluation. Without it, a list<br/>endpoint is N decisions or a leak"]
    D -->|no| E{"What must NOT move<br/>into the engine?"}
    PE --> E
    E --> F["Resource-attribute reads the engine cannot<br/>see, business rules that are not access rules,<br/>and anything requiring a side effect.<br/>An engine that grows these becomes a<br/>second application with worse tooling"]
```

Two positions the tree takes.

**Centralizing rules and centralizing the request path are separate decisions**, and conflating them is what makes "central authorization service" sound expensive. A versioned bundle distributed to a local engine gives one place to author and review Policy while keeping the hot path in memory. → [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md), [III.10](../part-3-architecture/10-scaling-authn-authz-services/README.md)

**A central PDP on every request path is a correlated failure domain**, and the honest version of "we'll make authorization strongly consistent with a central PDP and no cache" is that every request now depends on one more service and it still does not bind already-issued Tokens. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [IV.10](../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)

Reference: [V.2](../part-5-design-patterns/02-pep-pdp-pip-pap-pattern/README.md), [VI.12](../part-6-case-studies/12-generic-authorization-engine/README.md), [III.10](../part-3-architecture/10-scaling-authn-authz-services/README.md), [VII.4](../part-7-interview-guide/04-optimization-and-tradeoffs/README.md).

---

## Tree 7: How is the end-user Principal propagated inward?

Walked per internal hop, not once per system, because the correct answer differs between a hop inside one audience and a hop into a differently-privileged service. → [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md)

```mermaid
flowchart TD
    A{"Does the downstream hop need<br/>to know WHO the end user is?"}
    A -->|"no — it operates on data<br/>with no per-user authorization"| NONE["Propagate nothing but a correlation id.<br/>Say so explicitly, so the omission is a<br/>decision rather than an oversight"]
    A -->|yes| B{"Is the receiver inside the<br/>SAME audience as the Token<br/>we already hold?"}
    B -->|yes| PT["<b>Pass-through.</b> Cheapest, and correct<br/>ONLY here. Note the property being<br/>accepted: every hop now holds a Token<br/>valid at every other hop"]
    B -->|no| C{"Is the exchange service's<br/>latency and availability<br/>acceptable on this path?"}
    C -->|yes| TE["<b>Token exchange (RFC 8693).</b><br/>Re-mint per callee: narrower aud,<br/>narrower scope, actor recorded.<br/>A capture is useless one hop over"]
    C -->|no| D{"Can the receiver INDEPENDENTLY<br/>VERIFY what it is handed?"}
    D -->|"yes — a signed assertion<br/>in a header, verified locally"| HF["<b>Header-based identity forwarding</b>, where<br/>the header carries a SIGNED artifact.<br/>Acceptable"]
    D -->|"no — a plain X-User-Id<br/>from a trusted caller"| BAD["❌ Not propagation — an unverified claim.<br/>Any party that can set the header can set<br/>it to anything, and the gateway must STRIP<br/>inbound copies so a minted header is<br/>distinguishable from a forwarded one"]
    PT --> E{"Is the hop asynchronous?"}
    TE --> E
    HF --> E
    E -->|yes| ASY["Token lifetime and queue retention are<br/>UNRELATED numbers, and the Token's is<br/>smaller. Carry a verifiable assertion in the<br/>envelope, or re-derive authority at<br/>consumption from a durable record"]
    E -->|no| F{"Does the receiver make an<br/>authorization decision about<br/>a RESOURCE?"}
    ASY --> F
    F -->|yes| RES["It authorizes the PROPAGATED PRINCIPAL,<br/>never its own caller identity.<br/>Otherwise: confused deputy"]
    F -->|no| G["Still record the propagated Principal<br/>in Audit, so the action stays attributable<br/>to a person rather than to a service name"]
```

The `BAD` leaf is worth restating because it is a whole family of mistakes in one node: **a claim crossing a Trust Boundary must be independently verifiable by its receiver.** A signed, `aud`-scoped, short-lived Token qualifies. A plain header never does, at any layer, regardless of how internal the network is. → [I.7](../part-1-foundations/07-trust-boundaries/README.md), [VII.2](../part-7-interview-guide/02-common-mistakes/README.md)

Reference: [IV.1](../part-4-distributed-systems/01-token-propagation-across-services/README.md), [V.6](../part-5-design-patterns/06-delegation-and-impersonation-pattern/README.md), [VI.3](../part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md), [III.5](../part-3-architecture/05-api-gateway-and-bff-patterns/README.md).

---

## Tree 8: Does this permission change need a fast path?

The tree that keeps an organization from either treating every role edit as an emergency or treating a compromised admin like a reorg. Classification happens at write time. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

```mermaid
flowchart TD
    A["A permission change<br/>is being committed"] --> B{"Direction?"}
    B -->|"additive — grant a Role,<br/>widen a Scope"| ADD["<b>Normal path.</b> Staleness UNDER-permits,<br/>fails closed, and produces a 403 the user<br/>reports in under a minute.<br/>Ride the 30-60 s TTL. Build nothing"]
    B -->|"lateral — swap one<br/>Role for another"| LAT["Inherits the SUBTRACTIVE requirement,<br/>and must be ONE version transition so no<br/>verifier holds the union of old and new"]
    B -->|"subtractive"| C{"How BROAD is it?"}
    LAT --> C
    C -->|"one subject"| D{"Privilege value?"}
    C -->|"every holder — a Role's<br/>composition, or a Policy rule"| BROAD["<b>Deliberately slow and staged.</b><br/>Versioned bundle → shadow evaluation →<br/>diff review → atomic activation.<br/>Faster propagation spreads a mistaken<br/>predicate faster. The fast path here is<br/>the ROLLBACK"]
    D -->|"compromised credential,<br/>termination, tenant suspension,<br/>abuse response"| FAST["<b>Fast path.</b> Push invalidation to every<br/>instance PLUS a per-request pv comparison.<br/>Push gives speed and can be lost —<br/>the pv PULL gives correctness and cannot.<br/>Converges in one request because of the pull"]
    D -->|"routine downgrade,<br/>reorg, project ended"| ROUT["<b>Normal path</b> — 30-60 s TTL.<br/>Riding the TTL is the correct answer,<br/>and most changes land here"]
    ADD --> E["Whichever path: the bound is the MAXIMUM<br/>over every copy — L1s, L2s, issued Tokens,<br/>partner consents, long-lived connections,<br/>other regions"]
    ROUT --> E
    FAST --> E
    BROAD --> E
    E --> F{"Is the fast path exercised<br/>more than twice a year?"}
    F -->|no| G["Route ROUTINE revocations through it.<br/>A second code path used annually will not<br/>work the day it is needed"]
    F -->|yes| H["Keep the normal path's TTL SHORT anyway.<br/>The fast path's failure mode IS the normal<br/>path, and only the TTL bounds an<br/>unhealthy subscriber"]
```

The single most useful idea in this tree is that **the majority of permission changes in any real organization are additive or routine**, need no fast path, and riding a 60-second TTL is the correct design for them. Reserving the expensive machinery for the small subset that needs it is what makes the machinery affordable enough to keep working. → [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md)

Reference: [IV.9](../part-4-distributed-systems/09-consistency-of-permission-changes/README.md), [IV.5](../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), [IV.6](../part-4-distributed-systems/06-distributed-authorization-caching/README.md), [Consistency Checklist](consistency-checklist.md).

---

## Using these live

The trees are independent by design, but three of them decide more than the rest combined, and in an interview they are worth reaching for unprompted. → [VII.1](../part-7-interview-guide/01-decision-tree/README.md), [VII.6](../part-7-interview-guide/06-how-to-think-in-the-interview/README.md)

| Situation | Tree to walk out loud |
|---|---|
| The prompt is vague — "design authentication" | **Tree 0.** Naming the relationship reframes the whole conversation |
| "How do you store the login state?" | **Tree 1**, and state a revocation latency as a number |
| "How would you model permissions?" | **Tree 2**, and volunteer the resource-level check before being asked |
| "How do services authenticate to each other?" | **Tree 3**, two layers, two questions |
| "What if the auth service is down?" | **Tree 5**, and lead with fail-open versus degraded-input |
| "How fast does a revocation take effect?" | **Tree 8**, and ask *which* revocation |

For the temporal version — what to address first, second, and third when the clock is running — use [VII.1](../part-7-interview-guide/01-decision-tree/README.md). For the exhaustive sweep afterwards, use [Design Checklist](design-checklist.md) and [Security Checklist](security-checklist.md).
