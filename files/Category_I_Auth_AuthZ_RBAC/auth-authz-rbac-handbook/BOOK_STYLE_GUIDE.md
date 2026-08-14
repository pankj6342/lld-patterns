# BOOK_STYLE_GUIDE.md

This file is binding for every chapter. Its purpose is to make ~59 chapters read as if written by one engineer in one sitting, not assembled from independent fragments.

## 0. This is an HLD book, not an LLD book — read this before writing anything

The sibling handbooks in this series (State-Machine & Lifecycle, Event/Notification, Resource Booking, Aggregation/Ranking) are **LLD-flavored**: their central hard problem lives inside one service's boundary — the correct fields on one entity, the correct DDL, the correct optimistic-locking predicate, the correct in-process design pattern. Code and schema are load-bearing content there, because the thing being taught is best expressed as a class diagram and a table.

This book is different. The central hard problem in authentication, authorization, RBAC, and privilege is **not** "what fields does a `Role` row have." It is:

- Which side of a trust boundary is a claim allowed to cross, and in what form (cookie, bearer token, mTLS certificate, signed header)?
- Where in a request's path is a decision actually enforced — the edge gateway, a sidecar, a middleware, or the business logic itself — and what does each choice cost?
- What does a system do differently when the caller is a human via a browser, an internal service inside the same trust domain, or an external service the organization does not control?
- What breaks under distribution — a revoked token still accepted by a service that cached the old permission set, a clock-skewed node rejecting a valid token, a compromised service account with more reach than the workload it belongs to?
- What is the blast radius when a specific credential, token, or role definition is compromised, and how was that radius bounded by design rather than discovered by incident?

These are HLD questions: they are about **topology, protocol, trust, and failure across process and organizational boundaries**, not about one aggregate's persistence. Write accordingly:

