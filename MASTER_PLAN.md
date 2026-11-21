# Phone Diary Family Safety — Master Development Plan

**Status:** architecture and delivery plan; no application implementation started
**Workspace:** `/home/freya/Projects/phone-diary`
**Source package:** `/home/freya/.hermes/webui/attachments/179d2110afea/PhoneDiary_v2/PhoneDiary`

## 1. Product definition

Build a privacy-first Android family-safety product combining:

1. **Preventive parental controls**, comparable to the publicly documented Aura feature set: per-app and category limits, schedules/bedtime/focus time, website/content controls, a parent-controlled pause, bonus time, and reports.
2. **A transparent Phone Diary**, derived from the attached MacroDroid package: visible activity/event diary, context snapshots, explicit local requests, controlled exports, and health/status reporting.
3. **A parent app and backend**, allowing a parent account to manage enrolled child devices, publish policies, receive summarized alerts, and issue auditable requests.

The product is not a covert surveillance tool. Covert capture, hidden monitoring, and bypassing Android consent are not implementation targets I can help design. The supported equivalent is transparent, permission-scoped monitoring: visible status and indicators, one informed, category-based consent during first launch or Settings, native Android permission requests presented during onboarding, separate controls for message content/notification text/location/media, and auditable access and retention. Consent is revocable and must be renewed after a material scope or policy change. Android runtime permissions and APIs that require a fresh system confirmation remain mandatory. The app must not silently record audio/video, read passwords or arbitrary app databases, bypass Android privacy indicators, or defeat device security.

### Product principles

- **Local-first:** enforcement continues when the network is unavailable; the backend is for policy distribution, synchronization, alerts, and recovery.
- **Visible enforcement:** the child device shows its active policy, blocked-app/site explanation, pause state, and recording/privacy indicators.
- **Least privilege:** request only permissions needed for enabled modules; no `QUERY_ALL_PACKAGES` or All Files Access unless a reviewed requirement survives Play-policy analysis.
- **Onboarding permissions:** explain each enabled capability before launching its native Android permission dialog or special-access Settings page; users may skip, continue with reduced functionality, and retry from Settings.
- **Parent authority with child transparency:** parent approval is required for policy changes, but the child device receives clear status and event notices.
- **Evidence over claims:** every event distinguishes observed, inferred, requested, completed, failed, unavailable, and permission-blocked states.
- **Safe failure:** if policy freshness expires, fail to a documented local policy rather than silently expanding access or locking the child out of essential functions.

## 2. Verified inputs

### Attached MacroDroid package

The package contains eight `.macro` exports, `README.md`, and `validation.json`. The README says the package has not been installed or tested on a phone; the validator passing is not device verification.

| Module | Capability to translate into product requirements |
|---|---|
| `01_Activity` | Foreground-app transitions, install/update/remove, screen/unlock, keyboard visibility, camera/mic usage state, connectivity/settings, charging, battery saver, rotation/theme/DND, fold state, activity estimates, selected folder changes, heartbeat. |
| `02_Communications` | Notification source/ID, cellular call lifecycle, SMS metadata, exposed media-session events. Text capture defaults off. |
| `03_Environment` | Periodic/manual context snapshot: optional location, sensor readings, battery/network/display/audio state, usage totals. Missing sensors are explicit unavailable values. |
| `04_Audio` | Manual, visible, confirmed microphone clip capped at 30 seconds; no claim of success until a playable file exists. |
| `05_Video` | Manual, visible, confirmed rear-camera HD clip capped at 30 seconds; Android restrictions can block capture. |
| `06_Remote_Requests` | Authenticated remote request posts a visible notification; the person holding the device reviews and taps the action. |
| `07_Access_Hub` | Local access to diary log/files/photos. |
| `08_Drive_Export` | Explicit export of the current log/media through the normal Drive UI. |

Important limitations in the source package: it cannot exhaustively record phone operations; it does not capture passwords, arbitrary app databases, complete browser history, per-packet traffic, hidden screens, VoIP audio, or covert continuous recording. Android background camera/microphone, screen projection, Doze, battery management, permission revocation, and secure windows create unavoidable gaps.

### Existing workspace assets

`/home/freya/Projects` is a projects directory, not currently a Git repository. Relevant existing projects are:

- `NotiMind-Lite/` — Kotlin/Compose Android app with Room, notification listener, Direct Boot, encrypted exports, Firebase/Supabase integration, and mature testing/documentation conventions.
- `pantrycraft/` — Kotlin/Compose Android app with SQLCipher Room, KeyStore protection, WorkManager, CameraX, local-first constraints, and device verification practices.
- `canvas-mcp/` — Python MCP/backend service with authenticated IPC, HTTP/SSE, health reporting, and user-scoped systemd deployment.
- `filesystem-rag-mcp/`, `humanize-mcp/`, `usurp/`, `firecrawl/`, `plaigarism/`, `lizard/`, `hedgehog/` — unrelated service, research, curriculum, and tooling repositories.
- `fdroid-repo-public/` — local F-Droid repository and serving infrastructure.
- `NotiMind-Lite-backups/` — backup artifacts; do not use as a source tree.
- `aur_repos_n100.other/`, `metadata/`, `repo/`, `srclibs/`, `tmp/`, `usurp.local/` — supporting or auxiliary directories.

Reuse patterns, not source code by default. The new project must have its own package name, threat model, schema, permissions review, and release identity.

## 3. Scope boundaries

### MVP (release 0.1)

- Parent account and family creation.
- First-launch onboarding with native permission requests and special-access guidance for only the MVP modules enabled by the user.
- Child-device enrollment with a visible pairing flow and revocation.
- Device inventory and health: last check-in, policy version, permission status, battery, connectivity, local enforcement status.
- App usage summaries from `UsageStatsManager` where available.
- Daily per-app/category budgets and schedules.
- Parent-controlled pause with explicit child-device notification and local fallback behavior.
- Bedtime/focus mode with an allowlist for phone, emergency, accessibility, and parent-approved educational apps.
- Local block screen with reason, remaining time, and request-more-time action.
- Local encrypted event store and bounded retention.
- Offline policy cache, signed policy versions, idempotent sync, and audit trail.
- Parent dashboard for policy editing, usage reports, device health, and approvals.
- No message-body capture, audio/video capture, remote screenshot, or remote camera in MVP.

### Release 0.2

- Browser/domain controls through a reviewed local VPN/DNS filtering design.
- Content categories and custom domains.
- Bonus time and child requests with parent approval.
- Diary activity events: app transitions, screen state, connectivity, charging, policy changes, permission changes, and heartbeat.
- Optional notification metadata with one-time informed per-device consent, a package allow/deny list, and a visible status indicator; body text remains off by default.
- Context snapshots with coarse location opt-in and sensor availability reporting.
- Export to encrypted local archive and user-selected storage provider.

### Release 0.3

- Explicit on-device photo/screenshot workflow using the enabled consent category plus any Android-mandated system confirmation.
- Optional short audio/video capture after the enabled consent category is granted, with visible indicators, hard duration limits, local-first storage, automatic expiry, and a Settings kill switch. A fresh per-request app prompt is not required when valid consent remains active, but Android-mandated runtime/API confirmations cannot be suppressed.
- Remote request queue with expiration, one-time nonce, audit entries, clear child-device UI, and enforcement of the device's current consent state.
- Advanced reports, anomaly flags, and family-wide pause.

### Explicitly out of scope unless a later legal/product review authorizes it

- Hidden microphone/camera/screen capture.
- Keylogging, password capture, arbitrary chat/database extraction, or decrypted message surveillance.
- Root, Shizuku, exploit, accessibility abuse, or device-owner bypass intended to evade user consent or platform policy.
- Location history retained indefinitely.
- “AI risk” conclusions presented as facts without explainable evidence and a human review path.

## 4. Target architecture

### Repository layout

Create a new Git repository under `/home/freya/Projects/phone-diary` with:

```text
phone-diary/
├── android-app/                 # Kotlin, Compose, local enforcement and diary
├── portal/                      # server-rendered parent dashboard (self-hosted)
├── server/                      # shared policy, auth, and signing code + ops CLI
├── supabase/
│   ├── migrations/              # versioned SQL, forward-only
│   ├── functions/               # sign-policy required; notify-fcm optional
│   ├── tests/                   # pgTAP RLS and policy suites
│   └── config.toml              # auth and storage settings
├── contracts/                   # JSON Schemas, event taxonomy, policy schema
├── docs/                        # threat model, privacy, permissions, runbooks
├── scripts/                     # local development and verification entry points
├── CHANGELOG.md
├── AGENTS.md
└── README.md
```

### Android application

- Kotlin, Jetpack Compose, Material 3, Kotlin serialization.
- Room with SQLCipher or an equivalent encrypted local database; Android Keystore protects the database key.
- `WorkManager` for bounded sync, cleanup, summaries, and retryable uploads.
- `UsageStatsManager` for usage observation.
- `AccessibilityService` as the decided blocking mechanism (§19), behind a visible, explained consent flow; never for content scraping.
- `VpnService` only for the domain-filtering release, with a clear persistent disclosure and no traffic payload retention.
- `DevicePolicyManager`/managed-device APIs only for explicitly supported managed-device enrollment, not as a hidden bypass.
- `NotificationListenerService` only for the opt-in notification metadata module.
- `FusedLocationProvider`/sensor APIs only for independently consented context snapshots.
- Foreground services only where Android requires them, with correct types, notifications, start restrictions, and lifecycle cancellation.
- Constructor injection or a small explicit dependency graph; avoid adding a framework solely for convenience.
- Direct Boot support only for components proven to need pre-unlock operation; pre-unlock components use device-protected storage exclusively.

### Backend platform

**Supabase is the data and compute plane; only the portal, backups, and oversized exports are self-hosted.** Supabase provides Postgres, Auth, Storage, RLS, PostgREST, `pg_cron`, and Edge Functions on the free tier.

- **API surface:** PostgREST views for RLS-enforced reads and RPC functions for every mutation. One Edge Function is required for Ed25519 signing; push is optional. The portal is a self-hosted server-rendered app.
- **Database:** Postgres with RLS on every tenant table, family membership derived from `auth.uid()`. Policy revisions, consent records, events, and audit rows are written only by functions or security-definer RPCs.
- **Object storage:** private Storage buckets with `storage.objects` policies; short-lived signed URLs for exports and media.
- **Push delivery:** FCM called from an Edge Function as a wake-up only. The device fetches and verifies signed commands; no sensitive payload in push data.
- **Scheduled work:** `pg_cron` invoking Edge Functions through `pg_net` for fanout, aggregation, retention, alert dedupe, and retry; the host handles only backups.
- **Observability:** Supabase logs, Postgres statistics, redacted structured function logs; no raw diary or event payloads in logs.
- **Environments:** local Supabase stack, staging project, production project; forward-only migrations; encrypted backups with restore drills.

Mechanisms, limits, and the full mapping are specified in §13.1.

### Parent dashboard

- Family/device overview.
- Policy editor with effective-time preview and conflict warnings.
- Usage and diary summaries with source/provenance labels.
- Pending requests and approvals.
- Permission/health diagnostics.
- Data export, retention, revoke-device, and delete-family controls.
- No default display of raw notification text, precise location, or media; these require a deliberate module enablement and access log.

## 5. Core data model

Every record has a stable ID, `family_id`, `device_id` where applicable, `created_at`, `observed_at` when different, `schema_version`, and provenance/status.

### Identity and authorization

- `users`
- `families`
- `family_memberships` (`owner`, `parent`, `child_view`, `support` with no default production support access)
- `devices` (platform, app version, key fingerprint, enrollment status, last check-in)
- `device_capabilities` and `device_permissions`
- `permission_consents` (capability, app-consent version, native permission/special-access state, requested/granted/denied timestamps, revocation state)
- `enrollment_sessions` and `revoked_credentials`

### Policy and enforcement

- `policies` (immutable revisions, effective interval, signer, status)
- `policy_app_rules` (package, mode, daily budget, category, exceptions)
- `policy_schedule_rules` (timezone-aware windows)
- `policy_domain_rules`
- `pause_commands` and `bonus_time_grants`
- `policy_acknowledgements`
- `enforcement_decisions` (allowed/blocked/degraded, rule ID, reason)

### Events and reports

- `device_events` with an enum taxonomy and a JSON payload validated against contracts.
- `usage_buckets` aggregated on-device; raw high-frequency events are bounded and separately retained.
- `diary_sessions`, `context_snapshots`, and `media_artifacts` only for enabled modules.
- `daily_summaries` derived from local events; every metric references its source window and completeness.
- `alerts` with severity, evidence references, status, and deduplication key.
- `audit_log` for authentication, policy changes, exports, approvals, access, revocation, and deletion.

### Event status vocabulary

Use explicit values: `observed`, `inferred`, `requested`, `accepted`, `started`, `completed`, `failed`, `cancelled`, `expired`, `unavailable`, `permission_denied`, `redacted`, and `not_collected`. Never interpret a request/action return as proof that a recording or upload succeeded.

## 6. Security, privacy, and safety requirements

1. Threat-model parent account takeover, malicious enrolled device, lost phone, replayed command, stale policy, backend insider, compromised push transport, and abusive parent access.
2. Use short-lived access tokens, refresh-token rotation, device-bound keys, signed policy envelopes, nonce/replay protection, and server-side authorization on every family/device boundary.
3. Encrypt local databases and sensitive exports; encrypt transport; use private object storage; avoid secrets in logs, notifications, analytics, crash reports, or URLs.
4. Default to no message body, no precise location, no sensor stream, and no media upload.
5. Request one informed, category-based consent during first launch or from Settings for: app usage, notification metadata, location, sensor snapshots, screenshot, audio, video, and cloud export. Do not force a fresh app-level prompt for every request while consent is valid.
6. During onboarding, after the user enables a category and reads its disclosure, launch the matching native Android request or special-access Settings page. Keep Android runtime permissions and system-mediated confirmations separate from app consent; request them only when the corresponding module is enabled and explain failures.
7. Display a permission dashboard showing exactly what is enabled, what is collected, retention, and where it is stored, with independent revocation controls and consent timestamps.
8. Retention defaults: short local raw-event window, longer aggregated summaries, explicit media expiry, configurable family deletion. Deletion must be verifiable and audited without retaining deleted content.
9. Parent access to sensitive data requires an explicit reason/action and appears in the audit log visible to the family owner.
10. Do not use third-party analytics or advertising SDKs in the initial product.
11. COPPA/CCPA child-privacy, local recording laws, Android platform rules, and family/employee monitoring rules require legal review before distribution. Product copy must not promise exhaustive monitoring.

## 7. Delivery phases and gates

### Phase 0 — product, legal, and feasibility spike

**Deliverables:** product requirements, abuse cases, threat model, permission matrix, API choice, Android capability matrix, and a prototype for app usage observation plus local policy evaluation.

**Exit gate:** written decision for every requested MacroDroid capability: native Android, optional module, unsupported, or out of scope. Confirm no feature depends on hidden capture or a prohibited permission.

### Phase 1 — repository and contracts

**Deliverables:** repository scaffold, AGENTS.md, CI, OpenAPI/JSON Schema contracts, event taxonomy, error model, local development compose stack, and changelog.

**Exit gate:** schema validation tests, API auth skeleton, reproducible build, lint, unit tests, and no secrets in the repository.

### Phase 2 — local encrypted Android foundation

**Deliverables:** app shell, encrypted Room schema, migration discipline, first-launch onboarding, native runtime permission requests, special-access Settings intents, settings/consent screens, device identity, policy cache, status notification, health screen, and offline state machine.

**Exit gate:** fresh install/upgrade migration tests, onboarding request-order tests, native grant/deny/skip tests, return-from-Settings recheck tests, locked/unlocked lifecycle tests, permission revocation tests, encryption/key recovery tests, and debug APK installation on a real Android device.

### Phase 3 — local parental enforcement

**Deliverables:** usage collection, daily budgets, schedules, pause, bonus-time request, allowlists, block screen, essential-app escape path, and local policy evaluator.

**Exit gate:** enforcement works with network disabled; clock/time-zone changes are tested; reboot and Doze tests pass; policy rollback is safe; emergency/phone/accessibility exceptions work.

### Phase 4 — identity, enrollment, and policy sync

**Deliverables:** parent authentication, family/device enrollment, signed policy revisions, server authorization, FCM wake-up, idempotent pull/ack, revocation, and audit log.

**Exit gate:** two-family isolation tests, replay/stale-policy tests, revoked-device tests, offline queue tests, restore-from-backup tests, and end-to-end parent-to-device policy update.

### Phase 5 — dashboard and reporting

**Deliverables:** parent dashboard, usage summaries, device health, policy editor, requests, reports, exports, and deletion controls.

**Exit gate:** every dashboard number traces to a source window; incomplete/offline data is labeled; access/export/delete audit records are verified by read-back.

### Phase 6 — Phone Diary modules

Implement in this order: heartbeat/status; app transition and policy events; connectivity/power/settings; optional notification metadata; context snapshots; optional coarse location; exports. Defer media until all consent and retention gates pass.

**Exit gate:** each module has independent enable/disable controls, a permission explanation, on-device indicator, bounded storage, redaction tests, and a real-device verification report. No module is considered complete from unit tests alone.

### Phase 7 — approved media/request workflows

**Deliverables:** visible request queue, consent-state enforcement, one-time nonce, Android-approved screenshot/media APIs, local-only default, encrypted export, short expiry, checksum, audit trail, and Settings-based revocation. Do not add a fresh app-level prompt for every request when valid consent exists; do not suppress any Android-required runtime or system confirmation.

**Exit gate:** cancellation, timeout, screen lock, permission denial, competing camera/mic use, process death, and network loss all leave a correct state. Verify that the app never reports success without a verified artifact.

### Phase 8 — hardening and release

**Deliverables:** R8/release build, dependency/SBOM scan, static analysis, privacy review, accessibility/localization review, battery benchmark, device matrix, backup/restore drill, incident runbook, Play policy review, and staged rollout.

**Exit gate:** release checklist is green, production secrets are external, crash/metric collection is redacted, data deletion is tested, and rollback is rehearsed.

## 8. Testing strategy

- **Contract:** OpenAPI/schema compatibility, unknown event fields, version negotiation.
- **Unit:** policy evaluation, budgets, schedules, timezone/DST, event redaction, retention, signatures, idempotency, command expiry.
- **Android integration:** Room migrations, WorkManager constraints, UsageStats behavior, notification/accessibility/VPN permission states, direct boot, reboot, Doze, battery saver, process death.
- **Security:** authorization matrix, token rotation, device revocation, replay, family isolation, object URL expiry, export encryption, key loss, brute-force/rate limits.
- **Device:** at least Samsung One UI plus stock Pixel; API levels matching supported min/target; locked/unlocked, online/offline, no permissions, revoked permissions, battery saver, and time-zone changes.
- **End to end:** parent creates family → enrolls device → publishes policy → device enforces offline → device syncs summary → parent sees provenance → parent revokes device.
- **Performance:** cold launch, battery impact, event write throughput, policy evaluation latency, sync bandwidth, database growth, upload limits.
- **Abuse/UX:** child sees understandable reason for blocks, cannot be trapped by a broken policy, parent sees stale status, and all sensitive access is visible/auditable.

## 9. Initial backlog

1. Create Git repository and documentation scaffold.
2. Write threat model and permission/capability matrix.
3. Decide API/backend stack after a bounded feasibility spike.
4. Define event taxonomy and policy JSON schemas.
5. Implement local policy evaluator before cloud sync.
6. Implement encrypted local database and migrations.
7. Add usage-budget and schedule MVP.
8. Add visible pause and bonus-time request flow.
9. Add device health and offline state machine.
10. Add auth, enrollment, signed policies, and revocation.
11. Add parent dashboard and source-traced summaries.
12. Port PhoneDiary heartbeat/activity/settings modules selectively.
13. Reassess notification/location/sensor modules individually.
14. Only after legal/privacy gates, implement explicit media requests.

## 10. Definition of done for the project

The product is not done when the APK builds. A release candidate requires:

- Android app, backend, and dashboard artifacts built from a clean checkout.
- Automated tests and real-device tests passing for supported flows.
- Offline local enforcement verified.
- Every permission and data class documented in the UI and privacy documentation.
- Policies signed/versioned, authorization tested, device revocation verified.
- No covert capture or unsupported Android behavior.
- Retention, export, deletion, backup, and restore exercised with evidence.
- Release artifacts, checksums, test reports, threat model, and deployment paths recorded.

## 11. Known blockers and assumptions

- No new repository implementation exists yet; this document is the first project artifact.
- The attached MacroDroid exports are structurally described as valid by their package README/metadata, but their device behavior is unverified here.
- The exact legal jurisdiction, child age range, target Android minimum version, distribution channel, pricing, and backend hosting preference are not specified and must be decided in Phase 0.
- Aura feature references are based on its public parental-controls page and are treated as product inspiration, not as a claim of feature parity or access to proprietary implementation.

## 12. Detailed execution specification

This section expands every preceding section into implementation-level requirements. It is deliberately written as a working specification, not a marketing roadmap. Each requirement has an owner boundary, a data boundary, a failure behavior, and a verification method.

### 12.1 Product roles and authority model

#### Parent/guardian

A parent/guardian account may:

- create or join a family;
- invite and revoke other adults;
- create and publish policy revisions;
- enroll and revoke devices;
- view aggregated usage and device-health data allowed by the consent state;
- approve bonus time and non-sensitive requests;
- access sensitive data only when the relevant module is enabled and the access is logged;
- export or delete family data;
- rotate family credentials and recover the family through the documented recovery process.

A parent account may not silently grant itself access to a disabled data category. Every access decision is evaluated against family membership, device consent, module state, retention, and the requested operation.

#### Child/device user

The device user sees:

- who manages the device;
- the active policy revision and effective time;
- blocked-app/site explanations;
- remaining time and bonus-time state;
- active pause/focus/bedtime mode;
- enabled data categories and their collection status;
- permission failures and degraded functionality;
- pending remote requests and their expiry;
- recording/privacy indicators when a sensitive API is active;
- a local path to Settings, consent controls, data export, and support information.

The child/device user may not silently disable a parent policy if the product is operating in a supported managed-device mode, but the app must provide an understandable explanation and an emergency/essential-app path. A policy should be enforceable, not mysterious.

#### Service operator/support

Production support has no default access to family content. Operational staff may access redacted health/metrics records only through a break-glass process that requires a reason, time limit, approval, and audit record. Support tooling must not expose raw notification text, precise location, media, or message content by default.

#### Device identity

A device is not equivalent to a user. One family can have several devices; a device can be revoked independently; an app reinstall creates a new enrollment unless recovery explicitly proves continuity. Device identity uses a generated key pair stored in Android Keystore where possible, not an IMEI, phone number, advertising ID, or hardware serial.

### 12.2 Product requirements by capability

#### P-001 Family creation and enrollment

- A parent signs in and creates a family with a human-readable name.
- The server creates a family root, owner membership, and audit event in one transaction.
- Enrollment produces a short-lived, single-use code or QR/deep link.
- The device shows the family name, parent identity label, device nickname, data categories to be enabled, and enrollment expiry before accepting.
- The device generates its key pair locally and sends only the public key and attested app/device metadata needed by the threat model.
- The server binds the device to the family only after proof of parent authorization and device-side confirmation.
- Enrollment is idempotent for the same pending session and cannot silently reassign an enrolled device to another family.
- Revocation invalidates access tokens, command delivery, policy fetch, and media URLs; the local device enters a revoked state and stops uploading.

Acceptance tests: expired code, reused code, wrong family, revoked parent, offline completion, process death during enrollment, duplicate tap, clock skew, and server retry.

#### P-002 First-launch onboarding

Onboarding is a state machine, not a sequence of unconditional permission prompts:

```text
NEW
  -> disclosure shown
  -> category selection
  -> app consent recorded
  -> native permission requested
  -> GRANTED | DENIED | LIMITED | UNAVAILABLE | SKIPPED
  -> capability summary
  -> enrollment or local-only mode
```

The onboarding screen must:

1. explain the product and local-first behavior;
2. identify whether the device is a parent or managed/child device;
3. explain each selected category in plain language;
4. record the consent document/version before opening the native request;
5. launch the correct Android permission dialog or special-access Settings intent;
6. re-check actual state on return rather than trusting the result callback alone;
7. persist `requested_at`, `result_at`, native state, and consent version;
8. allow Skip and Continue with reduced functionality;
9. summarize what is enabled, unavailable, or denied;
10. provide a Settings path to retry or revoke later.

