# SSO Portal for Enterprise

> One login, forty applications, and an assertion that is a valid Credential at exactly one of them — unless the audience check was skipped, in which case it is a valid Credential at all forty.

**Depends on:** [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Session](../../part-2-domain-model/07-session/README.md), [SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md), [OAuth2/OIDC Flows Deep Dive](../../part-3-architecture/07-oauth2-oidc-flows-deep-dive/README.md), [Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md), [Failure Modes and Fallback](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md), [Adapter Pattern for External IdPs](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md)
**Used by:** [Admin RBAC Console](../05-admin-rbac-console/README.md), [Generic Authorization Engine](../12-generic-authorization-engine/README.md)
**Trust relationship:** UI-to-service, federated. A human authenticates once at an Identity Provider inside the organization's trust domain, and each Service Provider — some internally built, some external SaaS — accepts an assertion about that Authentication instead of collecting a Credential itself.

## Core Idea

Federation moves the Authentication event out of every application and into one Identity Provider, and replaces it everywhere else with **a signed statement that it happened**. That statement is a Credential in the hands of whoever holds it, which produces the two questions this chapter is about.

First: how does a Service Provider know an assertion was minted *for it*? The answer is the audience and recipient fields, and it is the single most consequential validation in the entire protocol — an SP that skips it accepts assertions minted for any other SP in the federation, which turns one compromised or careless application into a login at all of them.

Second: what happens at offboarding? A Session established from an assertion outlives the assertion, so revoking the Identity at the IdP does not revoke the Sessions at forty SPs. That is [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)'s problem with a compliance deadline attached, and it is why SCIM provisioning exists as the *other* half of federation rather than as an integration nicety.

## Concept

### The system

A 12,000-employee organization. One IdP (an enterprise IdP product, with the corporate directory behind it). Roughly 40 Service Providers in three categories, and the categories matter because the answers differ:

| Category | Count | Protocol | Deprovisioning path |
|---|---|---|---|
| Internally built applications | 14 | OIDC — the organization controls both sides | Session kill via the change bus, seconds |
| Major SaaS with full support | 9 | SAML 2.0 + SCIM 2.0 | SCIM `active: false`, minutes |
| Long-tail SaaS | 17 | SAML, no SCIM, some with no SLO | Manual or CSV, hours to weeks — the real problem |

The portal itself is a tile page listing the applications a given employee may reach. It is a convenience surface and — worth stating because it is frequently assumed otherwise — **not an Enforcement Point.** Hiding a tile does not prevent SP-initiated access to that application, and any authorization that matters lives at the SP.

### Trust is established at configuration time

[Part III, Chapter 6](../../part-3-architecture/06-sso-and-federation/README.md)'s central point: nothing about the runtime protocol establishes trust. Trust is a configuration artifact exchanged before any user logs in — the IdP's entity id and signing certificate at the SP, the SP's entity id and Assertion Consumer Service URL at the IdP.

Two consequences that get lost in implementation:

**The signing certificate is configured, not discovered from the message.** A SAML Response can embed a `<KeyInfo>` certificate, and a verifier that validates the signature against *that* certificate has validated nothing — an attacker signs their forged assertion with their own key and ships the matching certificate. Verification uses the certificate pinned at configuration time, and the embedded one is ignored entirely. This is a real, repeatedly-shipped vulnerability in SAML libraries and integrations.

**Certificate rollover needs two configured certificates.** IdP signing certificates expire, and an SP that accepts only one has an outage at rollover. Two simultaneously-trusted certificates during overlap is the same dual-key mechanism as everywhere else in this book ([Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md)).

### The validation gauntlet, and the one field that matters most

