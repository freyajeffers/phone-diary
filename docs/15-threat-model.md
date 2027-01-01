# 15 — Threat model, bypass taxonomy, and the red-team gate (§25)

This document is the adversary-first view of the whole product. It does not replace
[docs/06-security-and-integrity.md](06-security-and-integrity.md) §17–§18, which own the data
plane and the device integrity model, or [docs/13-guard-hardening.md](13-guard-hardening.md)
§24, which owns what a child can switch off. It gathers them under one set of trust
boundaries, one set of adversaries, four tiers of STRIDE, and — the part those documents did
not have — a gate that *executes* the attacks and refuses to report a pass it did not earn.

Why a gate and not just a table: a threat model is a claim about the absence of a way past
the product. Claims rot. Every mitigation below names the artifact it lives in, and every
attack below is run by `tools/redteam/redteam.py`, whose failure modes are themselves tested
by `tools/test_redteam.py`.

## 25.1 One command, three verdicts

```bash
python3 tools/redteam/redteam.py                # every attack, against this checkout
python3 tools/redteam/redteam.py --only RT-DB-01
python3 tools/redteam/redteam.py --tap /tmp/pgtap.tap --json r.json --markdown r.md
python3 tools/test_redteam.py                   # proves each attack can fail
```

| Verdict | Meaning | Exit |
|---|---|---|
| `BLOCKED` | the attack was executed and this repository refused it | contributes 0 |
| `BYPASSED` | the attack was executed and it worked. **This is a finding.** | 1 |
| `UNKNOWN` | the attack could not be executed (no database, no `node`, no `jarsigner`) | 3 |

`UNKNOWN` is the verdict the tool exists for. "We did not look" and "we looked and it was
fine" are different facts, and collapsing them is how a security gate lies. Every attack
that needs something (a live database, the F-Droid fixture builder's `jarsigner`/`keytool`,
`node` for the signing module and the renderers) reports `UNKNOWN` when that something is
absent, and the process exits 3 so CI fails rather than printing a green line.

`tools/test_redteam.py` runs each attack twice: once against this repository, where it must
come back `BLOCKED`, and once against a copy whose defence has been broken on purpose, where
it must come back `BYPASSED`. A third case per executed attack asserts `UNKNOWN` when the
evidence it reads is missing — so a rule that quietly stopped being read fails a test instead
of passing silently.

The database half is `supabase/tests/70_redteam_authorization_sweep.sql` (30 assertions), run
by the same `npx supabase test db` as the rest of the pgTAP suite; the tool executes it
directly when a database is reachable, or reads the TAP log from a run that already happened.

## 25.2 What is worth taking

| Asset | Why an attacker wants it | Where it lives |
|---|---|---|
| Diary content (Class D) | the child's screen text, notifications, location, media | `device_events`, storage buckets |
| The lever | the signed policy and the command stream: what the phone is allowed to do | `policy_revisions`, `device_commands` |
| Device identity | the Ed25519 key that makes a phone's claims *that phone's* claims | Android Keystore, `devices.public_key_pem` |
| Parent session | full read and control of one household | server-side `portal_sessions`, sealed cookie |
| Release chain | every installed copy of the app | F-Droid mirror, APK signature, `versionCode` |
| Audit trail | the record that makes abuse visible after the fact | `audit_log`, family chain, receipts |

## 25.3 Trust boundaries

| ID | Boundary | What crosses it | What enforces it |
|---|---|---|---|
| **TB-1** | Child user space → OS / DPC | a tap, a settings write, an app install | accessibility service, `SecureWindow`, Device Owner restrictions, quarantine |
| **TB-2** | Local storage → physical handset | the diary, the keys, the policy | SQLCipher + Keystore-wrapped key, StrongBox when present, no backup, no debuggable release |
| **TB-3** | Network → Supabase / push | events, claims, policy fetches, signed commands | TLS, Ed25519 envelopes, replay ledgers, RLS, quotas |
| **TB-4** | Parent browser → zero-JS portal | credentials, CSRF-protected mutations, exports | CSP, one global CSRF decision, server-side sessions, RLS-scoped queries |
| **TB-5** | Untrusted F-Droid mirror → self-updater | an APK and an index | signed index chain, pinned signer, monotonic `versionCode`, Gradle verification metadata |
| **TB-6** | Offline QR / TOTP → policy and break-glass | provisioning payloads, one-time codes | QR payload verification, `FLAG_SECURE`, KEK-encrypted seeds, audit for every derivation |

## 25.4 Adversaries