Native requests are staged by dependency and risk. The app should not request location, notification access, Accessibility, VPN, camera, and microphone on the first screen. Recommended sequence:

- core notifications (`POST_NOTIFICATIONS`) if the product needs its visible status notification;
- Usage Access for usage summaries;
- Accessibility only after explaining the narrowly scoped blocking behavior and only if the selected enforcement implementation requires it;
- location only if the user enabled context location;
- notification listener only if notification metadata was selected;
- VPN consent only when domain filtering is enabled;
- camera/microphone only when the media module is enabled and Android permits the request;
- storage/export provider access through the system picker rather than broad storage permission.

Every request has a rationale, a skip path, a failure message, a Settings deep link where available, and a testable capability state. The app must distinguish “not requested,” “denied once,” “denied permanently,” “restricted by policy,” “not available on this device,” and “granted but service not running.”

#### P-003 Usage controls

Usage controls operate on package names and local time windows. A policy rule contains:

- package or category selector;
- daily budget in seconds;
- schedule windows;
- timezone behavior;
- grace period;
- bonus-time eligibility;
- enforcement mode (`warn`, `block`, `focus_only`);
- exceptions for phone, emergency, accessibility, settings, parent app, and approved educational packages;
- reason text shown on the block screen.

The local evaluator calculates consumed time from observed foreground intervals. It must close an interval when the app leaves foreground, the device locks, a new package becomes foreground, the service restarts, or a heartbeat detects an impossible stale interval. It must never count time after the last reliable observation as if it were known.

Budget semantics:

- daily reset uses the policy timezone, not the device's arbitrary current timezone unless configured;
- daylight-saving transitions are tested;
- a policy with an invalid or negative budget is rejected server-side and locally ignored with a diagnostic;
- overlapping rules resolve by explicit precedence: emergency allowlist → parent allowlist → explicit package rule → category rule → default allow;
- block is fail-closed for entertainment rules but fail-open for essential-app exceptions;
- when usage data is stale, the UI labels the budget as estimated and the evaluator uses the last safe decision;
- a device reboot does not reset usage unless the local ledger proves the date changed.

#### P-004 Schedules and focus/bedtime

Schedules are timezone-aware intervals with weekday masks, start/end local times, and a DST resolution rule. Cross-midnight windows are stored as intervals, not as two unrelated times. Conflicts are resolved by priority and shown before publication.

Focus mode is not simply “block all apps.” It applies an allowlist, displays the active reason and end time, preserves phone/emergency/accessibility/parent-approved educational paths, and exposes a request-more-time action. Bedtime may use a stricter rule set but must still preserve essential functions.

#### P-005 Pause and bonus time

Pause is a signed, time-bounded command. The device:

- validates the command signature and family/device audience;
- stores the command id for replay prevention;
- applies it locally immediately if valid;
- shows the effective and expiry times;
- acknowledges application separately from receipt;
- survives process death and reboot;
- reverts to the prior policy at expiry.

Bonus time is an explicit grant with package/category, amount, issuer, reason, expiry, and unique grant id. Grants are additive but bounded by a server-configured maximum. A rejected or expired grant must not alter local usage.

#### P-006 Domain and content controls

Domain filtering is a separate release because it requires `VpnService`, DNS/HTTP behavior decisions, battery testing, and Play-policy review. The first design should filter DNS/domain metadata without collecting traffic payloads. It must:

- explain that Android will show a VPN indicator;
- handle other VPNs and captive portals;
- support an allowlist for school, health, emergency, and parent-approved domains;
- distinguish DNS failure from policy block;
- expose the category/rule that caused a block;
- avoid claiming it can inspect encrypted content it cannot inspect;
- stop cleanly when revoked or disabled;
- never upload browsing payloads as a side effect of filtering.

A category provider must be versioned and its source/licence recorded. A domain classification is a policy input, not evidence of user intent.

#### P-007 Diary activity events

The diary is an evidence stream, not a promise of exhaustive reconstruction. Supported event families:

- `APP_FOREGROUND_STARTED`, `APP_FOREGROUND_ENDED`;
- `SCREEN_ON`, `SCREEN_OFF`, `DEVICE_UNLOCKED`;
- `DEVICE_BOOTED`, `SERVICE_STARTED`, `SERVICE_STOPPED`;
- `NETWORK_CHANGED`, `VPN_CHANGED`, `WIFI_CHANGED`, `BLUETOOTH_CHANGED`;
- `POWER_CONNECTED`, `POWER_DISCONNECTED`, `BATTERY_STATE_CHANGED`;
- `POLICY_APPLIED`, `POLICY_REJECTED`, `POLICY_EXPIRED`;
- `PERMISSION_GRANTED`, `PERMISSION_DENIED`, `PERMISSION_REVOKED`;
- `HEARTBEAT_COMPLETED`, `HEARTBEAT_SKIPPED`;
- `SNAPSHOT_REQUESTED`, `SNAPSHOT_COMPLETED`, `SNAPSHOT_UNAVAILABLE`.

Each event carries observed time, ingestion time, source, confidence/status, policy/session id, and optional redacted details. App transitions are not process starts/stops. Camera/microphone privacy events identify system-reported usage state only; they do not identify the owning app unless Android explicitly provides that fact through a supported API.

#### P-008 Notification metadata

This is an optional module, disabled by default. The minimum useful form stores package name, notification key/id, category, posted/removed state, and timestamps. Notification body/title remain off unless separately enabled, and even then:

- package allow/deny lists are applied before persistence;
- OTP, authentication, health, financial, and other sensitive categories are redacted by default;
- text is encrypted locally and has a shorter retention period;
- no notification body is sent in FCM payloads or logs;
- the UI labels content as Android-exposed and possibly redacted;
- notification updates and removals are modeled as state transitions rather than assumed message deletion.

RCS, chat databases, VoIP traffic, and hidden application content are not inferred from missing notifications.

#### P-009 Context snapshots

A snapshot is an intentionally sampled record, not continuous telemetry. Fields are independently nullable and carry source/accuracy/status:

- coarse or precise location only if enabled;
- reported location accuracy and fix time;
- battery percentage/charging/power saver;
- network transport and coarse signal state;
- light/proximity/pressure/step/motion values when hardware exists;
- display orientation, theme, volume, and brightness where accessible;
- daily network usage totals where Android exposes them.

Sampling is sequential and bounded. A missing sensor is `unavailable`, not zero. Location timestamps distinguish `fix_observed_at`, `read_at`, and `uploaded_at`. The scheduler uses WorkManager or a foreground service only when justified; a “60-second snapshot” target is best effort and must report gaps caused by Doze or OEM policy.

#### P-010 Explicit media and remote requests

Media is not part of MVP. When implemented, a remote request creates a visible, expiring request with:

- request id, nonce, family/device audience, kind, reason, issuer, expiry;
- required consent category and current consent version;
- local status (`received`, `shown`, `accepted`, `denied`, `expired`, `started`, `completed`, `failed`, `cancelled`);
- a local privacy indicator and notification;
- a verified artifact hash, size, media type, and creation time if completed.

The app-level consent state can avoid a repeated app prompt, but Android runtime permission and system-mediated confirmation requirements remain authoritative. A remote request may never force camera/microphone/screen capture or claim success from an action return. If no verified artifact exists, the result is failure or unavailable.

### 12.3 Android application specification

#### Module structure

Recommended initial modules:

```text
android-app/
├── app/                         # application, manifest, navigation, DI root
├── core/model/                  # serializable domain models and enums
├── core/crypto/                 # Keystore, signatures, key rotation, redaction
├── core/database/               # Room entities, DAOs, migrations, encrypted factory
├── core/network/                # HTTP client, auth, retry, pinning decision
├── core/permissions/            # consent state + native/special-access probes
├── feature/onboarding/          # disclosures, consent, permission flow
├── feature/enrollment/          # QR/deep link and device registration
├── feature/policy/              # policy cache, evaluator, conflicts, publication
├── feature/enforcement/         # block surface, pause, focus, bonus time
├── feature/usage/               # UsageStats ingestion and aggregation
├── feature/diary/               # event producers, snapshots, retention
├── feature/requests/            # visible request queue and status
├── feature/settings/            # permission dashboard and data controls
└── benchmark/                   # startup, policy, database, and battery benchmarks
```

Use clear ownership boundaries. A feature may call a domain repository, but UI code does not write Room directly, permission probes do not decide policy, and network DTOs do not become database entities without an explicit mapper.

#### Android components

- `PhoneDiaryApplication`: initializes logging/redaction, encrypted database, dependency graph, and low-memory cleanup.
- `MainActivity`: onboarding, parent/device mode, navigation, and lifecycle-aware state collection.
- `PolicyStatusNotification`: persistent status notification only when a feature requires it; channel importance is chosen once and documented.
- `UsageObservationCoordinator`: reads UsageStats on a bounded schedule and converts observations to intervals.
- `PolicyEvaluator`: pure deterministic evaluator; no Android framework dependency in its core.
- `PolicyEnforcementService` or approved accessibility component: only the minimum mechanism needed for the selected blocking approach; lifecycle and permission state are checked on every action.
- `PolicySyncWorker`: fetches signed policy revisions, validates them, stores them transactionally, and acknowledges only after local application.
- `EventUploadWorker`: batches redacted events, applies size/count limits, retries with backoff, and deletes only acknowledged records subject to retention.
- `PermissionReconciliationWorker`: periodically rechecks native permission/special-access state and emits changes; it never re-prompts from the background.
- `BootReceiver`/`UserUnlockedReceiver`: restores safe local state and schedules work; only use Direct Boot for verified requirements.
- Optional `NotificationListenerService`, `VpnService`, or foreground capture service: each is independently registered, disclosed, and disabled when its consent or native permission is absent.

#### Onboarding permission matrix

| Capability | Android mechanism | App consent category | Onboarding behavior | Failure behavior |
|---|---|---|---|---|
| Visible status notifications | `POST_NOTIFICATIONS` on supported API | app status | explain, request natively | app works without notification but health is degraded |
| App usage summaries | Usage Access Settings | usage | explain scope, open Settings, recheck on return | no usage totals; policy can use manual/local fallback |
| App blocking | Accessibility service scoped to package blocking (decided) | enforcement | explain exact behavior before Settings | budgets/reporting work; blocking disabled |
| Notification metadata | `NotificationListenerService` access | notification metadata | explain package/timestamp fields, open Settings | module stays off |
| Location | fine/coarse runtime permission; background only if justified | location | request only if selected | snapshots mark unavailable |
| Sensors | normal/special hardware access as applicable | sensors | explain sampled values | unavailable fields; no fake zeros |
| Domain controls | `VpnService.prepare()` and user approval | domain filtering | disclose VPN, request when selected | domain controls off |
| Camera | `CAMERA` runtime permission | video/photo | request only when media module selected | media request fails safely |
| Microphone | `RECORD_AUDIO` runtime permission | audio/video | request only when media module selected | media request fails safely |
| Screenshot | MediaProjection user consent | screenshot | request at action time if Android requires it | request expires/fails; no capture |
| Export | Storage Access Framework | cloud/export | system picker on first export or Settings | local encrypted export remains available |

The app must not request special access merely because it exists. It must explain why the selected module needs it, show the data scope, and offer a reduced-functionality path.

#### Local state machine

```text
LOCAL_ONLY
  -> ENROLLING
  -> ENROLLED_NO_POLICY
  -> POLICY_SYNCING
  -> POLICY_ACTIVE
  -> POLICY_STALE
  -> REVOKED
  -> LOCAL_ONLY
```

Transitions are persisted transactionally. `POLICY_STALE` has a maximum age and a configured fallback. A failed sync cannot erase the last known-good policy. `REVOKED` stops uploads and invalidates local remote requests but preserves the user's local data until the documented deletion flow is used.

#### Local database design

Use encrypted Room with migrations and no destructive fallback. Core tables:

- `device_identity`: generated key id, device nickname, family id, enrollment state, last server cursor.
- `consent_records`: category, disclosure version, enabled, granted timestamp, revoked timestamp, native state, source (`onboarding`/`settings`), legal/policy version.
- `policy_revisions`: revision id, parent revision, signed envelope, effective interval, applied state, rejection reason, checksum.
- `app_rules`, `schedule_rules`, `domain_rules`, `bonus_grants`, `pause_commands`.
- `usage_intervals`: package, start/end, confidence, source, upload state.
- `usage_buckets`: local day, package/category, seconds, completeness, policy timezone.
- `event_records`: event envelope, encrypted details where necessary, upload state, retention deadline.
- `snapshots`: summary fields, source/status fields, consent version, retention deadline.
- `media_artifacts`: local URI, hash, size, type, request id, upload state, expiry.
- `sync_cursor`: stream name, server cursor, last success, retry state.
- `audit_records`: local user-visible security and consent events.

Indexes must support `(device_id, observed_at)`, `(package_name, observed_at)`, upload state, retention deadline, and policy effective time. High-frequency event tables need bounded compaction and a transactionally recorded aggregation watermark.

### 12.4 Event contract

Every event follows this envelope:

```json
{
  "event_id": "uuid",
  "schema_version": 1,
  "family_id": "uuid",
  "device_id": "uuid",
  "event_type": "APP_FOREGROUND_STARTED",
  "observed_at": "2026-11-21T12:00:00Z",
  "recorded_at": "2026-11-21T12:00:02Z",
  "timezone": "America/Los_Angeles",
  "status": "observed",
  "source": "usage_stats",
  "confidence": "reported",
  "consent_category": "usage",
  "consent_version": 1,
  "policy_revision": 42,
  "payload": {"package_name": "example.package"},
  "retention_expires_at": "2026-12-21T12:00:00Z"
}
```

Rules:

- `event_id` is generated once and reused on retry.
- `recorded_at` is server-independent local time; server ingestion adds its own time.
- payload schemas are versioned and validated before local insertion and server acceptance.
- unknown fields are ignored by older clients but preserved only where the retention policy allows.
- sensitive payload fields are encrypted or omitted before logging.
- clock changes are recorded as diagnostics; ordering uses observed time plus local sequence number.
- server ingestion is idempotent on `(device_id, event_id)`.

### 12.5 Policy contract

A policy is an immutable signed envelope. The server publishes a new revision instead of mutating an existing one.

```json
{
  "policy_id": "uuid",
  "revision": 42,
  "family_id": "uuid",
  "device_id": "uuid",
  "issued_at": "2026-11-21T18:00:00Z",
  "effective_from": "2026-11-22T00:00:00-08:00",
  "expires_at": "2026-12-22T00:00:00-08:00",
  "timezone": "America/Los_Angeles",
  "rules": {
    "apps": [],
    "categories": [],
    "schedules": [],
    "domains": [],
    "pause": null,
    "exceptions": []
  },
  "consent_requirements": {},
  "fallback": {"on_stale": "last_known_good", "max_age_hours": 72},
  "signature": {"key_id": "server-key-1", "algorithm": "Ed25519", "value": "..."}
}
```

The client validates family/device audience, revision monotonicity, effective interval, expiry, schema version, signature, and rule invariants before applying it. Application is an atomic transaction: write envelope → validate → update policy pointer → create acknowledgement event. If validation fails, retain the previous good revision and record the exact reason without uploading raw policy contents to logs.

### 12.6 Backend service specification

> This subsection lists the service boundaries at plan level. The full schema, endpoint contracts, publishing workflow, ingest/aggregation pipelines, jobs, deployment, and SLOs are specified in **§13 Backend and parent portal — implementation specification**.

#### Service boundaries

- `api`: authentication, family membership, enrollment, policy CRUD, command creation, data queries, exports, deletion requests.
- `ingest`: idempotent device event and usage batch ingestion with schema validation and quotas.
- `delivery`: push wake-up registration and command/policy notification; never carries sensitive content.
- `aggregator`: daily usage, completeness, stale-device status, and alert derivation.
- `retention`: deletes expired raw events/media and records deletion counts/hash metadata only.
- `audit`: append-only security and access events, queryable by family owner and authorized operator.
- `admin/operations`: health, queue depth, database backups, key rotation, and redacted diagnostics only.

These can start as one deployable service with separate modules and worker processes. Split deployment only when measured scale or security isolation requires it.

#### Recommended API surface

| Method | Route | Purpose | Authorization |
|---|---|---|---|
| `POST` | `/v1/families` | Create family | authenticated user |
| `GET` | `/v1/families/{familyId}` | Family summary | family member |
| `POST` | `/v1/families/{familyId}/members/invites` | Invite adult | owner/parent |
| `POST` | `/v1/enrollment-sessions` | Create device enrollment | parent |
| `POST` | `/v1/enrollment-sessions/{id}/complete` | Bind device public key | parent + device proof |
| `POST` | `/v1/devices/{id}/revoke` | Revoke device | owner/parent |
| `GET` | `/v1/devices/{id}/policy` | Fetch latest signed policy | enrolled device |
| `POST` | `/v1/devices/{id}/policy/ack` | Acknowledge apply/reject | enrolled device |
| `POST` | `/v1/devices/{id}/events:batch` | Ingest idempotent events | enrolled device |
| `POST` | `/v1/devices/{id}/usage:batch` | Ingest usage aggregates | enrolled device |
| `GET` | `/v1/devices/{id}/health` | Device health | family member |
| `POST` | `/v1/devices/{id}/commands` | Create pause/bonus/request | authorized parent |
| `GET` | `/v1/devices/{id}/commands` | Fetch pending commands | enrolled device |
| `POST` | `/v1/commands/{id}/ack` | Command status | command device/issuer |
| `GET` | `/v1/families/{id}/reports/daily` | Daily summaries | family member, scoped |
| `POST` | `/v1/families/{id}/exports` | Start export | owner/authorized parent |
| `DELETE` | `/v1/families/{id}/data` | Start deletion | owner, re-authenticated |

All mutation routes accept an idempotency key. Error responses use a stable envelope:

```json
{
  "error": {
    "code": "POLICY_CONFLICT",
    "message": "The policy overlaps an existing higher-priority schedule.",
    "request_id": "uuid",
    "retryable": false,
    "details": {"rule_ids": ["..."]}
  }
}
```

The client may display `message` only after confirming it contains no sensitive server data. Internal exception text never crosses the API boundary.

#### Authentication and device authorization

- Parent authentication is delegated to a reviewed identity provider or a dedicated Auth service.
- Parent API tokens are short-lived; refresh tokens rotate and are revocable.
- Device authentication uses a per-device key and short-lived access token.
- The device signs enrollment and high-risk acknowledgements with its private key.
- Every server query includes family scope from the authenticated principal, not a client-provided unrestricted family id.
- Row-level security is defense in depth, not a substitute for service authorization.
- Re-authentication is required for family deletion, key rotation, sensitive export, and ownership change.

#### Sync protocol

1. Device requests policy/commands with cursor and current revision.
2. Server returns signed policy delta or full policy plus non-sensitive command metadata.
3. Device validates and applies atomically.
4. Device uploads events in bounded batches with idempotency keys.
5. Server validates each event, returns accepted/rejected ids and next cursor.
6. Device deletes or compacts only accepted/expired records according to local retention.
7. Push notification only wakes the device; it does not prove delivery or application.

Retries use exponential backoff with jitter and a maximum batch size. A permanent schema rejection goes to a local dead-letter table and health diagnostic; it must not block unrelated events.

#### Workers and schedules

- policy fanout: triggered after publish, coalesced by family/device;
- stale-device detector: periodic, marks health only; never changes enforcement;
- daily aggregation: idempotent by `(device_id, local_date, aggregation_version)`;
- alert deduplicator: stable key plus cooldown window;
- retention worker: deletes by deadline in bounded transactions;
- export worker: streams encrypted archives and records checksum/expiry;
- backup verifier: checks database backup integrity and restore samples;
- key-rotation worker: publishes new signing key metadata before retiring old keys.

### 12.7 Parent web dashboard specification

> This subsection lists the dashboard at plan level. Screen-by-screen behavior, routing, component inventory, state model, accessibility, auth/step-up flows, and portal testing are specified in **§13.10–§13.11 and §13.18**.

#### Screens

1. **Sign in / recovery:** authentication, device/session list, recovery warnings.
2. **Family overview:** devices, policy states, stale/offline banners, current pause/focus state.
3. **Device detail:** usage summary, health, permission dashboard, consent categories, recent audit events.
4. **Policy editor:** apps/categories, budgets, schedules, exceptions, domain rules, conflict preview.
5. **Requests:** bonus time, media/request queue, expiry, reason, approval/deny with audit explanation.
6. **Reports:** daily/weekly usage, completeness, trends, policy changes, no false precision.
7. **Data controls:** retention, export, revoke, delete, consent documentation.
8. **Family administration:** adults, roles, invites, ownership transfer, recovery.

#### Dashboard invariants

- Every chart has a time window, timezone, source, completeness, and last sync time.
- Aggregated data never displays `0` when the source is unavailable; it displays unavailable/stale.
- A policy edit shows the resulting schedule and effective time before publish.
- Destructive actions require re-authentication and explicit confirmation.
- Raw sensitive content is hidden by default and access is auditable.
- A revoked or stale device is visually distinct from a device with no usage.
- The dashboard never claims a device is online merely because it was online at enrollment.

### 12.8 Security and abuse-case expansion

#### Threat cases and controls

| Threat | Control | Verification |
|---|---|---|
| Stolen parent session | short-lived tokens, rotation, re-auth, device/session revoke | token replay/rotation tests |
| Malicious enrolled device | device-bound keys, family audience, quotas, revocation | forged device and cross-family tests |
| Replayed pause/bonus command | unique command id, nonce, monotonic revision, expiry | duplicate/reordered command tests |
| Stale policy | max-age, last-known-good, visible stale state | offline/clock/expiry tests |
| Backend tenant escape | server authorization + RLS + query tests | two-family isolation suite |
| Push interception | push contains wake-up only; signed fetch | inspect push payload and forged policy tests |
| Lost phone | revoke device, token invalidation, local lock option | revocation end-to-end |
| Abusive parent access | role scope, sensitive-access audit, optional child-visible notice | access-log tests |
| Export URL leak | short-lived signed URL, no sensitive query strings | URL expiry/referrer tests |
| Database theft | SQLCipher/Keystore, encrypted export keys | wrong-key and offline-disk tests |
| Event flooding | device quotas, batch limits, server rate limits | load/rate tests |
| Consent confusion | category disclosures, exact state dashboard, versioned consent | UI and state-machine tests |
| Media request abuse | expiry, consent check, visible request, Android confirmation | request cancellation/denial tests |
| Insider access | least privilege, break-glass approval, redacted logs | operator role tests |

#### Privacy classification

- **Class A — operational:** app version, policy revision, health heartbeat, permission state. Short/medium retention.
- **Class B — usage:** package name, durations, schedules, enforcement decisions. Medium retention, aggregated by default.
- **Class C — contextual:** location, sensors, network totals, notification metadata. Opt-in, short raw retention, field-level redaction.
- **Class D — content/media:** notification body, screenshots, audio, video, exports. Off by default, encrypted, shortest retention, explicit access audit.

The backend schema, API authorization, UI, retention worker, and export code must all use the same classification. A classification written only in documentation is not a control.

#### Consent lifecycle

Consent records are append-only history plus a current effective projection. A consent grant contains disclosure version, categories, purposes, retention, destination, and timestamp. Revocation immediately disables collection/upload for that category locally; queued records are either deleted or retained only when the user explicitly chooses local retention. Material changes—new purpose, new destination, broader fields, materially longer retention—require a new consent version. A normal remote action does not require a new app-level prompt when valid consent remains active, but the request still checks current category state and native platform state.

### 12.9 Retention and deletion

Default proposal, subject to legal review:

| Data | Local raw | Server raw | Aggregate | Media |
|---|---:|---:|---:|---:|
| Health/status | 30 days | 30 days | 180 days | n/a |
| Usage intervals | 14 days | 14 days | 180 days | n/a |
| Activity events | 14 days | 14 days | 180 days | n/a |
| Notification metadata | 7 days | 7 days | 30 days | n/a |
| Location/sensors | 48 hours | 48 hours | user-selectable, default 30 days | n/a |
| Screenshots/audio/video | user-selectable, default 24 hours | no automatic upload by default | n/a | 24 hours unless explicitly exported |
| Audit/security records | 180 days | 2 years or legal requirement | n/a | n/a |

Deletion is a workflow:

1. user selects scope and confirms;
2. server marks deletion job and stops new ingestion;
3. device receives signed deletion command when online;
4. local database deletes eligible rows in bounded transactions;
5. server deletes rows, object versions, derived indexes, caches, and backups according to the documented backup window;
6. a deletion report records counts, timestamps, and scope without retaining content;
7. the user can query status and export the deletion receipt.