```mermaid
flowchart TD
    A["SAML Response arrives at the SP's<br/>Assertion Consumer Service<br/>🌐 via the user's browser — an untrusted channel"] --> B{"Signature present on the<br/>ASSERTION (not merely the Response)?"}
    B -->|no| D1["REJECT — a signed Response wrapping<br/>an unsigned assertion is the XSW attack"]
    B -->|yes| C{"Signature valid against the<br/>CONFIGURED IdP certificate?"}
    C -->|"validated against the cert<br/>embedded in the message"| X1["🔴 Anyone can sign anything.<br/>The check is decorative"]
    C -->|no| D2["REJECT"]
    C -->|yes| E{"Issuer equals the configured<br/>IdP entity id?"}
    E -->|no| D3["REJECT"]
    E -->|yes| F{"AudienceRestriction contains<br/>THIS SP's entity id?"}
    F -->|"not checked"| X2["🔴 An assertion minted for ANY other SP<br/>in the federation is accepted here.<br/>One careless SP compromises all of them"]
    F -->|no| D4["REJECT"]
    F -->|yes| G{"SubjectConfirmationData Recipient<br/>equals this ACS URL, and<br/>Destination matches?"}
    G -->|"not checked"| X3["🔴 An assertion captured at another SP's<br/>ACS replays here"]
    G -->|no| D5["REJECT"]
    G -->|yes| H{"NotBefore ≤ now ≤ NotOnOrAfter,<br/>with ≤60s leeway?"}
    H -->|no| D6["REJECT — stale or premature"]
    H -->|yes| I{"InResponseTo matches an<br/>AuthnRequest WE issued and<br/>have not yet consumed?"}
    I -->|no| D7["REJECT — unsolicited response"]
    I -->|yes| J{"Assertion ID unseen?<br/>(replay cache, TTL > NotOnOrAfter)"}
    J -->|"seen"| D8["REJECT — replay"]
    J -->|"unseen — reserve it"| K["✅ Authentication complete →<br/>Principal produced from (issuer, subject)"]
    K --> L["Map IdP group claims → SP Roles<br/>via the SP's OWN mapping table"]
    L --> M["Create the SP Session — identifier<br/>rotated, own idle + absolute clocks"]
    M --> N["Audit: authn.success {issuer, subject,<br/>assertion id, authn context, SP}"]
```

The three red boxes rank in this order by severity:

**Audience unchecked is the worst.** Every SP in a federation receives assertions signed by the same IdP key. An SP that verifies only the signature and the issuer will accept an assertion minted for a different SP — so any SP whose logs, error tracker, or a malicious administrator can produce a captured assertion becomes a login at the careless one. In a 40-application federation, the weakest audience check sets the security of the whole estate. This is precisely why `AudienceRestriction` exists rather than being redundant with the signature.

**Recipient/Destination unchecked** is the same class one level finer: it binds the assertion to a specific endpoint rather than to a specific service, which matters when one SP has several ACS URLs or when an assertion is captured mid-flight in a browser that visits both.

**Signature validated against an embedded certificate** is the most catastrophic but the least common today, because mature libraries do it correctly by default. Hand-rolled XML handling is where it appears.

Note that the assertion travels **through the browser**, which is an untrusted relay. Everything above exists because the transport provides no integrity guarantee whatsoever — the user can read, store, and replay the assertion they are carrying.

### SAML or OIDC, and why the organization is on both

[Part III, Chapter 6](../../part-3-architecture/06-sso-and-federation/README.md) compares them properly; the operational summary for this estate:

- **Internally built applications use OIDC.** The organization controls both ends, so it gets JSON, JWKS-based key rotation with `kid` selection, a well-defined `aud` claim, and discovery. Audience validation is a single claim comparison instead of an XPath expression.
- **SaaS uses whatever the vendor supports**, which is SAML for most enterprise products. The organization does not get a choice, which is the actual reason SAML persists.

The validation *obligations* are identical in both. `aud` in an ID Token is the same control as `AudienceRestriction` in an assertion; `nonce` is `InResponseTo`; `iss` is `Issuer`. An SP that validates an OIDC ID Token's signature and expiry but not its audience has the same defect as the SAML SP above, and it is easier to commit because a JWT looks self-evidently fine.

The adapter contract from [Part V, Chapter 7](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md) is what keeps this from producing two authorization models: each protocol handler normalizes to the same Principal shape, asserts nothing the assertion did not carry, and hands off to one Role-mapping step.

### Identity linking on `(issuer, subject)`, never on email

The account at the SP is keyed on the pair `(issuer, subject)` — the IdP's stable identifier for the human. Email is an attribute, not an identifier, and two things go wrong when it is used as the key:

- **Email changes.** A name change or a domain migration silently creates a second account, or worse, silently merges the person into someone else's.
- **Email is reusable and reassignable.** In an organization that reissues `j.smith@` to a new hire, keying on email hands the departed employee's SP-side access to the new one, along with their history.

The IdP's `sub` (or `NameID` with a persistent format) is stable, opaque, and never reassigned. This is [Part V, Chapter 7](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md)'s rule and it is the difference between an identity model that survives a corporate reorganization and one that does not.