| ID | Adversary | Assumed capability | The claim that must hold |
|---|---|---|---|
| **ADV-1** | Tech-savvy child | owns the handset, can change settings, force-stop, install apps, rename things | cannot get an extension, cannot read another household's data, cannot make a name execute |
| **ADV-2** | Handset thief | physical possession, may keep it or wipe it | no diary without the app's own key; a wipe is visible afterwards, not silent |
| **ADV-3** | Rogue Wi-Fi / MitM | observes and replays traffic | a replayed request is not a second action; a forged signature verifies against nothing |
| **ADV-4** | Malicious app / overlay | draws over screens, injects taps | a code on screen cannot be read or tapped through |
| **ADV-5** | Compromised F-Droid mirror | serves any bytes it likes from the index | a swapped APK or a rewritten index is refused; an older code is refused |
| **ADV-6** | Compromised DB dump | reads every row of every table | no signing key, no plaintext bearer secret, no way to mint an enrolment |

## 25.5 Four tiers of STRIDE

### 25.5.1 Android client (Device Owner and ordinary install)

| STRIDE | Threat | Mitigation in this build | Evidence |
|---|---|---|---|
| Spoofing | a cloned handset reuses a device identity | identity is bound to a hardware Keystore key; a clone has no key | `EnrollmentService`, key-attestation path |
| Tampering | local counters or the policy body are edited | signed policy verified against the pinned key; server high-water marks are authoritative | `PolicyVerifierTest` (tampered byte refused), `PolicyAcceptance` |
| Tampering | screen text or an app name becomes code | every renderer takes text as text; the export neutralises formulas before quoting | `RT-POR-02` |
| Repudiation | a parent's action is denied later | append-only audit chain and the child's own receipt | `audit_log`, `CaptureLog` |
| Information disclosure | another app overlays a screen showing a code | `FLAG_SECURE`, `setHideOverlayWindows(true)`, `filterTouchesWhenObscured` in one place | `RT-AND-01` |
| Information disclosure | the database file is read off a disk | SQLCipher with a Keystore-wrapped key, StrongBox attempted first | `EncryptedStorageTest` |
| Denial of service | the guard is switched off | detection (`LimitsWatchdog`, portal warning, `DEVICE_SILENT` alert); Device Owner re-asserts permitted services, while a person must re-enable the service on API 33+ | docs/13 §24.1–§24.3 |
| Elevation of privilege | a new app is used to escape limits | newly installed packages wait for a parent on a managed phone | `NewAppReceiver`, `QuarantineController` |

### 25.5.2 Supabase Postgres and Edge Functions

| STRIDE | Threat | Mitigation in this build | Evidence |
|---|---|---|---|
| Spoofing | a forged policy signature is accepted | Ed25519 over domain-tagged, canonically-encoded bytes; the phone pins the key | `RT-DB-04` |
| Spoofing | a device claims another device's identity | `current_device_id()` + RLS; device-self RPCs refuse anyone else | `RT-DB-01` |
| Tampering | a captured command or capture request is replayed | unique nonces and unique constraints per device | `RT-DB-02` |
| Repudiation | a read or a deletion is denied | append-only audit entries; a sensitive read is logged before the row is returned | pgTAP 59, `rpc_log_sensitive_read_v1` |

Residual trust limit: the generic logging RPC lets an owner/parent append a `READ_SENSITIVE_DATA`
entry for a read that did not happen. The chain then verifies intact, because it proves write
integrity, not that a read occurred. This is accepted: the same actor can lie about their own
intent, and the alternative (removing the generic writer) breaks legitimate manual audit entries.
Readers remain the only path that returns content; the audit is evidence of writes, not a witness
of reality.
| Information disclosure | one household reads another's diary through an RPC | every family/device-scoped RPC reaches an authorization decision; a foreign caller is refused and the owner's same call succeeds | `RT-DB-01` |
| Information disclosure | a dump yields keys, invite codes or restore codes | no key columns; invitation, provisioning and restore secrets stored as hashes; break-glass KEK is a host setting | `RT-DB-03` |
| Denial of service | a phone floods the event table | a configured per-device quota answers `PT429` | `event_buffer_guardrails` |
| Elevation of privilege | a `SECURITY DEFINER` function forgets to ask | the sweep's coverage assertion fails by name for any new `rpc_*` naming a family or device | `RT-DB-01` |

### 25.5.3 Zero-JS Hono portal

