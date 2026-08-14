# IoT Device Identity and Provisioning

> 400,000 devices with a ten-year field life, no human present, and intermittent connectivity — where a device is structurally a workload, and the only two questions that matter are what happens when one device's key leaks and what happens when the root certificate expires.

**Depends on:** [Authentication Models](../../part-1-foundations/03-authentication-models/README.md), [Privilege and Least Privilege](../../part-1-foundations/05-privilege-and-least-privilege/README.md), [Credential](../../part-2-domain-model/03-credential/README.md), [Service-to-Service Auth Architecture](../../part-3-architecture/03-service-to-service-auth-architecture/README.md), [mTLS and Service Identity](../../part-4-distributed-systems/02-mtls-and-service-identity/README.md), [Key Management and Rotation](../../part-4-distributed-systems/04-key-management-and-rotation/README.md), [Revocation and Logout Everywhere](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)
**Trust relationship:** service-to-service. A device is a workload with an infrastructure-provisioned identity, no human to challenge, and no factor to step up — with three properties no data-centre workload has: a ten-year lifetime, physical accessibility to attackers, and connectivity that cannot be assumed.

## Core Idea

An IoT device is the same thing as a pod in [Microservices mTLS + JWT Mesh](../03-microservices-mtls-jwt-mesh/README.md): a workload holding a private key, presenting a certificate, authorized to do a narrow set of things. The mechanisms transfer directly — per-workload identity, mTLS in both directions, short-lived operational credentials, authorization at the receiving service.

Three constraints break the mesh's convenient assumptions. A mesh rotates certificates hourly because its workloads are always online and re-issue is free; a device may be offline for three weeks. A mesh workload's private key lives in a container an attacker must breach the cluster to reach; a device's key lives in a box an attacker can buy and put under a microscope. A mesh's CA can be replaced in an afternoon; a device shipped in 2026 must still trust something in 2036.

So the design keeps the mesh's principles and changes three parameters: **identity is per-device and permanent, operating credentials are short-lived but not hourly, and the root of trust is planned for rotation from the first unit shipped.** Getting the last one wrong bricks a fleet, and it is the failure mode most teams have never considered.

## Concept

### The system

Commercial-building HVAC and energy controllers. 400,000 units in the field across 30,000 buildings, manufactured on four contract-manufacturing lines, with a design life of ten to fifteen years. They publish telemetry every 30 seconds, receive setpoint commands, and accept firmware updates. Connectivity is a building's own network — behind a NAT, sometimes behind a captive portal, occasionally offline for weeks during a refurbishment.

The device is a Principal:

```
Principal {
  sub:      "spiffe://devices.acme/line-3/dev-00A7F291"   // from the certificate SAN
  device_id: "dev-00A7F291"
  site:     "site-4471"          // from the registry, not from the certificate
  model:    "hvac-c2"
  fw:       "2.14.1"             // attested, and a Policy input
  scopes:   ["telemetry:publish", "commands:subscribe"]
  status:   "active"             // active | quarantined | decommissioned
}
```

Note what comes from where. The identity comes from the certificate; the *site* comes from the device registry, because a device is physically moved between buildings and re-issuing a certificate for a maintenance event is the wrong coupling. Certificates carry identity; the registry carries mutable attributes. Conflating them means every commissioning change is a PKI operation.

### The shared fleet credential, priced properly

The anti-pattern is one key, or one certificate, or one MQTT username and password, shared by every device in the fleet. It ships because it makes manufacturing trivial: flash the same image, no per-unit step, no per-unit record.