### Group claims are input to a mapping the SP owns

The IdP asserts group memberships: `Groups: [eng-platform, finance-readonly, all-employees]`. The SP does **not** treat those as Roles. It maps them, through a table it owns, to its own Roles, deny-by-default: an unmapped group grants nothing.

Two reasons this direction of ownership is not negotiable:

1. **The IdP's group namespace is not the SP's authorization model.** A directory group exists for mailing lists, for licence assignment, and for org-chart reasons. Treating `finance-*` as a Role prefix means a directory administrator creating `finance-interns` has granted privilege in an application they have never opened.
2. **Deny-by-default keeps the mapping reviewable.** With 12,000 employees and thousands of groups, an SP that accepts any group as a Role has an authorization surface nobody can enumerate.

The Principal that results is `{ sub: (issuer, subject), roles: [mapped SP roles], amr/authn_context, session_index, tenant: n/a }` — and the SP's Authorization Decisions run against that, using the same RBAC engine as any non-federated application ([Part V, Chapter 1](../../part-5-design-patterns/01-rbac-engine-pattern/README.md)). Federation changed where Authentication happened; it changed nothing about Authorization.

### Two sessions, two clocks, and why logout is hard

After SSO there are **two** Sessions: one at the IdP and one at each SP ([Part III, Chapter 6](../../part-3-architecture/06-sso-and-federation/README.md)). They have independent lifetimes, and the consequences are the two most-reported SSO surprises:

- **Ending the IdP Session does not end the SP Sessions.** The employee is "logged out" and still has eight hours at every application they visited today.
- **Ending an SP Session does not end the IdP Session.** Clicking logout at the SP and clicking the tile again logs straight back in with no Credential prompt, which users report as a bug and which is the protocol working as designed.

Single Logout exists to address the first and is unreliable in practice: it depends on every SP implementing a logout endpoint, on the browser being able to reach all of them (front-channel iframes are blocked by third-party cookie restrictions), and on none of them being asleep. The design position that follows: **SLO is best-effort, and short SP Session lifetimes are the actual control.** A four-hour absolute SP Session bounds the worst case with no cross-application coordination.

## Architecture / Flow

### Components, two trust domains and a third-party tier

```mermaid
flowchart TB
    subgraph PUB["🌐 EMPLOYEE'S BROWSER — untrusted relay"]
        BR["Browser<br/>carries the assertion between IdP and SP.<br/>Holds: IdP session cookie +<br/>one SP session cookie per application"]
    end

    subgraph CORP["🏢 CORPORATE TRUST DOMAIN — we operate all of this"]
        IDP["Identity Provider<br/>· WebAuthn + device posture<br/>· owns the ONE Authentication event<br/>· signs assertions / ID Tokens<br/>· publishes JWKS + SAML metadata"]
        DIR[("Corporate directory<br/>employment status is the<br/>authoritative Identity lifecycle")]
        PORTAL["SSO portal (tile page)<br/>convenience only — NOT an Enforcement Point"]
        SCIM["Provisioning service<br/>SCIM 2.0 client, per-SP adapters,<br/>reconciliation loop"]
        HR["HR system<br/>termination event is the trigger"]
        subgraph OWN["internally built SPs — OIDC"]
            SP1["Expense app"]
            SP2["Wiki"]
            SP3["Admin console (case study 5)"]
        end
        BUS["Change bus<br/>IdentityDeactivated fan-out"]
        AUD[("Audit store<br/>authn events from the IdP +<br/>authz decisions from every SP")]
        BG["Break-glass accounts<br/>local, WebAuthn, sealed,<br/>alert on use"]
    end

    subgraph SAAS["🌍 EXTERNAL SaaS — third-party infrastructure"]
        S1["SaaS A — SAML + SCIM ✓"]
        S2["SaaS B — SAML + SCIM ✓"]
        S3["SaaS C — SAML, no SCIM ✗<br/>manual deprovisioning"]
    end

    HR -->|"termination event"| DIR
    DIR --> IDP
    DIR --> SCIM
    BR -->|"① login once — WebAuthn ceremony"| IDP
    BR -->|"① tile click → SP-initiated flow"| PORTAL
    PORTAL -.->|"deep link only"| SP1
    BR -->|"① AuthnRequest / authorization request"| IDP
    IDP -->|"① signed assertion, VIA the browser"| BR
    BR -->|"① POST assertion to the SP's ACS"| SP1
    BR --> S1
    BR --> S3
    IDP -.->|"metadata + signing cert,<br/>exchanged at CONFIGURATION time"| S1
    IDP -.-> S2
    IDP -.-> S3
    SCIM -->|"③ SCIM PATCH active:false"| S1
    SCIM -->|"③ SCIM PATCH active:false"| S2
    SCIM -.->|"③ no API — ticket + weekly reconciliation"| S3
    DIR --> BUS
    BUS -.->|"kill SP sessions immediately"| SP1
    BUS -.-> SP2
    BUS -.-> SP3
    IDP -.-> AUD
    SP1 -.-> AUD
    BG -.->|"used only when the IdP is unavailable"| SP3
```