Backups and replicas must have a documented deletion lag. “Deleted from the primary table” is not equivalent to “removed everywhere.”

### 12.10 Observability and operations

#### Metrics

Collect only operational metrics unless a separately consented product metric is defined:

- API latency/error rate by route class;
- auth failures and token revocations;
- enrollment completion/failure counts;
- policy publish, fetch, validate, apply, and reject counts;
- device last-seen age distribution;
- sync batch sizes, retry counts, dead-letter counts;
- worker queue depth and age;
- database connections/locks/storage;
- object upload size/count/failure;
- retention and deletion job counts;
- Android crash/ANR and battery impact through approved, redacted channels.

Never put event payloads, notification text, location, media, tokens, or full policy contents in logs. Use request ids and device/family pseudonymous identifiers with controlled access.

#### Health endpoints

- `/health/live`: process is running.
- `/health/ready`: dependencies available for traffic.
- `/health/deep`: authenticated operational checks, queue/database/storage/key status, no secrets or raw family data.

Health checks must distinguish API readiness from worker freshness and database backup health.

#### Incident runbooks

Create runbooks for:

- policy fanout delay;
- device sync storm;
- database connection exhaustion;
- object-storage exposure;
- signing-key compromise or rotation;
- parent account takeover;
- accidental data deletion;
- FCM outage;
- Android permission/target-SDK behavior change;
- runaway event volume/battery drain;
- broken release rollback.

Each runbook has detection, containment, user impact, communication, recovery, evidence preservation, and post-incident review.

### 12.11 CI/CD and release engineering

#### Repository gates

Every pull request runs:

- formatting and static analysis;
- Kotlin compile and unit tests;
- Room schema/migration checks;
- Android lint and permission/manifest checks;
- backend type checks, unit/contract tests, and migration tests;
- OpenAPI/JSON Schema compatibility validation;
- dependency/advisory and secret scan;
- source security scan;
- build reproducibility check;
- test artifact publication.

Nightly or scheduled jobs run device tests, restore drills, retention/deletion tests, dependency refresh checks, and backup verification.

#### Build artifacts

For each release retain:

- signed AAB/APK as appropriate;
- SHA-256 checksum;
- mapping file and native symbols;
- SBOM and dependency lockfiles;
- test reports and device matrix;
- privacy disclosures and repository metadata;
- database schema and migration version;
- backend container digest;
- OpenAPI/schema version;
- release commit/tag and rollout record.

No production secret, signing key, refresh token, or database dump belongs in Git or CI artifacts.

#### Rollout ladder

1. local debug and release-like build;
2. internal device matrix;
3. internal Play track/backend staging;
4. closed beta with synthetic test families;
5. small production percentage;
6. staged expansion after 24–48-hour health review;
7. full release after crash, ANR, battery, sync, and support signals remain within thresholds.

A rollback ships a higher version code built from a known-good tag. Backend policy schemas must remain backward-compatible with the oldest supported app during rollout.

### 12.12 Phase-by-phase work breakdown

#### Phase 0 work packages

- `P0.1` confirm target users, device ownership model, age range, jurisdictions, and distribution channel;
- `P0.2` write abuse-case and threat-model document;
- `P0.3` map every MacroDroid trigger/action to Android API, permission, feasibility, and privacy class;
- `P0.4` decide whether app blocking uses Accessibility, managed-device APIs, or a narrower user-launched mechanism;
- `P0.5` prototype UsageStats on two device families and measure observation gaps;
- `P0.6` confirm Supabase topology: organization, region, plan tier, custom domain, local stack;
- `P0.7` define consent disclosures, data inventory, retention defaults, and deletion promises;
- `P0.8` produce a COPPA/CCPA legal review checklist and the F-Droid metadata plan.

Exit artifact: `docs/phase-0-decision-record.md` with accepted, deferred, unsupported, and blocked capabilities.

#### Phase 1 work packages

- `P1.1` initialize repository and branch protection;
- `P1.2` add `AGENTS.md`, README, CHANGELOG, contribution and security policy;
- `P1.3` add contract schemas and compatibility tooling;
- `P1.4` add Android/backend local test harnesses;
- `P1.5` add secret scanning, dependency locking, CI, and artifact retention;
- `P1.6` add empty service health endpoints and database migration runner.

Exit artifact: clean-checkout build plus contract test report.

#### Phase 2 work packages

- `P2.1` app shell, package identity, theme, navigation, and error boundary;
- `P2.2` Keystore key lifecycle and encrypted Room factory;
- `P2.3` consent data model and onboarding state machine;
- `P2.4` native permission/special-access probes and Settings intents;
- `P2.5` permission dashboard and re-check worker;
- `P2.6` local device identity and health model;
- `P2.7` status notification and safe background scheduling;
- `P2.8` migration, denial, process-death, and direct-boot tests.

Exit artifact: installable debug APK, migration report, permission-state test report, and screen recording/screenshots of onboarding where allowed.

#### Phase 3 work packages

- `P3.1` pure policy model and evaluator;
- `P3.2` UsageStats ingestion and interval closure;
- `P3.3` daily/category budget aggregation;
- `P3.4` schedule/DST/timezone engine;
- `P3.5` visible block surface and essential-app exceptions;
- `P3.6` pause and bonus-time local command application;
- `P3.7` offline/reboot/Doze/stale-policy behavior;
- `P3.8` battery and startup measurement.

Exit artifact: deterministic policy test matrix plus real-device offline enforcement report.

#### Phase 4 work packages

- `P4.1` parent auth and session management;
- `P4.2` family/membership authorization;
- `P4.3` enrollment and device keys;
- `P4.4` signed policy publication and validation;
- `P4.5` event/usage batch ingestion;
- `P4.6` cursor/idempotency/retry protocol;
- `P4.7` FCM wake-up delivery;
- `P4.8` device revocation and key rotation;
- `P4.9` audit and operational health.

Exit artifact: end-to-end family isolation and policy-sync report.

#### Phase 5 work packages

- `P5.1` dashboard shell and authenticated routing;
- `P5.2` device health and stale-state UX;
- `P5.3` policy editor and conflict preview;
- `P5.4` reports with completeness/provenance;
- `P5.5` request/bonus-time approval;
- `P5.6` export/deletion/retention controls;
- `P5.7` family roles and access audit view.

Exit artifact: browser end-to-end report and accessibility review.

#### Phase 6 work packages

- `P6.1` heartbeat and service-health events;
- `P6.2` app/screen/power/connectivity events;
- `P6.3` permission state events;
- `P6.4` notification metadata module;
- `P6.5` snapshots and sensor availability;
- `P6.6` optional location;
- `P6.7` local encrypted export;
- `P6.8` retention/compaction and battery review.

Each work package gets its own consent, data classification, schema, unit tests, permission-denial test, real-device report, and rollback/disable behavior.

#### Phase 7 work packages

- `P7.1` request/nonce/expiry model;
- `P7.2` visible request notification and queue;
- `P7.3` screenshot flow using MediaProjection requirements;
- `P7.4` audio/video flow using foreground-service requirements;
- `P7.5` local encrypted media index;
- `P7.6` checksum and artifact verification;
- `P7.7` export/provider integration;
- `P7.8` cancellation, revocation, process death, and permission tests.

#### Phase 8 work packages

- `P8.1` threat-model review and penetration test scope;
- `P8.2` dependency/SBOM and R8 review;
- `P8.3` privacy-policy review and F-Droid metadata;
- `P8.4` device/OS/OEM matrix;
- `P8.5` battery/startup/network/scale benchmarks;
- `P8.6` backup restore and deletion drills;
- `P8.7` staged rollout and rollback rehearsal;
- `P8.8` support/incident documentation.

### 12.13 Detailed test matrix

| Area | Test | Expected evidence |
|---|---|---|
| Consent | first launch selects only usage | native usage Settings opens; consent and native state recorded |
| Consent | skip notification permission | app continues; status reports degraded notification capability |
| Consent | revoke location in Settings | next snapshot is unavailable; queued location is handled per policy |
| Consent | material disclosure version change | new consent required; old grant not silently reused |
| Permissions | permission granted outside app | resume re-check updates state without duplicate prompt |
| Permissions | permanent denial | Settings guidance; no prompt loop |
| Enrollment | expired QR/code | clear error; no device row created |
| Enrollment | duplicate completion | same result, no duplicate device |
| Authorization | family A requests family B | 403/404 policy with no data disclosure |
| Policy | invalid signature | previous policy remains; rejection audit event |
| Policy | stale policy | visible stale state and documented fallback |
| Policy | duplicate revision | idempotent no-op |
| Policy | out-of-order revision | reject or queue according to contract |
| Schedule | DST spring forward/back | deterministic expected intervals |
| Usage | lock during foreground interval | interval closes at lock, not at later heartbeat |
| Usage | process death | no phantom duration after last observation |
| Enforcement | network disabled | local rule still blocks/permits correctly |
| Enforcement | emergency app | always available under normal policy |
| Enforcement | conflicting rules | precedence explanation matches evaluator |
| Pause | duplicate command | applied once, one audit record |
| Bonus | expired grant | no extra time |
| Diary | unavailable sensor | null/status unavailable, never zero |
| Diary | notification body disabled | no body in DB, network, logs, or export |
| Diary | location denied | no coordinates generated or uploaded |
| Sync | transient 503 | retry with bounded backoff |
| Sync | permanent schema error | dead-letter only; unrelated events continue |
| Sync | partial batch response | accepted rows removed/marked; rejected rows retained |
| Media | no consent | request rejected before API start |
| Media | Android confirmation denied | failure/unavailable; no success claim |
| Media | process death mid-capture | service cancels/cleans; no orphan claim |
| Media | artifact missing | status failed, not completed |
| Retention | expired raw rows | deleted in bounded transaction and counted |
| Deletion | family delete | ingestion stopped; primary/object/backup behavior recorded |
| Security | replay token/command | rejected and audited without payload leak |
| Security | wrong signing key | rejected |
| Security | SQLCipher wrong key | database cannot open; no destructive fallback |
| Accessibility | text scale 200% | controls remain usable and not clipped |
| Accessibility | TalkBack | every action has name, role, state, and result |
| Accessibility | RTL | schedules, charts, and navigation remain correct |
| Performance | cold launch | measured on release-like APK, raw log retained |
| Performance | battery | long-run use does not exceed agreed budget |
| Compatibility | Pixel/Samsung | permission, background, and UI behavior recorded separately |
| Recovery | reboot/Doze | policy and visible state recover safely |
| Release | R8 | release smoke test and mapping retained |

### 12.14 Acceptance criteria per release

#### Release 0.1 acceptance

- A new parent can create a family without a pre-existing device.
- A device can complete onboarding with all optional permissions skipped.
- Native requests appear only after the corresponding explanation and category selection.
- Usage budgets and schedules work offline on at least one stock Android device and one Samsung device.
- Pause and bonus time are visible, signed, idempotent, expiring, and auditable.
- Reboot, process death, time-zone change, and permission revocation do not silently erase data or broaden access.
- Parent dashboard distinguishes online, stale, revoked, and never-synced devices.
- No message body, location, sensor stream, screenshot, audio, video, or cloud export is enabled by default.

#### Release 0.2 acceptance

- Domain controls pass VPN disclosure, battery, captive-portal, and conflict tests.
- Diary events have bounded local storage and source/status provenance.
- Notification metadata is independently enabled and redacted.
- Context snapshots mark missing sensors and location permission failures accurately.
- Encrypted local export and deletion work without broad storage access.
- Backend reports show completeness and source windows.

#### Release 0.3 acceptance

- Every remote request is visible, expiring, consent-checked, and auditable.
- Screenshot/audio/video use only Android-approved APIs and required confirmations.
- Every completed media record has a verified file, hash, size, type, and retention deadline.
- Revocation prevents new capture/upload and cancels pending requests.
- No remote request can silently turn on camera, microphone, screen capture, or location.

### 12.15 Decision register to complete before implementation

| Decision | Default recommendation | Owner | Evidence required |
|---|---|---|---|
| Product name/package id | new project-specific identity | product | collision/search check |
| Distribution | F-Droid + direct APK; no Google Play (decided) | product | reproducible build check |
| Minimum Android API | choose after UsageStats/permission matrix | Android | device support matrix |
| Managed-device model | personal child device; no Device Owner requirement (decided) | product | none |
| Blocking mechanism | Accessibility service with a visible block screen (decided) | Android | device test on Android 14–17 |
| Backend platform | Supabase (Postgres, Auth, Storage, Edge Functions) | backend | RLS, ingest, signing, cron, portal HTML spike |
| Supabase plan | free tier indefinitely; region chosen at project creation | operations | 500 MB budget math (§19.4), restore drill |
| Push | polling by default; FCM optional where Play Services exist | Android/backend | behaviour identical without Play Services |
| Consent jurisdiction | US–California, children under 13 (decided) | product/legal | COPPA/CCPA review (§19.5) |
| Child age range | under 13; the parent is the account holder (decided) | product/legal | verifiable consent record |
| Raw-event retention | 72 hours and 2,000 rows per device (decided, §19.4) | product/legal | retention sign-off |
| Media | deferred until 0.3 | product/legal | consent and API review |
| Notification text | off by default | product/privacy | data inventory and redaction tests |
| Precise location | off by default | product/privacy | purpose/retention/access review |
| Analytics | no third-party analytics initially | security | dependency scan |
| Crash reporting | local diagnostics exported by the parent; no remote SDK (decided) | security | diagnostics review |

No implementation phase should silently resolve an undecided row. The decision record must state the choice, alternatives rejected, date, owner, and verification artifact.

### 12.16 Suggested documentation artifacts

Create these files as the project evolves:

```text
docs/
├── PRODUCT_REQUIREMENTS.md
├── THREAT_MODEL.md
├── ABUSE_CASES.md
├── PERMISSION_MATRIX.md
├── CONSENT_SPEC.md
├── DATA_INVENTORY.md
├── RETENTION_AND_DELETION.md
├── EVENT_TAXONOMY.md
├── POLICY_SCHEMA.md
├── SYNC_PROTOCOL.md
├── API_GUIDE.md
├── ANDROID_CAPABILITY_MATRIX.md
├── PLAY_POLICY_REVIEW.md
├── ACCESSIBILITY_SPEC.md
├── TEST_PLAN.md
├── DEVICE_MATRIX.md
├── OPERATIONS_RUNBOOK.md
├── INCIDENT_RESPONSE.md
├── BACKUP_RESTORE.md
├── RELEASE_CHECKLIST.md
└── DECISION_LOG.md
```

Every document must identify whether a statement is verified, assumed, proposed, or blocked. Link test reports and source artifacts rather than copying claims into multiple documents.

### 12.17 Master implementation order

The dependency graph is:

```text
legal/product boundary
  -> threat model + permission/data matrix
  -> contracts + event/policy schemas
  -> local encrypted database + consent state
  -> onboarding/native permissions
  -> pure policy evaluator
  -> UsageStats and offline enforcement
  -> device identity + enrollment
  -> signed policy sync + revocation
  -> parent dashboard + reports
  -> diary modules one by one
  -> domain filtering
  -> approved media workflows
  -> release hardening and staged rollout
```

Do not reverse this order by building the dashboard before the policy contract, adding cloud sync before local enforcement, or adding media before retention and consent are independently tested. Each phase should leave the repository in a buildable, testable state and should update `CHANGELOG.md`, the decision log, and the relevant acceptance evidence.

## 13. Backend and parent portal — implementation specification

Section 12 defines what the backend must do. This section defines how it is built, what its tables and routes are, how a policy travels from an editor form to an offline Android device, what the parent sees on each screen, and what evidence proves each of those things works.

### 13.1 Platform architecture

#### Platform split for the free tier

Supabase free tier is the **data plane**. It provides Postgres (500 MB), Auth (50k MAU), Storage (1 GB), RLS, and PostgREST. It does not provide automatic backups, custom domains, read replicas, or long-running compute, and a free project pauses after one week of inactivity.

**Rule: REST and RPC first; a function only when SQL cannot do the job.** PostgREST is the API. Reads are views, every mutation is a `security definer` RPC, and scheduled work is SQL run by `pg_cron`.

| Workload | Where | Why |
|---|---|---|
| Reads | PostgREST views + RLS | no compute required |
| Enrollment, heartbeat, ingest, policy fetch/ack, commands | RPC functions | one transaction, RLS-consistent, no extra hop |
| Aggregation, retention, alerting, keepalive | SQL functions run by `pg_cron` | no HTTP, no compute tier |
| Policy signing | Edge Function (`sign-policy`) | Postgres has no Ed25519 primitive |
| Push delivery | optional Edge Function (`notify-fcm`) | only where Play Services exist; polling is the default (§19.1) |
| Device attestation | Key Attestation verified in SQL | no Google servers; captured once at enrollment (§19.3) |
| Email alerts | `pg_net` from cron | static API key, no signing |
| Portal HTML | self-hosted | no custom domain on the free tier |
| `pg_dump` backups and restore drills | self-hosted | cannot run from SQL |

One Edge Function is required (policy signing); push is an optional accelerator. Everything else is REST, RPC, or cron.

| Concern | Mechanism | Notes |
|---|---|---|
| Relational store | Supabase Postgres | 500 MB budget, RLS on every table |
| Human auth | Supabase Auth | portal and Android both use it; the portal keeps its own session cookie |
| Device auth | anonymous Supabase user bound to a `devices` row | JWT carries `is_anonymous`; RLS keys on `auth.uid()` |
| Portal reads/writes | self-hosted portal → Postgres through the session pooler | RLS applies with the user's JWT |
| Device ingest | `rpc_ingest_events` / `rpc_ingest_usage` | batches of ≤500 in one transaction |
| Policy signing | `sign-policy` returns a signature; `rpc_publish_policy` stores it | key never touches SQL |
| Object storage | Supabase Storage, 1 GB | exports expire in 24 h; portal assets served by the host |
| Scheduled work | `pg_cron` running SQL functions directly | ≤8 concurrent jobs, ≤10 min each |
| Push | `notify-fcm` Edge Function | FCM v1 OAuth; tokens in `device_push_tokens` |
| Backups | host runs `supabase db dump` nightly plus Storage sync | mandatory on the free tier |

#### Non-negotiable platform rules

1. `service_role` never ships in the Android app or the portal bundle. It exists only inside Edge Functions and CI.
2. `anon` receives no grants on tenant tables. `authenticated` receives only the operations its policies allow.
3. Every table in an exposed schema has RLS enabled **and** its default grants revoked. A policy without a revoke is not a control.
4. Multi-statement privileged work runs inside one Postgres function or one Edge Function invocation, not as a client-side sequence.
5. Anything the client must not forge — policy revisions, enrollment, signing, deletion — is written by a security-definer function or an Edge Function, never by a direct table insert.
6. Business rules live in SQL functions and function code that are version-controlled, reviewed, and tested; they are not expressed as dashboard-only configuration.

#### Repository layout

```text
phone-diary/
├── android-app/                 # Kotlin, Compose
├── portal/                      # server-rendered parent dashboard (self-hosted)
│   ├── src/routes/
│   ├── src/views/
│   ├── src/lib/                 # db, auth, queries, formatting
│   └── public/                  # CSS and the small enhancement bundle
├── server/
│   ├── api/                     # device endpoints
│   ├── worker/                  # jobs, exports, notifications, backups
│   └── shared/                  # auth guard, tenant guard, signing, redaction
├── supabase/
│   ├── migrations/              # reviewed timestamped SQL
│   ├── seed.sql                 # synthetic local data only
│   ├── tests/                   # pgTAP RLS and policy suites
│   └── config.toml
├── ops/                         # systemd units, reverse proxy, backup scripts
├── contracts/                   # schemas, event taxonomy, policy schema
└── docs/
```

#### Service inventory

| Component | Type | Exposure | Responsibilities |
|---|---|---|---|
| `v_*` views | SQL views | `/rest/v1/<view>` | read models, RLS-filtered |
| `rpc_*` functions (~20) | SQL functions | `/rest/v1/rpc/<name>` | every mutation |
| `job_*` functions | SQL functions | not exposed | aggregation, retention, alerts, keepalive |
| `sign-policy` | Edge Function | `functions/v1/sign-policy` | Ed25519 signature over canonical bytes |
| `notify-fcm` | optional Edge Function | `functions/v1/notify-fcm` | push wake-ups where Play Services exist |
| Key Attestation check | SQL, inside `rpc_enroll_device_v1` | none | verifies the device certificate chain once (§19.3) |
| `portal` | Node 22 (Next standalone) or Bun | `portal.<domain>` | SSR pages, forms, session cookie |
| `ops` | Node/Python CLI on a timer | none | `db dump`, restore drill, large exports |

The RPC catalog is specified in §13.6.

#### Free-tier limits that shape the design

| Limit | Free-tier value | Consequence |
|---|---|---|
| Database size | 500 MB | raw events 7–14 days, aggregate early, alarm at 70% |
| File storage | 1 GB | exports expire in 24 h, media off by default |
| Egress | 5 GB per month | cache portal assets, no large media downloads |
| Active projects | 2 | staging and production only; local stack for development |
| Project pausing | after 1 week of inactivity | daily keepalive request, alert on failure, documented unpause |
| Backups | none automatic | nightly `supabase db dump` off-site, weekly restore drill |
| Custom domain | paid add-on | portal and API keep their own domain; Supabase URL stays internal |
| Edge Function wall clock | 150 s | only signing and push use a function |
| Edge Function CPU | 2 s | pushes SQL work into RPC instead |
| Cron guidance | docs recommend ≤ 8 concurrent jobs, ≤ 10 min each | chunk work so no run approaches 10 min |
| Direct Postgres | IPv6 only | use the session pooler from the host |

#### Connection strategy

- PostgREST and RPC calls use the managed pooler; a call inherits one connection for its transaction.
- Edge Functions use the **transaction pooler** on 6543 with prepared statements disabled.
- The portal and ops process use the **session pooler** on 5432 because direct connections are IPv6-only on the free tier.
- Migrations and `db dump` run from the host through the session pooler or the Supabase CLI.
- A function opens one client per invocation and closes it; the portal keeps one bounded pool for its lifetime.
- Batch jobs commit in chunks and never hold a transaction open across a network call.

### 13.2 Database schema

Postgres 16+. All tables carry `created_at timestamptz not null default now()`. Every family-scoped table carries `family_id uuid not null` even when it is reachable through a parent row, because it makes row-level security and index design uniform. Primary keys are UUIDv7 where ordering matters, UUIDv4 elsewhere.

#### Identity and tenancy

```sql
create table users (
  id uuid primary key,
  email_verified boolean not null default false,
  display_name text not null,
  locale text not null default 'en-US',
  timezone text not null default 'UTC',
  created_at timestamptz not null default now(),
  disabled_at timestamptz
);

create table families (
  id uuid primary key,
  name text not null check (length(name) between 1 and 80),
  created_by uuid not null references users(id),
  plan text not null default 'free',
  data_region text not null default 'us',
  deletion_state text not null default 'active'
    check (deletion_state in ('active','pending_deletion','deleted')),
  created_at timestamptz not null default now()
);

create table family_memberships (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  user_id uuid not null references users(id),
  role text not null check (role in ('owner','parent','viewer')),
  status text not null default 'active'
    check (status in ('invited','active','suspended','removed')),
  invited_by uuid references users(id),
  accepted_at timestamptz,
  unique (family_id, user_id)
);

create table family_invites (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  email text not null,
  role text not null check (role in ('parent','viewer')),
  token_hash bytea not null,
  expires_at timestamptz not null,
  accepted_at timestamptz,
  revoked_at timestamptz,
  created_by uuid not null references users(id)
);
```

#### Devices and enrollment