| Property | Shared fleet credential | Per-device identity |
|---|---|---|
| Extraction cost | Buy one unit on a resale site, dump the flash, read the key. Under £200 and a weekend | Same effort yields one device's key |
| What extraction yields | The ability to impersonate **any** of 400,000 devices, publish telemetry as any of them, and receive commands intended for any of them | The ability to impersonate one device in one building |
| Revocation | Revoking bricks the entire fleet. Therefore it is never done — the credential stays valid after it is known to be public | Revoke one device id. Nothing else notices |
| Attribution | Every message is "a device." Which one is unknowable | Every message names a device, so a compromised one is identifiable and containable |
| Remediation | A recall, a firmware campaign to 400,000 units, or acceptance of a permanently public credential | Quarantine one device, dispatch a technician |
| Per-device authorization | Impossible — the credential says nothing about which device | A device may publish only to its own topic |

The final row is the one that gets underestimated. A shared credential makes *authorization* impossible, not merely weak: with no per-device identity, the broker cannot restrict device A to device A's topics, so any device — or anything holding the key — can publish telemetry for any site and subscribe to any site's commands. That is a building-control system in which one compromised unit can send setpoints to 30,000 buildings.

This is [Part I, Chapter 5](../../part-1-foundations/05-privilege-and-least-privilege/README.md)'s blast-radius reasoning with the multiplier written out. Per-device provisioning costs a few seconds per unit on the manufacturing line and a database row. There is no version of the shared-credential design that is acceptable at this scale.

### Provisioning: the key must never leave the device

The private key is generated **on the device**, inside a secure element or TPM, and never exists anywhere else. The manufacturing line does not hold it, does not transport it, and cannot recover it. This eliminates an entire category of compromise — a leaked provisioning database, a contract manufacturer's misconfigured file share, a technician's laptop — because there is nothing in those places to leak.

The flow is a certificate signing request, not a key delivery:

1. The secure element generates a keypair on first power-up. The private key is marked non-exportable in hardware.
2. The device produces a CSR containing its hardware-unique identifier.
3. The factory registrar — an on-premise service authenticated to the CA, with a bounded issuance quota per line per shift — validates the identifier against the manufacturing order and returns a **birth certificate**.
4. The birth certificate and the trust anchors are written to the device. The registrar records the pairing in the device registry as `manufactured`, not `active`.

Two controls on that flow matter as much as the cryptography. **The issuance quota** means a compromised factory registrar can mint a bounded number of unauthorized identities before the anomaly is visible, rather than an unbounded number. And **`manufactured` is not `active`**: a device does not become an authorized Principal until it is claimed during commissioning, which means a pallet of stolen units cannot connect and do anything useful.

### Two certificates, two lifetimes

A single certificate cannot satisfy both requirements. Identity must be permanent — it is what a device *is*, established once at manufacture. Operating credentials must be short-lived — that is what bounds a compromise. So there are two:

| | Birth certificate | Operational certificate |
|---|---|---|
| Lifetime | 15 years | 30 days |
| Purpose | Prove "I am dev-00A7F291" to the provisioning endpoint, once per renewal | Authenticate every ordinary connection to the broker |
| Used for | Obtaining operational certificates only | Telemetry, commands, firmware |
| Key | Non-exportable, in the secure element, generated at manufacture | Also in the secure element, rotated at renewal |
| If compromised | The device's identity is compromised for its lifetime → revoke the device id | 30 days maximum exposure, and renewal fails afterwards because the registry has quarantined it |

Thirty days rather than the mesh's one hour is a connectivity decision, not a security preference. A device offline for three weeks must be able to reconnect and renew; a one-hour lifetime would mean any interruption longer than an hour requires an out-of-band recovery path, which at 400,000 units is a support organization. The renewal attempt begins at one third of the lifetime — ten days before expiry — which gives twenty days of retry opportunity for a device on a flaky network.

### Renewal at scale: jitter, and the fail-safe commit

Two ways a renewal design fails catastrophically, both of which have happened to real fleets.

**The synchronized stampede.** Certificates issued during a manufacturing run all expire within hours of each other, so 40,000 devices attempt renewal in the same ten minutes and the provisioning service falls over — after which none of them renew and the fleet expires together. The fix is randomized lifetimes at issuance (30 days ± 3) plus jittered renewal windows plus exponential backoff with a cap, and it must be in the *device firmware*, because a fix that requires a server-side change cannot help devices that can no longer connect.

