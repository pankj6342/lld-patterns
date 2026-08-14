# Authentication, Authorization, RBAC & Privilege Handbook

## Why this handbook exists

A browser logging a user into a web app, a mobile client refreshing an OAuth token, a payments service calling an inventory service inside a mesh, and a CI/CD pipeline pulling secrets from a vault look like unrelated problems. Engineers usually solve each one from scratch, and each attempt re-derives the same mistakes: a login endpoint that conflates "who are you" with "what can you do," a service-to-service call trusted because it arrived on the internal network, a JWT whose signature is checked but whose audience and expiry are not, a permission check performed once at login and never re-evaluated, an admin console with a `role` string compared with `==` in nineteen different places.

They are not unrelated. Every one of them is a specific configuration of the same underlying chain:

```
Identity → Credential → Authentication → Session/Token → Principal (claims) → Authorization Decision → Enforcement → Privilege Boundary → Audit
```

This handbook teaches that chain once, in depth, and then shows it reconfigured across three structurally different trust relationships — a human at a browser talking to a service (UI-to-service), one internal service talking to another inside a perimeter the organization controls (service-to-service), and an internal service talking to a service the organization does not control (service-to-external-service) — and across twelve fully worked systems. Learn the abstraction and every "new" authentication or authorization system becomes an exercise in configuration, not invention.

## Who this is for

Senior and staff engineers, security-minded architects, and backend/distributed-systems engineers who need to design who-is-this and what-can-they-do into a system correctly the first time, and engineers preparing for LLD/system-design interviews where these systems are asked constantly ("design a login system," "design an RBAC permission system," "design an API gateway with auth," "design OAuth for a mobile app," "how would you secure service-to-service calls in a microservices architecture"). Familiarity with basic OOP, REST, SQL, HTTP, and general distributed systems vocabulary (load balancers, caching, eventual consistency) is assumed. No prior cryptography background is assumed — the handbook explains exactly as much cryptographic mechanism as authorization design requires, and no more.

## How to read this

The book is written to be read in order, at least once. Part I builds the vocabulary; every later part uses it without re-explaining it. If you already know the vocabulary and want a specific answer, jump directly — [SUMMARY.md](SUMMARY.md) is the full index, and every chapter lists its **Depends on** prerequisites at the top so you can backfill gaps.

- **First read (learn the model):** Part I → II → III → IV → V in order.
- **Interview prep (apply the model fast):** Part I, skim Part II, then go straight to Part VI (case studies) and Part VII (interview guide).
- **Reference lookup:** use [SUMMARY.md](SUMMARY.md) or the [Appendix](appendix/) glossary/checklists directly.
- **"I only care about service-to-service auth":** read Part I, then [Part II — Token](part-2-domain-model/08-token/README.md), then [Part III, Chapter 3](part-3-architecture/03-service-to-service-auth-architecture/README.md) and [Part IV, Chapters 1–2](part-4-distributed-systems/01-token-propagation-across-services/README.md), then [Case Study 3](part-6-case-studies/03-microservices-mtls-jwt-mesh/README.md).
- **"I only care about calling a third-party API safely":** read Part I, then [Part III, Chapter 4](part-3-architecture/04-service-to-external-service-auth-architecture/README.md), then [Case Study 4](part-6-case-studies/04-third-party-api-integration/README.md).

Chapters are dense by design — see [BOOK_STYLE_GUIDE.md](BOOK_STYLE_GUIDE.md) for the format. They are meant to be read in one sitting each, not skimmed for keywords.

## Repository structure

```
auth-authz-rbac-handbook/
├── README.md                     ← this file
├── SUMMARY.md                    ← full table of contents
├── ARCHITECTURE.md               ← concept dependency graph for the whole book
├── BOOK_STYLE_GUIDE.md            ← terminology, naming, diagram, and writing conventions
├── part-1-foundations/           ← vocabulary: identity, authentication, authorization, RBAC/ABAC, privilege, session/token, trust boundaries
├── part-2-domain-model/          ← entities: Principal, Credential, Role, Permission, Policy, Session, Token, Scope, Grant, Audit
├── part-3-architecture/          ← UI-to-service, service-to-service, service-to-external-service, gateways, SSO, OAuth2/OIDC, enforcement points
├── part-4-distributed-systems/   ← token propagation, mTLS, zero trust, key rotation, revocation, distributed authz caching, multi-tenancy
├── part-5-design-patterns/       ← RBAC engine, PEP/PDP/PIP/PAP, Strategy, Chain of Responsibility, Decorator, Delegation, Adapter, Specification, Proxy, Observer
├── part-6-case-studies/          ← 12 fully worked systems (web login, mobile OAuth2, mTLS mesh, third-party API integration, admin RBAC, multi-tenant SaaS...)
├── part-7-interview-guide/       ← decision tree, common mistakes, follow-ups, checklist
├── diagrams/                     ← shared/reusable diagram sources
├── code/                         ← shared reference implementation (generic authorization engine)
└── appendix/                     ← glossary, design/security/API/consistency checklists, decision trees
```

Each chapter lives in its own numbered folder as a single `README.md`, so the repository renders cleanly as a GitBook.

## The three trust relationships this book treats as first-class

Most authentication material focuses exclusively on a human logging into a website. That is one of three structurally different problems this book treats with equal depth, because production systems need all three and the correct mechanism is different in each case:

| Relationship | Who proves what, to whom | Typical mechanism | Covered primarily in |
|---|---|---|---|
| **UI-to-service** | A human, via a client the human does not fully trust (browser, mobile app), proves identity to a service they do control | Session cookie or OAuth2/OIDC + short-lived access token, refresh token, MFA | [Part III, Ch. 2](part-3-architecture/02-ui-to-service-auth-architecture/README.md); [Case Studies 1, 2, 8, 10](part-6-case-studies/) |
| **Service-to-service (internal)** | One workload proves identity to another workload, both owned by the same organization, usually inside a private network or mesh | mTLS with workload identity, or a short-lived JWT signed by an internal issuer, service accounts | [Part III, Ch. 3](part-3-architecture/03-service-to-service-auth-architecture/README.md); [Part IV, Ch. 2](part-4-distributed-systems/02-mtls-and-service-identity/README.md); [Case Studies 3, 7](part-6-case-studies/) |
| **Service-to-external-service** | An internal workload proves identity to a service the organization does not operate and cannot fully trust or fully control | API keys, OAuth2 client-credentials grant, signed webhooks, HMAC request signing | [Part III, Ch. 4](part-3-architecture/04-service-to-external-service-auth-architecture/README.md); [Case Studies 4, 9](part-6-case-studies/) |

The three share the causal chain from [ARCHITECTURE.md](ARCHITECTURE.md) — every relationship still needs an Identity, a Credential, an Authentication step, and a resulting Principal that Authorization decisions are made against. What differs is who holds the Credential, how much that holder is trusted, and what happens when the Credential leaks. Confusing the three — for instance, trusting a request because it originated inside the VPC, or forwarding a user's session cookie to a third-party API — is one of the most common production security defects, and this book names that defect explicitly wherever it can occur.

## Roadmap

| Part | Theme | Chapters |
|---|---|---|
| I | Foundations | 9 |
| II | Core Domain Model | 12 |
| III | Architecture | 10 |
| IV | Distributed Systems | 10 |
| V | Design Patterns | 10 |
| VI | Case Studies | 12 |
| VII | Interview Guide | 6 |

Start here: [Part I, Chapter 1 — Understanding Authentication and Authorization Systems](part-1-foundations/01-understanding-authentication-and-authorization-systems/README.md).