Three placement decisions:

**The corporate directory is the authoritative Identity lifecycle, and HR is its trigger.** Not the IdP, not any SP. An employee's Identity exists because employment exists, and terminating employment must be the single event that starts every revocation path. Systems where the IdP is the source of truth have an offboarding step that someone has to remember.

**The provisioning service is a first-class component, not a script.** It holds a per-SP adapter, a reconciliation loop that periodically diffs the directory against each SP's user list, and an explicit registry of which SPs have no API. The 17 long-tail applications are the actual risk, and a design that does not name them has not addressed offboarding.

**Break-glass accounts exist, are local to critical SPs, and alert on use.** An IdP outage in a fully-federated organization is a total lockout, including lockout from the tools needed to fix the IdP ([Part IV, Chapter 10](../../part-4-distributed-systems/10-failure-modes-and-fallback/README.md)). The correct answer is a small number of local, WebAuthn-protected, sealed accounts whose every use generates an alert — not a password fallback on the IdP, which would reduce the whole estate's assurance to that password.

### SP-initiated SSO, boundaries drawn

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (untrusted relay)
    participant SP as Expense app (SP)
    participant IDP as Identity Provider
    participant DIR as Corporate directory
    participant PDP as SP's RBAC engine
    participant AUD as Audit store

    Note over BR,SP: ══ boundary ① ══ employee opens a deep link, no SP Session
    BR->>SP: GET /expenses/report/8841
    SP->>SP: no Session → build AuthnRequest,<br/>store request id r-77 + the deep link as RelayState
    SP-->>BR: 302 to IdP with AuthnRequest (id=r-77) + RelayState

    Note over BR,IDP: ══ boundary ① ══ same browser, different origin
    BR->>IDP: GET /sso?SAMLRequest=...&RelayState=...
    IDP->>IDP: existing IdP Session? no → challenge
    IDP-->>BR: WebAuthn ceremony (origin-bound, phishing-resistant)
    BR->>IDP: assertion over the IdP's challenge
    IDP->>DIR: employment status active? groups?
    DIR-->>IDP: active · groups [eng-platform, all-employees]
    Note over IDP: ── the ONE Authentication event in the estate ──
    IDP->>IDP: create IdP Session (absolute 10h) · SessionIndex si-31
    IDP->>AUD: authn.success {subject u-9931, amr [webauthn],<br/>device posture ok, sp: expense-app}
    IDP-->>BR: HTML form auto-POST — signed assertion<br/>{Issuer, Audience: expense-app, Recipient: acs URL,<br/>InResponseTo: r-77, NotOnOrAfter: +5m,<br/>SessionIndex: si-31, Groups: [...]}

    Note over BR,SP: ══ boundary ① ══ the assertion crosses through an UNTRUSTED relay
    BR->>SP: POST /saml/acs {SAMLResponse, RelayState}
    SP->>SP: signature on the ASSERTION, against the CONFIGURED cert ✓<br/>Issuer ✓ · Audience == expense-app ✓ · Recipient == our ACS ✓<br/>Destination ✓ · NotBefore/NotOnOrAfter ±60s ✓<br/>InResponseTo == r-77, unconsumed ✓ · assertion id unseen ✓
    Note over SP: ── Authentication accepted → Principal from (issuer, subject) ──
    SP->>SP: map groups → SP Roles via OUR table, deny-by-default:<br/>eng-platform → expense_submitter · all-employees → (nothing)
    SP->>SP: create SP Session {absolute 4h, idle 30m, session_index si-31}<br/>— identifier rotated, own clocks, independent of the IdP's
    SP->>AUD: authn.federated {issuer, subject, assertion id, sp, roles mapped}
    SP-->>BR: 302 to RelayState (/expenses/report/8841) + Set-Cookie SP session

    Note over BR,SP: ══ boundary ① ══ ordinary authorized request
    BR->>SP: GET /expenses/report/8841 (Cookie: SP session)
    SP->>PDP: decide {principal, expense:read, report 8841}
    PDP-->>SP: permit {rule: submitter_own_reports}
    SP->>AUD: authz.permit {subject u-9931, expense:read, 8841}
    SP-->>BR: 200
