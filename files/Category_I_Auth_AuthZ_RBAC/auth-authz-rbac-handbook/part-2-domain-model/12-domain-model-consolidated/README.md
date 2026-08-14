# Domain Model Consolidated

> Part II in one diagram and one request. This is the reference the rest of the book links back to: every entity, every relationship, and one refund traced through all of them.

**Depends on:** all of Part II — [1](../01-entities-aggregates-relationships/README.md), [2](../02-principal/README.md), [3](../03-credential/README.md), [4](../04-role/README.md), [5](../05-permission/README.md), [6](../06-policy/README.md), [7](../07-session/README.md), [8](../08-token/README.md), [9](../09-scope-and-claim/README.md), [10](../10-grant-and-delegation/README.md), [11](../11-audit-log/README.md)
**Used by:** [Part III — Layered AuthN/AuthZ Architecture](../../part-3-architecture/01-layered-authn-authz-architecture/README.md), every Part V pattern, all twelve [Part VI case studies](../../part-6-case-studies/01-web-app-login-and-session/README.md), [Part VII — Decision Tree](../../part-7-interview-guide/01-decision-tree/README.md)
**Trust relationship:** all three — the walkthrough below crosses every one of them in a single request, which is the point of choosing it

## Core Idea

Part II turned Part I's vocabulary into eleven entities. Read separately they are a glossary; read together they are one mechanism, and the mechanism is easier to hold in mind as a single traced request than as eleven definitions.

This chapter does two things and nothing else. It presents the consolidated entity graph annotated with ownership, lifetime, and revocation lever — the reference diagram Parts III through VI point at. And it walks one concrete action, a support agent refunding an invoice, through every entity in order, so that each abstraction has one canonical instance attached to it.

## Concept

### The consolidated model

```mermaid
flowchart TB
    subgraph EXT["EXTERNAL REGISTRY — owned elsewhere (HR, customer DB, workload registry)"]
        ID["Identity<br/>ref: u_5512 · type: human · status: active<br/>lifetime: employment · revoke: deprovision"]
    end

    subgraph CATALOG["CATALOG — authored by engineers and admins · changes weekly · heavily cached"]
        PERM["Permission<br/>invoice:refund<br/>atomic capability · published vocabulary<br/>revoke: deprecate, never delete"]
        ROLE["Role<br/>refund_approver<br/>bundle of Permissions · optional bounded hierarchy<br/>revoke: deprecate"]
        POL["Policy<br/>target · condition · effect · reason<br/>versioned bundle · atomic activation<br/>revoke: activate a prior version"]
        SCOPEDEF["Scope vocabulary<br/>reports:read · offline_access<br/>coarse, human-readable consent strings"]
        ROLE -->|"N:M composition"| PERM
        POL -->|"references by name"| PERM
        POL -->|"references by name"| ROLE
        SCOPEDEF -.->|"maps to a Permission set<br/>that it may unlock"| PERM
    end

    subgraph INSTANCE["INSTANCE — authoritative, revocable, auditable · changes hourly"]
        CRED["Credential<br/>1:N per Identity · typed · rotatable with overlap<br/>verifier stores: digest | public key | KMS ref<br/>revoke: retire or mark compromised + cascade"]
        GRANT["Grant<br/>subject · object · scope · expires_at ·<br/>granted_by · approved_by · reason · provenance<br/>revoke: set revoked_at (soft, never delete)"]
    end

    subgraph CARRIER["CARRIER — output of Authentication"]
        SESS["Session<br/>server-owned aggregate · two expiry clocks ·<br/>sid rotated on every privilege change<br/>revoke: one write → effective next request"]
        TOK["Token<br/>immutable, in no aggregate · claims frozen ·<br/>aud re-minted per hop · exp per verifier clock<br/>revoke: NOT NATIVELY — pv, denylist, or lifetime"]
    end

    subgraph RUNTIME["RUNTIME — materialized per request, never persisted"]
        PRIN["Principal<br/>sub · type · tenant · roles · scopes ·<br/>amr · auth_time · carrier ref · delegation chain<br/>lifetime: one request"]
        CLAIM["Claim<br/>an issuer's assertion — identity, authorization,<br/>context, or delegation. Trusted only after iss check"]
        SCOPE["Scope (on this carrier)<br/>SUBTRACTIVE: caps what the bearer may exercise.<br/>Never grants."]
        DEC["Authorization Decision<br/>Permit | Deny | NotApplicable | Indeterminate<br/>+ reason + deciding rule"]
    end

    subgraph RECORD["RECORD — append-only, separate write authority, years of retention"]
        AUD["Audit Log<br/>who · what · under what authority · when<br/>roles_at_time and reason_code denormalized on purpose"]
    end

    ID -->|"1:N holds"| CRED
    ID -->|"1:N is subject of"| GRANT
    GRANT -->|"N:1 confers"| ROLE
    GRANT -.->|"or directly"| PERM
    GRANT -.->|"or a consent Scope set"| SCOPEDEF
    CRED ==>|"verified once → AUTHENTICATION"| SESS
    CRED ==>|"verified once → AUTHENTICATION"| TOK
    SESS -->|"exchanged at the boundary for<br/>one Token per callee audience"| TOK
    SESS ==>|"materializes from CURRENT state"| PRIN
    TOK ==>|"materializes from FROZEN claims"| PRIN
    GRANT ==>|"resolved into roles/scopes on"| PRIN
    TOK -->|carries| CLAIM
    TOK -->|carries| SCOPE
    SESS -->|carries| CLAIM
    PRIN ==>|"evaluated against"| POL
    SCOPE -->|"∩ caps the result"| DEC
    POL ==>|produces| DEC
    DEC ==>|"recorded with reason, deciding rule,<br/>policy version, and justifying Grant"| AUD
    GRANT -.->|"every change, transactionally"| AUD
    CRED -.->|"every verification outcome"| AUD
    SESS -.->|"creation and termination with reason"| AUD
```