**The premature commit.** The device receives a new certificate, deletes the old one, reboots, and discovers the new certificate does not work — a clock problem, a chain problem, a truncated write. It now has no valid credential and no way to obtain one. At fleet scale this is a bricking event requiring physical intervention at every site.

The fail-safe rule: **a new credential is committed only after a successful authenticated connection using it, and the old credential is retained until then.** The device holds both, tries the new one, and on any failure falls back to the old one — which is still valid, because renewal happened ten days early precisely so an overlap exists. This is the dual-credential overlap from [Part II, Chapter 3](../../part-2-domain-model/03-credential/README.md), with the commit gated on proof of function rather than on optimism.

### Root of trust rotation: the ten-year problem

A device shipped in 2026 verifies the cloud's certificate against a root embedded in its firmware. That root has an expiry date. If it expires in 2031 and the fleet's design life runs to 2041, then in 2031 every device that has not received a firmware update stops trusting the cloud — and cannot be updated, because the update channel is authenticated by the root that just expired.

This is a genuinely hard problem and the mitigations must be designed in before the first unit ships:

- **Ship two roots from day one.** A current root and a successor root, both trusted by the firmware, with the successor unused until the cutover. The successor's private key stays offline until needed.
- **Long root lifetimes and a short chain in between.** A 30-year offline root, 5-year intermediates per manufacturing line, 30-day leaves. The root does the least work and is exposed least.
- **The trust store must be updatable,** and the update must be verifiable by a signature the device already trusts — which is what the second root exists for.
- **The device verifies the cloud, too.** This is mutual TLS: the device validates the broker's certificate chain and hostname. A device that accepts any server certificate can be pointed at an attacker's broker by DNS manipulation on a building's network, which is a realistic attack given that the network belongs to the customer and not to the manufacturer.

The intermediate-per-line structure also bounds a manufacturing compromise: a leaked line-3 intermediate key means revoking one intermediate and re-provisioning the devices from that line, not the whole fleet.

### Authorization: the certificate names the topic

Device authentication is the easy half. The half that is skipped is authorization, and the shape of the mistake is uniform across IoT platforms: the broker authenticates the device's certificate and then permits publish and subscribe on any topic.

The correct design templates the policy on the identity in the certificate:

```
allow publish   on  telemetry/${device_id}/#
allow subscribe on  commands/${device_id}/#
allow publish   on  provisioning/${device_id}/renew
deny   everything else
```

One policy document, 400,000 devices, no per-device policy rows. The substitution happens at connection time from the *verified* certificate SAN, never from a client-supplied identifier in the connect packet — which is the same rule as every other chapter in this part, applied to MQTT.

Without it, one compromised unit can publish forged telemetry for every site (corrupting billing and analytics fleet-wide) and subscribe to every site's command topic (learning the control patterns of 30,000 buildings). The device was correctly authenticated the entire time.

Firmware version is also a Policy input, not merely an inventory field. A device on a version with a known remote-code-execution vulnerability is restricted to the update topic and denied normal operation until it upgrades — quarantine as an authorization state rather than as a spreadsheet.

## Architecture / Flow

### Components, three physical trust domains

