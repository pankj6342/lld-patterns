# ARCHITECTURE.md — Concept Dependency Graph

This document is the map of the book. It exists so every chapter is written knowing what the reader already knows and what they don't know yet. No chapter should use a concept before it has been defined. No chapter should re-explain a concept already defined earlier — it should link back instead.

**This is an HLD book.** Unlike the LLD-flavored sibling handbooks in this series, the dependency graph below is a graph of *trust and protocol concepts* (who proves what, to whom, in what artifact, verified where), not of entity fields or persistence mechanics. See [BOOK_STYLE_GUIDE.md §0](BOOK_STYLE_GUIDE.md#0-this-is-an-hld-book-not-an-lld-book--read-this-before-writing-anything) before writing or reviewing any chapter against this graph.

## Why this document exists

Most AI-assisted or multi-author technical books drift: terminology shifts between chapters, concepts get re-introduced with slightly different definitions, and later chapters accidentally assume knowledge that was never taught. This file is the single source of truth for **order** and **dependency**. Every chapter, before being written, is checked against this graph.

## The core dependency chain

The entire book hangs off one causal chain. Everything else — case studies, patterns, distributed systems concerns — is an elaboration of one of these links.

```mermaid
flowchart TD
    A[Identity] --> B[Credential]
    B --> C[Authentication]
    C --> D[Session / Token]
    D --> E[Principal - claims context]
    E --> F[Authorization Decision]
    F --> G[Enforcement]
    G --> H[Privilege Boundary]
    H --> I[Audit]
```

Read this as a sentence: *a real-world actor has an Identity, proves control of that Identity by presenting a Credential, is Authenticated when the Credential is verified, receives a Session or Token that stands in for repeated proof, is represented at request time as a Principal carrying a set of claims, has each requested action evaluated as an Authorization Decision against those claims, has that decision Enforced at a specific point in the request path, is constrained throughout by a Privilege Boundary that limits how much damage a single compromised Identity can do, and every step along the way is Audited so the system can answer "who did what, when, and under what authority" after the fact.*

Every authentication or authorization system in existence — a web login form, a mobile OAuth2 flow, a service mesh's mTLS handshake, an API key sent to a payment processor, an admin console's role picker, a CI pipeline's short-lived cloud credential — is a specific configuration of this chain. The book's central claim is that this chain is invariant; only the configuration of each link, and which of the three trust relationships (UI-to-service, service-to-service, service-to-external-service) it is instantiated for, changes.

This chain is deliberately **independent** of the sibling handbooks in this series, though it intersects two of them at named points:

- The State-Machine handbook's chain (`State → Transition → Guard → Trigger/Event → Action → Invalid Transition Handling → Persistence & Recovery`) is the correct model for a Session's or Token's own lifecycle (issued → active → expired/revoked) and this book borrows that vocabulary explicitly rather than re-deriving it — see [Session](part-2-domain-model/07-session/README.md) and [Token](part-2-domain-model/08-token/README.md).
- The Event/Notification handbook's chain (`Event → Topic/Channel → Subscription → Delivery → Acknowledgment → Retry/DLQ → Ordering/Idempotency`) is the correct model for propagating a revocation or a permission change to every service that cached it — see [Revocation and Logout Everywhere](part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md).

This handbook is about something those two are not: *establishing who is making a request, and deciding, under that identity, exactly what they are allowed to do* — and doing so correctly across three structurally different trust relationships in the same system.

## Full book knowledge graph

```mermaid
flowchart TD
    subgraph P1[Part I - Foundations]
        F1[Understanding AuthN/AuthZ Systems]
        F2[Identity vs Authentication vs Authorization]
        F3[Authentication Models]
        F4[Authorization Models]
        F5[Privilege and Least Privilege]
        F6[Sessions vs Tokens]
        F7[Trust Boundaries]
        F8[Threat Model]
        F9[Glossary and Decision Framework]
        F1 --> F2 --> F3 --> F4 --> F5 --> F6 --> F7 --> F8 --> F9
    end

    subgraph P2[Part II - Domain Model]
        D1[Entities, Aggregates, Relationships]
        D2[Principal]
        D3[Credential]
        D4[Role]
        D5[Permission]
        D6[Policy]
        D7[Session]
        D8[Token]
        D9[Scope and Claim]
        D10[Grant and Delegation]
        D11[Audit Log]
        D12[Domain Model Consolidated]
        D1 --> D2 --> D3
        D3 --> D7
        D3 --> D8
        D2 --> D4 --> D5 --> D6
        D8 --> D9
        D6 --> D10
        D2 --> D11
        D4 --> D12
        D9 --> D12
        D10 --> D12
    end

    subgraph P3[Part III - Architecture]
        A1[Layered AuthN/AuthZ Architecture]
        A2[UI-to-Service Auth Architecture]
        A3[Service-to-Service Auth Architecture]
        A4[Service-to-External-Service Auth Architecture]
        A5[API Gateway and BFF Patterns]
        A6[SSO and Federation]
        A7[OAuth2/OIDC Flows Deep Dive]
        A8[Session vs Token Architecture]
        A9[Authorization Middleware and Enforcement Points]
        A10[Scaling AuthN/AuthZ Services]
        A1 --> A2 --> A3 --> A4
        A2 --> A5
        A2 --> A6 --> A7
        A2 --> A8
        A1 --> A9 --> A10
    end

    subgraph P4[Part IV - Distributed Systems]
        S1[Token Propagation Across Services]
        S2[mTLS and Service Identity]
        S3[Zero Trust Architecture]
        S4[Key Management and Rotation]
        S5[Revocation and Logout Everywhere]
        S6[Distributed Authorization Caching]
        S7[Multi-Tenant Isolation]
        S8[Clock Skew and Token Expiry]
        S9[Consistency of Permission Changes]
        S10[Failure Modes and Fallback]
        S1 --> S2 --> S3
        S1 --> S4 --> S5
        S5 --> S6 --> S7
        S1 --> S8
        S6 --> S9 --> S10
    end

    subgraph P5[Part V - Design Patterns]
        PT[RBAC Engine, PEP/PDP/PIP/PAP,
Strategy, Chain of Responsibility,
Decorator, Delegation, Adapter,
Specification, Proxy, Observer]
    end

    subgraph P6[Part VI - Case Studies]
        CS[12 fully worked systems]
    end

    subgraph P7[Part VII - Interview Guide]
        IG[Decision Tree, Mistakes,
Follow-ups, Tradeoffs, Checklist]
    end

    P1 --> P2 --> P3 --> P4
    P2 --> P5
    P3 --> P5
    P4 --> P5
    P5 --> P6
    P4 --> P6
    P6 --> P7
```

## Dependency rules the author must follow

1. A chapter may only use terms defined in Part I onward, in order. If Part III needs a domain term not yet defined, Part II is wrong, not Part III.
2. The three trust relationships (UI-to-service, service-to-service, service-to-external-service) are introduced together in [Trust Boundaries](part-1-foundations/07-trust-boundaries/README.md) and must be treated with equal weight from that point forward. No later chapter may silently default to "authentication" meaning only "a human logs into a website" — every architecture and distributed-systems chapter must state which of the three relationships it is describing, or explicitly say "all three."
3. Part V (patterns) is placed after distributed systems, not before, for the same reason the State-Machine handbook places its patterns late: a pattern read before the reader has felt the corresponding pain (a permission check duplicated across nineteen call sites, a token that cannot be revoked, a gateway that hardcodes one identity provider) reads as indirection for its own sake rather than as a solution.
4. Part VI (case studies) is the payoff. No new domain concept should be introduced for the first time in a case study — case studies **apply** the Part I–V vocabulary to a specific configuration of a specific trust relationship. If a case study needs a concept not yet covered, that concept is missing from Part I–V and must be added there.
5. Part VII assumes the entire book. It is reference material, not new teaching.
6. Authentication (proving identity) and Authorization (deciding permitted actions) are never merged into one step in any diagram or code sample, even when a single middleware function performs both in sequence. The chain requires a Principal to exist as an output of Authentication before Authorization can be evaluated against it — collapsing the two is the single most common defect this book names, starting in [Identity vs Authentication vs Authorization](part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md).

## How each Part maps onto the causal chain

| Part | Primarily elaborates |
|---|---|
| I — Foundations | Identity → Credential → Authentication → Session/Token (defines the vocabulary, plus the three trust relationships) |
| II — Domain Model | Turns the vocabulary into concrete entities: Principal, Credential, Role, Permission, Policy, Session, Token, Scope, Grant, Audit |
| III — Architecture | How systems are structured to authenticate and authorize correctly across UI-to-service, service-to-service, and service-to-external-service calls |
| IV — Distributed Systems | What breaks when Authentication and Authorization must be correct across many nodes, many services, many tenants, and under key rotation, revocation, and partial failure |
| V — Design Patterns | Reusable code shapes for representing Roles/Policies, chaining enforcement, delegating identity, and adapting external identity providers |
| VI — Case Studies | Every link in the chain instantiated for 12 real systems spanning all three trust relationships |
| VII — Interview Guide | Compressed decision procedure for reconstructing this whole graph live, under time pressure |

## Cross-reference discipline

Every chapter links backward to the chapters it depends on (using relative Markdown links) and, where useful, forward to where a concept is elaborated further (e.g., "token revocation at scale is covered in depth in [Part IV, Chapter 5](part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)"). This is enforced by [BOOK_STYLE_GUIDE.md](BOOK_STYLE_GUIDE.md).
