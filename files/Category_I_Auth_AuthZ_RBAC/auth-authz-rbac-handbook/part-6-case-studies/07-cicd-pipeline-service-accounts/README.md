# CI/CD Pipeline Service Accounts

> A deploy pipeline with no cloud credential stored anywhere — and why the industry's default alternative, a static access key in a CI secret, is the single most commonly breached Credential in modern infrastructure.

**Depends on:** [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md), [Trust Boundaries](../../part-1-foundations/07-trust-boundaries/README.md), [Credential](../../part-2-domain-model/03-credential/README.md), [Service-to-External-Service Auth Architecture](../../part-3-architecture/04-service-to-external-service-auth-architecture/README.md), [SSO and Federation](../../part-3-architecture/06-sso-and-federation/README.md), [Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md), [Adapter Pattern for External IdPs](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md)
**Used by:** [IoT Device Identity and Provisioning](../11-iot-device-identity-and-provisioning/README.md)
**Trust relationship:** service-to-service **and** service-to-external-service. The CI runner is a workload calling the organization's cloud control plane and its secret manager — but the runner belongs to a platform the organization does not operate, so the CI provider is an *external OIDC issuer* and the first crossing is an inbound federation, not an internal call.

## Core Idea

A deploy pipeline needs privilege that is, in aggregate, close to production administrator: push an image, update a task definition, run a migration, invalidate a CDN cache, read a database password. The naive way to give it that is a long-lived cloud access key pasted into a CI secret, and it is the industry default. It is also a Credential that never expires, works from any IP on earth, is readable by anyone who can influence a workflow file, and is unattributable to a specific run.

OIDC federation removes the Credential entirely. The CI provider signs a short-lived, claim-rich JWT describing *which repository, which branch, which workflow, which environment, and which actor* is running, the cloud provider verifies it against the provider's published keys, and issues a 15-minute credential scoped to one Role. Nothing durable is stored on either side. The trust is configured once, at configuration time, exactly as [Part III, Chapter 6](../../part-3-architecture/06-sso-and-federation/README.md) describes for any federation — and the CI provider is just another external IdP behind the adapter contract of [Part V, Chapter 7](../../part-5-design-patterns/07-adapter-pattern-for-external-idps/README.md).

The interesting content is not that this is better. It is that the federation's security collapses to a *single field* — the subject-matching condition in the trust policy — and that field is misconfigured constantly, in a way that is silent and grants a very large amount of access to strangers.

## Concept

### The system

A monorepo deploying three services to AWS across `staging` and `production`, plus one GCP dependency for analytics, running on GitHub Actions. What a production deploy needs:

| Step | Privilege required | Where it lives |
|---|---|---|
| Build and push image | `ecr:PutImage` on one repository | Cloud IAM Role `ci-build` |
| Read the DB migration password | `secret:read` on one secret path | Vault Role `ci-migrate` |
| Run migrations | Network reach plus that password | — |
| Update the service | `ecs:UpdateService` on three named services | Cloud IAM Role `ci-deploy-prod` |
| Invalidate CDN | `cloudfront:CreateInvalidation` on one distribution | Same Role |
| Publish analytics schema | GCP `bigquery.tables.update` on one dataset | GCP service account via Workload Identity Federation |

Six capabilities, three trust domains, and — in the anti-pattern — one static key with the union of all of them plus whatever else was easier to attach.

### The anti-pattern, priced

Not a straw man. This is what most pipelines do, and the blast radius is worth enumerating because the enumeration is what makes the alternative worth the migration effort ([Part I, Chapter 5](../../part-1-foundations/05-privilege-and-least-privilege/README.md)).