```mermaid
flowchart TB
    subgraph PKI["🔐 PKI — offline and air-gapped where it matters"]
        ROOT["Device Root CA (30y)<br/>offline, HSM, ceremony-only.<br/>A SUCCESSOR root ships in firmware<br/>from unit #1, unused until cutover"]
        INT3["Intermediate: line-3 (5y)<br/>HSM at the manufacturer"]
        INT4["Intermediate: line-4 (5y)"]
        ROOT --> INT3
        ROOT --> INT4
    end

    subgraph FAC["🏭 FACTORY FLOOR — a third party's premises"]
        JIG["Provisioning jig<br/>· triggers on-device keygen<br/>· relays the CSR<br/>· writes cert + BOTH trust anchors<br/>· holds NO device private key, ever"]
        REG["Factory registrar<br/>· authenticates to the intermediate CA<br/>· quota per line per shift<br/>· records device as 'manufactured'"]
        DEVN["Device on the line<br/>secure element generates a<br/>non-exportable keypair"]
        JIG --> DEVN
        JIG --> REG
        REG --> INT3
    end

    subgraph FIELD["🏢 CUSTOMER PREMISES — a network we do not control"]
        DEV["Deployed controller<br/>holds: birth cert (15y) +<br/>operational cert (30d) +<br/>two trust anchors.<br/>Verifies the BROKER's chain too"]
    end

    subgraph CLOUD["☁️ OUR CLOUD"]
        BRK["MQTT broker / device gateway<br/>· mTLS both directions<br/>· identity from the verified SAN only<br/>· topic policy templated on ${device_id}<br/>· single chokepoint — the revocation<br/>  enforcement point"]
        PROV["Provisioning service<br/>· accepts birth-cert-authenticated CSRs<br/>· issues 30d ± 3d operational certs<br/>· refuses if the registry says<br/>  quarantined or decommissioned"]
        DREG[("Device registry<br/>device_id → status, site, model, fw,<br/>cert serials, last_seen<br/>— the AUTHORITATIVE allow-list")]
        PDP["PDP<br/>topic policy + firmware-version conditions<br/>+ quarantine state"]
        TEL["Telemetry ingest"]
        CMD["Command service<br/>publishes to commands/${device_id}"]
        OPS["Fleet operations console<br/>quarantine, decommission,<br/>staged firmware rollout"]
        AUD[("Audit store<br/>connects, denials, renewals,<br/>quarantines, decommissions")]
    end

    DEVN -.->|"shipped, status: manufactured — cannot yet operate"| DEV
    DEV -->|"① mTLS with the BIRTH cert +<br/>CSR for an operational cert"| PROV
    PROV --> DREG
    PROV --> INT3
    PROV -->|"operational cert, 30d ± 3d"| DEV
    DEV -->|"① mTLS with the OPERATIONAL cert<br/>device verifies the broker's chain against<br/>a firmware-pinned root — mutual, both ways"| BRK
    BRK --> DREG
    BRK --> PDP
    BRK --> TEL
    CMD --> BRK
    OPS --> DREG
    DREG -.->|"status change → disconnect now,<br/>refuse the next renewal"| BRK
    BRK -.-> AUD
    PROV -.-> AUD
    OPS -.-> AUD
```

Three decisions:

**The device registry is the authoritative allow-list, and the broker consults it on every connection.** Not a CRL, not OCSP. A certificate revocation list distributed to 400,000 intermittently-connected devices is unworkable, and OCSP from a device on a captive-portal network is unreliable. But the broker is a single chokepoint that every device must pass through, and it is always online — so revocation is a registry status change enforced at the one place that cannot be bypassed. This is [Part IV, Chapter 5](../../part-4-distributed-systems/05-revocation-and-logout-everywhere/README.md)'s point that revocation architecture follows from topology, and here the topology is unusually favourable.

**The factory holds no private keys and has a bounded issuance quota.** The contract manufacturer is a third party on premises the organization does not control, and the design assumes it will eventually be compromised.

**`manufactured` is a distinct status from `active`.** Stolen inventory cannot connect and operate. Claiming happens at commissioning, tied to a work order and an installer identity.

### Manufacture to first telemetry