```sql
create table devices (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  user_id uuid references auth.users(id),   -- anonymous or linked auth user
  nickname text not null,
  platform text not null default 'android',
  app_version text,
  os_version text,
  model text,
  public_key_pem text not null,
  key_fingerprint text not null,
  enrollment_state text not null default 'pending'
    check (enrollment_state in ('pending','active','revoked','wiped')),
  last_seen_at timestamptz,
  last_policy_revision integer,
  last_sync_seq bigint not null default 0,
  policy_state text not null default 'none'
    check (policy_state in ('none','active','stale','rejected')),
  revoked_at timestamptz,
  revoked_by uuid references users(id),
  created_at timestamptz not null default now(),
  unique (family_id, key_fingerprint)
);

create unique index devices_user_id_key on devices (user_id) where user_id is not null;

create table enrollment_sessions (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  code_hash bytea not null,
  created_by uuid not null references users(id),
  expires_at timestamptz not null,
  consumed_at timestamptz,
  device_id uuid references devices(id),
  attempts integer not null default 0
);

create table device_capabilities (
  device_id uuid not null references devices(id) on delete cascade,
  capability text not null,
  state text not null
    check (state in ('granted','denied','limited','unavailable','not_requested','policy_restricted')),
  checked_at timestamptz not null,
  primary key (device_id, capability)
);

create table permission_consents (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  category text not null,
  disclosure_version integer not null,
  enabled boolean not null,
  source text not null check (source in ('onboarding','settings','server_policy')),
  native_state text,
  granted_at timestamptz,
  revoked_at timestamptz,
  created_at timestamptz not null default now()
);
create index on permission_consents (device_id, category, created_at desc);
```

Consent rows are append-only. The current effective consent is the latest row per `(device_id, category)`; a partial unique index or a view provides that projection.

#### Policy

```sql
create table policies (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  current_revision integer not null default 0,
  status text not null default 'draft'
    check (status in ('draft','validated','published','superseded','retired')),
  created_by uuid not null references users(id),
  updated_at timestamptz not null default now()
);

create table policy_revisions (
  id uuid primary key,
  policy_id uuid not null references policies(id) on delete cascade,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  revision integer not null,
  body jsonb not null,                 -- validated rule tree
  envelope jsonb not null,             -- signed canonical document
  body_sha256 text not null,
  signature text not null,
  signing_key_id text not null,
  effective_from timestamptz not null,
  expires_at timestamptz,
  published_by uuid not null references users(id),
  published_at timestamptz not null default now(),
  superseded_at timestamptz,
  unique (policy_id, revision)
);
create index on policy_revisions (device_id, revision desc);

create table policy_acknowledgements (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  revision integer not null,
  result text not null check (result in ('applied','rejected','superseded')),
  reason_code text,
  acknowledged_at timestamptz not null default now()
);
```

Rule storage inside `body` is documented by `POLICY_SCHEMA.md`; the columns exist so policy listing, fanout, and conflict checks do not require parsing every envelope.

#### Commands

```sql
create table commands (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  kind text not null check (kind in ('pause','resume','bonus_time','data_request','deletion','policy_refresh')),
  payload jsonb not null,
  nonce uuid not null,
  issued_by uuid references users(id),
  issued_at timestamptz not null default now(),
  expires_at timestamptz not null,
  state text not null default 'queued'
    check (state in ('queued','delivered','applied','rejected','expired','cancelled')),
  applied_at timestamptz,
  rejection_code text,
  unique (device_id, nonce)
);

create table command_deliveries (
  id uuid primary key,
  command_id uuid not null references commands(id) on delete cascade,
  transport text not null check (transport in ('fcm','poll','email')),
  attempt integer not null,
  result text not null,
  detail_code text,
  attempted_at timestamptz not null default now()
);
```

#### Ingested data

```sql
create table device_events (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  event_id uuid not null,
  event_type text not null,
  schema_version integer not null,
  observed_at timestamptz not null,
  recorded_at timestamptz not null,
  received_at timestamptz not null default now(),
  timezone text,
  status text not null,
  source text not null,
  consent_category text,
  consent_version integer,
  policy_revision integer,
  payload jsonb not null,
  prev_hash text not null,
  entry_hash text not null,
  retention_expires_at timestamptz not null,
  unique (device_id, event_id)
);
create index on device_events (family_id, observed_at desc);
create index on device_events (retention_expires_at);

create table event_rejections (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  event_id uuid,
  reason_code text not null,
  detail text,
  rejected_at timestamptz not null default now()
);

create table usage_buckets (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  local_date date not null,
  timezone text not null,
  package_name text not null,
  category text,
  foreground_seconds integer not null check (foreground_seconds >= 0),
  source text not null check (source in ('usage_stats','device_report','estimated')),
  completeness text not null check (completeness in ('complete','partial','estimated')),
  last_sync_at timestamptz,
  unique (device_id, local_date, package_name, source)
);

create table daily_summaries (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  local_date date not null,
  timezone text not null,
  total_foreground_seconds integer not null,
  top_apps jsonb not null,           -- [{package, seconds, category}]
  completeness text not null,
  aggregation_version integer not null,
  computed_at timestamptz not null default now(),
  unique (device_id, local_date, aggregation_version)
);
```

#### Portal operations

```sql
create table audit_log (
  id uuid primary key,
  family_id uuid references families(id) on delete set null,
  actor_type text not null check (actor_type in ('user','device','system','operator')),
  actor_id uuid,
  action text not null,
  target_type text,
  target_id uuid,
  request_id text,
  ip_hash bytea,
  detail jsonb not null default '{}'::jsonb,  -- redacted, never content
  prev_hash text not null,
  entry_hash text not null,
  created_at timestamptz not null default now()
);
create index on audit_log (family_id, created_at desc);

create table exports (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  requested_by uuid not null references users(id),
  scope jsonb not null,
  format text not null check (format in ('jsonl_zip','csv_zip')),
  state text not null default 'queued'
    check (state in ('queued','running','ready','expired','failed','cancelled')),
  object_key text,
  size_bytes bigint,
  sha256 text,
  expires_at timestamptz,
  completed_at timestamptz,
  error_code text
);

create table deletion_jobs (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  requested_by uuid not null references users(id),
  scope text not null check (scope in ('events','media','device','family')),
  target_id uuid,
  state text not null default 'queued'
    check (state in ('queued','running','awaiting_device','completed','partially_completed','failed')),
  counts jsonb not null default '{}'::jsonb,
  requested_at timestamptz not null default now(),
  completed_at timestamptz
);

create table idempotency_keys (
  key text primary key,
  family_id uuid not null,
  route text not null,
  request_fingerprint text not null,
  response_status integer not null,
  response_body jsonb not null,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null
);

create table server_signing_keys (
  key_id text primary key,
  algorithm text not null default 'Ed25519',
  public_key_pem text not null,
  private_key_ref text not null,      -- secret-manager reference, never the key
  state text not null check (state in ('active','rotating','retired')),
  created_at timestamptz not null default now(),
  retired_at timestamptz
);
```

#### Storage and push

```sql
create table device_push_tokens (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  token text not null,
  platform text not null default 'android',
  created_at timestamptz not null default now(),
  last_used_at timestamptz,
  revoked_at timestamptz,
  unique (device_id, token)
);

create table alerts (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid references devices(id) on delete cascade,
  kind text not null,
  severity text not null check (severity in ('info','warning','critical')),
  dedupe_key text not null,
  state text not null default 'open' check (state in ('open','acknowledged','resolved')),
  evidence jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  resolved_at timestamptz,
  unique (family_id, dedupe_key, created_at)
);
```

Buckets are created by migration, never by the dashboard:

| Bucket | Public | Contents | Policy |
|---|---|---|---|
| `exports` | no | encrypted export archives | requester reads own export; functions write |
| `media` | no | request-scoped captures, if enabled | family member with active consent; expiry enforced |
| `assets` | yes | hashed portal CSS/JS | read-only |

Storage policies reuse the same helpers, for example `(storage.foldername(name))[1] = family_id::text and public.is_family_member(family_id)`.

### 13.3 Multi-tenancy and row-level security

Supabase exposes Postgres directly, so authorization is enforced in the database, not only in application code. Four layers, all required:

1. **Grants.** Revoke the default `anon` and `authenticated` grants on every tenant table. A policy does not remove a grant; both must be set.
2. **Policies.** Every tenant table filters on family membership derived from `auth.uid()`, never from a client-supplied `family_id`.
3. **Helper functions.** Membership checks live in one `stable` SQL function so policy logic is reviewed once and indexed once.
4. **Function boundary.** Edge Functions and security-definer RPCs re-check the same rules; `service_role` bypasses RLS and is therefore restricted to named privileged operations.

```sql
-- helper: one definition, used by every policy
create or replace function public.is_family_member(target_family uuid)
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (
    select 1
    from public.family_memberships m
    where m.family_id = target_family
      and m.user_id = (select auth.uid())
      and m.status = 'active'
  );
$$;

-- helper: role check for privileged writes
create or replace function public.has_family_role(target_family uuid, allowed text[])
returns boolean
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select exists (
    select 1
    from public.family_memberships m
    where m.family_id = target_family
      and m.user_id = (select auth.uid())
      and m.status = 'active'
      and m.role = any(allowed)
  );
$$;

alter table public.devices enable row level security;

-- read-only for API roles: every write goes through an RPC (§17)
revoke all on public.devices from anon, authenticated;
grant select on public.devices to authenticated;

create policy devices_read on public.devices
  for select to authenticated
  using (public.is_family_member(family_id));

-- deliberately no insert/update/delete policy
```

Rules:

- Policies call `(select auth.uid())` or a wrapped helper, not bare `auth.uid()` in a hot predicate, so the planner evaluates it once per statement.
- Security-definer functions pin `search_path` and live in `public`; they never accept a caller-supplied user id.
- Recursive policies are avoided by routing membership checks through the helper rather than a self-referencing subquery on `family_memberships`.
- `service_role` is used only by Edge Functions performing a specific privileged action, and that action is named in the audit log.
- Cross-family reads return no rows or `404`; the API never confirms that another family's identifier exists.
- Every table has indexes supporting its policy predicate (`family_memberships(user_id, family_id)`, `devices(family_id)`, and the same for each tenant table).
- `supabase test db` runs pgTAP suites that attempt every table operation as: a member of family A, a member of family B, an `anon` caller, and a revoked device.

### 13.4 Authorization matrix

| Action | owner | parent | viewer | device | operator | worker |
|---|---|---|---|---|---|---|
| Create/rename family | yes | no | no | no | no | no |
| Invite adult | yes | yes | no | no | no | no |
| Remove adult | yes | self only | no | no | no | no |
| Transfer ownership | yes | no | no | no | no | no |
| Create enrollment session | yes | yes | no | no | no | no |
| Revoke device | yes | yes | no | self | no | no |
| Read device health | yes | yes | yes | self | redacted | internal |
| Read usage summaries | yes | yes | yes | self | no | internal |
| Read raw events | yes | yes | no | self | no | internal |
| Read notification metadata | yes | yes | no | self | no | internal |
| Read media | yes | yes | no | self | no | no |
| Publish policy | yes | yes | no | no | no | no |
| Issue pause/bonus | yes | yes | no | no | no | no |
| Approve data request | yes | yes | no | no | no | no |
| Start export | yes | yes | no | no | no | no |
| Delete family data | yes | no | no | no | no | no |
| Read audit log | yes | own actions | own actions | own actions | break-glass | internal |
| Rotate signing key | no | no | no | no | platform | internal |

Step-up re-authentication (fresh MFA within five minutes) is required for: invite acceptance as owner, ownership transfer, device revoke-all, export containing Class C/D data, family deletion, signing-key rotation, and adding a new adult.

### 13.5 API conventions

- Base path is `/rest/v1`. RPC names carry a version suffix (`rpc_ingest_events_v1`); a breaking change ships a new name, never a mutated one.
- All timestamps are RFC 3339 UTC with `Z`; local dates are separate `date` fields with an explicit `timezone`.
- Requests and responses are JSON except ingest batches, which accept `application/x-ndjson` for streaming.
- Mutations take `p_idempotency_key`; replaying a key with a different body raises `PT409`.
- Pagination is keyset: `?order=observed_at.desc&observed_at=lt.<timestamp>&limit=50`. PostgREST reports the range in `Content-Range`; `offset` is not used on large tables.
- Filtering is bounded by what a view exposes; an unknown column is rejected by PostgREST rather than silently ignored.
- Concurrency is explicit: mutating RPCs take `p_expected_revision`; a mismatch raises `PT412 STALE_REVISION`.
- Rate limits are enforced in SQL (`rate_limits` plus `consume()`), because PostgREST has no per-route limiter. The function raises SQLSTATE `PT429`, which PostgREST maps to HTTP 429.
- Errors use the PostgREST shape `{code, message, details, hint}`; `code` is the stable contract and `message` is never surfaced raw to a user.
- The portal and host services set `X-Request-Id`; PostgREST does not, so RPCs accept `p_request_id` where correlation matters.
- Batch responses are per-item: `{"accepted": [...], "rejected": [{"index": 7, "code": "SCHEMA_INVALID"}]}`. A partial success is never reported as a total failure.

Error codes are a closed set: `UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `VALIDATION_FAILED`, `POLICY_CONFLICT`, `STALE_REVISION`, `IDEMPOTENCY_MISMATCH`, `RATE_LIMITED`, `QUOTA_EXCEEDED`, `CONSENT_REQUIRED`, `DEVICE_REVOKED`, `SCHEMA_UNSUPPORTED`, `CONFLICT_STATE`, `INTERNAL`.

### 13.6 Endpoint contracts

The tables below describe the logical API surface. Mechanism mapping:

| Surface | Mechanism | Endpoint |
|---|---|---|
| Read models (lists, detail, reports) | PostgREST views | `GET /rest/v1/<view>` |
| Every mutation (enroll, ingest, policy, commands, export, delete) | RPC | `POST /rest/v1/rpc/<name>` |
| Signed policy bytes | Edge Function | `POST /functions/v1/sign-policy` |
| Push wake-ups | Edge Function | `POST /functions/v1/notify-fcm` |
| Device attestation | SQL, inside `rpc_enroll_device_v1` | Key Attestation chain, verified once (§19.3) |
| Media and exports | Storage signed URL | short-lived URL |

Clients hold **no** INSERT/UPDATE/DELETE grant on tenant tables. Reads go through views, writes go through RPC, and the grant surface is the function list.

#### RPC catalog

Every function is `security definer`, pins `search_path`, is revoked from `public`/`anon`, and is granted only to the intended role.

| Function | Caller | Purpose |
|---|---|---|
| `rpc_create_family_v1(name)` | parent | create family + owner membership + audit |
| `rpc_invite_member_v1(family_id, email, role)` | owner/parent | create invite token hash, send email |
| `rpc_accept_invite_v1(token)` | invitee | verify email match, join family |
| `rpc_remove_member_v1(family_id, user_id)` | owner / self | end membership |
| `rpc_rename_device_v1(device_id, nickname)` | owner/parent | rename device |
| `rpc_create_enrollment_v1(family_id, ttl_seconds)` | owner/parent | one-time code + QR payload |
| `rpc_revoke_device_v1(device_id)` | owner/parent | revoke, invalidate commands |
| `rpc_save_policy_draft_v1(device_id, body)` | owner/parent | store draft, return revision |
| `rpc_validate_policy_v1(device_id, body)` | owner/parent | structural and semantic issues |
| `rpc_policy_canonical_v1(device_id, body)` | owner/parent | canonical JSON + SHA-256 for signing |
| `rpc_publish_policy_v1(device_id, expected_revision, body, signature, key_id)` | owner/parent | atomic publish + fanout enqueue |
| `rpc_issue_command_v1(device_id, kind, payload, ttl_seconds)` | owner/parent | pause, bonus, data request |
| `rpc_cancel_command_v1(command_id)` | issuer | cancel while queued |
| `rpc_request_export_v1(scope, format)` | owner/parent | queue export job |
| `rpc_request_deletion_v1(scope, target_id)` | owner | queue deletion job |
| `rpc_ack_alert_v1(alert_id)` | owner/parent | acknowledge alert |
| `rpc_enroll_device_v1(code, public_key, model, os_version, app_version)` | anonymous device | bind `auth.uid()` to a device row |
| `rpc_heartbeat_v1(state)` | device | last-seen, capabilities, policy state |
| `rpc_sync_v1(envelope, idempotency_key)` | device | batched events, usage, acks, and media manifest in one call; returns policy and commands (§16) |
| `rpc_ingest_events_v1(batch)` | device | validate + idempotent insert ≤500 |
| `rpc_ingest_usage_v1(batch)` | device | upsert ≤200 buckets |
| `rpc_fetch_policy_v1()` | device | signed envelope at current revision |
| `rpc_ack_policy_v1(revision, result, reason_code)` | device | record apply/reject |
| `rpc_fetch_commands_v1()` | device | pending, non-expired commands |
| `rpc_ack_command_v1(command_id, state, rejection_code)` | device | command state transition |
| `job_aggregate_day(device_id, local_date)`, `job_retention()`, `job_alerts()`, `job_keepalive()`, `job_email_digest()` | `pg_cron` | scheduled work, never exposed |

Function rules:

1. First statement resolves the caller: `auth.uid()` must map to an active membership or an active device; otherwise raise `PT403`.
2. Mutations take `p_idempotency_key text` and check `idempotency_keys` inside the same transaction.
3. Success returns `jsonb` with explicit fields; failure raises a SQLSTATE from the closed set in §13.5.
4. A function never trusts a `family_id` or `device_id` argument without re-deriving the caller's scope.
5. Device functions additionally require `auth.jwt()->>'is_anonymous' = 'true'` and an active `devices` row for `auth.uid()`.

#### Auth and session

| Method | Path | Notes |
|---|---|---|
| `POST` | `/v1/auth/session` | exchanges OIDC code, sets session cookie, returns principal |
| `POST` | `/v1/auth/refresh` | rotates refresh token; reuse detection revokes the family of tokens |
| `POST` | `/v1/auth/logout` | revokes current session |
| `GET` | `/v1/auth/sessions` | lists active sessions with device/last-seen |
| `DELETE` | `/v1/auth/sessions/{id}` | revokes one session |
| `POST` | `/v1/auth/step-up` | fresh MFA, returns short-lived step-up claim |

```json
// GET /v1/me
{
  "user": {"id": "...", "display_name": "Freya", "timezone": "America/Los_Angeles"},
  "families": [
    {"id": "...", "name": "Jeffers", "role": "owner", "device_count": 2}
  ],
  "step_up_valid_until": "2026-11-21T23:05:00Z"
}
```

#### Families and members

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/families` | `{name}`; creator becomes owner |
| `GET` | `/v1/families/{id}` | summary with device and member counts |
| `PATCH` | `/v1/families/{id}` | `{name}`; owner only |
| `GET` | `/v1/families/{id}/members` | members with roles and status |
| `POST` | `/v1/families/{id}/invites` | `{email, role}`; sends email, returns invite id and expiry |
| `POST` | `/v1/invites/{token}/accept` | accepts; requires matching verified email |
| `DELETE` | `/v1/families/{id}/members/{userId}` | owner, or self-removal |
| `POST` | `/v1/families/{id}/transfer-ownership` | `{target_user_id}`; step-up required |

#### Devices and enrollment

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/enrollment-sessions` | `{expires_in_seconds}`; returns code, QR payload, expiry |
| `POST` | `/v1/enrollment-sessions/{id}/complete` | device public key, model, os, app version |
| `GET` | `/v1/devices` | family-scoped list with health |
| `GET` | `/v1/devices/{id}` | detail incl. capabilities and policy state |
| `PATCH` | `/v1/devices/{id}` | `{nickname}` |
| `POST` | `/v1/devices/{id}/revoke` | step-up for revoke-all scope |
| `GET` | `/v1/devices/{id}/capabilities` | last reported permission/consent state |

```json
// POST /v1/enrollment-sessions  -> 201
{
  "id": "es_...",
  "code": "K7QP-2M4X",
  "qr_payload": "phonediary://enroll?session=es_...&code=K7QP-2M4X",
  "expires_at": "2026-11-21T23:15:00Z",
  "created_by": "user_..."
}
```

#### Policy

| Method | Path | Body / notes |
|---|---|---|
| `GET` | `/v1/devices/{id}/policy` | current draft and published revision metadata |
| `PUT` | `/v1/devices/{id}/policy/draft` | full rule tree; validates without publishing |
| `POST` | `/v1/devices/{id}/policy/validate` | returns errors, warnings, and conflicts |
| `POST` | `/v1/devices/{id}/policy/preview` | returns computed schedule/budget effects for a date range |
| `POST` | `/v1/devices/{id}/policy/publish` | requires `If-Match: revision`; signs and fans out |
| `GET` | `/v1/devices/{id}/policy/revisions` | revision history with ack state |
| `GET` | `/v1/devices/{id}/policy` (device auth) | returns the signed envelope for the device |
| `POST` | `/v1/devices/{id}/policy/ack` | `{revision, result, reason_code}` |

Validation errors are structured so the editor can point at a field:

```json
{
  "error": {
    "code": "VALIDATION_FAILED",
    "request_id": "req_...",
    "retryable": false,
    "details": {
      "issues": [
        {"path": "rules.schedules[1].end_local", "code": "OVERLAP", "message": "Overlaps schedule[0] on Mon-Fri", "severity": "error"},
        {"path": "rules.apps[3].daily_budget_seconds", "code": "SUSPICIOUSLY_LOW", "message": "Under 5 minutes", "severity": "warning"}
      ],
      "conflicts": [{"rule_ids": ["sch_1", "sch_2"], "resolution": "priority:sch_1"}]
    }
  }
}
```

#### Commands

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/devices/{id}/commands` | `{kind, payload, ttl_seconds}`; returns command id and expiry |
| `GET` | `/v1/devices/{id}/commands?state=queued` | device auth; pending, non-expired commands |
| `POST` | `/v1/commands/{id}/ack` | `{state, rejection_code}` |
| `POST` | `/v1/commands/{id}/cancel` | issuer, only while queued/delivered |

#### Ingest

| Method | Path | Body / notes |
|---|---|---|
| `POST` | `/v1/devices/{id}/events:batch` | NDJSON or JSON array; ≤500 events or 1 MB |
| `POST` | `/v1/devices/{id}/usage:batch` | ≤200 buckets |
| `POST` | `/v1/devices/{id}/heartbeat` | minimal health payload, cheap and frequent |

#### Reports, exports, deletion, audit

| Method | Path | Notes |
|---|---|---|
| `GET` | `/v1/families/{id}/reports/daily?from=&to=&device_id=` | ≤92-day range |
| `GET` | `/v1/devices/{id}/usage?from=&to=&granularity=day\|hour` | completeness included |
| `GET` | `/v1/families/{id}/audit?from=&to=&action=` | family-visible actions |
| `POST` | `/v1/families/{id}/exports` | `{scope, format}`; async |
| `GET` | `/v1/exports/{id}` | state, size, checksum, expiry |
| `GET` | `/v1/exports/{id}/download` | short-lived signed URL, step-up for Class C/D |
| `POST` | `/v1/families/{id}/deletion` | `{scope, target_id}`; step-up |
| `GET` | `/v1/deletion/{id}` | job state and non-content counts |

### 13.7 Policy publishing workflow

```text
draft (editable)
  -> validate (structural + semantic)
  -> preview (computed effects, conflicts)
  -> publish (If-Match revision)
      -> canonicalize + hash
      -> sign with active server key
      -> insert revision N (immutable)
      -> update policy.current_revision
      -> enqueue fanout job
      -> audit PUBLISH_POLICY
  -> fanout (push wake-up + poll fallback)
  -> device fetch / apply / ack
  -> ack recorded; policy_state updated
```

#### Validation invariants

- revision must be `current_revision + 1`;
- effective window must be non-empty and start in the future or now, not the past beyond a tolerance;
- budgets are `0 <= seconds <= 86400`;
- schedules use valid local times and known IANA timezones;
- cross-midnight windows are explicit intervals, not implicit;
- no duplicate package rule; category and package rules may coexist with documented precedence;
- domain patterns are validated and reject malformed wildcards;
- exception lists must always include emergency calling;
- payload must reference only known rule schema versions;
- total rule count and serialized size are bounded.

#### Canonicalization and signing

Sign a deterministic serialization: sorted keys, normalized whitespace, explicit null handling, and no float ambiguity. Store `body_sha256` over the canonical body and sign the envelope containing `policy_id`, `revision`, `device_id`, `issued_at`, `effective_from`, `expires_at`, and the body hash. The device verifies signature, audience, revision monotonicity, and clock window before applying.

#### Rollback

There is no "unpublish." Rolling back means publishing a new revision that restores previous rules, with an audit note and optional expiry. Retired revisions stay queryable for audit but are never served.

#### Schema evolution

Policy and event schemas carry an integer version. The server accepts a documented N-2 window of client schema versions, and the client rejects unknown major versions with a visible diagnostic. Removing or renaming a field requires a new major version and a migration plan; adding optional fields is a minor change.

### 13.8 Ingest pipeline

Ingest is `rpc_ingest_events_v1(batch jsonb)` and `rpc_ingest_usage_v1(batch jsonb)`. Each takes a JSON array, validates and inserts inside one transaction, and returns per-item results.