| Property of a static CI access key | Consequence |
|---|---|
| Never expires | Compromise is permanent until someone notices and rotates. Mean time to detection for a leaked cloud key is measured in weeks |
| Usable from anywhere | An attacker uses it from their own machine. Nothing about the credential is bound to the CI platform, the repository, or the pipeline |
| Readable by anyone who can influence a workflow | A workflow file change, a compromised third-party action, a `pull_request_target` misuse, or a malicious dependency in the build can print it or exfiltrate it. Secret masking is a log filter, not a boundary |
| Frequently over-scoped | It accumulates capability across all environments because narrowing it means breaking a pipeline someone is waiting on |
| Unattributable | CloudTrail shows the access key's identity. It cannot say which run, which commit, which branch, or which human triggered it |
| Rotation is a coordinated outage | So it does not happen. Keys five years old are ordinary |
| Copied to laptops for debugging | "Just to reproduce the build locally." Now it is in a shell history and a `.env` file |

Every one of those properties is a property of *long-lived shared secrets*, which is exactly the Credential class [Part II, Chapter 3](../../part-2-domain-model/03-credential/README.md) identifies as the weakest available. The presence of a secret manager does not fix it — a static key in Vault, fetched by CI using a static Vault token stored in a CI secret, has moved the problem one hop and kept every property in the table.

### The federation, and what the claims actually say

The CI provider mints a JWT per job, on request, with claims that describe the execution context precisely:

```
{
  "iss": "https://token.actions.githubusercontent.com",
  "aud": "sts.amazonaws.com",                        // set by us, per exchange
  "sub": "repo:acme/platform:environment:production",
  "repository": "acme/platform",
  "repository_owner": "acme",
  "ref": "refs/heads/main",
  "sha": "9f2c81...",
  "workflow": "deploy",
  "job_workflow_ref": "acme/platform/.github/workflows/deploy.yml@refs/heads/main",
  "runner_environment": "github-hosted",
  "actor": "priya",                                  // who triggered it
  "exp": <now + 5 min>
}
```

This is a Principal for a workload, and it carries far more than a static key ever could: the repository, the branch, the environment, the workflow file, and the human who pressed the button. Everything downstream — authorization and Audit alike — becomes richer as a direct consequence.

The cloud provider's trust policy is the Policy that consumes those claims. It must pin four things, and the number of things it *must* pin is the entire subject of the next section:

1. **The issuer** — a specific OIDC provider registered with its thumbprint or via its discovery document.
2. **The audience** — `aud` must equal a value the organization set. The provider's default audience is shared by every customer of that CI platform.
3. **The subject pattern** — repository *and* ref or environment, with no wildcard that widens beyond intent.
4. **The Role's own permissions** — narrow, per environment, per capability.

### The one field that collapses the whole design

```mermaid
flowchart TD
    A["OIDC JWT arrives at the cloud STS<br/>🌍 from the CI provider's infrastructure"] --> B{"Signature valid<br/>against the issuer's JWKS<br/>(kid lookup)?"}
    B -->|no| D1["DENY"]
    B -->|yes| C{"iss exactly equals the<br/>registered provider?"}
    C -->|no| D2["DENY"]
    C -->|yes| E{"aud equals the value<br/>the trust policy pins?"}
    E -->|"not checked"| X1["🔴 ANY workload on that CI platform<br/>— including a stranger's repository —<br/>can assume this Role"]
    E -->|no| D3["DENY"]
    E -->|yes| F{"sub matches the<br/>trust policy condition?"}
    F -->|"condition is repo:acme/*"| X2["🔴 ANY repository in the org,<br/>including a public one a<br/>contributor can add a workflow to"]
    F -->|"StringLike with a leading wildcard"| X3["🔴 sub is attacker-influenced text.<br/>*:environment:production matches<br/>repo:evil/anything:environment:production"]
    F -->|"exact repo + environment"| G{"Environment protection rule:<br/>required reviewer approved?"}
    F -->|no match| D4["DENY"]
    G -->|no| D5["DENY — job never gets the token"]
    G -->|yes| H["✅ Issue credentials —<br/>15 min, Role ci-deploy-prod,<br/>session name = repo + run id + sha"]
```

The three red boxes are all real, all published as incident write-ups, and all consist of a single overly-permissive string. The reasoning that prevents them:

**`aud` unpinned is the worst of the three.** The CI provider's token endpoint will mint a token with any audience for any repository on the platform. If the trust policy does not require a specific audience, the only remaining check is `sub`, and if `sub` is also loose, the Role is assumable by anyone with a free account on that CI platform.