```mermaid
sequenceDiagram
    autonumber
    participant SE as Secure element (on device)
    participant JIG as Provisioning jig (factory)
    participant REG as Factory registrar
    participant CA as Line intermediate CA
    participant DREG as Device registry
    participant INST as Installer (commissioning app)
    participant PROV as Provisioning service
    participant BRK as MQTT broker
    participant AUD as Audit store

    Note over SE,JIG: ══ FACTORY FLOOR — a third party's premises ══
    JIG->>SE: trigger keypair generation
    SE->>SE: generate P-256 keypair, private key NON-EXPORTABLE.<br/>It will never exist anywhere else, including here
    SE-->>JIG: public key + hardware unique id
    JIG->>REG: CSR {hw_uid, public key}
    REG->>REG: hw_uid ∈ this shift's manufacturing order? ·<br/>shift issuance quota not exhausted?
    REG->>CA: sign
    CA-->>REG: birth certificate {CN: dev-00A7F291,<br/>SAN: spiffe://devices.acme/line-3/dev-00A7F291, 15y}
    REG->>DREG: INSERT device {status: manufactured, line: 3, birth serial}
    REG-->>JIG: birth cert
    JIG->>SE: write birth cert + trust anchor R1 + successor anchor R2
    Note over SE: two roots from unit #1. R2 is unused for years and is<br/>the ONLY thing that makes a 2036 root cutover possible

    Note over INST,DREG: ══ CUSTOMER PREMISES — commissioning, months later ══
    INST->>DREG: claim dev-00A7F291 → site-4471 (work order WO-88,<br/>installer authenticated, action audited)
    DREG->>DREG: status: manufactured → active, site assigned
    DREG->>AUD: device.claimed {dev-00A7F291, site-4471, installer, WO-88}

    Note over SE,PROV: ══ boundary: field device → our cloud, over the CUSTOMER's network ══
    SE->>PROV: mTLS ClientHello + BIRTH certificate<br/>+ CSR for an operational certificate
    PROV->>PROV: verify chain to R1 · verify the device also<br/>validated OUR certificate (mutual — the handshake completed)
    PROV->>DREG: status of dev-00A7F291?
    DREG-->>PROV: active, site-4471, fw 2.14.1
    Note over PROV: manufactured → REFUSE. quarantined → REFUSE.<br/>decommissioned → REFUSE. This is the revocation point
    PROV->>CA: sign operational cert, 30d ± 3d jitter
    PROV-->>SE: operational certificate
    PROV->>AUD: cert.issued {dev-00A7F291, serial, expires}

    Note over SE,BRK: ══ ordinary operation ══
    SE->>BRK: mTLS with the OPERATIONAL cert.<br/>Device verifies the broker's chain + hostname against R1
    BRK->>BRK: verify chain · extract device_id from the VERIFIED SAN<br/>— never from the MQTT connect packet's client id
    BRK->>DREG: status still active? fw version allowed?
    DREG-->>BRK: active, fw 2.14.1 permitted
    BRK->>BRK: instantiate the topic policy:<br/>publish telemetry/dev-00A7F291/# · subscribe commands/dev-00A7F291/#
    BRK->>AUD: device.connected {dev-00A7F291, cert serial, source ip}
    SE->>BRK: PUBLISH telemetry/dev-00A7F291/hvac {temp, setpoint, kwh}
    BRK-->>SE: accepted

    Note over SE,BRK: a compromised device probes beyond its scope
    SE->>BRK: PUBLISH telemetry/dev-00B4C112/hvac (another site's topic)
    BRK-->>SE: DENIED — topic outside the templated policy
    BRK->>AUD: authz.deny {dev-00A7F291, publish, telemetry/dev-00B4C112/#}<br/>— HIGH SIGNAL: a device attempting another device's topic<br/>is compromised or malfunctioning, never normal
```

The final exchange is the payoff for per-device identity. With a shared fleet credential, that publish is indistinguishable from legitimate traffic and no denial is possible. With per-device identity and a templated policy, it is a single high-confidence detection.

### Renewal, quarantine, decommission