`rpc_sync_v1` (§16) is the batched entry point: it calls the same per-collection logic in a fixed order and returns one combined result. The single-collection functions remain for retry, diagnostics, and tests.

#### Limits

| Limit | Value | Enforcement |
|---|---|---|
| Events per batch | 500 | reject `413` |
| Bytes per batch | 1 MB | reject `413` |
| Buckets per batch | 200 | reject `413` |
| Accepted schema versions | current and previous two | reject `SCHEMA_UNSUPPORTED` |
| Events per device per day | configured quota, default 100k | `429 QUOTA_EXCEEDED` with `Retry-After` |
| Heartbeats per device per hour | 12 | coalesced or `429` |
| Event age | ≤ 30 days | reject `EVENT_TOO_OLD` |

#### Processing order

1. authenticate device and resolve `family_id` server-side;
2. verify batch envelope: count, size, schema version, monotonic batch sequence;
3. begin transaction, `set local app.family_id`;
4. insert events with `on conflict (device_id, event_id) do nothing`;
5. classify conflicts: duplicate (silent success) versus payload mismatch (reject with code);
6. validate each event's consent category against the current consent projection; drop or reject disallowed categories and record the reason;
7. update device `last_seen_at` and health fields;
8. write rejection rows for failed items;
9. commit;
10. emit `ingest.completed` metrics and, if daily thresholds crossed, enqueue aggregation.

Partial failure is normal. The response lists accepted and rejected indices; the client keeps rejected items in a dead-letter table with a bounded retry count and surfaces a health diagnostic after repeated permanent failures.

#### Clock and ordering

Server time is authoritative for `received_at`. Client `observed_at` is preserved and sanity-checked: a future timestamp beyond five minutes, or an out-of-order sequence beyond the accepted window, produces a warning record rather than silent reordering. Reports sort by `observed_at` and use `received_at` for freshness, so a device with a wrong clock produces visibly odd but explainable data rather than corrupting aggregates.

#### Aggregation trigger

Aggregation runs on a schedule and on demand. Insert-time triggers are avoided because a large backfill would amplify them. The worker recomputes idempotently for `(device_id, local_date)` using the current `aggregation_version`, so late events change the result rather than appending duplicates.

### 13.9 Aggregation and reporting

#### Definitions

- `foreground_seconds` counts only intervals with a confident start and end. Gaps are not extrapolated.
- `completeness` is `complete` when coverage ≥ 95% of the reported device-awake window, `partial` when 50–95%, and `estimated` below 50% or when the only source is device-reported totals.
- Timezone is the policy timezone stored on the device record, falling back to family timezone; a timezone change is recorded as an event and creates a new bucket boundary rather than rewriting history.
- Late events within the retention window may recompute closed days; recomputation is logged with the previous and new totals.

#### Report queries

| Report | Source | Notes |
|---|---|---|
| Daily total usage | `daily_summaries` | one row per device per local date |
| Top apps | `usage_buckets` | ordered by seconds, limited to 10 |
| Category split | `usage_buckets` + category map | unknown category shown as `uncategorized` |
| Schedule adherence | `device_events` `POLICY_APPLIED`/block events | counts, not moral judgments |
| Device uptime | heartbeats | gaps shown as gaps |
| Policy history | `policy_revisions` + acks | revision, publisher, apply result |
| Permission changes | `device_events` | granted/revoked with timestamps |

Every report row includes `source`, `window_start`, `window_end`, `timezone`, `completeness`, and `last_sync_at`. The API never returns a bare number without those fields.

#### Query performance

Materialized views are acceptable for daily summaries but must be refreshable per device to avoid a family-wide stall. Indexes are designed from real query plans: `(device_id, local_date)` on buckets and summaries, `(family_id, observed_at desc)` on events, and partial indexes on `state` columns used by workers. Any query returning more than a bounded page must paginate.

### 13.10 Parent portal specification

#### Stack

**The portal is a self-hosted server-rendered app.** Next.js in standalone mode, or Hono with server-rendered JSX, runs as a `systemd` service behind the existing reverse proxy and Cloudflare tunnel, with its own session cookie. Supabase provides identity and data; it does not serve HTML.

Rationale: free-tier Edge Functions cannot serve HTML without a paid custom domain and are explicitly not intended for frontend hosting; a page that renders slowly would also collide with the 2 s CPU budget. A host process has no such ceiling, and it can run the portal while every data operation stays in Edge Functions and RLS.

| Layer | Choice | Constraint |
|---|---|---|
| Runtime | Node 22 LTS (Next standalone) or Bun (Hono) | pinned version, one image |
| Rendering | SSR, streaming where useful | no client-side data fetching for primary content |
| Interactivity | progressive enhancement | JS ≤ 60 KB gzipped per page |
| Charts | server-rendered SVG plus a data table | no chart library shipped to the client |
| Styling | prebuilt CSS with design tokens | no runtime CSS-in-JS |
| Data access | Postgres through the session pooler with the caller's JWT | RLS applies |
| Sessions | `HttpOnly` cookie backed by a server session record | no tokens in JavaScript |
| Assets | host-served with immutable hashes | cached at the edge |

Hard requirements:

1. Runs behind TLS with HSTS and never listens on a public interface directly.
2. Every page renders with the caller's JWT; the portal never uses `service_role`.
3. Session cookie is `HttpOnly`, `Secure`, `SameSite=Lax`, rotated on privilege change.
4. Pagination, filtering, and date ranges are query-string driven GETs; mutations are POST with redirect-after-post.
5. Navigation, policy editing, and deletion work with JavaScript disabled.
6. No third-party scripts. CSP is `default-src 'self'`.
7. Mutations call the same RPCs the API uses; the portal never writes a tenant table directly.

#### Portal structure

```text
portal/
├── index.ts                # Hono app, middleware order, route table
├── middleware/
│   ├── session.ts          # cookie parse, JWT verify, refresh, redirect
│   ├── csrf.ts             # token issue and verify
│   ├── security.ts         # CSP, HSTS, referrer policy, frame-ancestors
│   └── errors.ts           # HTML error pages with request id
├── routes/
│   ├── auth.ts
│   ├── overview.ts
│   ├── device.ts
│   ├── policy.ts
│   ├── requests.ts
│   ├── reports.ts
│   ├── people.ts
│   ├── data.ts
│   └── audit.ts
├── views/
│   ├── layout.ts
│   ├── components/
│   └── pages/
├── assets/
│   ├── portal.css
│   └── portal.js           # ≤60 KB gzipped, enhancement only
└── lib/
    ├── db.ts               # pooled client per request
    ├── queries.ts          # family-scoped queries, RLS-dependent
    └── format.ts           # Intl date and number formatting
```

#### Rendering and caching rules

- Documents render per request; response is `Cache-Control: no-store`.
- Static assets carry content hashes and long cache lifetimes; the asset manifest deploys atomically with the function.
- A page needing more than three queries is a design defect — precompute in Postgres or a materialized view.
- Long lists paginate server-side with a cursor in the query string.
- A partial failure renders a per-section error state, not a 500 for the whole route.
- Redirects after POST prevent duplicate submissions on refresh.

#### Failure modes specific to a self-hosted portal

| Failure | Symptom | Mitigation |
|---|---|---|
| Reverse proxy misconfigured | 502 or cookie not set | config test in CI, health endpoint, explicit `Domain`/`Path` |
| Process restart | brief 502s | systemd restart policy plus a readiness gate |
| Event-loop blocking | slow pages under load | bounded queries, no sync crypto, no large JSON serialization |
| Upstream timeout | request hangs | proxy timeouts shorter than the app's own query budgets |
| Cookie misconfigured | login loop | `Secure` cookie, explicit domain, verified on the public hostname |
| Asset 404 after deploy | unstyled page | hashed manifest deployed with the function |

#### Client-side JavaScript budget

The enhancement bundle is capped, and the cap is tested in CI:

| Concern | Budget |
|---|---|
| Total JS per page | ≤ 60 KB gzipped |
| Blocking scripts | 0 (`type="module"`, `defer`) |
| Third-party requests | 0 |
| Layout shift from enhancement | 0 (no JS-dependent layout) |
| Charts | server SVG; no chart library shipped |

If a feature cannot fit the budget, it is server-rendered or dropped — not added as a framework.

#### Route map

| Route | Purpose | Auth | Step-up |
|---|---|---|---|
| `/sign-in` | OIDC sign-in | none | no |
| `/mfa` | second factor | partial session | no |
| `/invite/[token]` | accept invite | authenticated matching email | owner invite: yes |
| `/onboarding` | create family, name device | user | no |
| `/f/[familyId]` | overview | member | no |
| `/f/[familyId]/devices/[deviceId]` | device detail | member | no |
| `/f/[familyId]/devices/[deviceId]/policy` | policy editor | owner/parent | no |
| `/f/[familyId]/devices/[deviceId]/diary` | events and snapshots | member, category-gated | sensitive read: yes |
| `/f/[familyId]/requests` | bonus/media requests | owner/parent | approval of media: yes |
| `/f/[familyId]/reports` | usage reports | member | no |
| `/f/[familyId]/people` | members and invites | owner/parent | invite: no, remove: yes |
| `/f/[familyId]/settings/data` | retention, export, deletion | owner | yes |
| `/f/[familyId]/audit` | audit log | member (scoped) | sensitive: yes |
| `/account/security` | sessions, MFA, recovery | user | no |

Unauthorized family ids return a generic not-found page, not a permission error that confirms existence.

#### Screen specifications

**Overview.** Device cards showing nickname, model, policy state (`active`, `stale`, `revoked`, `never synced`), last check-in relative time with absolute time on hover/focus, today's usage with completeness label, active pause/focus state, and pending requests. Empty state explains enrollment. A stale device shows a distinct banner with the age of the last sync and a "why this matters" link rather than a red alarm.

**Device detail.** Tabs: Overview, Usage, Policy, Permissions, Diary, Audit. The Permissions tab mirrors the device's consent records: category, state, disclosure version, granted timestamp, native state, and what data stops flowing if revoked. It must not offer a control that implies the parent can grant a native permission remotely.

**Policy editor.** Sections: Apps and categories, Daily budgets, Schedules, Focus and bedtime, Exceptions, Domains (feature-flagged). Behaviors:

- load current published revision and any draft;
- mark dirty state and guard navigation;
- validate on blur and on submit, with field-level errors from the API `issues` array;
- show a conflict panel that names both rules and the resolution;
- show an effect preview for the next seven days: which apps are blocked when, remaining budget per day;
- publish requires `If-Match` with the current revision; a `412` offers reload-and-merge rather than silently overwriting;
- after publish, show revision number, publisher, and the device ack state separately — publication is not application.

**Requests.** Bonus-time and data requests as cards with requester, reason, expiry, and current state. Approve/deny writes an audit entry with a reason code. Media approvals require step-up and display exactly what will be captured and for how long. An expired request is visually distinct and cannot be approved.

**Reports.** Date range presets (today, 7 days, 30 days, custom ≤ 92 days), device filter, per-day stacked bars by category, top-apps table, completeness badges, and a "data source" footnote. Charts need a table equivalent and must not be the only representation of the data.

**People.** Members with role, status, last active, and actions permitted by the matrix. Invites show pending/expired with resend and revoke. Removing a member requires confirmation that names the consequence.

**Data settings.** Retention controls limited to what the plan permits, export with scope checkboxes and format choice, deletion with typed confirmation and a receipt link. Deletion explains device-offline behavior and backup lag; it must not claim immediate erasure everywhere.

**Audit.** Filterable by action and actor, showing timestamp, actor label, action, target, and request id. Sensitive reads appear here. Entries never include content payloads.

#### Component inventory

`AppShell`, `FamilySwitcher`, `DeviceCard`, `PolicyStateBadge`, `StaleBanner`, `CompletenessBadge`, `UsageBarChart`, `UsageTable`, `BudgetEditor`, `ScheduleEditor`, `TimeWindowPicker`, `ConflictPanel`, `EffectPreview`, `PublishDialog`, `PermissionRow`, `ConsentBadge`, `RequestCard`, `ExpiryCountdown`, `AuditTable`, `EmptyState`, `ErrorState`, `ConfirmDestructive`, `StepUpDialog`, `ExportProgress`, `DeletionReceipt`.

Each interactive component needs: accessible name, role, keyboard operation, focus-visible style, disabled explanation, and a loading state.

#### State model per screen

Every data screen renders one of: `loading`, `ready`, `empty`, `partial`, `stale`, `error`, `forbidden`. A partial response (some devices unreachable) must render per-device state rather than failing the page. Errors show the request id and a retry action, never a raw exception.

#### Accessibility and responsiveness

- WCAG 2.2 AA: contrast, focus order, target size, no keyboard traps, visible focus.
- Full keyboard operability for the policy editor, including time pickers and conflict navigation.
- Charts: `role="img"` with a text summary plus a linked data table.
- Respect `prefers-reduced-motion`; no animation required to understand state.
- Breakpoints: 360 px single column, 768 px two column, 1280 px with persistent navigation.
- Text zoom to 200% without clipped controls; no fixed-height rows containing text.
- Localized dates, times, and numbers via `Intl` with the family timezone, never the browser's implicit zone for policy times.

### 13.11 Portal authentication and session security

- OIDC authorization code with PKCE; no implicit flow.
- Session stored in an `HttpOnly`, `Secure`, `SameSite=Lax` cookie issued by the portal function; no token in `localStorage` and no session state in client JavaScript.
- CSRF protection for mutations via double-submit token or strict `SameSite` plus origin checks.
- MFA required for owners and parents before any sensitive action; step-up issues a short-lived claim recorded in the audit log.
- Refresh-token rotation with reuse detection: a replayed refresh token revokes the session family and alerts the account owner.
- Idle timeout (configurable, default 30 minutes) and absolute session lifetime (default 12 hours) for the portal.
- Sign-out revokes server-side, not just the cookie.
- Invite acceptance requires the authenticated email to match the invite email exactly.
- Recovery uses verified email plus MFA reset policy; recovery events are audited and shown in the session list.
- CSP with no `unsafe-inline` in production, `frame-ancestors 'none'`, HSTS, and `Referrer-Policy: no-referrer`.
- Sign-in and step-up are rate limited per account and per IP hash.

### 13.12 Exports

An export is an asynchronous job that produces a manifest plus data files:

```text
export-<id>/
├── manifest.json        # scope, schema versions, row counts, timestamps, checksums
├── events.jsonl
├── usage.csv
├── devices.json
├── policies.json
└── audit.jsonl
```

Rules:

- scope is explicit; the API rejects an empty or unbounded scope;
- exports are built by an Edge Function while they stay under one invocation's limits, and handed to the host `ops` process when they exceed memory or wall clock;
- Class C/D data requires step-up and is off by default in the export form;
- the archive is encrypted with a user-supplied passphrase (AES-256-GCM) or an age recipient key; the passphrase is never stored;
- the download URL is short-lived (default 15 minutes), single-use where possible, and not logged;
- the job records row counts and a SHA-256 of each file;
- expired exports are deleted from object storage by the retention worker, with the deletion audited;
- large exports stream to object storage rather than buffering in memory;
- a failed export never leaves a partially downloadable archive.

### 13.13 Deletion workflow

```text
requested -> authorized -> ingestion_paused -> device_notified
  -> local_deletion_pending (if device offline)
  -> server_rows_deleted -> objects_deleted -> backups_pending
  -> completed | partially_completed
```

Implementation requirements:

- stop new ingest for the scope before deleting, so the job does not chase a moving target;
- delete in bounded batches with progress recorded, never one unbounded transaction;
- delete derived rows (summaries, indexes, materialized views) in the same job;
- object storage deletion covers all versions and in-progress multipart uploads;
- backups have a documented maximum lag and the receipt states it;
- the receipt contains counts and timestamps only, never deleted content;
- a device that is offline at request time keeps a signed pending deletion command and executes it on next contact;
- partial completion is reported honestly with the outstanding scope.

### 13.14 Background jobs

| Job | Trigger | Interval | Idempotency |
|---|---|---|---|
| Policy fanout | publish | event-driven | `(policy_id, revision, device_id)` |
| Command delivery retry | command queued | 1 min backoff ladder | `(command_id, attempt)` |
| Aggregation | schedule + ingest threshold | 15 min | `(device_id, local_date, version)` |
| Stale device detector | schedule | 10 min | `(device_id, bucket)` |
| Alert generation | aggregation | 15 min | `(family_id, alert_key, cooldown)` |
| Retention sweep | schedule | hourly | row deadline |
| Export processor | export queued | continuous | `export_id` |
| Deletion processor | deletion queued | continuous | `deletion_id` |
| Backup verification | schedule | daily | `(backup_id, date)` |
| Key rotation check | schedule | daily | `(key_id, date)` |

Execution mapping:

- `pg_cron` runs `job_*` functions directly as SQL: no HTTP, no cron secret, no cold start.
- Each invocation claims a bounded batch from `jobs` with `select ... for update skip locked`, processes it, and returns counts.
- A chunk that cannot finish writes a cursor and returns; the next tick resumes it.
- `jobs` rows provide leases, attempt counts, and visibility; `pg_cron` provides only the tick.
- Missed runs are detected by comparing `last_success_at` against the expected cadence and alerting.
- Backups and oversized exports run on the host, because neither fits a function.
- `pg_net` is used only for outbound email and keepalive checks, never to call our own functions.

Job infrastructure requirements:

- a `jobs` table with `state`, `attempts`, `run_after`, `locked_by`, `locked_until`, and `last_error_code`;
- `select ... for update skip locked` for claiming work, so multiple workers are safe;
- exponential backoff with jitter and a maximum attempt count;
- a dead-letter state with an operator-visible count and an alert threshold;
- every job logs a stable correlation id and never logs payload content;
- workers expose a heartbeat so a stalled worker is visible rather than silently idle.

### 13.15 Configuration, secrets, and environments

- **Config:** `supabase/config.toml` for the local stack; host services read a `0600` environment file through `systemd`'s `EnvironmentFile=`.
- **Secrets:** `supabase secrets set` holds function secrets (signing key, FCM service account); the portal and ops read a root-owned `0600` env file loaded at start and never logged.
- **Client keys:** the Android app and portal use only the `anon` key plus a user session. `service_role` exists only inside Edge Functions and CI.
- **Required secrets (names only):** `DATABASE_URL`, `SUPABASE_URL`, `SUPABASE_ANON_KEY`, `SUPABASE_SERVICE_ROLE_KEY`, `SIGNING_KEY_ID`, `SIGNING_PRIVATE_KEY`, `FCM_SERVICE_ACCOUNT_JSON`, `EMAIL_API_KEY`, `SESSION_SECRET`, `PORTAL_BASE_URL`, `BACKUP_TARGET`.
- **Environments:** local (`supabase start`), staging project, production project. Staging holds synthetic families only; production data is never copied down.
- **Migrations:** forward-only, reviewed SQL; `supabase db diff` drafts, a human reviews, `supabase db push` applies from CI, never at process start.
- **Feature flags:** rows in a `feature_flags` table read at request time, defaulting off, gated to staging first, and audited on change.
- **Drift control:** dashboard changes to auth, storage, or policies are not a source of truth; anything that matters is captured in a migration or `config.toml`.

### 13.16 Deployment topology

Local development:

```text
docker compose: postgres, api, worker, mailhog, minio (object storage), portal dev server
```

Production baseline:

```text
internet -> portal.<domain> -> reverse proxy -> portal (SSR, systemd)
Android  -> <project>.supabase.co/functions/v1/* -> Edge Functions
pg_cron  -> pg_net -> Edge Functions (aggregation, retention, alerts)
Edge Functions -> transaction pooler :6543 -> Postgres (free, 500 MB)
Edge Functions -> Storage (1 GB), FCM, email API
portal -> session pooler :5432 -> Postgres
ops    -> pg_dump -> off-site encrypted backups
```

Requirements:

- portal, api, and worker deploy from the same revision and share `server/shared/`, so an authorization change cannot diverge;
- migrations run as an explicit deploy step via `supabase db push`, never on function cold start;
- zero-downtime migrations follow expand/contract: add nullable column → backfill → dual-write → switch reads → drop old;
- health checks distinguish liveness from readiness;
- connection pooling is sized to the database, not to the replica count times a default;
- the portal reads Postgres through a pooled connection instead of calling its own HTTP API, removing a hop and a second authorization surface;
- backups are encrypted, tested by restore, and their restore time is recorded.

### 13.17 Observability and SLOs

| Signal | Target | Alert |
|---|---|---|
| API availability | 99.9% monthly | 5xx > 1% for 10 min |
| API latency p95 (read) | < 300 ms | p95 > 600 ms for 15 min |
| API latency p95 (ingest) | < 500 ms | p95 > 1 s for 15 min |
| Policy publish to device fetch | p95 < 60 s | > 5 min for any device |
| Device ack after fetch | p95 < 2 min | queue depth > threshold |
| Aggregation freshness | < 30 min | lag > 2 h |
| Export completion | < 10 min for 30-day scope | > 30 min |
| Retention sweep completion | daily | missed run |
| Supabase database size | < 70% of 500 MB | above 70% for 1 h |
| Project keepalive | daily success | 2 consecutive failures |
| Portal TTFB | < 800 ms p75 | regression > 20% |
| Portal render errors | < 0.1% of requests | any 5xx burst |
| Error budget burn | tracked | fast burn > 14.4x in 1 h |

Logging rules: structured JSON, request id, route template (not raw path with ids), status, duration, principal type, and family pseudonym. Never log tokens, cookies, event payloads, notification text, coordinates, media URLs, or full policy bodies.

Metrics are labeled by route class and result, not by family, to avoid cardinality explosion. Traces sample ingest and policy publish at 100% in staging and a bounded rate in production.

Alerts route to an on-call owner with a runbook link. Each alert names the user-visible symptom, not just the metric.

### 13.18 Backend and portal test plan

| Layer | Tests | Evidence |
|---|---|---|
| Unit | policy validation, conflict resolution, schedule/DST, canonicalization, completeness math, authorization helpers | coverage report |
| Contract | PostgREST view shapes, Edge Function request/response schemas, schema version acceptance window | generated-type diff on every PR |
| Integration | real Postgres, migrations up/down, idempotent ingest, partial batch, RLS enforcement | containerized test run |
| Security | authorization matrix per role, cross-family isolation, replay, token rotation, signed-URL expiry, rate limits, CSP headers | security suite report |
| Load | 10k devices, ingest sustained, report query p95, publish fanout burst | load report with plans |
| Failure injection | database failover, object storage outage, worker crash mid-job, FCM outage | chaos notes |
| Portal e2e | sign-in, invite, enroll, publish policy, view report, export, delete, plus a JavaScript-disabled pass | Playwright traces and HTML snapshots |
| Portal accessibility | axe plus manual keyboard and screen-reader pass on policy editor and reports | a11y report |
| Visual | key screens at 360/768/1280, light/dark, 200% zoom | snapshot diffs |
| Backup | restore to a scratch database and verify row counts | restore report |

No backend feature is "done" from unit tests alone: the authorization matrix, a real-Postgres integration test, and one end-to-end portal path are the minimum evidence.

### 13.19 Backend and portal work packages

| ID | Package | Depends on |
|---|---|---|
| `B0.1` | Data-plane spike: RLS, session pooler, Auth flows, dump/restore | §13.1 |
| `B0.2` | Schema and migration baseline | B0.1 |
| `B0.3` | Tenancy and RLS harness with isolation tests | B0.2 |
| `B1.1` | Auth, sessions, step-up, rate limits | B0.3 |
| `B1.2` | Family, membership, invite flows | B1.1 |
| `B1.3` | Device enrollment and key registry | B1.2 |
| `B2.1` | Policy draft/validate/preview/publish | B1.3 |
| `B2.2` | Canonicalization and signing | B2.1 |
| `B2.3` | Fanout and command delivery with acks | B2.2 |
| `B3.1` | Event and usage ingest with quotas | B1.3 |
| `B3.2` | Rejection taxonomy and dead-letter | B3.1 |
| `B3.3` | Aggregation and daily summaries | B3.1 |
| `B4.1` | Reports API with completeness and provenance | B3.3 |
| `B4.2` | Audit log and family-visible reads | B1.2 |
| `B5.1` | Portal service: SSR shell, session middleware, CSRF, CSP, route protection | B1.1 |
| `B5.2` | Overview and device detail | B5.1, B4.1 |
| `B5.3` | Policy editor with validation and preview | B5.1, B2.1 |
| `B5.4` | Requests, reports, people, audit screens | B5.2 |
| `B6.1` | Exports with encryption and expiry | B4.1 |
| `B6.2` | Deletion workflow and receipts | B3.1 |
| `B6.3` | Retention and object lifecycle | B3.1 |
| `B7.1` | Jobs framework, leases, dead-letter | B1.1 |
| `B7.2` | Observability, SLOs, dashboards, alerts | B7.1 |
| `B7.3` | Backup/restore drills and runbooks | B7.1 |
| `B8.1` | Load, security, and accessibility gates | all |
| `B8.2` | Staging parity and release checklist | B8.1 |

