# How to Think in the Interview

> How to spend forty-five minutes on an authentication and authorization problem, what to narrate while thinking, how to recover after assuming the wrong trust relationship, and what separates a senior answer from a competent one on this specific subject.

**Depends on:** [Decision Tree](../01-decision-tree/README.md), [Common Mistakes](../02-common-mistakes/README.md), [Follow-up Questions](../03-follow-up-questions/README.md), [Optimization and Tradeoffs](../04-optimization-and-tradeoffs/README.md), [Interview Checklist](../05-interview-checklist/README.md)
**Trust relationship:** all three — this chapter synthesizes across the whole book

## Core Idea

Everything else in Part VII is content. This chapter is process: how to allocate the time, what to say while thinking, and what to do when the first answer turns out to have assumed the wrong thing.

The technique that carries all of it is using the book's causal chain — Identity → Credential → Authentication → Session/Token → Principal → Authorization Decision → Enforcement → Privilege Boundary → Audit — as an out-loud scaffold. It produces a design in a defensible order, and it makes a skipped link audible to the candidate before it becomes visible to the interviewer.

## Concept

### What separates a senior answer here

Four habits, and they are specific to this subject rather than general interview advice. Each is observable in a transcript, each takes one sentence, and each removes a whole class of follow-up.

**1. Name the trust relationship before naming any mechanism.** "Which of the three relationships are we designing for — a human at an untrusted client, internal workload to workload, or our workload to a provider we do not operate?" It is the highest-signal sentence available in this interview because it determines whether MFA is applicable at all, whether a Session is even expressible, whose Credential is at stake, and the fastest achievable revocation. A mid-level answer starts with a mechanism (JWT, OAuth2, RBAC) and inherits whichever relationship that mechanism implies. ([Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md))

**2. Never present Authentication and Authorization as one step.** Not in a sentence, not in a diagram, not in a middleware description. "The JWT is validated, which produces a Principal — and that Principal has been authorized for nothing yet, so the next step is a Policy evaluation against it, and the resource-level part of that happens after the resource loads." Collapsing them is the defect this book names first and most often, and its absence in a candidate's language is what a competent interviewer listens for in the first five minutes. ([Identity vs Authentication vs Authorization](../../part-1-foundations/02-identity-vs-authentication-vs-authorization/README.md))

**3. Ask "what happens when this Credential leaks" before finalizing the mechanism choice.** Not afterwards as a risk note — *before*, because the answer changes the choice. It is what turns Token lifetime into a security parameter, makes Scope narrowing mandatory rather than tidy, makes per-workload identity obviously correct over a shared service account, and explains why the internal issuer signing key belongs in a KMS. The sentence form is fixed: which resources, which actions, for how long, detectable how, bounded by which specific decision. ([Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md))