```mermaid
sequenceDiagram
    autonumber
    participant DEV as Device (field)
    participant PROV as Provisioning service
    participant DREG as Device registry
    participant BRK as Broker
    participant OPS as Fleet ops console
    participant AUD as Audit store

    Note over DEV: ── renewal begins at 1/3 of lifetime: 10 days before expiry ──
    DEV->>DEV: jittered wake-up (prevents a fleet-wide stampede)
    DEV->>PROV: mTLS with the birth cert + CSR
    PROV->>DREG: status?
    DREG-->>PROV: active
    PROV-->>DEV: new operational cert (30d ± 3d)
    DEV->>DEV: store the new cert ALONGSIDE the old — do not delete
    DEV->>BRK: connect using the NEW cert
    alt new certificate works
        BRK-->>DEV: connected
        DEV->>DEV: COMMIT — now delete the old cert
        Note over DEV: commit is gated on proof of function. Deleting first<br/>and failing after is a fleet-bricking event
    else new certificate fails (clock, chain, truncated write)
        BRK-->>DEV: handshake failure
        DEV->>DEV: fall back to the OLD cert — still valid for ~10 days
        DEV->>BRK: connect with the old cert
        DEV->>AUD: (via telemetry) renewal_failure diagnostic + backoff
    end

    Note over OPS,DREG: ── a device is suspected compromised ──
    OPS->>DREG: quarantine dev-00A7F291 {reason: anomalous topic attempts}
    DREG-->>BRK: status change — disconnect NOW
    BRK->>DEV: connection closed
    DEV->>BRK: reconnect with a still-valid operational cert
    BRK->>DREG: status?
    DREG-->>BRK: quarantined
    BRK->>BRK: policy for quarantined: DENY telemetry and commands,<br/>ALLOW only firmware/${device_id}/# — so remediation<br/>remains possible without restoring capability
    BRK->>AUD: device.quarantined_connection {dev-00A7F291}
    Note over DEV,PROV: the certificate is still cryptographically valid.<br/>Revocation here is a REGISTRY decision enforced at the<br/>broker — no CRL, no OCSP, and nothing to distribute
    DEV->>PROV: renewal attempt at the next window
    PROV->>DREG: status?
    DREG-->>PROV: quarantined → REFUSE
    Note over DEV: within 30 days the operational cert expires and the<br/>device is cryptographically inert as well as policy-denied

    Note over OPS,DREG: ── end of life ──
    OPS->>DREG: decommission dev-00A7F291 {reason: replaced, WO-102}
    DREG->>AUD: device.decommissioned {device, reason, actor}
    Note over DREG: birth cert serial added to a permanent deny set.<br/>A resold or dumpster-recovered unit can never re-enrol,<br/>even though its 15-year birth certificate has not expired
```

The permanent deny set on the birth certificate serial is what makes decommissioning meaningful for hardware that physically outlives its deployment. Devices get resold, scrapped, and recovered from skips; a birth certificate valid until 2041 is a re-enrolment capability unless the registry refuses it forever.

## Code

Identity extraction at the broker — the one line that decides whether the whole design works.

```java
// ❌ WRONG — the device id is taken from the MQTT CONNECT packet's client
// identifier, which the client chooses. mTLS succeeded, so the connection is
// authenticated; the *identity used for authorization* is self-asserted.
// Any device with any valid fleet certificate can claim to be any device.
String deviceId = connectPacket.clientId();                  // client-supplied
TopicPolicy policy = policyTemplate.instantiate(deviceId);   // ...for whoever they claim

// ✅ RIGHT — identity comes from the verified certificate and nothing else.
X509Certificate peer = tlsSession.peerCertificate();         // chain already validated
DeviceId deviceId = SpiffeId.parse(peer.subjectAlternativeNames())
        .orElseThrow(() -> new AuthenticationFailedException("no device SAN"));
if (!connectPacket.clientId().equals(deviceId.value()))      // mismatch is a red flag
    audit.anomaly("client_id_mismatch", deviceId, connectPacket.clientId());
DeviceRecord rec = registry.lookup(deviceId)                 // authoritative allow-list
        .orElseThrow(() -> new AuthenticationFailedException("unknown device"));
if (rec.status() != ACTIVE) return policyFor(rec.status());   // quarantined → firmware only
TopicPolicy policy = policyTemplate.instantiate(deviceId);    // telemetry/<id>/# only
```