Reading the heavy arrows top to bottom gives the causal chain from [ARCHITECTURE.md](../../ARCHITECTURE.md) with entities substituted for concepts, which is the whole of Part II in one sentence: *an Identity holds Credentials; verifying one authenticates and produces a Session or Token; the Grants held by that Identity are resolved into the Roles and Scopes carried on a Principal; a Policy is evaluated against that Principal to produce a Decision, capped by the carrier's Scope; and the Decision, with its reason and the Grant that justified it, is recorded.*

### Reference table

| Entity | Group | Persisted | Lifetime | Revocation lever | Chapter |
|---|---|---|---|---|---|
| Identity | External | Elsewhere | Employment / account life | Deprovision in the owning registry, cascading to Grants | — |
| Credential | Instance | Yes (metadata + verifier artifact) | Until retired, rotated, or compromised | Retire, or mark compromised and cascade to Sessions, Tokens, and Grants created under it | [3](../03-credential/README.md) |
| Grant | Instance | Yes | Until `expires_at` — expiry is the default | `revoked_at`, soft, never a delete | [10](../10-grant-and-delegation/README.md) |
| Role | Catalog | Yes | Years | Deprecate; existing Grants keep working, new ones refused | [4](../04-role/README.md) |
| Permission | Catalog | Yes | Indefinite — a published vocabulary | Deprecate with an alias; a rename is a breaking change | [5](../05-permission/README.md) |
| Policy | Catalog | Yes, versioned | Per bundle version | Activate a previous version atomically | [6](../06-policy/README.md) |
| Session | Carrier | Yes | Idle timeout ∧ absolute expiry | One write; effective on the next request | [7](../07-session/README.md) |
| Token | Carrier | Metadata only, never the artifact | `exp`, per verifier clock | Not natively: privilege version, `jti` denylist, short lifetime, or key rotation | [8](../08-token/README.md) |
| Principal | Runtime | **Never** | One request | Nothing to revoke; it is recomputed | [2](../02-principal/README.md) |
| Scope / Claim | Runtime | Vocabulary and consent Grant only | Carrier lifetime | Revoke the consent Grant | [9](../09-scope-and-claim/README.md) |
| Audit event | Record | Yes, append-only | Years | **Never** — append-only is the design goal | [11](../11-audit-log/README.md) |

The two rows that carry the most weight are Principal (never persisted, which is why one Identity yields many) and Token (no revocation lever of its own, which is the tradeoff the entire Carrier layer is organized around).

### The invariants

Twelve rules the model must satisfy. Parts III through VII assume all of them, and the [interview checklist](../../part-7-interview-guide/05-interview-checklist/README.md) is largely a compressed form of this list.