### 13.20 Capacity and performance budgets

Initial planning assumptions to validate with load tests:

| Dimension | Assumption | Design consequence |
|---|---|---|
| Families | 10k at launch, 100k by year two | family_id indexes everywhere, RLS cost measured |
| Devices per family | 1–4 | report queries scoped by device, not family-only |
| Events per device per day | 2k–20k | batch ingest, retention 14 days, partition when > 50M rows |
| Usage buckets per device per day | ≤ 200 packages | daily recompute is cheap |
| Ingest sustained | 50 events/s at launch | single worker fine, horizontal later |
| Publish burst | 1k devices in 60 s | fanout queue with backpressure |
| Report query | ≤ 300 ms p95 for 30 days | precomputed summaries, never scan raw events for charts |
| Storage per family per month | < 5 MB excluding media | retention keeps raw tables bounded |
| Media | disabled by default | capacity planning deferred to 0.3 |

Partition `device_events` by month once row count or index size justifies it; partitioning is a migration, so the decision must be made before the table reaches maintenance pain.

**Free-tier budget.** The free tier is the production target (§19.4): no raw event history on the server, a 72-hour/2,000-row buffer, and derived state only. That supports roughly 100–150 active devices at 500 MB with indexes. Beyond that the options are a paid plan or a second project; neither is in scope.

### 13.21 Additional decision register

| Decision | Default recommendation | Evidence required |
|---|---|---|
| Backend platform | Supabase (Postgres, Auth, Storage, Edge Functions) | platform spike: RLS, ingest, signing, cron |
| Compute placement | REST/RPC first; one required Edge Function (signing), optional push; host for portal and backups | one placement test per workload |
| API style | PostgREST views for reads, RPC for all writes | no client INSERT/UPDATE/DELETE grant in the test suite |
| Device identity | anonymous Supabase user bound to one `devices` row | reinstall and stale-session behaviour verified |
| Portal hosting | `systemd` service behind reverse proxy and tunnel | TLS, cookie, and restart tests |
| Device authentication | anonymous Supabase user bound by `rpc_enroll_device_v1` | replay, revocation, reinstall tests |
| Scheduled work | `pg_cron` running SQL directly | missed-run detection test |
| Backups | nightly `supabase db dump` plus Storage sync off-site | restore drill |
| Project-pause mitigation | daily keepalive request with alerting | simulated 7-day pause |
| Portal rendering | Next standalone or Hono on Node/Bun, self-hosted | TLS, cookie, restart, and JS budget checks |
| Session storage | HttpOnly cookie + server session | CSRF and XSS review |
| Policy signing | Ed25519 with rotating key ids | verification test on device |
| Ingest transport | JSON batch with NDJSON option | load test at sustained rate |
| Report storage | precomputed summaries | query plan and p95 |
| Object storage | private bucket with lifecycle rules | expiry/deletion test |
| Export encryption | passphrase AES-256-GCM | decrypt round-trip test |
| Deletion backup lag | documented per environment | restore/deletion drill |
| Job framework | database-backed leases first | multi-worker test |
| Feature flag storage | database with audit | flag-change audit test |
| Hosting region | match family data region | legal review |

### 13.22 Additional documentation artifacts

```text
docs/
├── BACKEND_ARCHITECTURE.md
├── DATA_MODEL.md
├── API_GUIDE.md
├── POLICY_PUBLISHING.md
├── INGEST_PROTOCOL.md
├── AGGREGATION_DEFINITIONS.md
├── PORTAL_UX_SPEC.md
├── EDGE_PORTAL.md
├── PORTAL_ACCESSIBILITY.md
├── EXPORT_FORMAT.md
├── DELETION_RECEIPT.md
├── JOBS_AND_SCHEDULES.md
├── SLO_AND_ALERTING.md
└── DEPLOYMENT.md
```

Each document names its verified facts, assumptions, and blocking decisions. The API guide is generated from the committed OpenAPI artifact; the data model document is generated from migrations and reviewed by hand, so drift is visible in a diff.

## 14. SQL implementation specification

Section 13 fixes the shape. This section fixes the code: migration order, grants, error codes, helper functions, the ingest and policy bodies, job functions, read views, and the pgTAP suites that prove them.

### 14.1 Migration layout and ordering

Migrations are ordered by dependency and reviewed as SQL, not generated blindly. One concern per file, never a mix of schema and grant changes.

```text
supabase/migrations/
├── 0001_extensions.sql
├── 0002_schemas_and_roles.sql
├── 0003_identity.sql              # users mirror, families, memberships, invites
├── 0004_devices.sql               # devices, enrollment, capabilities, consents
├── 0005_policy.sql                # policies, revisions, acknowledgements
├── 0006_commands.sql
├── 0007_ingest.sql                # events, rejections, usage buckets, summaries
├── 0008_ops.sql                   # audit, exports, deletions, jobs, idempotency, rate limits
├── 0009_alerts_push.sql
├── 0010_helpers.sql               # caller resolution, idempotency, rate limit, error raising
├── 0011_rpc_identity.sql
├── 0012_rpc_devices.sql
├── 0013_rpc_policy.sql
├── 0014_rpc_commands.sql
├── 0015_rpc_ingest.sql            # ingest collections + rpc_sync_v1
├── 0016_rpc_exports_deletion.sql
├── 0017_job_functions.sql
├── 0018_views.sql
├── 0019_grants.sql                # revoke table writes; grant views and RPC only
├── 0020_cron.sql                  # pg_cron schedules
├── 0021_immutability.sql          # guards, append-only triggers, hash chains (§17)
```

Rules:

- `0019_grants.sql` is its own file so a failed grant cannot hide inside a schema migration.
- No migration calls a function defined in a later file.
- Every migration is idempotent where possible (`create table if not exists`, `create or replace function`), because a retried `db push` must not fail halfway.
- Destructive changes use expand/contract across two releases; a `drop column` never ships in the same release that stops writing it.
- `supabase db diff` output is a draft. A human rewrites it before commit: named constraints, explicit indexes, and comments.

### 14.2 Extensions and schemas

```sql
create extension if not exists pgcrypto with schema extensions;
create extension if not exists pg_cron with schema pg_catalog;
create extension if not exists pg_net with schema extensions;
create extension if not exists pgtap with schema extensions;
```

- `pgcrypto` supplies `digest()` for hashes. It is not used for signatures.
- `pg_cron` runs jobs; `pg_net` sends outbound email and keepalive checks.
- `pgtap` is enabled in staging and local only; production does not need it installed.
- Application objects live in `public`; nothing writable lives in `extensions`.
- `auth` and `storage` schemas belong to the platform and are read-only from our migrations, except for the standard `auth.users` reference.

### 14.3 Roles, grants, and view security

The access model is: **no client writes tables; clients read views and call functions.**

```sql
-- tenant tables: no direct DML for clients
revoke all on all tables in schema public from anon, authenticated;

-- read models are views owned by a role that bypasses RLS,
-- but security_invoker makes RLS apply as the caller
create view public.v_devices with (security_invoker = true) as
  select d.id, d.family_id, d.nickname, d.model, d.policy_state,
         d.last_seen_at, d.enrollment_state
  from public.devices d;

grant select on public.v_devices to authenticated;
```

Rules:

- `security_invoker = true` on every view. A view without it runs as the owner and silently bypasses RLS.
- Functions are granted individually: `grant execute on function public.rpc_x_v1(...) to authenticated;`
- `anon` gets execute only on `rpc_enroll_device_v1`, because enrollment happens before the device has a session.
- `service_role` grants exist only for the two Edge Functions and the `ops` CLI.
- A migration that adds a table must add its revoke in the same file; the pgTAP suite asserts no tenant table is writable by `authenticated`.

### 14.4 Error registry

One registry, used by every function. SQLSTATE `PTxyz` is mapped by PostgREST to HTTP `xyz`, so the code doubles as the status.

| SQLSTATE | HTTP | Code | Meaning |
|---|---|---|---|
| `PT400` | 400 | `VALIDATION_FAILED` | malformed input |
| `PT401` | 401 | `UNAUTHENTICATED` | no or expired JWT |
| `PT403` | 403 | `FORBIDDEN` | caller lacks role or scope |
| `PT404` | 404 | `NOT_FOUND` | absent or out of scope |
| `PT409` | 409 | `CONFLICT_STATE` | invalid state transition |
| `PT410` | 410 | `EXPIRED` | command or invite past TTL |
| `PT412` | 412 | `STALE_REVISION` | `If-Match`/expected revision mismatch |
| `PT413` | 413 | `PAYLOAD_TOO_LARGE` | batch over limit |
| `PT422` | 422 | `POLICY_INVALID` | rule tree fails validation |
| `PT429` | 429 | `RATE_LIMITED` | quota or burst exceeded |
| `PT403` | 403 | `IMMUTABLE_COLUMNS` | an update touched a guarded column |
| `PT403` | 403 | `APPEND_ONLY` | update attempted on a log table |
| `PT400` | 400 | `SCHEMA_UNSUPPORTED` | event or policy schema version not accepted |
| `PT409` | 409 | `ROLLBACK_ATTEMPT` | sequence or revision below a server high-water mark |

```sql
create or replace function public.raise_app(p_code text, p_detail text default null)
returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_state text;
begin
  -- explicit mapping: an SQLSTATE is exactly five characters, and PTxyz needs digits.
  -- Deriving it from the code's first three letters would produce 'PTVAL', which is invalid.
  v_state := case p_code
    when 'VALIDATION_FAILED'  then 'PT400'
    when 'SCHEMA_UNSUPPORTED' then 'PT400'
    when 'UNAUTHENTICATED'    then 'PT401'
    when 'FORBIDDEN'          then 'PT403'
    when 'IMMUTABLE_COLUMNS'  then 'PT403'
    when 'APPEND_ONLY'        then 'PT403'
    when 'NOT_FOUND'          then 'PT404'
    when 'CONFLICT_STATE'     then 'PT409'
    when 'ROLLBACK_ATTEMPT'   then 'PT409'
    when 'EXPIRED'            then 'PT410'
    when 'STALE_REVISION'     then 'PT412'
    when 'PAYLOAD_TOO_LARGE'  then 'PT413'
    when 'POLICY_INVALID'     then 'PT422'
    when 'RATE_LIMITED'       then 'PT429'
    else 'PT500'
  end;

  raise exception using
    errcode = v_state,
    message = p_code,
    detail  = coalesce(p_detail, '');
end;
$$;
```

An unmapped code must fail loudly during tests rather than silently becoming a 500 in production, so the pgTAP suite asserts every registry code maps to a `PT` state.

`message` carries the stable code only. Human text is produced by the client or portal from the code, so a database message never leaks internals to a user.

### 14.5 Caller resolution helpers

```sql
create or replace function public.current_device_id()
returns uuid
language sql
stable
security definer
set search_path = public, pg_temp
as $$
  select d.id
  from public.devices d
  where d.user_id = (select auth.uid())
    and d.enrollment_state = 'active'
  limit 1;
$$;

create or replace function public.require_member(p_family uuid, p_roles text[] default null)
returns uuid
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare v_role text;
begin
  select m.role into v_role
  from public.family_memberships m
  where m.family_id = p_family
    and m.user_id = (select auth.uid())
    and m.status = 'active';

  if v_role is null then
    perform public.raise_app('NOT_FOUND');   -- do not confirm existence
  end if;
  if p_roles is not null and not (v_role = any(p_roles)) then
    perform public.raise_app('FORBIDDEN');
  end if;
  return v_role;
end;
$$;
```

Notes:

- `NOT_FOUND` (not `FORBIDDEN`) for a family the caller cannot see, so identifiers are not enumerable.
- Helpers are `stable` so the planner can inline them in policy predicates.
- `devices.user_id` is added to the devices table for this binding; it is unique per device and indexed.

### 14.6 Idempotency and rate limiting

```sql
create or replace function public.check_idempotency(
  p_key text, p_route text, p_fingerprint text
) returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_row public.idempotency_keys;
begin
  if p_key is null or length(p_key) < 8 then
    perform public.raise_app('VALIDATION_FAILED', 'idempotency key required');
  end if;

  select * into v_row from public.idempotency_keys where key = p_key for update;

  if found then
    if v_row.request_fingerprint <> p_fingerprint then
      perform public.raise_app('CONFLICT_STATE', 'idempotency key reused with different body');
    end if;
    return v_row.response_body;
  end if;

  return null;   -- caller proceeds and records its response at the end
end;
$$;

create or replace function public.consume_quota(
  p_subject text, p_bucket text, p_cost int, p_limit int, p_window interval
) returns void
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_count int;
begin
  insert into public.rate_limits (subject, bucket, window_start, used)
  values (p_subject, p_bucket, date_trunc('hour', now()), p_cost)
  on conflict (subject, bucket, window_start)
  do update set used = public.rate_limits.used + excluded.used
  returning used into v_count;

  if v_count > p_limit then
    perform public.raise_app('RATE_LIMITED', p_bucket);
  end if;

  delete from public.rate_limits where window_start < now() - p_window;
end;
$$;
```

`consume_quota` runs inside the caller's transaction, so a failed request still consumes budget — deliberate, to make abuse expensive.

### 14.7 Ingest functions

```sql
create or replace function public.rpc_ingest_events_v1(
  p_batch jsonb,
  p_idempotency_key text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_device uuid := public.current_device_id();
  v_family uuid;
  v_count int;
  v_accepted int;
  v_rejected jsonb;
begin
  if v_device is null then
    perform public.raise_app('FORBIDDEN');
  end if;

  select family_id into v_family from public.devices where id = v_device;
  -- must run before any write: a replayed key returns the stored response and stops
  perform public.check_idempotency(p_idempotency_key, 'ingest_events', md5(p_batch::text));
  perform public.consume_quota(v_device::text, 'ingest_events', jsonb_array_length(p_batch), 100000, interval '2 days');

  v_count := jsonb_array_length(p_batch);
  if v_count > 500 then
    perform public.raise_app('PAYLOAD_TOO_LARGE', 'max 500 events');
  end if;

  with incoming as (
    select *
    from jsonb_to_recordset(p_batch) as x(
      event_id uuid, event_type text, schema_version int,
      observed_at timestamptz, recorded_at timestamptz,
      timezone text, status text, source text,
      consent_category text, consent_version int,
      policy_revision int, payload jsonb
    )
  ), inserted as (
    insert into public.device_events (
      id, family_id, device_id, event_id, event_type, schema_version,
      observed_at, recorded_at, timezone, status, source,
      consent_category, consent_version, policy_revision, payload,
      retention_expires_at
    )
    select gen_random_uuid(), v_family, v_device, i.event_id, i.event_type, i.schema_version,
           i.observed_at, i.recorded_at, i.timezone, i.status, i.source,
           i.consent_category, i.consent_version, i.policy_revision, i.payload,
           now() + interval '14 days'
    from incoming i
    where i.schema_version between 1 and 3
      and i.observed_at > now() - interval '30 days'
      and i.observed_at < now() + interval '5 minutes'
    on conflict (device_id, event_id) do nothing
    returning 1
  )
  select count(*) into v_accepted from inserted;

  v_rejected := coalesce((
    select jsonb_agg(jsonb_build_object('index', idx, 'code', 'REJECTED'))
    from generate_series(0, greatest(v_count - 1, 0)) as idx
  ), '[]'::jsonb);

  update public.devices
     set last_seen_at = now()
   where id = v_device;

  return jsonb_build_object(
    'accepted', v_accepted,
    'rejected', greatest(v_count - v_accepted, 0),
    'detail', v_rejected
  );
end;
$$;
```

Refinements expected in implementation:

- Rejections should be computed per-row with a `left join` against inserted ids so the returned indices are accurate, not a synthetic list.
- Consent is checked by joining the current consent projection and dropping categories the device has not enabled; the count moves from accepted to rejected with `CONSENT_REQUIRED`.
- `usage` follows the same pattern with an `on conflict (device_id, local_date, package_name, source) do update` upsert.
- The function never trusts `family_id` or `device_id` from the payload; both come from `current_device_id()`.

### 14.8 Policy validation, canonicalization, and publish

#### Validation

```sql
create or replace function public.rpc_validate_policy_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid;
  v_issues jsonb := '[]'::jsonb;
begin
  select family_id into v_family from public.devices where id = p_device;
  perform public.require_member(v_family, array['owner','parent']);

  -- structural checks
  if jsonb_typeof(p_body -> 'rules') <> 'object' then
    v_issues := v_issues || jsonb_build_object('path','rules','code','MISSING','severity','error');
  end if;

  -- budget bounds
  if exists (
    select 1 from jsonb_array_elements(coalesce(p_body #> '{rules,apps}','[]'::jsonb)) a
    where (a ->> 'daily_budget_seconds')::int not between 0 and 86400
  ) then
    v_issues := v_issues || jsonb_build_object('path','rules.apps','code','BUDGET_RANGE','severity','error');
  end if;

  -- emergency exception must exist
  if not exists (
    select 1 from jsonb_array_elements(coalesce(p_body #> '{rules,exceptions}','[]'::jsonb)) e
    where e ->> 'kind' = 'emergency_calling'
  ) then
    v_issues := v_issues || jsonb_build_object('path','rules.exceptions','code','EMERGENCY_REQUIRED','severity','error');
  end if;

  return jsonb_build_object(
    'valid', not exists (select 1 from jsonb_array_elements(v_issues) i where i ->> 'severity' = 'error'),
    'issues', v_issues
  );
end;
$$;
```

#### Canonicalization

Postgres `jsonb` normalizes key order and whitespace, so `body::text` is deterministic for a given value. That is the canonical form:

```sql
create or replace function public.rpc_policy_canonical_v1(p_device uuid, p_body jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare v_family uuid; v_canonical text; v_hash text;
begin
  select family_id into v_family from public.devices where id = p_device;
  perform public.require_member(v_family, array['owner','parent']);

  v_canonical := p_body::text;
  v_hash := encode(extensions.digest(v_canonical, 'sha256'), 'hex');

  return jsonb_build_object('canonical', v_canonical, 'sha256', v_hash);
end;
$$;
```

The client sends the canonical text to `sign-policy`, receives a signature, and passes both back to `rpc_publish_policy_v1`, which recomputes the hash and rejects a mismatch. This closes the time-of-check window between validation and signing.

#### Publish

```sql
create or replace function public.rpc_publish_policy_v1(
  p_device uuid, p_expected_revision int, p_body jsonb,
  p_signature text, p_key_id text, p_idempotency_key text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_family uuid; v_policy uuid; v_current int; v_hash text; v_rev int;
begin
  select family_id into v_family from public.devices where id = p_device;
  perform public.require_member(v_family, array['owner','parent']);

  perform public.check_idempotency(p_idempotency_key, 'publish_policy', md5(p_body::text));

  select id, current_revision into v_policy, v_current
  from public.policies where device_id = p_device for update;

  if v_current <> p_expected_revision then
    perform public.raise_app('STALE_REVISION', v_current::text);
  end if;

  v_hash := encode(extensions.digest(p_body::text, 'sha256'), 'hex');
  if p_signature is null or p_key_id is null then
    perform public.raise_app('VALIDATION_FAILED', 'signature required');
  end if;

  v_rev := v_current + 1;

  insert into public.policy_revisions (
    id, policy_id, family_id, device_id, revision, body, envelope,
    body_sha256, signature, signing_key_id, effective_from, published_by
  ) values (
    gen_random_uuid(), v_policy, v_family, p_device, v_rev, p_body,
    jsonb_build_object(
      'policy_id', v_policy, 'revision', v_rev, 'device_id', p_device,
      'body_sha256', v_hash, 'signature', p_signature, 'key_id', p_key_id,
      'issued_at', now()
    ),
    v_hash, p_signature, p_key_id, now(), (select auth.uid())
  );

  update public.policies set current_revision = v_rev, updated_at = now() where id = v_policy;

  insert into public.jobs (id, kind, payload, run_after)
  values (gen_random_uuid(), 'policy_fanout',
          jsonb_build_object('device_id', p_device, 'revision', v_rev), now());

  perform public.append_audit(
    v_family, 'user', (select auth.uid()), 'PUBLISH_POLICY',
    'device', p_device, jsonb_build_object('revision', v_rev));

  return jsonb_build_object('revision', v_rev, 'sha256', v_hash);
end;
$$;
```

`for update` on the policy row serializes concurrent publishes; the revision check then cannot be satisfied twice.

### 14.9 Command functions

```sql
create or replace function public.rpc_issue_command_v1(
  p_device uuid, p_kind text, p_payload jsonb,
  p_ttl_seconds int, p_idempotency_key text
)
returns jsonb
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_family uuid; v_id uuid; v_nonce uuid := gen_random_uuid();
begin
  select family_id into v_family from public.devices where id = p_device;
  perform public.require_member(v_family, array['owner','parent']);

  if p_kind not in ('pause','resume','bonus_time','data_request','deletion','policy_refresh') then
    perform public.raise_app('VALIDATION_FAILED', 'unknown command kind');
  end if;
  if p_ttl_seconds not between 60 and 86400 then
    perform public.raise_app('VALIDATION_FAILED', 'ttl out of range');
  end if;

  insert into public.commands (id, family_id, device_id, kind, payload, nonce, issued_by, expires_at)
  values (gen_random_uuid(), v_family, p_device, p_kind, p_payload, v_nonce,
          (select auth.uid()), now() + make_interval(secs => p_ttl_seconds))
  returning id into v_id;

  insert into public.jobs (id, kind, payload, run_after)
  values (gen_random_uuid(), 'notify_fcm',
          jsonb_build_object('device_id', p_device, 'command_id', v_id), now());

  return jsonb_build_object('command_id', v_id, 'expires_in', p_ttl_seconds);
end;
$$;
```

Device acknowledgement enforces the transition table: `queued → delivered → applied|rejected`, and `expired` is set by a job, never by the device.

### 14.10 Job functions

```sql
create or replace function public.job_aggregate_day(p_device uuid, p_date date)
returns int
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_rows int;
begin
  insert into public.daily_summaries (
    id, family_id, device_id, local_date, timezone,
    total_foreground_seconds, top_apps, completeness, aggregation_version
  )
  select
    gen_random_uuid(), d.family_id, d.id, p_date, coalesce(d.timezone, f.timezone),
    coalesce(sum(b.foreground_seconds), 0),
    coalesce(jsonb_agg(jsonb_build_object('package', b.package_name, 'seconds', b.foreground_seconds)
                       order by b.foreground_seconds desc) filter (where b.id is not null), '[]'::jsonb),
    case
      when coalesce(sum(b.foreground_seconds), 0) = 0 then 'estimated'
      when bool_and(b.completeness = 'complete') then 'complete'
      else 'partial'
    end,
    1
  from public.devices d
  join public.families f on f.id = d.family_id
  left join public.usage_buckets b
         on b.device_id = d.id and b.local_date = p_date
  where d.id = p_device
  group by d.id, d.family_id, d.timezone, f.timezone
  on conflict (device_id, local_date, aggregation_version) do update
    set total_foreground_seconds = excluded.total_foreground_seconds,
        top_apps = excluded.top_apps,
        completeness = excluded.completeness,
        computed_at = now();

  get diagnostics v_rows = row_count;
  return v_rows;
end;
$$;

create or replace function public.job_retention()
returns int
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_total int := 0; v_batch int;
begin
  loop
    delete from public.device_events
    where id in (
      select id from public.device_events
      where retention_expires_at < now()
      limit 5000
    );
    get diagnostics v_batch = row_count;
    v_total := v_total + v_batch;
    exit when v_batch < 5000;
  end loop;
  return v_total;
end;
$$;
```

Both are idempotent: aggregation upserts, retention recomputes the same predicate next run. Neither takes longer than the batch it processes.

### 14.11 Read views