- **Sequence diagrams and architecture/component diagrams are the primary diagram types of this book**, not state diagrams or ER diagrams (though both still appear where a Session's or Token's own lifecycle, or a Role's data shape, genuinely calls for one).
- **Code is illustrative, not the point.** A chapter earns a code block only when a snippet clarifies a protocol detail or a decision structure faster than prose (e.g., what a validated JWT's claim check actually looks like, or the shape of a policy-evaluation function). Do not pad chapters with repository/service/controller boilerplate the way an LLD chapter would — that boilerplate is exactly the content this book is not about.
- **Every architecture-relevant chapter must be explicit about which trust relationship it is describing** — UI-to-service, internal service-to-service, or service-to-external-service — because the correct answer genuinely differs by relationship. Default answers that quietly assume "a human at a browser" are treated as a defect.
- **Tradeoffs are argued at the level of "who holds the secret, who verifies it, and what happens when it leaks,"** not at the level of "B-tree index vs hash index." Database schemas appear only where genuinely necessary (e.g., how a Role/Permission assignment is stored) and are kept minimal.
- **Diagrams should show boundaries** — draw the trust boundary or network boundary explicitly (a dashed box, a labeled edge) whenever a diagram crosses one. A sequence diagram that doesn't show where the internet, the DMZ, the internal network, and a third party's infrastructure begin and end has omitted the one thing this book is trying to teach.

Everything else in this style guide (terminology, chapter template, naming, voice) still applies. Only the balance of content — architecture and protocol reasoning over schema and code — differs from the sibling handbooks.

## 1. Format philosophy

This is a **learning-notes handbook**, not narrative prose. Optimize for a reader who wants to *understand and reuse* an idea in under 10 minutes, not be told the same thing three times in three styles. Concretely:

- Say things once. If a concept was explained in an earlier chapter, link to it — do not re-explain.
- Prefer short paragraphs (2-5 sentences) that carry one idea each, over long expository paragraphs.
- Use structure (headers, tables, short lists) freely where it improves scanability, but every list item should carry real content, not restate the header.
- Skip throat-clearing ("In this chapter, we will explore...", "It is important to understand that..."). Start with the idea.
- No motivational filler, no "as we will see", no repeated restatement of what was "just said above."
- A chapter should feel complete but should not pad length for the sake of a page-count target.

## 2. Chapter template

Every chapter's `README.md` follows this structure. Sections may be omitted if genuinely not applicable, but the order is fixed. Note the HLD-adjusted section set relative to the sibling handbooks: **Architecture / Flow** replaces "Model / Design" as the structural centerpiece, and **Code** and **Database** are explicitly optional and minor.

```markdown
# Chapter Title

> One-line framing: the question this chapter answers.

**Depends on:** links to prerequisite chapters
**Used by:** links to chapters that build on this one (optional)
**Trust relationship:** UI-to-service | service-to-service | service-to-external-service | all three (omit only for pure-vocabulary Foundations chapters)

## Core Idea
2-4 sentences. Why this concept exists and what problem it solves. This replaces
"Introduction" and "Learning Objectives" as prose — the point is delivered immediately.

## Concept
The main teaching content. WHY before HOW. Use sequence and architecture diagrams
inline wherever a request, token, or credential moves between parties — this is
usually the fastest way to make a trust boundary legible. Break into subheadings as needed.

## Architecture / Flow
The concrete mechanism: which components exist, what crosses which boundary, in what
form, and who verifies it at each hop. This is the structural centerpiece of most
chapters in this book — the HLD equivalent of "Model / Design" in the sibling handbooks.

## Code (optional, minimal)
Only when a short snippet clarifies a protocol or decision detail faster than prose —
e.g. a claim check, a signature verification call, a policy predicate. Never a full
service/controller/repository stack. 10-25 lines, illustrative, elided with `// ...`.

## Data Shape (optional, minimal)
Only when a concrete schema is genuinely the point (e.g., how a role-permission
assignment is stored). A few columns and a sentence on why, not a full DDL block with
indexes and partitioning strategy — that belongs in the LLD-flavored sibling books.

## Tradeoffs
Table or short list of options and consequences, argued in terms of who holds a
secret, who verifies a claim, and what a compromise or failure costs. No hedging —
take a position.

## Interview Angle
2-5 sharp points: what an interviewer is really probing for, common wrong answers.

## Key Takeaways
3-6 bullet points. Genuinely compress the chapter, not a listing of section titles.

## Further Reading (optional)
Only if there's a real external reference worth naming (RFC numbers, named specs).
```

Do not include "Exercises" sections — this is a reference handbook, not a workbook. Do not include filler "Summary" sections that restate "Key Takeaways" in paragraph form.

## 3. Terminology (canonical, non-negotiable)

| Term | Definition | Do not confuse with |
|---|---|---|
| **Identity** | The persistent, real-world referent a system reasons about — a person, a workload, a device, an organization. Exists independently of any system session. | Principal |
| **Credential** | Something a Principal presents to prove control of an Identity — a password, a private key, a certificate, a shared secret. Verified once, at Authentication time. | Token |
| **Authentication (AuthN)** | The act of verifying that a presented Credential does prove control of the claimed Identity. Answers "who is this," nothing more. | Authorization |
| **Authorization (AuthZ)** | The act of deciding whether an already-authenticated Principal is permitted to perform a specific action on a specific resource. Answers "what can they do," and is meaningless without a prior Authentication step having produced a Principal. | Authentication |
| **Principal** | The runtime representation of "who is making this request" — carries an Identity plus a set of claims (roles, scopes, tenant, attributes) resolved at Authentication time and consulted at Authorization time. Distinct from Identity: the same human Identity produces a different Principal in a support session versus an admin session. | Identity |
| **Session** | Server-held state that lets a Principal be recognized across multiple requests without re-presenting a Credential each time, typically referenced by an opaque cookie value. | Token |
| **Token** | A self-contained, portable artifact (usually signed or encrypted) that carries a Principal's claims and can be verified by a party that never talked to the issuer directly. Contrast with a Session, which requires a lookup against server-held state. | Session |
| **Role** | A named, reusable bundle of Permissions, assigned to Principals so that privilege is granted and revoked in bulk rather than one Permission at a time. | Permission |
| **Permission** | The smallest unit of authorized capability — typically an (action, resource-type) pair, e.g. `invoice:refund`. Roles are composed of Permissions; Permissions are never composed of Roles. | Role |
| **Policy** | A rule, or set of rules, that a Policy Decision Point evaluates against a Principal's claims and a resource's attributes to produce an Authorization Decision. RBAC (role membership), ABAC (attribute predicates), and ReBAC (relationship graphs) are three different Policy evaluation strategies, not three unrelated systems. | Role |
| **Scope** | A claim, usually attached to a Token, that narrows what the Token's bearer may do — deliberately less than everything the underlying Principal could do via a Session. The mechanism behind least-privilege delegation to third-party clients. | Permission |
| **Grant** | A specific, recorded instance of a Principal being given a Role, Permission, or Scope — the row that answers "why does this Principal have this," as opposed to the Role/Permission/Scope definitions themselves. | Role |
| **Privilege** | The total set of actions a Principal is actually capable of performing at a given moment, considering every Role, Grant, Scope, and Policy in force — the *effective*, evaluated union, not any single assignment. | Permission |
| **Least Privilege** | The design principle that a Principal's effective Privilege at any moment should be the minimum needed for the task at hand, no more — enforced by narrow Scopes, time-bounded Grants, and Just-In-Time elevation rather than by broad standing Roles. | — |
| **Enforcement Point** | The specific place in a request's path where an Authorization Decision is actually applied — an edge gateway, a service mesh sidecar, a middleware, or in-process business logic. Distinct from where the *decision* is computed (see PDP). | Policy Decision Point |
| **Policy Decision Point (PDP)** | The component that evaluates a Policy against a Principal and a resource and returns permit/deny. May be co-located with the Enforcement Point (in-process check) or a separate network call (centralized authorization service). | Enforcement Point |
| **Trust Boundary** | A line across which a claim about identity or permission is no longer taken at face value and must be re-verified — between a browser and a service, between two internal services, or between an internal service and an external one. The three trust relationships this book treats as first-class are three different shapes of this boundary. | Network boundary |
| **Revocation** | Invalidating a previously issued Session or Token before its natural expiry, and the distributed problem of making every party that trusted it stop doing so promptly. | Expiry |
| **Audit** | The durable, ordered record of authentication attempts, authorization decisions, and privilege changes, distinct from application logs — kept specifically to answer "who did what, under what authority, when" after the fact. | Transition Log (the State-Machine handbook's term for a different kind of history) |

Always use these exact terms. Never merge Authentication and Authorization into a single unnamed step, even when one function performs both — the chapter must still name the moment a Principal is produced and the separate moment a Policy is evaluated against it. Colloquial use in chapter titles/case studies is fine (e.g., "Admin RBAC Console" as a domain name), but the technical nouns inside a chapter are always Identity/Credential/Authentication/Principal/Authorization/Enforcement as defined above.

## 4. The three trust relationships — always name which one

Every chapter in Parts III, IV, and VI must state explicitly, near the top, which of the following it is addressing (see the **Trust relationship** header field in the chapter template):

| Relationship | Shorthand | Default mechanism this book assumes unless stated otherwise |
|---|---|---|
| **UI-to-service** | Human via an untrusted client (browser, mobile app) to a service the organization owns | Session cookie, or OAuth2/OIDC producing a short-lived access token + refresh token |
| **Service-to-service (internal)** | One internally-owned workload to another, inside a perimeter the organization controls | mTLS with workload identity, or a short-lived internally-signed JWT, or both |
| **Service-to-external-service** | An internally-owned workload to a service the organization does not operate | API key, OAuth2 client-credentials grant, HMAC-signed requests, signed webhooks |

A chapter that discusses "authentication" without naming which relationship it means has, by default, silently picked UI-to-service — which is the single most common source of design mistakes this book catalogs (see [Trust Boundaries](part-1-foundations/07-trust-boundaries/README.md) and [Common Mistakes](part-7-interview-guide/02-common-mistakes/README.md)).

## 5. Naming conventions (code & schema, used sparingly per §0)

- Entities: singular PascalCase — `Principal`, `Role`, `Permission`, `Policy`, `Grant`, `AuditEvent`.
- Services: `<Entity>Service` for orchestration (`AuthorizationService`), `<Entity>Repository` for persistence, `<Entity>Client` for calls to an external or internal dependency.
- The claims carried by an authenticated request are modelled as a `Principal` object/record, never as a raw map passed around by convention.
- DB tables, where shown at all: plural snake_case — `roles`, `permissions`, `role_permissions`, `grants`, `audit_events`.
- DB primary keys: `id` (UUID). Foreign keys: `<entity>_id`.
- Token claim names follow RFC 7519 registered claims where applicable (`sub`, `iss`, `aud`, `exp`, `iat`, `jti`) and custom claims are namespaced (`https://handbook.example/roles`) rather than bare (`roles`), matching real-world OIDC practice.
- Java package root for all code samples: `com.handbook.authzrbac.<module>`.

## 6. Java / Spring conventions (used sparingly per §0)

- Java 21, Spring Boot 3.x / Spring Security idioms where code appears at all (constructor injection, records for claims/DTOs, sealed interfaces for closed decision outcomes such as `sealed interface Decision { record Permit() ...; record Deny(String reason) ...; }`).
- Show interfaces before implementations when both appear.
- Snippets are 10-25 lines, illustrative, elided with `// ...`. A chapter that needs more than one substantial code block to make its point should instead add an Architecture/Flow diagram and shrink the code.
- Exceptions: a shared hierarchy rooted at `SecurityException`-style domain exceptions (`AuthenticationFailedException`, `AuthorizationDeniedException`, `TokenExpiredException`, `TokenRevokedException`).

## 7. Diagram conventions

- **Sequence diagrams (`sequenceDiagram`) and component/architecture diagrams (`flowchart`) are the primary diagram types of this book** — most chapters center on "what crosses which boundary, in what form, verified by whom." State diagrams (`stateDiagram-v2`) still appear for genuine lifecycle content (a Session's or Token's own states: issued, active, expired, revoked). ER diagrams (`erDiagram`) appear only in Part II and where a Data Shape section genuinely needs one.
- **Every diagram that crosses a trust boundary must draw the boundary explicitly** — a labeled subgraph or a dashed divider for "public internet," "DMZ / edge," "internal network," "third-party infrastructure." A diagram that shows a token moving from a browser to a gateway to an internal service without marking where the internal network begins has omitted the point of the diagram.
- One diagram should communicate one idea. Do not cram a full OAuth2 authorization-code flow and a service mesh mTLS handshake into a single diagram — they are different trust relationships and get different diagrams even when discussed in the same chapter.
- Label every sequence-diagram arrow with what is actually being transmitted (`Authorization: Bearer <access_token>`, `mTLS ClientHello + client cert`, `HMAC-SHA256 signature over request body`) — never a bare "request" or "auth" label. The label is the content.

## 8. Markdown & cross-referencing rules

- One `README.md` per chapter folder; the folder name is the chapter slug.
- All cross-references use relative links: `[Role](../04-role/README.md)`.
- Every chapter opens with **Depends on** links (backward references) and a **Trust relationship** tag directly under the title line.
- Do not duplicate content across chapters — link instead. If two chapters seem to need the same explanation, one of them owns it and the other links to it.
- Headings: sentence case (`## Token propagation`, not `## Token Propagation`) — exception: the chapter H1 title and this style guide's own headers, which use title case for document navigation clarity.

## 9. Voice

Second person is avoided in favor of direct statements ("A Bearer token is rejected, not silently downgraded, when its audience claim does not match" rather than "You should reject a Bearer token when its audience doesn't match"). Confident, declarative technical voice — take positions on tradeoffs rather than presenting all options as equally valid. Because this is an HLD book, positions are frequently about *where a decision or a secret should live* rather than about *how a class should be shaped* — argue accordingly.