1. **Authentication produces a Principal; Authorization consumes one.** No decision is evaluated before a Principal exists, and a valid Credential or signature authorizes nothing on its own.
2. **The Principal is never persisted, and it is immutable within a request.** No `principals` table; no middleware adding roles mid-request.
3. **Tenant is singular on a Principal.** A set converts every tenancy check into one that passes.
4. **A Role is a definition; a Grant is why someone holds it.** Expiry, reason, granter, approver, scope of applicability, and provenance live on the Grant.
5. **Grants expire by default.** Renewal is an explicit act; permanence requires justification.
6. **Scope intersects, never grants.** Effective capability is `Principal privilege ∩ carrier Scope`, and a Scope naming an unheld capability changes nothing.
7. **Deny by default; explicit deny overrides any number of permits.** Four decision outcomes, and Indeterminate fails closed *and* alerts.
8. **Every decision returns a reason and the deciding rule**, and both reach [Audit](../11-audit-log/README.md).
9. **Authorization happens at least twice per request** — once for the capability, once after the resource is loaded for tenancy and ownership. The second cannot move to the edge.
10. **A claim crossing a trust boundary must be independently verifiable by its receiver.** A signed, audience-scoped Token qualifies; an `X-User-Id` header never does.
11. **A Token is re-minted per audience at each hop**, never forwarded unchanged.
12. **Privilege changes are recorded transactionally with the change.** Decisions may be buffered; privilege changes may not be lost.

Every one of these is violated by some real production system, and each violation has a name from [Threat Model](../../part-1-foundations/08-threat-model-for-authn-and-authz/README.md): breaking (1) is the missing-permission-check bypass, (3) and (9) are cross-tenant IDOR, (6) is the delegated Token that outlives its subject's Roles, (10) is the forged identity header, (11) is the omni-audience internal Token, and (12) is the self-granted Role nobody can find afterward.

## Architecture / Flow

### One request, every entity

**The scenario.** Priya (Identity `u_5512`), a senior support agent at tenant `acme`, refunds invoice `9f2` for ₹42,000 after a duplicate-charge complaint. She holds `support_agent` permanently and `refund_approver` only through a 30-minute elevation she requested twenty minutes ago. The refund reaches the payment processor. Every entity in Part II participates.