**4. Treat failure mode and Audit as design requirements, not epilogue.** "Authorization fails closed here, and the degraded mode is bounded-stale inputs for low-value reads with an absolute age cap, refusal for privilege-minting operations." Then: "the refund is attributable to Priya rather than to `payment-service`, because the Principal survives to the decision point with the deciding rule and the Grant id recorded." Two sentences, thirty seconds, and almost nobody offers them unprompted. ([Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [Audit Log](../../part-2-domain-model/11-audit-log/README.md))

A fifth habit is less specific but decides how the other four land: **numbers rather than adjectives.** Sixty-second internal Token lifetime, five-minute Grant cache TTL, fifteen-minute absolute staleness cap, thirty-minute elevation window, one-hour workload certificate. A design that states these and justifies each against a blast radius is arguing. A design that says "short-lived" is describing.

### The interview's own shape

```mermaid
flowchart TD
    START["Prompt given"] --> SCOPE["Scoping — 0 to 6 min<br/>relationships in scope, actors,<br/>what is explicitly out of scope"]

    SCOPE --> CHAIN["Chain walk — 6 to 20 min<br/>Identity to Credential to AuthN to<br/>Session/Token to Principal to Decision"]
    SCOPE -->|"prompt was ambiguous about<br/>which relationship"| ASK["Ask, do not assume.<br/>One question, ten seconds,<br/>reshapes everything after it"]
    ASK --> CHAIN

    CHAIN --> ENF["Enforcement and placement — 20 to 30 min<br/>where each check runs, the bypass audit,<br/>resource-level check after the load"]

    ENF -->|"a required check has nowhere to live"| REBUILD["Rebuilding — a normal phase.<br/>Name the flaw, edit in place,<br/>keep the vocabulary"]
    REBUILD --> ENF

    ENF --> HARD["Hard parts — 30 to 40 min<br/>revocation, blast radius, tenancy,<br/>failure mode, Audit"]
    HARD --> HARD2["Follow-up asked → answer,<br/>then return to the diagram"]
    HARD2 --> HARD

    HARD --> CLOSE["Close — 40 to 45 min<br/>positions taken with their deciding property,<br/>gaps named with the closing mechanism,<br/>one question about operational reality"]
    CLOSE --> END["Done"]
```

Two observations about this shape. **Rebuilding is a normal phase with an outgoing edge** — being wrong at minute twenty-two is recoverable, and interviewers grade the recovery more generously than most candidates expect. And the **hard-parts phase loops** rather than running forward: answering a follow-up and then returning to the diagram keeps the conversation anchored, instead of drifting into a sequence of disconnected trivia answers.

### Time allocation for forty-five minutes

| Minutes | Phase | Output | The failure mode of this phase |
|---|---|---|---|
| 0–6 | Scoping | Relationships in scope, actors, resources, what is out of scope | Naming a mechanism before naming the relationship |
| 6–20 | Chain walk | Identity, Credential, verifier set, Session or Token with a latency number, Principal's claims, Policy model | Spending it on the Role/Permission join table |
| 20–30 | Enforcement | The three placements, the bypass audit, the resource-level check located after the load | Describing enforcement as "middleware checks permissions" with no placement named |
| 30–40 | Hard parts | Revocation fan-out, blast radius per Credential, tenancy, failure mode, Audit | Never reaching them because minute 6–20 overran |
| 40–45 | Close | Positions with deciding properties, gaps with mechanisms, one question | Filling the time rather than summarizing |

The proportions matter more than the exact numbers. The structural failure specific to this subject is overspending on the **authorization data model** — role hierarchies, permission naming schemes, join tables — and never reaching revocation, blast radius, failure mode, and Audit, which is where seniority is actually assessed. That material is genuinely interesting and it is the LLD-flavored part of an HLD problem. Watch the clock at minute twenty.

### The chain as live scaffolding

The chain is useful in the interview for a reason that is not obvious: it is a *sentence*, so it can be spoken while thinking, and each link names the artifact the next link needs.

```mermaid
flowchart TD
    ID["Identity<br/><i>'The actors here are a human employee,<br/>the order workload, and our organization<br/>at the processor'</i>"] --> CR["Credential<br/><i>'Each proves control with…<br/>and this party can verify it'</i>"]
    CR --> AN["Authentication<br/><i>'Verified at this boundary, producing…'</i>"]
    AN --> ST["Session / Token<br/><i>'…which is stood in for by this artifact,<br/>revocable within N seconds'</i>"]
    ST --> PR["Principal<br/><i>'carrying these claims: roles, tenant,<br/>scope, assurance, issued-at'</i>"]
    PR --> AD["Authorization Decision<br/><i>'This action on this resource is permitted if…'</i>"]
    AD --> EN["Enforcement<br/><i>'…checked at this specific place,<br/>and nothing bypasses it because…'</i>"]
    EN --> PB["Privilege Boundary<br/><i>'If this Credential leaks, the reach is…<br/>bounded by this decision'</i>"]
    PB --> AU["Audit<br/><i>'Recorded as: who, what,<br/>under what authority, when'</i>"]
    AU --> LOOP["Return to Credential:<br/><i>'…which means the blast radius is too wide,<br/>so this Credential needs a narrower Scope<br/>or a shorter lifetime'</i>"]
    LOOP -.-> CR
```

The dashed edge back to Credential is what makes this a working tool rather than a mnemonic. Reaching the Privilege Boundary link almost always reveals that a Credential chosen three minutes earlier is too broad or too long-lived — the shared service account, the omni-audience internal Token, the account-wide API key. Walking the chain is how that gets found at minute twenty-four instead of in the interviewer's next question. When the loop fires, say so: "working through blast radius, that internal Token is accepted by every service, so I am re-minting it per callee with a narrow `aud`." That sentence is strong precisely because it shows the design being *derived* rather than recalled.

### Deep versus broad

**Go broad across the relationships, deep on whatever the interviewer touches twice.**

Breadth first, because a system with three trust relationships and a shallow answer for each is a shared artifact both people can point at, while an exhaustive treatment of the login form is a monologue that leaves two thirds of the system undesigned. Get all relationships, all Credentials, all Enforcement Points on the board before optimizing any of them.

Then depth, chosen by signal rather than by comfort. A second question in the same area is the grading signal — an interviewer who asks "and what if the permission cache is stale?" after already asking about revocation has said exactly where the remaining time belongs.

Three areas are worth pre-emptive depth even unprompted, because they are where the score is decided and each costs one sentence: the resource-level check after the resource loads, the revocation latency as a number with the path that dominates it, and the failure mode with its degraded design. Volunteering those three removes the interviewer's three reserve questions and buys the right to stay broad elsewhere.

Two areas are worth deliberately refusing depth on unless asked: the internal cryptography of a signature algorithm, and a vendor comparison of identity providers or policy engines. Both are time sinks that produce no signal about authentication and authorization design.

### Recovering from a wrong first answer

Three shapes, three recoveries. Knowing which shape is happening is most of the work.

**Shape 1: the wrong trust relationship was assumed.** The prompt said "design authentication for our platform," the answer has been login forms and cookies for eight minutes, and the interviewer asks how the order service knows who the caller is. This is the most common wrong turn on this subject and it is cheap to fix, because nothing said so far was wrong — it was incomplete. "I have been designing the UI-to-service boundary. There are two more here: internal service-to-service, which needs workload identity plus a propagated assertion, and our outbound calls to the processor, which use an organization Credential. Let me do those two, then reconcile the Audit story across all three." No erasing. The vocabulary carries over intact, which is the whole reason the three relationships are named as a set.

**Shape 2: Authorization was collapsed into Authentication.** The design has a middleware that "checks the token and the user's role," and the interviewer asks what stops user A from reading user B's invoice. The recovery is a split, narrated as a correction: "I have been treating one step as two things. Validation produces a Principal — that is Authentication. The Role check is coarse Authorization and it belongs in middleware. But neither of them can see *which* invoice, so there is a third check after the load, comparing the invoice's tenant and owner to the Principal's. Without it every fetch endpoint enumerates the dataset." Splitting a step mid-interview reads as judgment, because the resulting design is strictly better and the reasoning is explicit.

**Shape 3: a mechanism was committed to before its blast radius was checked.** A Token was chosen and the interviewer asks about logout, or a shared service account was drawn and the interviewer asks what a compromise reaches. This is the expensive shape because a mechanism has downstream commitments. Recover by naming the property that was missed, not by defending the choice: "I chose a Token for stateless verification and did not price revocation. Logout retracts nothing already minted, so I need one of three things — short lifetimes as the bound, a privilege-version claim compared per request for privileged Principals, or a `jti` denylist. I would take the version claim, and I will note that it adds one keyed read per request, so the statelessness I was buying is partly given back." Naming the give-back is what makes the recovery credible.

The meta-rule across all three: **fix forward, out loud, without apology.** Erasing and restarting spends five minutes and signals the first answer was a guess. Editing in place, naming what was wrong and why the edit is correct, spends one minute and signals the design was derived from rules that are still being applied.

### What to say while thinking

Silence reads as being stuck; narration reads as reasoning. Five sentences do most of the work, and each is a chain link spoken aloud:

- "Before I pick a mechanism — which of the three relationships is this, and are there others in scope?" (Relationship, and it prevents the most common wrong turn.)
- "Validating that Token produces a Principal, and that Principal has been authorized for nothing yet." (The separation, stated in the language that makes it audible.)
- "That check cannot run in middleware, because it needs the resource's tenant — so it runs after the load." (The resource-level check, with its deciding data dependency.)
- "If this Credential leaks, the reach is X, for Y long, detectable by Z — which is too wide, so I am narrowing the Scope." (Blast radius, plus the loop back to Credential.)
- "If that dependency is unavailable, we deny — and the degraded mode is bounded-stale inputs for reads with an absolute age cap." (Failure mode, closing the gap interviewers hold in reserve.)

### Closing

Five minutes, three things, in this order. **Positions taken with their deciding property** — "Session rather than Token here, because every verifier can reach the store, which buys one-request revocation." **Gaps named with the mechanism that closes them** — "I have not covered Policy-bundle versioning across evaluators; the mechanism is a content-hashed bundle with a version pinned per evaluator." And **one question about operational reality** — what the on-call runbook for a suspected credential compromise actually looks like in their system, or how long deprovisioning currently takes end to end.

Naming a gap is not a confession. An unnamed gap the interviewer noticed costs more than a named one, and naming the mechanism converts the gap into evidence of knowing the landscape.

## Architecture / Flow

### The one-page mental sequence

Compressed to what can be held under pressure:

1. **Relationships** — which of the three, asked rather than assumed, all of them enumerated.
2. **Identity and Credential per relationship** — and who is able to verify each.
3. **Session or Token** — decided by where the verifier sits, with a revocation latency in numbers.
4. **Principal's claims** — roles, tenant, scope, assurance, issued-at.
5. **Policy model** — RBAC spine, ABAC conditions where dimensions vary, ReBAC only for inherited hierarchy.
6. **Resource-level check** — after the load, and for lists it is the query predicate.
7. **Enforcement placement plus the bypass audit** — gateway, middleware, business logic, and the second path named.
8. **Blast radius per Credential** — one sentence each, and loop back if any is too wide.
9. **Failure mode** — fail closed, degraded inputs, absolute staleness cap, distinct reason codes.
10. **Audit** — who, what, under what authority, when, with the Principal surviving every hop.

Steps 1–2 are the first six minutes. Steps 3–6 are the model. Steps 7–10 are where seniority is assessed, and they are the half most candidates never reach because they overspend on step 5.

### Register: what senior sounds like here

Three habits, all observable in transcript form.

**Decisions carry their deciding property.** "Token here, because the verifier is in another region and cannot reach the Session store" rather than "Token, because it scales better." The property is what makes the answer checkable, and it invites the interviewer to change the input rather than argue the conclusion.

**Reversibility is ranked.** "The one decision here I cannot revisit cheaply is putting the tenant predicate in the data-access layer — retrofitting that is a rewrite of every query, so I would do it on day one even before multi-tenancy is a requirement." That way of thinking generalizes past this subject and interviewers notice it.

**Failure is described as a query or a metric.** "Grants created in the last thirty days by a Principal that authenticated with a password rather than a passkey" is a sentence someone who has run an incident says. "We would have monitoring and alerting" is a sentence someone who has read about it says. Concreteness about detection is the cheapest available seniority signal and the hardest to fake.

## Tradeoffs

| Situation | Weaker instinct | Better move |
|---|---|---|
| Prompt is a one-liner | Start drawing a login flow | Ask which relationships are in scope, then enumerate all of them |
| Interviewer adds a requirement | Redesign the mechanism | Attach it to the existing chain — usually it is a new claim on the Principal or a new condition in the Policy |
| Wrong relationship assumed | Erase and restart | Keep everything, add the missing relationships, reconcile the Audit story |
| AuthN and AuthZ were merged | Defend the middleware | Split into three named checks and say what each can see |
| Mechanism chosen before blast radius | Defend the choice | Name the property that was missed and the give-back the fix costs |
| Interviewer probes an area twice | Answer and move on | Go deep there — the repeat is the grading signal |
| Time is short | Speed up the model | Cut breadth of Policy detail, never cut failure mode and Audit |
| Pressed on fail-closed | Concede to fail-open | Hold the position and offer the degraded-input distinction with a per-endpoint answer |
| A question is genuinely unknown | Speculate confidently | Name the bound precisely and the fact that would decide it |
| Five minutes left | Keep designing | Close: positions with properties, gaps with mechanisms, one question |

## Interview Angle

- The chain, narrated, is the whole technique. It produces the design in a defensible order, makes a skipped link audible before it is asked about, and its loop from Privilege Boundary back to Credential is what catches the over-broad Credential chosen three minutes earlier.
- Four sentences carry disproportionate weight and all four are cheap: name the relationship, separate AuthN from AuthZ, state the blast radius, state the failure mode. Any candidate can say all four in under a minute, and most say none of them.
- Interviewers grade recovery generously. Discovering at minute twenty-two that two more trust relationships exist, adding them in ninety seconds, and reconciling the Audit story scores higher than a first answer that was merely adequate.
- The structural failure specific to this subject is overspending on the authorization data model and never reaching revocation, blast radius, failure mode, and Audit. That is where the score is.
- Precise vocabulary is a signal in itself. Interviewers use Identity, Principal, Credential, Token, Permission, and Privilege interchangeably to see whether the candidate does too, and consistent precision reads as experience rather than pedantry.
- Holding the fail-closed position under pushback, with the degraded-input distinction rather than a concession, is one of the few places in a design interview where standing firm is the correct move.

## Key Takeaways

- Allocate roughly six minutes to scoping the relationships, fourteen to walking the chain, ten to enforcement placement, ten to the hard parts, five to closing. The common failure is overspending on the Policy data model.
- Four habits separate a senior answer on this subject: name the trust relationship before any mechanism, never present Authentication and Authorization as one step, ask what happens when a Credential leaks *before* finalizing the mechanism, and treat failure mode and Audit as requirements rather than epilogue.
- Narrate the causal chain out loud. Each link names the artifact the next needs, and the loop from Privilege Boundary back to Credential is what surfaces an over-broad Credential in time to fix it.
- Go broad across the relationships and deep on whatever the interviewer touches twice. Pre-empt depth only on the resource-level check, the revocation number, and the failure mode.
- Three wrong-answer shapes have three recoveries: add the missing relationships, split the merged step into three named checks, or name the blast-radius property that was missed along with the give-back the fix costs. All are fixed forward, out loud, without restarting.
- State security parameters as numbers, decisions with their deciding property, reversibility as a ranking, and failure detection as a query rather than as "monitoring."
- Close with positions taken, gaps named alongside the mechanism that would close them, and one question about operational reality.
- That completes the book's main argument. The reference material — the full [glossary](../../appendix/glossary.md), the [design](../../appendix/design-checklist.md), [security](../../appendix/security-checklist.md), [API](../../appendix/api-checklist.md), and [consistency](../../appendix/consistency-checklist.md) checklists, and the consolidated [decision trees](../../appendix/decision-trees.md) — lives in the appendix.