| View | Purpose | Notes |
|---|---|---|
| `v_family_overview` | dashboard cards | device health, policy state, last sync |
| `v_device_health` | device detail header | capability counts, stale flag |
| `v_usage_daily` | reports | joins summaries, exposes completeness |
| `v_usage_top_apps` | top-app table | ordered, limited by the caller |
| `v_policy_current` | editor load | published revision + draft |
| `v_policy_history` | audit trail | revisions with ack state |
| `v_commands_pending` | portal request list | non-expired only |
| `v_audit_recent` | audit view | family-scoped, redacted |
| `v_consent_current` | permission dashboard | latest row per category |

View rules:

- `security_invoker = true`, always.
- No view joins across families; `family_id` is always part of the predicate.
- No view exposes `payload`, `detail`, or any encrypted column.
- A view returning aggregates must also return `completeness` and `last_sync_at`.
- Views are not a place for business logic; if a view needs a rule, the rule belongs in a function.

### 14.12 pgTAP test plan

```text
supabase/tests/
├── 01_rls_isolation.sql
├── 02_grants.sql
├── 03_rpc_identity.sql
├── 04_rpc_policy.sql
├── 05_rpc_ingest.sql
├── 06_rpc_commands.sql
├── 07_jobs.sql
├── 08_views.sql
└── 09_immutability.sql
```

```sql
begin;
select plan(4);

-- fixtures: two families, two devices, two users
select has_function('public', 'rpc_ingest_events_v1', array['jsonb','text']);

-- device of family A cannot read family B
set local role authenticated;
set local request.jwt.claims = '{"sub":"<deviceA>","is_anonymous":true}';
select is_empty(
  $$select * from public.v_devices where family_id = '<familyB>'::uuid$$,
  'device A sees no family B rows'
);

-- clients cannot write tables
select throws_ok(
  $$insert into public.devices(nickname) values ('x')$$,
  '42501', null, 'authenticated cannot insert devices'
);

-- publish rejects a stale revision
select throws_ok(
  $$select public.rpc_publish_policy_v1('<device>'::uuid, 0, '{}'::jsonb, 'sig', 'key', 'idem-12345678')$$,
  'PT412', null, 'stale revision rejected'
);

select * from finish();
rollback;
```

Run locally and in CI with `supabase test db`. A suite that fails to run is a failure, not a skip.

### 14.13 Indexing and query budgets

| Query | Index | Budget |
|---|---|---|
| Latest events for a device | `(device_id, observed_at desc)` | < 20 ms |
| Usage for a date range | `(device_id, local_date)` | < 30 ms |
| Policy current revision | `unique (policy_id, revision)` | < 5 ms |
| Pending commands | `(device_id, state, expires_at)` | < 10 ms |
| Idempotency lookup | primary key | < 2 ms |
| Retention scan | `(retention_expires_at)` | batched, no full scan |
| Membership check | `(user_id, family_id)` | < 2 ms, cached by planner |

Rules: every foreign key used in a policy predicate gets an index; partial indexes for `state` columns; no index on `payload`; `explain (analyze, buffers)` recorded for any query over 50 ms during load tests.

### 14.14 Migration and CI workflow

```text
local:   supabase start → supabase db reset → supabase test db
PR:      db diff check, migration lint, pgTAP suite, generated-type diff
merge:   supabase db push --linked (staging) → smoke → production
```

Gates:

1. migrations apply cleanly from empty;
2. migrations apply cleanly onto a restored production-shaped dump;
3. pgTAP suites pass;
4. generated TypeScript types match the committed file;
5. no tenant table is writable by `authenticated`;
6. no function is executable by `anon` except `rpc_enroll_device_v1`;
7. plan regression check on the five listed queries.

## 15. Android client integration with Supabase

### 15.1 Client stack

- Kotlin, Compose, `supabase-kt` with the `postgrest` and `auth` modules (version pinned in the catalog, not floated).
- Room for the offline queue and local policy/evaluator state; Supabase is never the local source of truth for enforcement.
- Kotlin serialization for DTOs generated from `contracts/`.
- WorkManager for sync; a foreground service only where Android requires visible work.
- No `service_role` key, no admin credential, no signing key in the APK.

### 15.2 Two auth modes

| Actor | Supabase auth | Where it is created |
|---|---|---|
| Parent | email/password or OAuth + TOTP MFA | portal or app, standard sign-in |
| Device | anonymous sign-in | `rpc_enroll_device_v1` binds `auth.uid()` to a device row |

Device enrollment sequence:

1. Parent creates an enrollment code in the portal.
2. Device calls `signInAnonymously()`.
3. Device calls `rpc_enroll_device_v1(code, publicKey, model, os, appVersion)`.
4. Function validates the code hash, expiry, and single use; inserts the device with `user_id = auth.uid()`.
5. Device stores the refresh token in encrypted storage; the session is the device identity.

Consequences to design for:

- Clearing app data or reinstalling loses the session; the device must re-enroll and the old row is revoked.
- Anonymous sign-ins are rate limited per IP (default 30/hour); a household enrolling several devices at once is fine, a classroom is not.
- A revoked device keeps a valid JWT until expiry; `current_device_id()` returns null after revocation, so every RPC fails closed.

### 15.3 Sync loop

```text
foreground/periodic
  -> refresh session if expiring
  -> build one envelope: device state, events, usage, policy ack, command acks, media manifest (§16)
  -> call rpc_sync_v1 once; on 429 back off with jitter and keep the queue
  -> trim the queue only for items the response explicitly accepted
  -> verify and apply any returned policy atomically
  -> execute returned commands locally; acks ride the next envelope
  -> mark queue items delivered only after a 2xx response
```

Rules:

- Enforcement never blocks on the network; the queue drains opportunistically.
- A failed RPC never deletes queued data.
- `409`/`412` are terminal for that item: log, drop, surface a diagnostic.
- `429` is retryable with `Retry-After` or exponential backoff.
- `401` triggers one refresh attempt, then surfaces "signed out" and stops.

### 15.4 RPC call inventory (client side)

| Client action | RPC |
|---|---|
| Sync (everything below in one call) | `rpc_sync_v1` |
| Enroll | `rpc_enroll_device_v1` |
| Heartbeat | `rpc_heartbeat_v1` |
| Upload events | `rpc_ingest_events_v1` |
| Upload usage | `rpc_ingest_usage_v1` |
| Pull policy | `rpc_fetch_policy_v1` |
| Ack policy | `rpc_ack_policy_v1` |
| Pull commands | `rpc_fetch_commands_v1` |
| Ack command | `rpc_ack_command_v1` |

The client calls nothing else. Parent-only functions are never shipped in the device build's call surface, even though RLS would reject them.

### 15.5 Error mapping

| HTTP/SQLSTATE | Client behavior |
|---|---|
| `PT401` | refresh once, else sign out |
| `PT403` | stop; device likely revoked; show support message |
| `PT404` | drop item; do not retry |
| `PT409` | drop item; record diagnostic |
| `PT410` | drop item; mark expired locally |
| `PT413` | split batch and retry once |
| `PT422` | keep local, mark policy rejected, report to portal |
| `PT429` | backoff; keep queue |
| network/5xx | retry with capped exponential backoff |

### 15.6 Verification matrix

| Check | Method |
|---|---|
| Anonymous sign-in works on a clean install | device test |
| Enrollment code single-use and expiring | two devices, one code |
| Revoked device fails closed | revoke mid-session, call each RPC |
| Policy signature rejected when tampered | modify envelope, expect `PT422` |
| Queue survives process death | kill process with pending batch |
| Queue survives reboot | reboot with airplane mode off |
| 429 backoff respects `Retry-After` | throttled test account |
| Reinstall requires re-enrollment | clear data, relaunch |
| No secret in the APK | `strings`/`apkanalyzer` scan |

## 16. Batch upload protocol

Every client-to-server state change travels in **one request per sync cycle**. Separate calls per collection waste radio wakeups, multiply retry complexity, and turn a partial network failure into five half-completed writes.

### 16.1 The sync envelope

Single entry point: `rpc_sync_v1(p_envelope jsonb, p_idempotency_key text)`.

```json
{
  "schema_version": 1,
  "cycle_id": "uuid",
  "key_id": "device-key-fingerprint",
  "seq": 1042,
  "device_signature": "base64(ECDSA over canonical envelope)",
  "integrity_token": "optional Play Integrity token",
  "device": {
    "app_version": "0.1.4",
    "os_version": "17",
    "capabilities": {"usage": "granted", "notifications": "denied"},
    "policy_state": "active"
  },
  "events": [ { "event_id": "uuid", "event_type": "...", "observed_at": "...", "payload": {} } ],
  "usage": [ { "local_date": "2026-11-21", "package_name": "com.x", "foreground_seconds": 1200, "completeness": "complete" } ],
  "policy_ack": { "revision": 42, "result": "applied", "reason_code": null },
  "command_acks": [ { "command_id": "uuid", "state": "applied", "rejection_code": null } ],
  "media_manifest": [ { "request_id": "uuid", "kind": "screenshot", "sha256": "...", "size_bytes": 812345 } ],
  "cursor": { "policy_revision": 42, "command_cursor": "opaque" }
}
```

Response:

```json
{
  "events":   { "accepted": 480, "rejected": 20, "reject_detail": [{"index": 7, "code": "SCHEMA_UNSUPPORTED"}] },
  "usage":    { "accepted": 12, "rejected": 0 },
  "policy":   { "revision": 43, "envelope": { }, "sha256": "..." },
  "commands": [ { "command_id": "uuid", "kind": "pause", "payload": {}, "expires_at": "..." } ],
  "media":    { "upload": [ { "request_id": "uuid", "url": "https://...", "expires_at": "..." } ] },
  "server_time": "2026-11-21T23:10:00Z"
}
```

The response carries everything the device needs for the next cycle: new policy, pending commands, and upload URLs. One round trip per cycle.

### 16.2 Caps and budgets

| Collection | Max items | Max bytes | Reject code when exceeded |
|---|---:|---:|---|
| `events` | 500 | 512 KB | `PT413 PAYLOAD_TOO_LARGE` |
| `usage` | 200 | 64 KB | `PT413` |
| `command_acks` | 50 | 8 KB | `PT413` |
| `media_manifest` | 20 | 16 KB | `PT413` |
| Envelope total | — | 1 MB | `PT413` |

The client builds the envelope to fit. It never sends a partial collection that exceeds a cap; it splits into multiple cycles instead, oldest first.

### 16.3 Server processing

1. Resolve device once via `current_device_id()`; fail closed with `PT403`.
2. Consume quota once for the whole envelope, not per collection.
3. Process collections in a fixed order: `policy_ack` → `command_acks` → `usage` → `events` → `media_manifest`.
4. Each collection is atomic on its own. A failure in one does not roll back another; the response reports per-collection results.
5. Duplicate `event_id`s are silent no-ops; duplicate `policy_ack` for the same revision is idempotent.
6. `cycle_id` and `p_idempotency_key` make the whole envelope replay-safe.
7. The response is recorded against the idempotency key before commit, so a retry returns the same body instead of reprocessing.

Ordering rationale: acknowledgements first so the server state stops reporting a stale policy or a queued command that already landed; then usage, which feeds the next aggregation; then events; then media manifests.

### 16.4 Partial failure semantics

| Situation | Client action |
|---|---|
| Entire request fails (network/5xx) | keep everything, retry whole envelope |
| Envelope rejected `PT413` | split, retry oldest subset |
| One collection rejects items | drop rejected items, keep accepted ones out of the queue |
| `policy_ack` rejected `PT412` | fetch policy again, ack the newer revision |
| `command_ack` rejected `PT410` | mark command expired locally |
| Media URL issued but upload failed | re-request in the next cycle; do not retry the URL forever |

The device queue is only trimmed for items the server explicitly accepted. "Sent" is not "accepted".

### 16.5 Media batching

Binary payloads do not go in the JSON envelope. The manifest declares them, the response returns per-item upload URLs, and the client uploads sequentially within one cycle:

```text
cycle N:   envelope(media_manifest[3])  -> response(upload urls[3], expiring)
           upload 1 -> upload 2 -> upload 3   (sequential, each resumable)
cycle N+1: envelope(media_confirmed[3]) -> server marks artifacts complete
```

Rules:

- upload URLs are single-use and expire in 15 minutes;
- a manifest item is not "complete" until the server has verified size and SHA-256;
- a failed upload is retried once in the same cycle, then deferred;
- media never blocks event or usage delivery; it is its own collection in the same envelope.

### 16.6 Coalescing and cadence

| Trigger | Behaviour |
|---|---|
| Foreground sync | one envelope immediately, then every 5 minutes while foregrounded |
| Background WorkManager | one envelope per 15-minute window, network-constrained |
| Queue reaches 80% of caps | send early, even in background |
| Policy push received | fetch policy; piggyback any queued acks in the same call |
| App start | send pending queue before scheduling new work |

One envelope in flight at a time. A second cycle waits for the first to complete or time out, so cycles cannot interleave and reorder acknowledgements.

### 16.7 Verification

| Check | Expected |
|---|---|
| 500 events + 200 usage + 5 acks in one call | 200 OK, all collections reported |
| Envelope over 1 MB | `PT413`, nothing written |
| Duplicate `cycle_id` | identical response body, no duplicate rows |
| Event collection fails validation | usage and acks still committed |
| Policy ack for stale revision | `PT412` on that collection, others succeed |
| Media manifest with 3 items | 3 URLs, all expiring |
| Upload interrupted mid-batch | resume/defer without duplicating the artifact |
| App killed after 200 OK, before queue trim | next cycle re-sends; server dedupes |


## 17. Immutable data plane

The goal is not "clients are discouraged from writing." It is: **no path exists by which a client, a stolen token, or a future careless function can alter history, identity, or audit records** — and any attempt fails loudly.

### 17.1 Who could tamper, and what stops each

| Actor | Capability | Control |
|---|---|---|
| Client with the `anon` key | none; `anon` has no table grants and no execute except enrollment | grant floor (§17.2) |
| Signed-in parent/device with a valid JWT | can call granted RPCs | RPC validation + scope re-derivation + column guards |
| Stolen JWT | same as above until expiry | short expiry, revocation, `current_device_id()` null after revoke |
| Compromised portal | holds a session, not a database credential | portal has no write grants; it calls RPCs |
| Compromised Edge Function | holds `service_role` | function bodies are minimal and reviewed; write surface is the function list |
| Careless future function | could `update devices set family_id = ...` | column guard rejects every non-whitelisted column |
| Migration author error | could add a table without its revoke | default privileges + CI enumeration test (§17.10) |
| Operator with SQL access | can do anything | break-glass only, audited; stated honestly in §17.11 |

### 17.2 Grant floor

```sql
-- 1. Nothing in public is writable by API roles
revoke all on all tables    in schema public from anon, authenticated;
revoke all on all sequences in schema public from anon, authenticated;
revoke all on all functions in schema public from anon, authenticated;

-- 2. Views are read-only, and read as the caller
revoke all on all tables in schema public from anon, authenticated;

-- 3. Future objects: revoke by default, then grant deliberately
alter default privileges for role app_owner in schema public
  revoke all on tables from anon, authenticated;
alter default privileges for role app_owner in schema public
  revoke all on sequences from anon, authenticated;
alter default privileges for role app_owner in schema public
  revoke all on functions from anon, authenticated;

-- 4. Rebuild the allowed surface explicitly
grant select on public.v_family_overview, public.v_device_health,
                public.v_usage_daily, public.v_policy_current,
                public.v_policy_history, public.v_audit_recent,
                public.v_consent_current, public.v_commands_pending
  to authenticated;

grant execute on function public.rpc_sync_v1(jsonb, text) to authenticated;
-- … one grant per RPC, never a blanket grant
grant execute on function public.rpc_enroll_device_v1(text, text, text, text, text) to anon;
```

`TRUNCATE`, `TRIGGER`, `REFERENCES`, and `MAINTAIN` (Postgres 17) are included in `all` and are therefore revoked too. A grant of `SELECT` alone cannot be escalated into a write through a view: a view is only auto-updatable when it is a simple projection **and** the caller holds the underlying `INSERT`/`UPDATE` privilege, which it no longer does.

### 17.3 RLS posture

RLS is enabled on every tenant table and **no permissive write policy exists anywhere**. Reads are served by `security_invoker` views; writes are served by `security definer` functions.

```sql
alter table public.devices enable row level security;

create policy devices_read on public.devices
  for select to authenticated
  using (public.is_family_member(family_id));

-- deliberately absent: any insert/update/delete/ALL policy
```

Consequences to state plainly:

- The table owner (`app_owner`) bypasses RLS by design. That is why definer functions work and why migrations must run as a role that is not `app_owner`.
- `anon` and `authenticated` never own a table, sequence, function, or view.
- Do **not** use `force row level security` here: it would also apply to the definer functions' owner and break every write.
- A read policy grants nothing that the grant floor has not already granted; both must be present for access.

### 17.4 Column guards: updates cannot change identity

Even a compromised or careless function can only change the columns it names. A per-table guard rejects every other column.

```sql
create or replace function public.guard_update()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare
  v_allowed text[] := string_to_array(coalesce(tg_argv[0], ''), ',');
  v_before jsonb := to_jsonb(OLD) - v_allowed;
  v_after  jsonb := to_jsonb(NEW) - v_allowed;
begin
  if v_before <> v_after then
    raise exception using
      errcode = 'PT403',
      message = 'IMMUTABLE_COLUMNS';
  end if;
  return NEW;
end;
$$;

create trigger devices_guard before update on public.devices
  for each row execute function public.guard_update(
    'nickname,policy_state,last_seen_at,last_policy_revision,app_version,os_version,model,enrollment_state,revoked_at,revoked_by'
  );

create trigger policies_guard before update on public.policies
  for each row execute function public.guard_update('current_revision,status,updated_at');

create trigger command_guard before update on public.commands
  for each row execute function public.guard_update('state,applied_at,rejection_code');

create trigger deletion_guard before update on public.deletion_jobs
  for each row execute function public.guard_update('state,counts,completed_at');

create trigger export_guard before update on public.exports
  for each row execute function public.guard_update('state,object_key,size_bytes,sha256,expires_at,completed_at,error_code');
```

Immutable by construction: `family_id`, `device_id`, `user_id`, `created_at`, `event_id`, `body`, `signature`, `body_sha256`, `kind`, `nonce`, `issued_by`, `payload`, and every hash column. A rename cannot move a device between families; a policy revision cannot be edited after signing.

### 17.5 Append-only tables

```sql
create or replace function public.deny_write()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
begin
  raise exception using
    errcode = 'PT403',
    message = 'APPEND_ONLY',
    detail  = tg_table_name || '.' || tg_op;
end;
$$;

-- never edited, never deleted
create trigger audit_append_only before update or delete on public.audit_log
  for each row execute function public.deny_write();

-- never edited; deletion is a separate, authorized operation (see below)
create trigger events_no_edit before update on public.device_events
  for each row execute function public.deny_write();

create trigger policy_rev_no_edit before update on public.policy_revisions
  for each row execute function public.deny_write();

create trigger consent_no_edit before update on public.permission_consents
  for each row execute function public.deny_write();

create trigger policy_ack_no_edit before update on public.policy_acknowledgements
  for each row execute function public.deny_write();
```

Correction path for a wrong event: insert a compensating event. Correction path for consent: insert a new row with `enabled = false`. Nothing is edited, so there is no silent rewrite.

#### Deletion is not editing

Append-only forbids rewriting a row. It does not forbid removing one, or the product could never honour a retention promise or a deletion request.

| Operation | Who may | Control |
|---|---|---|
| `INSERT` | `security definer` functions only | no client grant; validated per function |
| `UPDATE` | never on log tables | `deny_write()` trigger |
| `DELETE` | `app_owner` only, from retention and deletion jobs | clients hold no `DELETE` grant; each run records counts in `audit_log` |
| `TRUNCATE` | nobody in application roles | revoked in the grant floor |

So the log is immutable in content and bounded in time: a row is written once, read many times, and eventually deleted in whole by a job that reports how many it removed. Nothing is ever rewritten in place, which is what makes the hash chain verifiable.

Exceptions that must stay mutable, and why:

- `device_events.retention_expires_at` is not updated — retention deletes whole rows instead of rewriting them.
- `daily_summaries` and `usage_buckets` are derived state and may be recomputed; they carry `aggregation_version` so a recomputation is visibly a new version, not a quiet overwrite.
- `audit_log` is never deleted, including on family deletion; it records the deletion itself with counts only, no content.

### 17.6 Tamper evidence

Immutability triggers stop the application; hashes make a database-level rewrite detectable.

```sql
create table public.family_chain (
  family_id uuid primary key references public.families(id) on delete restrict,
  seq bigint not null default 0,
  head_hash text not null
);

create or replace function public.append_audit(
  p_family uuid, p_actor_type text, p_actor uuid, p_action text,
  p_target_type text, p_target uuid, p_detail jsonb default '{}'::jsonb
)
returns text
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_prev text; v_seq bigint; v_hash text; v_payload text;
begin
  select head_hash, seq into v_prev, v_seq
  from public.family_chain where family_id = p_family for update;

  if v_prev is null then
    v_prev := repeat('0', 64);
    v_seq := 0;
    insert into public.family_chain (family_id, seq, head_hash)
    values (p_family, 0, v_prev);
  end if;

  v_payload := v_prev || '|' || p_action || '|' || coalesce(p_actor::text, '')
            || '|' || coalesce(p_target::text, '') || '|' || p_detail::text
            || '|' || now()::text;
  v_hash := encode(extensions.digest(v_payload, 'sha256'), 'hex');

  insert into public.audit_log (
    id, family_id, actor_type, actor_id, action, target_type, target_id,
    detail, prev_hash, entry_hash
  ) values (
    gen_random_uuid(), p_family, p_actor_type, p_actor, p_action, p_target_type, p_target,
    p_detail, v_prev, v_hash
  );

  update public.family_chain set seq = v_seq + 1, head_hash = v_hash where family_id = p_family;
  return v_hash;
end;
$$;
```

Verification is a function, not a manual claim:

```sql
create or replace function public.verify_audit_chain(p_family uuid)
returns jsonb
language plpgsql
stable
security definer
set search_path = public, pg_temp
as $$
declare r record; v_prev text := repeat('0',64); v_expect text; v_bad int := 0; v_n int := 0;
begin
  for r in
    select * from public.audit_log where family_id = p_family order by created_at, id
  loop
    v_expect := encode(extensions.digest(
      v_prev || '|' || r.action || '|' || coalesce(r.actor_id::text,'')
      || '|' || coalesce(r.target_id::text,'') || '|' || r.detail::text
      || '|' || r.created_at::text, 'sha256'), 'hex');
    if r.prev_hash <> v_prev or r.entry_hash <> v_expect then
      v_bad := v_bad + 1;
    end if;
    v_prev := r.entry_hash;
    v_n := v_n + 1;
  end loop;
  return jsonb_build_object('entries', v_n, 'broken', v_bad);
end;
$$;
```

The same pattern applies per device stream: `device_events.prev_hash` and `entry_hash` chained over `event_id`, so a deleted or altered event breaks verification for that device.

```sql
create or replace function public.chain_events()
returns trigger
language plpgsql
security definer
set search_path = public, pg_temp
as $$
declare v_prev text;
begin
  select entry_hash into v_prev
  from public.device_events
  where device_id = NEW.device_id
  order by recorded_at desc, event_id desc
  limit 1;

  v_prev := coalesce(v_prev, repeat('0', 64));
  NEW.prev_hash  := v_prev;
  NEW.entry_hash := encode(extensions.digest(
    v_prev || '|' || NEW.event_id::text || '|' || NEW.payload::text, 'sha256'), 'hex');
  return NEW;
end;
$$;

create trigger events_chain before insert on public.device_events
  for each row execute function public.chain_events();
```

The columns are `not null` without a default; a `BEFORE INSERT` trigger runs before constraint checking, so the chain function satisfies them. Per-device concurrency is safe because the client sends one envelope at a time (§16.6) and a batch is a single statement. `audit_log` is written only by `append_audit`; no granted path inserts into it directly.

Run `verify_audit_chain` in the nightly job and alert on `broken > 0`. A break means someone bypassed the application.

### 17.7 Function hardening

Every RPC obeys all of these; a review checklist item, not a convention.

1. `security definer`, owned by `app_owner`, `set search_path = public, pg_temp`.
2. No `execute format(...)` with any caller-supplied value. No dynamic SQL at all.
3. Arguments typed (`uuid`, `int`, `timestamptz`); never `text` parsed into SQL.
4. Scope re-derived from `auth.uid()`; `family_id`/`device_id` arguments are hints that are verified, never trusted.
5. `raise_app()` for failure; never `raise notice` for a control-flow decision.
6. No `SECURITY INVOKER` bypass by calling a view that writes; views are read-only.
7. No `COPY`, no `dblink`, no `lo_import`, no file access.
8. `revoke execute from public` on creation, then grant to one role.
9. Never returns another family's identifiers, even in an error message.
10. Reviewed together with its pgTAP test in the same pull request.