```

`session_index` stored on the SP Session is what makes IdP-initiated Single Logout possible later — the IdP's `LogoutRequest` names it, and the SP can find and kill the right Session. SPs that discard it can only implement "log out everyone from this IdP," which is why some vendors' SLO behaves so bluntly.

Note also that this is **SP-initiated**. IdP-initiated SSO — the tile posting an unsolicited assertion straight to the ACS — has no `InResponseTo` to validate against, which removes one replay control and makes RelayState an open-redirect surface. The position: prefer SP-initiated, accept IdP-initiated only where a vendor requires it, and where accepted, compensate with a strict assertion-id replay cache and a RelayState allow-list.

### Offboarding: revoke everywhere

```mermaid
sequenceDiagram
    autonumber
    participant HR as HR system
    participant DIR as Corporate directory
    participant IDP as Identity Provider
    participant BUS as Change bus
    participant SP1 as Internal SP (OIDC)
    participant SCIM as Provisioning service
    participant S1 as SaaS A (SCIM)
    participant S3 as SaaS C (no SCIM)
    participant AUD as Audit store

    HR->>DIR: termination effective 17:00 — the ONE trigger
    DIR->>IDP: deactivate Identity u-9931
    IDP->>IDP: delete IdP Session · revoke refresh Tokens ·<br/>disable WebAuthn credentials
    IDP->>AUD: identity.deactivated {u-9931, reason: termination}
    IDP-->>DIR: done — t+2s. But 6 SP Sessions are still alive

    par internal SPs — fast path
        DIR->>BUS: publish IdentityDeactivated {u-9931}
        BUS->>SP1: kill all Sessions for subject u-9931
        SP1-->>BUS: ack — t+4s
        Note over SP1: revocation is a delete against the SP's own<br/>Session store — the fast path from Part IV ch.9
    and SaaS with SCIM
        DIR->>SCIM: deprovision u-9931
        SCIM->>S1: PATCH /Users/xyz {active: false}
        S1-->>SCIM: 200 — t+40s
        Note over S1: vendor behaviour varies: some kill live sessions,<br/>some only block the next login. The bound is the<br/>vendor's SP session lifetime, which must be CONFIGURED down
    and SaaS without SCIM — the real gap
        DIR->>SCIM: deprovision u-9931
        SCIM->>SCIM: no API → open a ticket, notify the app owner,<br/>flag in the weekly reconciliation report
        SCIM->>S3: (nothing automated)
        Note over S3: 🔴 access persists until a human acts.<br/>Mitigations that do NOT depend on the vendor:<br/>· 4-hour max SP session (SAML-configured)<br/>· SSO-only, no local passwords<br/>· reconciliation diff every 24h
    end

    DIR->>IDP: attempt SAML Single Logout for all SessionIndexes
    IDP->>S1: LogoutRequest {SessionIndex si-31}
    S1-->>IDP: LogoutResponse ok
    IDP->>S3: LogoutRequest
    Note over IDP,S3: no response — front-channel iframe blocked by<br/>third-party cookie policy. SLO is BEST-EFFORT
    IDP->>AUD: revocation.summary {u-9931, internal: 6/6 confirmed,<br/>scim: 9/9 confirmed, manual: 17 pending,<br/>slo: 4 confirmed / 13 unknown}
```

The final Audit entry is the deliverable. "The employee was offboarded" is not a checkable statement; "6 of 6 internal Sessions killed, 9 of 9 SCIM deprovisions confirmed, 17 applications pending manual action, longest exposure bounded at 4 hours by SP session configuration" is. Producing that summary is what turns offboarding from a process into a measurable control, and it is the mechanism [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md) prescribes: acknowledgment-tracked fan-out with a named lagging-subscriber problem.

## Code

The audience check, in the form the vulnerability actually takes.

```java
// ❌ WRONG — signature and issuer verified, audience ignored. This SP now
// accepts any assertion the IdP ever minted for ANY of the other 39 SPs.
// The weakest-logging application in the federation is now a login here.
if (!signatureValidator.isValid(response, configuredIdpCert)) throw new AuthenticationFailedException("bad sig");
if (!response.issuer().equals(CONFIGURED_IDP_ENTITY_ID))      throw new AuthenticationFailedException("bad iss");
Principal p = principalFrom(response.subject());              // ← no audience, no recipient,
                                                              //   no InResponseTo, no replay cache