```mermaid
sequenceDiagram
    autonumber
    participant BR as Browser (untrusted)
    participant GW as Edge gateway
    participant AS as Auth service
    participant SS as Session store
    participant GS as Grant store
    participant CAT as Role/Permission catalog (cached)
    participant OS as Order service
    participant PS as Payment service
    participant PDP as Policy evaluator
    participant DB as Invoice store
    participant SM as Secret manager
    participant PP as Payment processor
    participant AUD as Audit store

    Note over BR,GW: ══ PUBLIC INTERNET — UI-to-service boundary ══
    BR->>GW: POST /invoices/9f2/refund<br/>Cookie: sid=8f3a (HttpOnly, Secure, SameSite) + CSRF token
    GW->>GW: strip every inbound X-* identity header
    GW->>AS: resolve sid
    AS->>SS: read Session 8f3a
    SS-->>AS: Session { identity u_5512, tenant acme, credential_id c_pk1,<br/>amr [pwd, webauthn], last_active 14:06, absolute_expiry 21:00,<br/>elevation_grant_id g_9f2, revoked_at null }
    Note over AS: Guards pass: not revoked, within idle window,<br/>within absolute expiry → Session is Active/Elevated
    AS->>GS: active Grants for u_5512, tenant acme
    GS-->>AS: g_1104 support_agent (permanent, HR_SYNC),<br/>g_9f2 refund_approver (expires 14:37, approved_by u_2201,<br/>reason "ticket 4412")
    AS-->>GW: Principal { sub u_5512, type HUMAN, tenant acme,<br/>roles [support_agent, refund_approver], scopes [],<br/>amr [pwd, webauthn], auth_time 14:02, carrier sid=8f3a, actingAs none }
    AS->>AUD: session resolved · elevation g_9f2 in force

    Note over GW,OS: ══ INTERNAL NETWORK — service-to-service boundary ══
    GW->>AS: mint internal Token, aud=orders-api, exp 60s
    AS-->>GW: JWT { iss, sub u_5512, aud orders-api, exp, jti, pv 7,<br/>ns/roles, ns/tenant, ns/amr, ns/sid }
    GW->>OS: mTLS (gateway workload cert) +<br/>Authorization: Bearer <jwt aud=orders-api>
    Note over OS: verify peer cert against mesh CA,<br/>verify JWT: pinned alg + kid from cached JWKS,<br/>iss, aud=orders-api, nbf/exp on local clock, pv==7<br/>→ identical Principal reconstructed
    OS->>AS: re-mint for aud=payments-api (NOT forwarded)
    AS-->>OS: JWT { aud payments-api, exp 60s, same sub }
    OS->>PS: mTLS (order-svc cert) + Bearer <jwt aud=payments-api>

    Note over PS,PDP: ── decision one: does the capability exist at all? ──
    PS->>PDP: decide(principal, invoice:refund, resource=none)
    PDP->>CAT: expand roles → permissions, scope-aware
    CAT-->>PDP: support_agent → {ticket:read, invoice:read, …},<br/>refund_approver → {invoice:refund, refund:read}
    PDP-->>PS: Permit (reason role_refund_approver, rule A)
    Note over PS: capability exists. Ownership and tenancy are still unknown —<br/>the resource has not been loaded.

    PS->>DB: load invoice 9f2
    DB-->>PS: { tenant acme, amount 42000, state SETTLED, created_by u_7781 }

    Note over PS,PDP: ── decision two: for THIS resource, by THIS Principal ──
    PS->>PDP: decide(principal, invoice:refund, resource=9f2,<br/>attributes { refund_limit 50000 })
    Note over PDP: rules matched:<br/>A permit role · D permit amount≤limit ∧ state=SETTLED<br/>∧ tenant match ∧ created_by ≠ sub<br/>C deny contractor money movement → NOT applicable<br/>combine deny-overrides → PERMIT
    PDP-->>PS: Permit (reason within_limit_settled_not_creator,<br/>rules A+D, policy bundle v41)
    PS->>AUD: AUTHZ_PERMIT { sub u_5512, action invoice:refund,<br/>resource invoice/9f2, tenant acme, reason, rules A+D,<br/>policy_version 41, grant_id g_9f2, roles_at_time, amr,<br/>sid, jti, request_id }

    Note over PS,PP: ══ THIRD-PARTY INFRASTRUCTURE — service-to-external-service ══
    PS->>SM: fetch processor credential (workload-identity authenticated)
    SM-->>PS: client-credentials access Token (org-level, scope: charges refunds)
    PS->>PP: POST /v1/refunds + Authorization: Bearer <processor token><br/>+ Idempotency-Key: <request_id>
    Note over PS,PP: nothing from the inner boundaries crosses:<br/>no cookie, no internal JWT, no mesh cert, no Priya
    PP-->>PS: 201 { refund_id: re_5521 }
    PS->>AUD: EXTERNAL_CALL { provider processor, refund_id re_5521,<br/>originating subject u_5512, grant_id g_9f2, request_id }
    PS-->>OS: 200
    OS-->>GW: 200
    GW-->>BR: 200

    Note over GS: at 14:37 the elevation Grant expires with no human action.<br/>The next Principal materialization omits refund_approver.
```

### Step-by-step, mapped to entities

| Step | What happens | Entities touched | Chapter |
|---|---|---|---|
| 1 | Browser presents an opaque Session reference plus a CSRF token. Nothing else is trusted | Session | [7](../07-session/README.md) |
| 2 | Gateway strips inbound `X-*` identity headers before anything else | — (Trust Boundary rule) | [Part I, 7](../../part-1-foundations/07-trust-boundaries/README.md) |
| 3–4 | Session resolved; Guards checked — not revoked, inside both clocks | Session | [7](../07-session/README.md) |
| 5 | Active Grants resolved for this Identity *and this tenant*, filtered by expiry and revocation | Grant, Identity | [10](../10-grant-and-delegation/README.md) |
| 6 | Principal materialized from current state: roles, `amr`, `auth_time`, carrier reference | Principal, Claim | [2](../02-principal/README.md), [9](../09-scope-and-claim/README.md) |
| 7 | Session resolution and the in-force elevation recorded | Audit Log | [11](../11-audit-log/README.md) |
| 8–9 | Internal Token minted with `aud: orders-api`, 60-second lifetime, `pv` claim; the Session reference does **not** cross inward | Token | [8](../08-token/README.md) |
| 10 | Callee verifies both layers: workload identity via mTLS, subject via signed Token | Credential (workload cert), Token | [3](../03-credential/README.md), [8](../08-token/README.md) |
| 11–12 | Token **re-minted** for `payments-api` rather than forwarded | Token | [8](../08-token/README.md) |
| 13–15 | Decision one: does this Principal hold the capability? Roles expanded against the cached catalog | Policy, Role, Permission | [6](../06-policy/README.md), [4](../04-role/README.md), [5](../05-permission/README.md) |
| 16–17 | Resource loaded — the tenancy and ownership facts become available only now | — | — |
| 18–19 | Decision two: attribute conditions, tenancy, not-the-creator, deny-overrides combining | Policy | [6](../06-policy/README.md) |
| 20 | Decision recorded with reason, deciding rules, Policy version, justifying Grant, and denormalized `roles_at_time` | Audit Log, Grant | [11](../11-audit-log/README.md) |
| 21–22 | Organization-level Credential fetched at runtime, scoped to charges and refunds | Credential, Scope | [3](../03-credential/README.md), [9](../09-scope-and-claim/README.md) |
| 23–24 | Outbound call carries only the organization's Credential and an idempotency key | Credential | [3](../03-credential/README.md) |
| 25 | External call recorded and attributed to the originating human, not to `payment-service` | Audit Log | [11](../11-audit-log/README.md) |
| 26 | Elevation Grant expires with no cleanup job | Grant | [10](../10-grant-and-delegation/README.md) |