### What else a naive implementation gets wrong

| Mistake | Why it happens | What it costs |
|---|---|---|
| One shared credential for the whole fleet | Manufacturing is trivially simple | One resold unit yields fleet-wide impersonation, revocation becomes unavailable, and per-device authorization becomes impossible |
| Private keys generated off-device and flashed | Easier tooling, and the keys can be "backed up" | A provisioning database that is a fleet-wide compromise. On-device non-exportable generation removes the asset entirely |
| Device id taken from the connect packet | It is the obvious field | Authentication succeeds and authorization uses a self-asserted identity |
| Authenticated devices allowed any topic | Authentication feels like the hard part | One compromised unit forges telemetry for every site and reads every site's commands |
| Per-device policy rows | It seems more explicit | 400,000 policy documents to keep consistent. Template on the verified identity instead |
| One long-lived certificate for everything | Fewer moving parts | Compromise lasts fifteen years, and there is no renewal path to enforce revocation through |
| Mesh-style one-hour certificates | It works in the data centre | Any outage longer than an hour needs an out-of-band recovery path, at 400,000 units |
| Certificates all expiring together | Issued during one manufacturing run | A synchronized renewal stampede, then a synchronized fleet expiry |
| Old certificate deleted before the new one is proven | It looks like clean state management | A truncated write or a clock problem becomes a physical-intervention bricking event |
| Device does not validate the broker's certificate | "TLS is for protecting the server" | DNS manipulation on the customer's own network points the fleet at an attacker's broker |
| One root, shipped once | Ten years is a long way off | The fleet stops trusting the cloud when the root expires, and the update channel is authenticated by that same root |
| CRL or OCSP for revocation | It is the textbook mechanism | Undistributable to intermittently-connected devices. The broker chokepoint plus a registry status is both simpler and stronger |
| `manufactured` treated as `active` | One status field is simpler | Stolen inventory connects and operates |
| No decommission deny set | The device is gone | A recovered unit re-enrols on a birth certificate valid for another decade |
| Firmware version as inventory only | It is a reporting field | A known-vulnerable fleet keeps full operational capability. Make it a Policy input and quarantine to the update topic |
| Site identity encoded in the certificate | It feels like useful context | Every physical relocation becomes a PKI operation. Certificates carry identity, the registry carries mutable attributes |
| Unbounded factory issuance | Nobody thought of the line as an attacker | A compromised registrar mints unlimited valid identities, undetected |

## Tradeoffs