**Wildcards in `sub` widen along the wrong axis.** `repo:acme/*` looks like "our organization," and it means "any repository the organization owns, including the documentation repo, including a public one where a first-time contributor's workflow runs." The subject must pin the repository *and* the ref or the environment, because those are the axes an attacker can move along.

**A leading wildcard makes `sub` attacker-controlled.** `sub` is a structured string, and pattern-matching it from the left with a wildcard means a repository the attacker names can produce a matching subject. Anchoring the match at the start is not a style preference.

The complementary control is on the CI side and is easy to forget: **subject pinning is only meaningful if the pinned thing is protected.** `ref:refs/heads/main` pinned in a trust policy while `main` accepts direct pushes from 40 engineers means 40 people can deploy to production by pushing a workflow change. Branch protection, required reviews, and environment protection rules are part of this authorization design, not adjacent process. This is the maker-checker control from [Admin RBAC Console](../05-admin-rbac-console/README.md) reappearing where nobody labels it as authorization.

### Chained federation: cloud, then vault

The pipeline needs a database password too, and the temptation is a static Vault token in a CI secret — which reintroduces everything the OIDC exchange just removed. Two correct options:

- **Second OIDC exchange.** Vault's JWT auth method verifies the *same* CI-issued token against the same issuer with its own bound claims and its own Role. Two independent verifications of one assertion, each with its own narrow authorization. This is the cleaner option because the two authorizations are independent — a Vault policy change cannot widen cloud access and vice versa.
- **Cloud-identity exchange.** Vault's cloud auth method verifies the *already-obtained* cloud credential. Fewer moving parts, but it makes Vault access transitively dependent on cloud Role membership, which couples two authorization decisions that should be separately reviewable.

Either way the secret returned is itself short-lived where possible: a dynamic database credential valid for the length of the migration, rather than a stored static password. That converts "the migration password leaked in a build log" from an incident into a non-event.

### Where key rotation went

The static-key design has a rotation problem it never solves. The federated design does not have one — it has *someone else's* rotation problem, which is automated. The CI provider rotates its OIDC signing keys on its own schedule and publishes them at its JWKS endpoint with `kid` identifiers; the cloud provider fetches and caches them and selects by `kid` ([Part IV, Chapter 4](../../part-4-distributed-systems/04-key-management-and-rotation/README.md)). No configuration on the organization's side changes when a rotation happens.

What the organization still owns:

- The **OIDC provider registration** — which must be trusted by discovery/thumbprint and reviewed when the provider announces a change.
- The **trust policies** — which are code, live in the infrastructure repository, and are reviewed like any Policy ([Part II, Chapter 6](../../part-2-domain-model/06-policy/README.md)).
- The **remaining static secrets** — third-party API keys the pipeline genuinely needs, which stay in Vault with dual-key rotation ([Third-Party API Integration](../04-third-party-api-integration/README.md)) rather than in CI secrets.

## Architecture / Flow

### Components, with the trust domains drawn