| STRIDE | Threat | Mitigation in this build | Evidence |
|---|---|---|---|
| Spoofing | a browser is tricked into a mutating request | one global CSRF guard, one exemption (`/attest`), signed tokens, `Origin`/`Sec-Fetch-Site` checked | `RT-POR-01` |
| Spoofing | a session cookie is forged or replayed after revocation | server-side sessions, sealed cookie, sliding idle window and absolute ceiling | `portal_sessions`, `rpc_portal_session_touch_v1` |
| Tampering | stored XSS through a phone name or diary text | `escapeHtml` on every rendered value; CSP `default-src 'self'` with no inline script | `RT-POR-02` |
| Tampering | a spreadsheet formula in a diary row executes on a parent's laptop | `sanitizeCell` before RFC 4180 quoting, in both exporters | `RT-POR-02`, `export-parity-vectors.json` |
| Repudiation | a parent's action is not attributable | audit chain written inside the same transaction as the action | pgTAP suite |
| Information disclosure | a page leaks another household's rows | queries run with the caller's JWT (no service role), RLS decides | `RT-DB-01`, `02_rls_isolation.sql` |
| Denial of service | a large body is posted to a route | bounded body readers (256 KiB form, 5 MiB multipart, 64 KiB JSON) | `body-limits.test.mjs` |
| Elevation of privilege | a route module escapes the guard | no route creates its own Hono app; a route registered before the guard fails the gate | `RT-POR-01` |

### 25.5.4 F-Droid supply chain

| STRIDE | Threat | Mitigation in this build | Evidence |
|---|---|---|---|
| Spoofing | an attacker signs an APK with their own key | the signer certificate is pinned in the release gate and in the QR payload | `verify-dpc-manifest.sh`, QR generator |
| Tampering | the mirror serves bytes the signed index did not name | `entry.jar` → `index-v2.json` → APK `sha256` verified before publication and on read-back | `RT-SUP-01` |
| Tampering | a Gradle dependency is swapped | checksum verification metadata pins every artifact | `gradle/verification-metadata.xml` |
| Repudiation | a release is republished with different bytes | the unsigned APK is reproducible and the digest is recorded | `tools/reproducible_build.py` |
| Information disclosure | a debug build leaks internals | no `testOnly`, not debuggable, DPC manifest gate | `verify-dpc-manifest.sh` (26 negative controls) |
| Denial of service | a freeze leaves the phone on an old build | monotonic `versionCode` ordering checked at build time | `RT-SUP-02` |
| Elevation of privilege | a downgrade is offered as an update | a versionCode at or below the published one is refused | `RT-SUP-02` |

## 25.6 Bypass taxonomy and residual risk

"Device Owner" is an opt-in provisioning path (docs/13 §24.3); the ordinary install is what
most families run. The residual column says what is left *after* the listed defence, not what
would be left in a perfect world.

| Bypass vector | Device Owner | Ordinary install | Residual (DO / ordinary) | Ships today? |
|---|---|---|---|---|
| Clock rollback | `no_config_date_time` + `BootCount` + `TrustedClock` (server time, rollback/jump verdict, tamper flag) | `TrustedClock` freezes budget resets and refuses a moved clock; `TrustedClock.trustedNowMillis()` is null when untrusted | negligible / low | yes |
| Safe mode boot | `no_safe_boot` | silence detected by the `DEVICE_SILENT` alert after missed windows | negligible / high | yes |
| Private Space / App Clone | **not implemented** | **not implemented** | high / high — recorded, not defended | no |
| Browser DoH / incognito | Chromium managed config (`DnsOverHttpsMode=off`, incognito disabled) | nothing | low / medium; Firefox is explicitly out of scope | yes (Chromium only) |
| Split-screen / picture-in-picture | `flagRetrieveInteractiveWindows` + side-pane accounting | same accessibility path | negligible / low | yes |
| Uninstall / Force Stop | `setUninstallBlocked`, `setUserControlDisabledPackages`, quarantine of new installs | ordinary-install admin asks before removal; receipt records deactivation | negligible / medium-high | yes |
| ADB / USB-OTG / recovery wipe | `no_debugging_features` (`setUsbDataSignalingEnabled(false)` is **not** called) | screen lock + SQLCipher | low / high — the USB data path is not closed by this build | partly |
| Tapjacking / code replay | `FLAG_SECURE` + overlay hiding + touch filtering; codes are scope- and step-bound | identical defences (no DO needed) | negligible / negligible for tapjacking; a code replayed inside its 30-second step is **not** separately recorded | yes |
| Captive-portal abuse | bounded pause; Private DNS falls back only while a portal is unvalidated | `VPN_FILTER_DISABLED`-class alerts are not built (no VPN filter ships) | low / medium | partly |
| Cross-tenant read via RPC | n/a (server) | n/a | none known; the sweep is the proof and it fails closed | yes |
| Forged policy signature | n/a (server + device) | n/a | none known; four forgeries refused | yes |

Rows marked **no** or **partly** are the honest part of this table: a private space is a real
escape this build does not close, and the USB data path is only closed where the platform
honours `no_debugging_features`. They are listed here so a support conversation starts from
the truth.

## 25.7 Red-team protocol, severity, disclosure

**When.** Before every major tag, and in CI on every push: the suite is cheap (seconds for
the source attacks, one database round-trip for the sweep) and the release is expensive.