### What would have gone wrong

The same request against the same code, with one entity modelled badly. This is the fastest way to see why each decision in Part II was taken.

| If this were different | The refund would… |
|---|---|
| Roles stored as an array on the user record | …still succeed at 14:50, because there was no `expires_at` to end the elevation. Standing privilege by default |
| Principal carrying a *set* of tenants | …succeed against a `globex` invoice, because the tenancy check passes on set membership |
| Only decision one performed (edge-only enforcement) | …succeed on any invoice in any tenant. Horizontal escalation, no exploit required |
| Session reference forwarded inward instead of exchanged for a Token | …work, and every internal hop would hold a Credential able to act as Priya across the whole application |
| One omni-audience internal Token | …work, and a compromise of `orders` would grant the ability to call every service as Priya |
| Scope authorized without intersecting current privilege | …succeed after `refund_approver` was revoked, because the carrier still says so |
| Decision returning a bare boolean | …be unexplainable afterward: no reason, no deciding rule, no Grant id in the record |
| Audit write fire-and-forget for the elevation Grant | …be indistinguishable from a self-granted elevation, since no record of the approval survives |
| `amr` absent from the Principal | …not be gateable on a phishing-resistant factor at all, because the Policy cannot see how login happened |
| No `credential_id` on the Session | …require terminating every one of Priya's sessions if her password later leaked, rather than only the ones it established |

## Tradeoffs

Every position Part II takes, in one table. Each is argued in its own chapter; this is the lookup.

| Decision | Position | Chapter |
|---|---|---|
| Role assignment storage | A `grants` row, never an array on the user record | [10](../10-grant-and-delegation/README.md) |
| Grant lifetime | Expiring by default; renewal is an explicit act | [10](../10-grant-and-delegation/README.md) |
| Effective Privilege | Computed per decision; any materialization is a labelled cache | [1](../01-entities-aggregates-relationships/README.md) |
| Principal persistence | Never persisted; immutable per request; one tenant | [2](../02-principal/README.md) |
| Principal contents | Role *names*, not expanded Permissions; `amr` and `auth_time` present; delegation chain present | [2](../02-principal/README.md) |
| Credential modelling | A typed entity, `1:N` per Identity, with rotation overlap and a compromise cascade | [3](../03-credential/README.md) |
| Symmetric secrets | Never distributed to multiple verifiers — verifier set equals forger set | [3](../03-credential/README.md) |
| Role hierarchy | Allowed, depth-bounded, cycle-free, always displayed as effective Permissions | [4](../04-role/README.md) |
| Scope of applicability | On the Grant, never in the Role name | [4](../04-role/README.md) |
| Multi-tenant Roles | Vendor templates referenced (not copied) plus custom Roles limited to the published vocabulary | [4](../04-role/README.md) |
| Permission granularity | Per capability, not per endpoint; `read` and `list` split; no `manage` verb | [5](../05-permission/README.md) |
| Wildcards | Within a resource only, never in the definition, segment-boundary matching | [5](../05-permission/README.md) |
| UI capabilities | Server-evaluated by the same PDP that enforces; the endpoint is the Enforcement Point | [5](../05-permission/README.md) |
| Combining algorithm | Deny by default; explicit deny overrides | [6](../06-policy/README.md) |
| Decision outcomes | Four, with reasons; Indeterminate fails closed and alerts | [6](../06-policy/README.md) |
| Policy changes | Versioned bundles, atomic activation, shadow evaluation before activation | [6](../06-policy/README.md) |
| Session expiry | Two clocks — sliding and absolute — with conditional `last_active_at` writes | [7](../07-session/README.md) |
| Session identifier | Opaque, high-entropy, rotated atomically on every privilege change | [7](../07-session/README.md) |
| Device/IP | Anomaly signals, not bindings | [7](../07-session/README.md) |
| Token signing | Asymmetric, algorithm pinned at the verifier, key in a KMS | [8](../08-token/README.md) |
| Token lifetime | Seconds internally, minutes externally; lifetime *is* revocation latency | [8](../08-token/README.md) |
| Token revocation | Short lifetime as the floor, privilege version for privileged Principals, denylist for targeted response | [8](../08-token/README.md) |
| Token audience | Re-minted per hop, never forwarded | [8](../08-token/README.md) |
| Scope semantics | Subtractive; intersect with live privilege at enforcement; coarse vocabulary | [9](../09-scope-and-claim/README.md) |
| Consent | A Grant row, not a separate table | [9](../09-scope-and-claim/README.md) |
| Impersonation | Never silent, read-only by default, minutes long, `may_act` scoped, both parties audited | [10](../10-grant-and-delegation/README.md) |
| Delegation | Intersects, never amplifies; depth-bounded; shortest expiry wins | [10](../10-grant-and-delegation/README.md) |
| Audit write coupling | Privilege changes transactional; decisions buffered durably, never sampled | [11](../11-audit-log/README.md) |
| Audit tamper-evidence | Separate write authority first, then hash chaining | [11](../11-audit-log/README.md) |