```mermaid
flowchart TB
    subgraph GH["🌍 CI PROVIDER — external infrastructure we do not operate"]
        REPO["Repository acme/platform<br/>· branch protection on main<br/>· environment 'production' with required reviewers<br/>· workflow files are the deploy Policy's subject"]
        RUN["Ephemeral runner (job)<br/>holds: nothing durable.<br/>Requests an OIDC token per exchange"]
        OIDC["CI OIDC issuer<br/>token.actions.githubusercontent.com<br/>· signs per-job JWTs<br/>· publishes JWKS, rotates its own keys"]
        REPO --> RUN
        RUN -->|"request token with aud=..."| OIDC
    end

    subgraph AWS["☁️ OUR CLOUD ACCOUNT — our trust domain, control plane"]
        IDP["Registered OIDC provider<br/>thumbprint/discovery pinned"]
        STS["STS<br/>AssumeRoleWithWebIdentity"]
        R1["Role ci-build<br/>ecr:PutImage on ONE repo<br/>sub: repo:acme/platform:ref:refs/heads/*"]
        R2["Role ci-deploy-prod<br/>ecs:UpdateService on 3 services<br/>+ cloudfront:CreateInvalidation<br/>sub: repo:acme/platform:environment:production"]
        ECR["Container registry"]
        ECS["ECS services (production)"]
        CT[("CloudTrail<br/>every call tagged with the<br/>role session name")]
    end

    subgraph VAULT["🔐 SECRET MANAGER — separate trust domain, separate authorization"]
        VJWT["JWT auth method<br/>bound_issuer + bound_audiences<br/>+ bound_claims {repository, ref}"]
        VROLE["Vault role ci-migrate<br/>read: db/creds/migrator (dynamic, 30 min)"]
        VAUD[("Vault audit device")]
    end

    subgraph GCP["☁️ SECOND CLOUD — analytics only"]
        WIF["Workload Identity Federation pool<br/>attribute condition on repository + ref"]
        BQ["BigQuery dataset"]
    end

    OIDC -.->|"JWKS published — fetched and cached by kid"| IDP
    OIDC -.-> VJWT
    OIDC -.-> WIF
    RUN -->|"③ OIDC JWT {aud: sts.amazonaws.com,<br/>sub: repo:acme/platform:environment:production}"| STS
    STS --> IDP
    STS --> R2
    STS -->|"15-min credentials, session name<br/>= acme-platform-run-8841-9f2c81"| RUN
    RUN -->|"③ separate OIDC JWT {aud: vault.acme.internal}"| VJWT
    VJWT --> VROLE
    VROLE -->|"dynamic DB credential, 30 min"| RUN
    RUN -->|"③ OIDC JWT {aud: //iam.googleapis.com/...}"| WIF
    WIF --> BQ
    RUN -->|"scoped calls with 15-min creds"| ECR
    RUN --> ECS
    STS -.-> CT
    ECS -.-> CT
    VROLE -.-> VAUD
```

Four decisions the diagram encodes:

**Three independent federations, three audiences, three authorization surfaces.** The cloud Role, the Vault role, and the GCP pool each verify the CI assertion themselves and each apply their own bound claims. Widening one does not widen the others, and a review of the Vault policy is a complete review of what the pipeline can read.

**Separate Roles per capability and per environment.** `ci-build` can push an image and can do nothing to a running service. `ci-deploy-prod` is pinned to the `production` environment, which is gated by required reviewers. This is what makes "the deploy pipeline" not a single super-identity.

**Nothing durable on the runner.** The runner holds three short-lived artifacts, each obtained on demand and none of them written to disk. A compromised build step captures a 15-minute credential rather than a permanent one, and it captures the one scoped to the step it compromised.

**Every cloud call is attributable to a run.** The role session name carries the repository, the run id, and the commit SHA, so a CloudTrail entry answers "which deploy did this" without correlation guesswork. That is the Audit property a static key structurally cannot provide.

### One production deploy, end to end