// ✅ RIGHT — the assertion must have been minted for THIS service provider,
// delivered to THIS endpoint, in response to a request WE made, exactly once.
Assertion a = response.assertions().stream()
        .filter(x -> signatureValidator.isValid(x, trustedCerts))   // on the ASSERTION,
        .findFirst().orElseThrow(() -> new AuthenticationFailedException("unsigned assertion"));
require(a.issuer().equals(CONFIGURED_IDP_ENTITY_ID),            "issuer");
require(a.audiences().contains(OUR_ENTITY_ID),                  "audience");   // ← the one
require(OUR_ACS_URL.equals(a.subjectConfirmation().recipient()), "recipient");
require(a.notBefore().minusSeconds(60).isBefore(now())
     && a.notOnOrAfter().plusSeconds(60).isAfter(now()),        "validity window");
require(authnRequests.consume(a.inResponseTo()),                "unsolicited");
require(assertionIds.reserveOnce(a.id(), a.notOnOrAfter()),     "replay");
Principal p = principalFrom(a).withRoles(groupMapper.map(a.groups()));  // deny-by-default
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| `AudienceRestriction` not validated | The signature "already proves it is genuine" | Assertions minted for any other SP are accepted. The whole federation is only as strong as its weakest audience check |
| `Recipient` / `Destination` not validated | It looks redundant with audience | An assertion captured at another endpoint replays here |
| Signature validated against the certificate embedded in the message | The message conveniently contains one | Any attacker signs any assertion. The check becomes decorative |
| Signature checked on the `Response` but not on the `Assertion` | One signature seems sufficient | XML signature wrapping: a signed wrapper around an unsigned, attacker-authored assertion |
| No `InResponseTo` validation | IdP-initiated flows do not have it | Unsolicited assertions are accepted, removing a replay control |
| No assertion-id replay cache | The validity window seems short enough | Within the window, an assertion is a reusable Credential — and a browser-relayed one is trivially captured |
| Only one IdP signing certificate configured | Rollover is a future problem | Estate-wide outage on the day the certificate rotates |
| Account keyed on email | Email is human-readable and present | A domain migration duplicates accounts; a reissued address hands over a departed employee's access |
| IdP group names used directly as Roles | It removes a mapping table | A directory administrator creating a group grants privilege in applications they have never used |
| Group mapping allow-by-default | Convenient during rollout | An authorization surface nobody can enumerate |
| SP Session lifetime longer than the IdP Session | Nobody set it | Offboarding revocation is bounded by the *longest* SP session, not by the IdP |
| Relying on SLO for offboarding | The protocol has a logout message | SLO is best-effort and silently blocked by browser cookie policy. Session lifetime is the real bound |
| No SCIM, no reconciliation, no register of gaps | The long tail is boring | Access persists for weeks at applications nobody remembers. This is the actual finding in most SSO audits |
| JIT provisioning with no deprovisioning counterpart | JIT solves onboarding elegantly | Accounts accumulate forever, and the offboarding path was never built |
| Password fallback on the IdP for outages | Lockout fear | The estate's assurance drops to a phishable factor. Local sealed break-glass accounts are the correct answer |
| Portal tile visibility treated as authorization | The tile list looks like an access list | Every SP is reachable by deep link. The portal is not an Enforcement Point |
| RelayState used without an allow-list | It is just a return URL | Open redirect, and in IdP-initiated flows a phishing primitive |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Protocol | SAML everywhere / OIDC everywhere / OIDC internal, SAML for SaaS | Mixed, behind one adapter contract. OIDC where the organization controls both ends, SAML because vendors require it |
| Flow initiation | SP-initiated / IdP-initiated | SP-initiated. `InResponseTo` is a real replay control and IdP-initiated discards it. Accept IdP-initiated only where a vendor forces it |
| Certificate trust | Discovered from the message / configured, two active | Configured, two active for rollover. Trust is a configuration-time artifact |
| Identity key | Email / `(issuer, subject)` | `(issuer, subject)`. Email is an attribute that changes and gets reassigned |
| Group handling | Groups as Roles / SP-owned mapping, deny-by-default | SP-owned mapping. The directory's namespace is not an authorization model |
| SP Session lifetime | Match the IdP (10h) / shorter (4h absolute) | Shorter. It is the only revocation bound that does not depend on a vendor's cooperation |
| Logout strategy | Rely on SLO / SLO best-effort + short sessions + SCIM | All three, with SLO explicitly labelled best-effort in the runbook |
| Deprovisioning | SCIM where available / SCIM + reconciliation + a named manual register | All three. The 17 applications with no API are the risk, and pretending otherwise is the finding |
| Provisioning model | JIT only / SCIM push only / JIT create + SCIM deactivate | Both. JIT makes onboarding instant, SCIM makes offboarding verifiable. JIT alone has no offboarding story |
| IdP outage | Password fallback / secondary IdP / local break-glass accounts | Break-glass: local, WebAuthn, sealed, alert on use. A fallback factor sets the ceiling for the entire estate |
| MFA placement | Per SP / once at the IdP | Once at the IdP, with the authentication context asserted so an SP can require a stronger one for sensitive actions ([case study 10](../10-bank-grade-mfa-and-step-up-auth/README.md)) |
| Portal role | Access control surface / convenience index | Convenience. Enforcement is at each SP, always |
| Audit aggregation | Per-SP logs / IdP authn + SP authz centralized | Centralized, correlated by subject and assertion id. "Which applications did this person reach today" must be one query |