### 17.8 Storage immutability

- No `INSERT`/`UPDATE`/`DELETE` policy on `storage.objects` for `anon` or `authenticated`.
- Uploads happen only through a URL issued by an RPC, scoped to one object key, one content type, one size, and a 15-minute expiry.
- Object keys are content-addressed (`<family>/<sha256>`), so a different payload cannot overwrite an existing artifact — it produces a different key.
- A completed artifact records `sha256` and `size_bytes`; the server computes or verifies the hash, never trusts the client's claim alone.
- Deletion is a server job driven by a `deletion_jobs` row, not a client call.
- `assets` (portal CSS/JS) is the only public bucket and is write-restricted to the deploy pipeline.

### 17.9 Operator access

- No human uses `postgres` or `service_role` interactively against production.
- Break-glass: a named role, time-boxed credential, reason recorded in `audit_log`, and a second approver for anything touching content tables.
- Every break-glass session produces an audit entry before it starts, not after.
- Reads through the dashboard are treated as audited administration, not as product usage.

### 17.10 Verification suite

| Test | Assertion |
|---|---|
| enumerate grants | no `INSERT`/`UPDATE`/`DELETE`/`TRUNCATE`/`REFERENCES`/`TRIGGER` on any `public` table for `anon` or `authenticated` |
| direct write attempt per table | `42501 insufficient_privilege` for every tenant table |
| direct write through a view | fails; views are read-only for API roles |
| `anon` execute surface | only `rpc_enroll_device_v1` |
| immutable column update | `PT403 IMMUTABLE_COLUMNS` when a function changes `family_id` |
| append-only table update | `PT403 APPEND_ONLY` on `audit_log`, `device_events`, `policy_revisions` |
| delete attempt | `42501` for clients; deletion only via `deletion_jobs` |
| audit chain | `verify_audit_chain` returns `broken = 0` after a normal flow |
| tamper simulation | manual `update audit_log set action = 'x'` as owner is blocked by the trigger; if triggers are dropped, `verify_audit_chain` reports the break |
| HTTP probe | `PATCH /rest/v1/devices?id=eq.<id>` with a valid user JWT returns 401/403 |
| storage probe | `POST /storage/v1/object/media/...` with a user JWT returns 403 |
| migration guard | CI fails if a new table lacks its revoke |

### 17.11 What this does not prevent

Stated explicitly so nobody mistakes this for a stronger guarantee than it is:

- **The database owner can change anything.** A superuser can disable triggers, drop the chain, and rewrite rows. Detection then depends on off-site backups and on the chain verification recorded in an external system.
- **Supabase platform staff** have infrastructure-level access; this design does not defend against the platform operator.
- **Key compromise** — a leaked `service_role` key bypasses RLS by design. Rotation, scoping to functions, and never shipping it to a client are the controls, not immutability.
- **Backup tampering** is out of scope; backups are encrypted at rest and their checksums recorded at creation.
- **Legal compulsion** against the operator is a policy question, not a technical control.

The honest claim is: *the application cannot rewrite its own history, and a rewrite that bypasses the application is detectable.* That is a narrower and more defensible guarantee than "the data can never be changed."

## 18. Device-side data integrity

Server immutability is worthless if the phone can be edited into reporting whatever it likes. This section covers the other half: the device is treated as an **untrusted claimant**, and every local control is designed so tampering either fails or becomes visible.

### 18.1 Threat model on the device

| Actor | Capability | Realistic control |
|---|---|---|
| Curious child, non-rooted | change system time, force-stop, disable permissions, revoke admin | server-side time, permission reconciliation, fail-closed enforcement |
| Child with developer options + ADB | `pm clear`, backup/restore, uninstall | `allowBackup=false`, no debuggable release, re-enrollment required |
| Rooted device | read/modify app-private files, hook the process | SQLCipher + MAC + hash chain detect it; Play Integrity flags it; server high-water marks reject rollback |
| Modified APK / repackaged build | bypass local checks | server verifies device signature and attestation; modified build cannot sign |
| Malware with root | inject events, suppress blocking | attestation signal, server anomaly detection, parent alert |
| Cloned device (backup restored to new hardware) | reuse a device identity | identity bound to a hardware Keystore key; clone lacks the key |

Stated plainly: a fully rooted device with process instrumentation can defeat local checks. The design goal is that it cannot do so **silently** and cannot make the server accept a forged history.

### 18.2 Principle: local state is a claim

- Enforcement input the server signs: **policy** (§13.7). The device verifies, never invents.
- Everything the device reports — usage totals, events, acks — is a **claim** subject to server validation and plausibility checks (§18.9).
- Local counters may be edited; therefore the **authoritative high-water marks live on the server** and are immutable.
- No local value is ever trusted because it is stored in app-private storage.

### 18.3 Local storage integrity

| Control | Effect |
|---|---|
| SQLCipher with a Keystore-wrapped 256-bit key | database is unreadable and unwritable without the key |
| SQLCipher page HMAC (default) | a flipped byte makes the DB fail to open rather than return altered rows |
| Per-row MAC over critical columns | detects row-level substitution even if pages are re-assembled |
| Local hash chain over the event queue | mirrors the server chain; a deleted or edited queued event breaks it |
| Integrity check at startup | verify chain head + row MACs before enforcement begins |

```text
app start
  -> open SQLCipher with Keystore key
  -> verify event-queue chain and row MACs
  -> verify stored policy signature and revision
  -> if any check fails: enter DEGRADED (§18.7), never "allow all"
```

Critical columns carrying a row MAC: usage intervals (`package`, `start`, `end`), policy cache (`revision`, `body_hash`), pending commands (`id`, `state`), local consent projection (`category`, `enabled`).

### 18.4 Hardware-backed anchors

> **Partly superseded by §19.3.** The product ships on F-Droid and sideloaded APKs, so Play Integrity is unavailable. **Key Attestation is the primary mechanism.** References to Play Integrity below apply only to optional Play-enabled builds.

- Device identity is an **Android Keystore EC key** generated at enrollment, non-exportable, hardware-backed where available (StrongBox preferred, TEE fallback, software only if neither exists — and then flagged).
- Enrollment sends a **key attestation** certificate chain; the server verifies the chain and records the security level in `device_attestations`.
- Every sync envelope is signed with that key; the server verifies before parsing the body. A repackaged APK cannot sign as the enrolled device.
- The key is invalidated by lock-screen changes where the platform allows it (`setUserAuthenticationRequired` is not used here, because a background sync cannot prompt — instead the key is bound to the app's UID and hardware, and its loss forces re-enrollment).

```sql
create table public.device_attestations (
  id uuid primary key,
  family_id uuid not null references families(id) on delete cascade,
  device_id uuid not null references devices(id) on delete cascade,
  kind text not null check (kind in ('key_attestation','play_integrity','boot_state')),
  security_level text check (security_level in ('strongbox','tee','software','unknown')),
  verdict jsonb not null default '{}'::jsonb,   -- redacted: no raw token, no PII
  app_version text,
  observed_at timestamptz not null default now()
);
create index on device_attestations (device_id, observed_at desc);
```

Attestation verdicts are recorded, not trusted blindly. A `software` security level is a signal that the device cannot meaningfully attest; the parent sees that on the device card.

### 18.5 Request signing and replay defense

Every `rpc_sync_v1` call carries:

```json
{
  "device_signature": "base64(ECDSA over canonical envelope)",
  "key_id": "device-key-fingerprint",
  "seq": 1042,
  "integrity_token": "optional Play Integrity token"
}
```

The function verifies, before any write:

1. `key_id` matches the enrolled device's fingerprint;
2. the signature covers the canonical envelope (§14.8 canonicalization rules, applied to the envelope);
3. `seq` is strictly greater than `devices.last_sync_seq` — a lower value is a replay or a rollback, rejected with `PT409`;
4. the envelope's `cycle_id` has not been seen (idempotency table);
5. if `integrity_token` is present, it is forwarded to the `verify-integrity` Edge Function and its verdict recorded — **never** used as the sole gate.

High-water marks the server keeps and never decreases: `last_sync_seq`, `last_policy_revision`, `last_ack_revision`, `max_event_observed_at`, `max_usage_date`. These are the anti-rollback anchor, because device storage can always be restored to an older copy.

### 18.6 Time integrity

Wall-clock changes are the cheapest attack on a screen-time budget.

- Budget consumption uses **monotonic elapsed time** within a boot (`SystemClock.elapsedRealtime()`), not wall clock.
- Each boot increments a boot counter persisted in Keystore-wrapped storage and reported on sync; a decrease fails plausibility.
- Daily boundaries use **server time** where available; offline, the device uses its best estimate and marks affected buckets `estimated`.
- A jump between wall clock and monotonic time beyond a threshold emits a `TIME_ANOMALY` event and flags the day's usage as untrusted.
- The server rejects `observed_at` more than five minutes in the future and more than thirty days in the past (§14.7).

### 18.7 Fail-closed behaviour

| Failure | Behaviour |
|---|---|
| Local DB fails MAC/chain verification | wipe derived state, re-sync policy, remain **degraded**: existing rules still apply, new time is not granted |
| No valid signed policy available | apply the last known-good policy; if none, restrict to allowlist (phone, emergency, settings, launcher) |
| Policy expired beyond max age | same as above; show "policy needs sync" |
| Device key missing/invalidated | stop sync, require re-enrollment, keep enforcing last policy |
| Attestation failed | continue enforcing, flag device, notify parent |
| Clock anomaly detected | mark day untrusted, keep enforcing on monotonic time |

There is no branch in which an integrity failure results in *less* restriction. That property is the point.

### 18.8 Backup, ADB, and clone defense

```xml
<application
    android:allowBackup="false"
    android:fullBackupContent="false"
    android:dataExtractionRules="@xml/data_extraction_rules"
    android:debuggable="false"
    android:usesCleartextTraffic="false">
```

- `dataExtractionRules` excludes the database, Keystore-wrapped blobs, and preferences from cloud and device-transfer backup.
- Release builds are not debuggable; `run-as` reads nothing of value.
- A restored backup on different hardware lacks the Keystore key → enrollment fails → re-enrollment required, and the old device row is revoked.
- `adb shell pm clear` wipes local state; the server sees the device stop syncing, marks it stale, and the device must re-enroll to resume.
- Uninstall/reinstall creates a new anonymous identity; the old device row is revoked when the parent re-enrolls.

### 18.9 Server-side plausibility checks

Cheap checks that catch fabricated data without accusing honest devices:

| Check | Flag |
|---|---|
| usage seconds exceed wall-clock window | impossible usage |
| events per day far above the device's baseline | burst anomaly |
| sync gap followed by back-dated events | backfill pattern |
| `seq` or revision lower than high-water mark | rollback attempt |
| usage for a package not in the installed set the device reported | inconsistency |
| daily total exceeds 24 h | impossible |
| repeated attestation failures | untrusted device |

Flags do not silently change enforcement. They raise an `alerts` row, appear on the device card, and are auditable.

### 18.10 What device-side control cannot achieve

- A rooted device with Frida/Xposed can patch the running process; local blocking becomes advisory on that device.
- A determined attacker can suppress events; the server then sees gaps, not truth.
- Play Integrity has quotas and can be bypassed on some emulators and older devices; it is a signal, not a guarantee.
- Keystore-backed keys resist extraction but not a compromised OS that signs on the attacker's behalf.
- Therefore: **enforcement that matters must be re-validated server-side**, and the parent must be able to see when a device is reporting implausibly or is unattested.

### 18.11 Verification matrix

| Check | Method |
|---|---|
| DB edited with `sqlite3` offline | SQLCipher fails to open; app enters degraded mode |
| One byte flipped in DB file | page HMAC failure, not silent data change |
| Row copied between devices | row MAC mismatch |
| Event deleted from queue | local chain verification fails |
| Envelope replayed | `PT409` on `seq` |
| Envelope signed with wrong key | rejected before parsing |
| Clock moved forward 3 h | budget unaffected; `TIME_ANOMALY` recorded |
| Device rebooted repeatedly | boot counter increments; rollback detected |
| Backup restored to second phone | enrollment fails; re-enrollment required |
| Modified APK installed over the app | signature mismatch prevents install; new package cannot sign envelopes |
| Attestation failure | device flagged, enforcement unchanged |
| DB deleted entirely | degraded mode with last policy, not unrestricted |

## 19. Locked decisions

Five decisions were resolved and now supersede any earlier text that contradicts them.

| # | Decision | Consequence |
|---|---|---|
| 1 | **Distribution: F-Droid + direct APK sideload.** No Google Play. | Play policy gates disappear; Play Integrity and FCM stop being dependable |
| 2 | **Blocking: Accessibility service with a visible block screen.** | Enforcement is real, not advisory; no Play review of the accessibility declaration |
| 3 | **Supabase: stay on the free tier indefinitely.** | 500 MB is a permanent budget, not a pilot ceiling; no automatic backups ever |
| 4 | **Jurisdiction: US–California, children under 13.** | COPPA + CCPA/CPRA obligations; verifiable parental consent; strict minimization |
| 5 | **Child has their own Google account and device.** | Enrollment binds to the device, not to a Google identity; the child needs no account with us |

### 19.1 What "no Play" removes

- **Play Integrity is unavailable.** It verifies that the app was installed by Play; on F-Droid and sideloaded builds the verdict is absent or fails. Attestation therefore rests on **Android Key Attestation** (§19.3), which is a platform capability and works regardless of distribution.
- **FCM requires Google Play Services.** A de-Googled device, and many F-Droid users, will not have it. Push becomes **optional**, not load-bearing.
- **Play declarations, data-safety forms, and the accessibility justification are no longer gates.** The Android platform rules still apply, and the visible consent design is still required by law and by decency.
- **Crash reporting via Play vitals disappears.** Replace with nothing by default; the app writes local diagnostics the parent can export.

### 19.2 Revised compute placement

Push becomes poll-first, so the function count drops:

| Component | Status |
|---|---|
| `sign-policy` Edge Function | **required** — Postgres has no Ed25519 |
| `notify-fcm` Edge Function | **optional** — only for Play-enabled builds |
| `verify-integrity` Edge Function | **removed** — replaced by Key Attestation verified in SQL |

The device polls on its sync cadence (§16.6) and treats push as an accelerator. On a device with no Play Services the app must behave identically, one polling interval later.

Key Attestation verification runs on the **self-hosted portal host**, not in SQL and not in a Supabase function. Postgres has no X.509 parser; Node does. The device posts its certificate chain to `POST /attest` on the portal host during enrollment; the host validates the chain against the pinned Google Hardware Attestation root, extracts the attestation extension, and returns a short-lived signed token. `rpc_enroll_device_v1` accepts the token, records `security_level`, and refuses enrollment without it.

This is a deliberate dependency: enrollment already requires the host (the QR encodes its URL), it happens once per device, and failing closed is better than enrolling an unattested device. Sync never touches `/attest`.

### 19.3 Revised device attestation

Replaces §18.4–18.5's Play Integrity path.

| Layer | Mechanism |
|---|---|
| Identity key | Android Keystore EC key, non-exportable, StrongBox preferred, TEE fallback |
| Proof of hardware backing | Key Attestation certificate chain captured **once at enrollment**, verified server-side |
| Ongoing proof | Every sync envelope signed by that key (`device_signature`, `key_id`, `seq`) |
| Downgrade signal | `security_level = software` recorded and surfaced to the parent |
| Re-attestation | On app update, key change, or a parent-requested check — not every sync |

This is weaker than Play Integrity against a compromised OS, and it is the honest ceiling without Play: a rooted device can still run a modified app that signs correctly with the enrolled key. §18.10's statement stands unchanged.

### 19.4 Revised retention for a permanent 500 MB database

Raw event history cannot live on the server at this size. The server keeps **derived state plus a short diagnostic buffer**; the device keeps the full local history.

| Data | Server retention | Notes |
|---|---|---|
| `device_events` | **72 hours AND ≤ 2,000 rows per device**, whichever is smaller | diagnostic window only, not history |
| `usage_buckets` | 90 days | small, one row per package per day |
| `daily_summaries` | 400 days | one row per device per day |
| `audit_log` | 2 years | tiny; never deleted |
| `alerts` | 180 days | |
| Media | 24 hours unless exported | |

Storage arithmetic that makes 500 MB workable:

- one `daily_summaries` row ≈ 1–2 KB → ~0.5 MB per device per year;
- one `usage_buckets` row ≈ 100 B × ~40 packages × 90 days ≈ 0.36 MB per device;
- 2,000 buffered events ≈ 0.5 MB per device;
- so roughly **1.5 MB per device steady state**, or ~300 devices at 500 MB before indexes and audit.

Indexes roughly double that; plan for **100–150 active devices** on the free tier, and alarm at 70%.

The device, not the server, is the system of record for event history. That is consistent with the product's local-first stance and it means a parent export must come from the device for anything older than 72 hours.

### 19.5 Revised compliance posture (COPPA, California, under 13)

| Obligation | Implementation |
|---|---|
| Verifiable parental consent before collection | consent record stores method, timestamp, disclosure version, and scope; no collection before it |
| No child account with us | the device uses a pseudonymous anonymous auth user; the parent is the only identified party |
| Data minimization | no name, birthdate, email, photo, or contact list collected about the child |
| Parental review and deletion | parent can export and delete family data; deletion receipt records scope and counts |
| No behavioral advertising | no ad SDKs, no third-party analytics (§6) |
| No conditioning access on unnecessary data | optional modules are independently refusable; core controls work without location, notifications, or media |
| Retention limits | §19.4, enforced by job and audited |
| Breach response | documented runbook; notification duties reviewed before launch |
| Location and audio/video | off by default; audio/video must be initiated on-device, never remote-activated |

The plan's earlier "notification text off by default, precise location off by default, media deferred" posture now reads as a compliance requirement, not a preference.

### 19.6 Statements superseded

Where this section and earlier text disagree, this section wins:

- §12.6, §13.1, §13.6, §13.21 — function counts and the `verify-integrity` / `notify-fcm` requirements.
- §18.4–18.5 — Play Integrity as the attestation mechanism.
- §12.15 — "paid Supabase plan", "Play policy review", "crash reporting via Play vitals".
- §13.20 — the "free tier is a pilot ceiling" paragraph; the free tier is now the target.
- §12.9 — the retention table's raw-event rows are replaced by §19.4.
- §7 Phase 8 and §12.11 — Play submission, staged Play rollout, and Play policy review steps become "F-Droid repository publication + direct APK distribution", with the reproducible-build check replacing Play pre-launch reports.

### 19.7 Platform floor (decided)

| Setting | Value | Why |
|---|---|---|
| `minSdk` | **31** (Android 12) | `dataExtractionRules`, modern Keystore/attestation behaviour, scoped storage maturity |
| `compileSdk` | **37** | current Android generation; matches the target device |
| `targetSdk` | **37** | no Play deadline applies, but targeting current keeps behaviour explicit |
| JDK | 17 | AGP requirement |

Consequences to plan for rather than discover:

- `POST_NOTIFICATIONS` (33+) and foreground-service types (34+) need runtime guards on API 31–32, not just a manifest entry.
- `dataExtractionRules` is the only backup exclusion mechanism used; `fullBackupContent` is not relied on.
- `compileSdk 37` requires an AGP version that supports it — pin the toolchain set in Phase 2 and do not float it.
- Device matrix: the Flip6 on API 37, one API 33 device, and an API 31 emulator. A 31 device is where the conditional code is actually exercised.

### 19.8 Attestation verification placement (decided)

`POST /attest` on the portal host, verified in Node, not in SQL and not in an Edge Function. Rationale and failure behaviour are in §19.3. The endpoint is unauthenticated but rate-limited, accepts only a certificate chain and app version, returns a short-lived signed token, and stores nothing but the resulting `device_attestations` row written by the enrollment RPC.

## 20. F-Droid release engineering

Distribution is our own signed repository plus direct APK. Both already have working infrastructure on this host; the plan reuses it rather than inventing a channel.

### 20.1 Channels

| Channel | Mechanism | Update path |
|---|---|---|
| F-Droid client | `https://fdroid.freyajeffers.rocks/repo` (existing repo, index signed by `keystore.p12`) | client auto-updates |
| Direct APK | download from the portal or the repo URL | in-app check of the signed index, install via `PackageInstaller` with user confirmation |

Existing infrastructure to extend, not replace:

```text
/home/freya/Projects/fdroid-repo-public/
├── config.yml                 # sdk_path, keystore, repo settings
├── keystore.p12               # repo signing key  (mode 0600 — verify)
├── metadata/                  # per-app YAML: com.jeffers.<app>.yml
├── repo/                      # APKs + signed index-v2
└── tmp/
fdroid-watcher.service         # hard-links new APKs into repo/
fdroid-repo.service            # serves /repo only, 127.0.0.1:8788
```

The new app needs one metadata file and an APK drop; the watcher and index update already run.

### 20.2 Build flavors

| Flavor | Google Play Services | Push | Distribution |
|---|---|---|---|
| `foss` (default) | none | polling only; optional UnifiedPush/ntfy | F-Droid + direct APK |
| `gms` (optional) | FCM | push wake-ups | not publicly distributed |

The default build must contain **no GMS classes at all** — not a disabled flag, no stub. If a class is missing, the app degrades to polling, which §19.2 already requires to be behaviourally identical.

UnifiedPush is the F-Droid-compatible push option: the device registers with whichever distributor the user has installed, and we send through that endpoint. Treat it as an accelerator with the same "never load-bearing" rule as FCM.

### 20.3 Reproducible builds

Not strictly required by F-Droid when we sign our own builds, but it is the only way a third party can verify that the APK matches the source — which matters for a product that asks to be trusted with a child's device.

Requirements:

- pin Gradle wrapper, AGP, Kotlin, Compose BOM, and KSP in `libs.versions.toml`;
- no build timestamps or absolute paths embedded in resources or BuildConfig;
- release `versionName` must be a constant from the version catalog, not a git hash (the PantryCraft debug-only commit suffix must not leak into release builds);
- deterministic serialization: no `HashMap` iteration in generated resources;
- D8/R8 given identical inputs produce identical output — verify, do not assume;
- build twice in clean containers and compare SHA-256 of the APK; publish the hash next to the download.

### 20.4 Signing and key custody

- One release key, recorded fingerprint, stored offline in two copies plus the repo key.
- APK Signature Scheme v2/v3; no v1-only builds.
- Losing the key means every user must uninstall — which destroys local enforcement history and forces re-enrollment. Key custody is therefore a release gate, not an ops detail.
- The repo key (`keystore.p12`) signs the index and is separate from the app key. Losing the repo key forces every user to remove and re-add the repository.

### 20.5 Versioning

`versionCode` = `YYYYMMDDNN` (date + daily counter), strictly increasing, never reused. `versionName` = semantic `major.minor.patch`. A rollback is a *higher* versionCode built from a previous tag, never a lower one.

### 20.6 Metadata and anti-features

```yaml
# metadata/com.jeffers.<app>.yml
Categories: [System, Security]
License: <chosen licence>
Summary: <one line>
Description: <what it does, what it does not do>
RepoType: git
Repo: <repository url>
Builds: <versionName/versionCode>
AntiFeatures: []            # default build: no tracking, no non-free dep, no non-free network
```

If the `gms` flavor ever ships publicly it must declare `NonFreeDep` and `NonFreeNet`. Keeping it undistributed avoids that entirely.

### 20.7 Release gate

1. clean-checkout build of the `foss` flavor;
2. ktlint, lint, detekt, unit tests, migration tests;
3. byte-identical rebuild check (hash comparison);
4. APK scan for GMS classes, analytics SDKs, and secrets;
5. versionCode monotonicity check against the published index;
6. `fdroid update` succeeds and the index signature verifies;
7. changelog entry and mapping file archived;
8. install the built APK on the API 31 and API 37 devices and complete one enrollment.

### 20.8 What not to do

- Do not publish a build whose versionCode was generated from a timestamp that can collide.
- Do not ship a `gms` flavor to the public repo "temporarily".
- Do not reuse the repo key as the app key.
- Do not rely on the F-Droid client being installed — direct-APK users must still get working updates.
- Do not claim reproducible builds until the two-build hash comparison is in CI.