```mermaid
sequenceDiagram
    autonumber
    participant PR as Engineer (priya)
    participant REPO as Repository + protections
    participant REV as Required reviewer
    participant RUN as Ephemeral runner
    participant OIDC as CI OIDC issuer
    participant STS as Cloud STS
    participant VAULT as Vault (JWT auth)
    participant ECS as ECS control plane
    participant CT as CloudTrail / audit

    Note over PR,REPO: ══ boundary: human to CI platform — SSO + WebAuthn, and this<br/>is the Authentication the whole chain ultimately rests on ══
    PR->>REPO: merge PR to main (branch protection: 1 review + checks)
    REPO->>RUN: start workflow deploy.yml — job "build"
    Note over RUN,OIDC: ══ boundary: runner to CI provider's token service ══
    RUN->>OIDC: request OIDC token, aud=sts.amazonaws.com
    OIDC-->>RUN: JWT {sub: repo:acme/platform:ref:refs/heads/main, sha, actor: priya, exp +5m}
    Note over RUN,STS: ══ boundary ③ external issuer → OUR cloud control plane ══
    RUN->>STS: AssumeRoleWithWebIdentity {role: ci-build, token,<br/>session_name: acme-platform-run-8841-9f2c81}
    STS->>STS: verify signature via cached JWKS(kid) · iss exact ·<br/>aud == sts.amazonaws.com · sub matches ref:refs/heads/main
    STS-->>RUN: 15-min credentials for ci-build
    STS->>CT: AssumeRoleWithWebIdentity recorded with the full claim set
    RUN->>RUN: build + push image (ecr:PutImage only — cannot touch ECS)

    Note over REPO,REV: ── job "deploy-prod" targets environment: production ──
    REPO->>REV: approval required before the job starts
    REV-->>REPO: approved (a different human than priya)
    Note over REPO: the runner receives NO token until this gate passes —<br/>the approval is upstream of Credential issuance, not a<br/>check inside the job
    REPO->>RUN: start job "deploy-prod"
    RUN->>OIDC: request OIDC token, aud=sts.amazonaws.com
    OIDC-->>RUN: JWT {sub: repo:acme/platform:environment:production, ...}
    RUN->>STS: AssumeRoleWithWebIdentity {role: ci-deploy-prod, token}
    STS->>STS: sub must equal environment:production — a ref-scoped<br/>token from the build job CANNOT assume this Role
    STS-->>RUN: 15-min credentials for ci-deploy-prod

    Note over RUN,VAULT: ══ boundary: independent second federation ══
    RUN->>OIDC: request OIDC token, aud=vault.acme.internal
    OIDC-->>RUN: JWT {same sub, different aud}
    RUN->>VAULT: POST /v1/auth/jwt/login {role: ci-migrate, jwt}
    VAULT->>VAULT: bound_issuer ✓ · bound_audiences ✓ ·<br/>bound_claims {repository: acme/platform, ref: refs/heads/main} ✓
    VAULT-->>RUN: Vault token (30 min) + dynamic DB credential (30 min, unique)
    RUN->>RUN: run migrations with a credential that expires with the job

    RUN->>ECS: UpdateService (3 named services only)
    ECS->>CT: UpdateService by ci-deploy-prod/acme-platform-run-8841-9f2c81
    ECS-->>RUN: deployment started
    Note over RUN: job ends — every credential is expired or expiring.<br/>Nothing durable existed at any point
    Note over CT: audit chain: priya's PR → reviewer's approval →<br/>run 8841 → commit 9f2c81 → this ECS deployment
```

The approval gate's placement is the design detail worth copying. It is upstream of Credential issuance: an unapproved job never receives a token at all, so there is nothing inside the job that could be bypassed by editing the job. Compare a design where the runner holds a production key and a step checks "was this approved?" — that check is code in a context the requester influences.

### Static key versus federation, as blast radius

```mermaid
flowchart LR
    subgraph BAD["❌ STATIC ACCESS KEY IN A CI SECRET"]
        B1["Credential: AKIA... + secret<br/>lifetime: forever"]
        B2["Reachable by: any workflow in the repo,<br/>any action it invokes, any dependency<br/>in the build, anyone who can read<br/>a debug log where it was echoed"]
        B3["Usable from: anywhere on the internet"]
        B4["Scope: accumulated union across<br/>build + deploy + staging + prod"]
        B5["Attribution: 'the CI user'"]
        B6["Revocation: manual rotation,<br/>coordinated, therefore rare"]
        B1 --> B2 --> B3 --> B4 --> B5 --> B6
    end

    subgraph GOOD["✅ OIDC FEDERATION, SHORT-LIVED CREDENTIALS"]
        G1["Credential: none stored.<br/>A 5-min assertion, minted per job"]
        G2["Reachable by: the job it was minted for.<br/>An exfiltrated assertion is single-purpose<br/>and expires in minutes"]
        G3["Usable from: anywhere — but only by<br/>presenting an assertion whose sub the<br/>trust policy accepts"]
        G4["Scope: one Role per capability<br/>per environment"]
        G5["Attribution: repo + ref + environment<br/>+ run id + commit + triggering human"]
        G6["Revocation: change one trust policy —<br/>effective immediately, no coordination"]
        G1 --> G2 --> G3 --> G4 --> G5 --> G6
    end
```