## Interview Angle

- "What does an SP validate on a SAML assertion?" is a checklist question with a ranked answer. Signature *on the assertion* against a *configured* certificate, issuer, **audience**, recipient/destination, validity window, `InResponseTo`, and a replay cache. Candidates who stop at "verify the signature" have described the vulnerable implementation.
- The audience question is the discriminator: "why isn't the signature enough?" Because every SP in the federation trusts the same signing key, so a signature proves the IdP minted it — not that it was minted for you.
- Expect "an employee is terminated at 17:00. What happens?" The strong answer separates the IdP Session, the internal SP Sessions, the SCIM-capable SaaS, and the long tail with no API — and gives the bound for each, naming SP session lifetime as the control that does not depend on vendors.
- "Why not key accounts on email?" It changes and it gets reassigned. Volunteering the reissued-address scenario shows operational experience.
- "Single Logout — does it work?" No, reliably. Front-channel logout depends on third-party cookies and every SP being reachable. Saying so, and naming short session lifetimes as the real mechanism, is more valuable than reciting the message flow.
- "What happens when the IdP is down?" Total lockout, including from the tools needed to fix it. Local sealed break-glass accounts with alerting, never a password fallback.

## Key Takeaways

- Federation replaces the Authentication event at every application with a signed assertion that it happened. That assertion is a Credential in the browser's hands, and the browser is an untrusted relay.
- Audience validation is the load-bearing check. Every SP trusts the same IdP key, so a valid signature proves the IdP minted the assertion, not that it was minted for this SP. An SP that skips it accepts assertions intended for all the others.
- The signing certificate is configured, never taken from the message, and two are trusted during rollover. The signature must be on the assertion, not merely on the wrapping response.
- `InResponseTo` plus an assertion-id replay cache are what make the short validity window meaningful. Preferring SP-initiated flows keeps the first of those available.
- Accounts are keyed on `(issuer, subject)`. Email changes, and reissued addresses hand over a departed employee's access.
- IdP group claims are input to a mapping the SP owns, deny-by-default. The directory's group namespace is not an authorization model, and directory administrators are not application administrators.
- There are two Sessions with two clocks. Ending the IdP Session does not end SP Sessions, SLO is best-effort, and short SP session lifetimes are the only revocation bound that does not depend on a vendor.
- Offboarding is a fan-out with acknowledgment tracking: the directory is the trigger, internal Sessions die in seconds, SCIM confirms in minutes, and the applications with no API are a named register with a reconciliation loop — not an assumption.
- A fully federated organization is one IdP outage away from total lockout. Local, sealed, WebAuthn break-glass accounts with alerting are the answer; a password fallback lowers the ceiling for the whole estate.
- Next: [Public API Platform with API Keys](../09-public-api-platform-with-api-keys/README.md) — external parties calling in, where the organization is the provider rather than the consumer.