## Interview Angle

- This chapter is the answer to "walk me through what happens when a user makes an authorized request." The traced sequence — Session lookup, Grant resolution, Principal materialization, Token minting per audience, two decisions with the second after the resource loads, external call with an organization Credential, Audit write with reason and Grant id — is a complete senior answer delivered in about ninety seconds.
- The single highest-value habit it installs is naming the *second* authorization call. Most candidates describe one check. Saying "the capability check can happen at the edge; the tenancy and ownership check cannot, because the resource is not loaded yet" pre-empts the IDOR follow-up entirely.
- Volunteering the "what would have gone wrong" table's entries as design justifications — rather than as best practices — is what makes the model sound reasoned. Each entry ties one field to one named failure.
- The twelve invariants are a usable checklist under time pressure. Walking two or three of them out loud when stuck produces structure, which is what the exercise measures.
- Expect the switch: "same system, but the caller is an internal batch job." The model reconfigures rather than breaks — no Session, no `amr`, no step-up, a workload Credential instead of a passkey, a service-account Grant instead of an elevation, and the same two decisions plus the same Audit record. Being able to reconfigure without redesigning is the signal.
- The precision pairs remain the fastest discriminators, and they are all in the reference table: Identity ≠ Principal, Credential ≠ Token, Role ≠ Grant, Permission ≠ Scope, Permission ≠ Privilege, Audit ≠ application log.

## Key Takeaways

- Eleven entities in five groups: Catalog (Permission, Role, Policy, Scope vocabulary) is authored and cached; Instance (Credential, Grant) is authoritative and revocable; Carrier (Session, Token) is Authentication's output; Runtime (Principal, Claim, Scope, Decision) is materialized per request; Record (Audit) is append-only. Identity sits outside, owned elsewhere.
- The heavy path through the graph *is* the causal chain: Credential verified → Session or Token issued → Grants resolved → Principal materialized → Policy evaluated → Decision capped by Scope → Audit written.
- Twelve invariants define the model, and each violation has a name from the threat model: skipping the Principal is the authorization bypass, a tenant set is cross-tenant IDOR, a forwarded omni-audience Token is universal internal access, a Scope not intersected is a delegation that outlives its subject.
- Authorization happens at least twice per request. The capability check may live at the edge; the tenancy and ownership check cannot, because the resource is unknown until it is loaded.
- Session and Token differ in exactly one structural way — the Session is inside an aggregate the server owns and the Token is not — and every other difference between them, including the absence of a revocation transition, follows from it.
- Grant is where governance lives: expiry by default, a reason, a granter distinct from an approver, a scope of applicability, and the provenance of the Credential used to create it.
- Audit is only able to answer "who did what under what authority" if the Principal survived every hop and the decision recorded its reason, deciding rule, Policy version, and justifying Grant — all of which exist only at the moment of the action.
- Part II is complete. [Part III](../../part-3-architecture/01-layered-authn-authz-architecture/README.md) takes these entities and asks where each one physically lives, across all three trust relationships.