The honest caveat, which belongs in the same breath as the recommendation: federation does not make credential theft impossible, it makes it *short-lived and narrow*. A compromised build step still gets 15 minutes with `ci-deploy-prod`, and 15 minutes is enough to deploy a malicious image. The controls that address *that* are supply-chain controls — pinned action versions by SHA, minimal third-party actions, artifact signing, and required approvals — not credential controls. Conflating the two produces a false sense of completion.

## Code

The trust policy, because in this system the Policy *is* the code, and one wildcard is the whole vulnerability.

```json
// ❌ WRONG — three independent failures in nine lines.
{ "Effect": "Allow",
  "Principal": { "Federated": "arn:aws:iam::111122223333:oidc-provider/token.actions.githubusercontent.com" },
  "Action": "sts:AssumeRoleWithWebIdentity",
  "Condition": {
    "StringLike": {
      "token.actions.githubusercontent.com:sub": "repo:acme/*"   // 1. any repo in the org
      //                                          2. no aud condition at all →
      //                                             any repo on the PLATFORM
      //                                          3. StringLike where StringEquals fits
} } }

// ✅ RIGHT — audience pinned, subject exact, one Role per environment.
{ "Effect": "Allow",
  "Principal": { "Federated": "arn:aws:iam::111122223333:oidc-provider/token.actions.githubusercontent.com" },
  "Action": "sts:AssumeRoleWithWebIdentity",
  "Condition": {
    "StringEquals": {
      "token.actions.githubusercontent.com:aud": "sts.amazonaws.com",
      "token.actions.githubusercontent.com:sub": "repo:acme/platform:environment:production"
} } }
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| Static cloud access key as a CI secret | It works in five minutes and every tutorial shows it | A permanent, location-independent, over-scoped, unattributable Credential readable by anything running in the pipeline |
| Static key moved into Vault, with a static Vault token in CI | It feels like adopting a secret manager | The problem moved one hop. The Vault token has every property the cloud key had |
| No `aud` condition in the trust policy | The examples omit it and it still works | Any repository on that CI platform, belonging to anyone, can assume the Role |
| `sub` wildcarded to the organization | "Only our repos" | Includes the docs repo and any public repo where an outside contributor's workflow can run |
| `StringLike` with a leading wildcard on `sub` | Convenient for multiple branches | `sub` becomes attacker-influenced text and the match becomes meaningless |
| One CI Role with the union of all capabilities | Narrowing breaks pipelines under time pressure | A compromised build step can deploy to production |
| Trust policy pinned to a branch with no branch protection | The policy says `refs/heads/main` | Anyone who can push to `main` can deploy to production. The pinned thing must itself be protected |
| Approval implemented as a step inside the job | It is visible in the workflow | The requester influences the job. Approval must gate token issuance, upstream of the runner |
| Third-party actions referenced by tag | Tags are readable | Tags move. A pinned SHA is the only reference that means one thing forever |
| Secrets exposed to fork PR workflows | `pull_request_target` is used to make PR builds work | An outside contributor's code runs with access to the pipeline's context |
| Long-lived cloud credentials cached to a file for later steps | Convenience across steps | A credential on disk outlives the step that needed it |
| Static database password fetched into an env var | It is "just for migrations" | A dynamic 30-minute credential costs one Vault configuration and removes the class |
| Role session name left as a default | Nobody sets it | CloudTrail cannot answer "which run did this," which is the primary forensic question |
| OIDC provider registered without pinning issuer/thumbprint | It is a one-time setup step | Trust anchored on something changeable |
| Assuming federation solves supply chain | Both are "CI security" | 15 minutes with a deploy Role is enough to ship a malicious image. Different controls, both needed |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Cloud Credential | Static access key / OIDC federation with short-lived credentials | Federation. There is no version of a static key that recovers attribution, location binding, or automatic expiry |
| Credential lifetime | 15 min / 1 h / session-length | 15 minutes, refreshed if a step genuinely needs longer. The number should be the job's actual need, not the provider's maximum |
| Role granularity | One `ci` Role / one per capability per environment | Per capability per environment. The build job must not be able to touch a running service |
| Subject pinning | Repository only / repository + ref / repository + environment | Environment for production (because it is gate-able), ref for build. Repository alone is not a boundary |
| Audience | Provider default / a value we set and pin | Pinned. An unpinned audience is the single worst misconfiguration available here |
| Match operator | `StringLike` / `StringEquals` | `StringEquals` wherever a single value is intended, which is almost always |
| Vault access | Static Vault token in CI / cloud-identity auth / second OIDC exchange | Second OIDC exchange. Two independent authorizations of one assertion, separately reviewable |
| Database credential | Stored password / dynamic short-lived credential | Dynamic, 30 minutes, unique per run. A leaked build log stops being an incident |
| Approval gate | Step inside the job / environment protection upstream of token issuance | Upstream. A gate the requester's code can reach is not a gate |
| Third-party actions | Tag references / SHA-pinned, minimal set | SHA-pinned. Federation narrows the credential, not the code that holds it |
| Remaining static secrets | CI secrets / secret manager with dual keys | Secret manager. Some third-party keys have no federated option and get the [case study 4](../04-third-party-api-integration/README.md) treatment |
| Multi-cloud | Broker through one cloud / federate independently to each | Independent federation. Chaining makes one cloud's Role membership a transitive grant on the other |
| Self-hosted runners | Reuse a host identity / ephemeral runners with per-job identity | Ephemeral. A persistent runner accumulates state and its host identity becomes the very long-lived Credential this design removed |

## Interview Angle

- "How does your CI pipeline authenticate to your cloud?" answered with "we store an access key in CI secrets" is the answer interviewers are listening for, and the follow-up is always about blast radius. Naming OIDC federation with short-lived credentials unprompted is a strong senior signal.
- The discriminating detail is the trust policy: which claims are pinned and with which operator. Candidates who say "we check the subject" without mentioning the audience have described the misconfiguration that grants the Role to strangers.
- Expect "what stops another repository in your org from assuming that Role?" A subject condition pinned to repository *and* environment or ref, with an anchored exact match.
- "Where did key rotation go?" is a good probe. The answer is that the CI provider rotates its signing keys and publishes them at a JWKS endpoint with `kid`, so nothing on the organization's side changes — and that this is why federation removes a rotation problem instead of relocating it.
- Volunteering that branch protection and environment approvals are *part of the authorization design* — because a pinned subject is only as strong as the protection on the thing pinned — separates people who have configured this from people who have read about it.
- The honest caveat is itself a signal: federation gives a 15-minute narrow credential and does not stop a compromised build step from using it. Supply-chain controls are a different axis.

## Key Takeaways

- A long-lived cloud access key in a CI secret is a permanent, location-independent, over-scoped, unattributable Credential reachable by anything running in the pipeline. Moving it into a vault behind a static vault token changes nothing.
- OIDC federation stores no Credential at all. The CI provider is an external OIDC issuer; the cloud provider verifies a per-job assertion and issues a 15-minute credential.
- The assertion is a rich workload Principal — repository, ref, environment, workflow file, commit, triggering human — which is why both authorization and Audit get better, not just credential hygiene.
- The federation's security reduces to the trust policy: pin the issuer, pin the audience, match the subject exactly on repository plus ref or environment, and use an equality operator. An unpinned audience or a wildcarded subject grants the Role to strangers.
- Subject pinning is only as strong as the protection on the pinned thing. Branch protection and environment approvals are part of this authorization design.
- Approval gates belong upstream of Credential issuance. A job that was never approved should never receive a token, rather than receiving one and checking.
- Federate independently to each trust domain — cloud, secret manager, second cloud — so each verifies the assertion with its own bound claims and each authorization is separately reviewable.
- Rotation moves to the issuer, where it is automated: JWKS plus `kid` selection means no configuration changes when the CI provider rotates keys.
- Federation bounds a stolen credential to minutes and one Role. It does not address a compromised build step using that credential legitimately — that requires supply-chain controls.
- Next: [SSO Portal for Enterprise](../08-sso-portal-for-enterprise/README.md) — federation again, with a human at the centre and an assertion whose audience validation is exactly as load-bearing as the one here.