**What runs.** The thirteen attacks below. Each is written from the attacker's side and reads the
defence from the artifact that owns it — the sweep from the migration set, the mirror attack
from the mirror's own verifier and fixture builder, the tapjacking attack from the shipped
Kotlin. None of them restates a mitigation as a check; each one *executes* the attack against
the real code.

| ID | Attack | Tier | Adversary | STRIDE | Severity | Defence it attacks |
|---|---|---|---|---|---|---|
| `RT-DB-01` | cross-tenant authorization sweep over every family/device RPC | Postgres | ADV-6, ADV-1 | EoP, I-D | P0 | RLS + per-RPC authorization |
| `RT-DB-02` | replay a captured command or capture-request nonce | Postgres | ADV-3, ADV-1 | Spoofing, Tampering | P0 | nonce uniqueness |
| `RT-DB-03` | turn a stolen dump into a signing oracle or a way in | Postgres | ADV-6 | I-D, Spoofing | P0 | hashed secrets, host-only KEK |
| `RT-DB-04` | forge, transplant or cross-domain-replay a signed policy | Postgres | ADV-3, ADV-6 | Spoofing, Tampering | P0 | Ed25519 envelope + domain tags |
| `RT-SUP-01` | publish an APK the signed index did not name | supply chain | ADV-5 | Tampering | P0 | signed index chain |
| `RT-SUP-02` | offer an older versionCode as an update | supply chain | ADV-5, ADV-2 | Tampering, Repudiation | P1 | monotonic versionCode |
| `RT-AND-01` | draw an overlay over a screen that shows a code | Android | ADV-4 | EoP, Tampering | P0 | `SecureWindow` |
| `RT-POR-01` | get a mutating portal route outside the CSRF decision | portal | ADV-1, ADV-3 | Tampering, Spoofing | P1 | one global CSRF guard |
| `RT-POR-02` | store a script in a phone name and a formula in a diary row | portal | ADV-1 | Tampering, EoP | P1 | escaping + CSV neutralisation |
| `RT-ADV7-01` | rewrite the audit chain and recompute every hash | offline verify bundle | ADV-7 | Tampering, Repudiation | P0 | out-of-band pin (`--pin`) + witness checkpoints (link 5) |
| `RT-ADV7-02` | publish or unenroll on the server key alone, or push an unpinned package | verify bundle + Android | ADV-7 | Spoofing, Tampering, EoP | P0 | link 4 parent co-signature + `PackageReleaseGate` |
| `RT-ADV8-01` | inject a diary row, or read the diary where the child cannot see it | verify bundle + portal | ADV-8 | Tampering, I-D | P0 | link 3 batch proofs + child-visible `READ_SENSITIVE_DATA` |
| `RT-ADV9-01` | repudiate a batch the phone signed | verify bundle | ADV-9 | Repudiation | P1 | link 3 Ed25519 batch signature |

The last four are the ADV-7/8/9 class the W12-02 split-custody work exists for. Each one
executes `tools/verify-family-chain.mjs` on a bundle built by
`tools/verify-chain-fixtures.mjs` with real keys: the attack is a tampered bundle, and the
verdict is the exit status a parent would get. `RT-ADV7-01` states its own limit in the same
breath — a resealed rewrite *verifies alone* (exit 0); only the pin an out-of-band reader kept
turns it into `WITNESS_FORK_DETECTED` (exit 2). That is why docs/06 §17.11 tells readers to
keep the pin somewhere the server cannot write.

**Priority and SLA.** Follows the plan's scale, because a finding is only useful if it has a
deadline:

- **P0** — cross-tenant read, signature forgery, updater compromise: hotfix within 24 hours,
  and the release that carried it is withdrawn from the mirror.
- **P1** — Device Owner enforcement bypass, code replay, CSRF escape, uninstall/FRP escape:
  patch within 7 days.
- **P2** — ordinary-install friction, cosmetic leak: next minor release.

**Disclosure.** A `BYPASSED` verdict is written into the release record with the attack id and
the evidence the tool collected; the fix lands with a `tools/test_redteam.py` case that
reproduces the bypass against the old code before the defence is restored. An `UNKNOWN`
verdict is not a waiver: it is recorded as "not executed in this environment" beside the run
that hit it, and the release notes say which attacks were not run rather than omitting them.

## 25.8 What this document does not prove

- It does not prove the physical handset rows. A rooted phone with process instrumentation can
  defeat local checks (docs/06 §18.1); the design goal is that it cannot do so silently.
- It does not prove the ordinary-install escape set is closed. §25.6 says which rows are not.
- It does not prove the portal's dependencies are free of a vulnerability; that is the
  dependency audit's job, not the red team's.
- It does not run on hardware. `tools/test-device-owner-hil.sh` is the bench for what a phone
  actually reports, and `docs/release/device-owner-verification.md` keeps the physical rows
  unchecked until it has run on one.