| Decision | Options | Position for *this* system |
|---|---|---|
| Identity granularity | Shared fleet credential / per-model / per-device | Per-device. Nothing else permits revocation, attribution, or per-device authorization |
| Key generation | Off-device and flashed / on-device in a secure element | On-device, non-exportable. The best protection for a secret is that it never exists in a second place |
| Certificate structure | One long-lived cert / birth cert + short operational cert | Two. Identity is permanent, operating capability is not |
| Operational lifetime | 1 h / 7 d / 30 d / 1 y | 30 days ± jitter, renewal at 10 days remaining. Chosen from connectivity reality, not from a security preference in the abstract |
| Renewal commit | Replace immediately / commit after a proven connection | Commit after proof, keeping the old credential until then. The alternative's failure mode is physical |
| Revocation mechanism | CRL / OCSP / registry allow-list at the broker | Registry at the broker. The one chokepoint every device must pass is always online, and nothing needs distributing |
| Quarantine behaviour | Full disconnect / deny operations, allow firmware | Deny operations, allow firmware. A quarantined device must remain remediable without regaining capability |
| Trust anchors in firmware | One root / two roots from day one | Two. Without a successor anchor, a root cutover across a fifteen-year fleet is impossible |
| CA hierarchy | Single CA / root + per-line intermediates | Root plus per-line intermediates. A manufacturing compromise is scoped to one line |
| Root custody | HSM online / offline HSM, ceremony only | Offline. The root signs intermediates a handful of times per decade |
| Server authentication | Device accepts any cert / validates chain and hostname | Validates. The customer's network is hostile by assumption |
| Authorization model | Per-device policy documents / one template on the verified identity | Template. One document, 400,000 devices, no drift |
| Mutable attributes | In the certificate / in the registry | Registry. Otherwise commissioning becomes a PKI workflow |
| Firmware version | Inventory field / Policy input | Policy input, with quarantine as a state. It is the only lever that makes a fleet-wide patch campaign enforceable |

## Interview Angle

- "How do you give a million devices identity?" is answered badly with a shared key and a note about firmware obfuscation. The expected answer is per-device keypairs generated on-device in a secure element, with a birth certificate issued against a manufacturing order.
- The blast-radius contrast is the highest-value thing to state explicitly: one shared key means one resold device compromises the fleet *and* makes revocation and per-device authorization impossible. Naming all three consequences, not just impersonation, is what distinguishes the answer.
- Expect "how do you rotate credentials on devices you cannot touch?" Two-tier certificates, device-initiated renewal well before expiry, jitter to avoid a stampede, and commit-after-proof so a failed rotation is recoverable.
- "How do you revoke one device?" The interviewer is checking whether CRLs get proposed. The strong answer identifies the broker as a mandatory chokepoint and makes revocation a registry status, with the short operational lifetime as the cryptographic backstop.
- The root-expiry question is a senior differentiator, and it is rarely volunteered: a fifteen-year fleet with a root expiring in year five is bricked, and the mitigation — ship a successor anchor with unit one — must be designed before manufacturing starts.
- Naming the topic-authorization template, and the fact that authentication without it lets one device speak for the whole fleet, shows the authorization half was not skipped.

## Key Takeaways

- A device is a workload. The mesh's mechanisms transfer: per-workload identity, mutual TLS, short-lived operating credentials, authorization at the receiving service.
- Three constraints change the parameters: a ten-to-fifteen-year lifetime, physical accessibility to attackers, and connectivity that cannot be assumed.
- A shared fleet credential is not a weaker version of per-device identity — it removes revocation and per-device authorization entirely. One unit bought on a resale site compromises everything.
- Private keys are generated on the device in a secure element and never exist elsewhere, so there is no provisioning database to leak.
- Two certificates: a 15-year birth certificate that proves identity and is used only to obtain credentials, and a 30-day operational certificate used for everything else. Identity is permanent, capability is not.
- Renewal starts at one third of the lifetime, is jittered to prevent fleet-wide stampedes, and commits only after a successful authenticated connection with the new credential — keeping the old one until then.
- Revocation is a device-registry status enforced at the broker, which every device must traverse and which is always online. CRLs and OCSP are unworkable for intermittently-connected fleets.
- Quarantine denies operation while allowing the firmware topic, so a compromised or vulnerable device stays remediable without regaining capability. Firmware version is a Policy input, not an inventory field.
- Ship two trust anchors from the first unit, keep the root offline with per-line intermediates, and have the device validate the broker's certificate — the customer's network is not trusted.
- Authorization is one policy template instantiated from the verified certificate SAN, never from a client-supplied identifier. Without it, an authenticated device can speak for the entire fleet.
- Next: [Generic Authorization Engine](../12-generic-authorization-engine/README.md) — the reusable version of the decision logic that all eleven of these systems have been implementing separately.
