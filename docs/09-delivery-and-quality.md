# Delivery plan, phases, and quality gates

> Part of the Phone Diary specification. Index: [README](../README.md) · §7, §8, §9, §10, §12, §12.1, §12.2, §12.4, §12.5, §12.6, §12.9, §12.10, §12.11, §12.12, §12.13, §12.14, §12.16, §12.17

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

#### Device gates that need a phone

Some claims cannot be tested without a handset, so they are run against the paired
device before a release rather than in CI:

| Command | Proves |
|---|---|
| `tools/check-limit.sh` | A published budget actually blocks: the guard is resumed as `BlockActivity`, the block screen says something a child can act on, and `LIMIT_REACHED` reaches the diary on the next sync. It discovers the live device id, baselines the event count, and polls rather than sleeping. It drives whatever serial `D` (or `ANDROID_SERIAL`) names and resolves the device row **by that phone's model**, then refuses to run if the row it found belongs to a different handset — "the newest active row" is the wrong phone as soon as a second one has ever been paired. |
| `tools/check-ux.sh` | The portal gates (pgTAP, units, e2e, first run, home check) against a portal built from the current commit on a local database. |

Neither belongs in CI: one needs an emulator that can host an accessibility service, and
both create real rows against whatever database the process is pointed at.

#### What CI actually runs (`.github/workflows/ci.yml`)

Parallel jobs, all from a clean checkout with no secrets:

| Job | Steps | Why it can run there |
|---|---|---|
| Portal (`portal`) | Licence audit, REUSE, governance docs, offline verifiers, schema discipline, portal units, Edge Functions, visual regression matrix, accessibility layers, zero-JS parity, i18n | Database-free checks that run directly on the runner with Node and Chromium, without waiting for Supabase containers. |
| Database (`database`) | `supabase start`, `supabase test db`, red team, diary search benchmark, `portal/test/first-run.sh` | The stack is started inside the runner and thrown away with it, so "creates real rows" costs nothing — the objection above was about a shared database, not about the tests. |
| Android (`android`) | `:app:ktlintCheck`, `:app:detekt`, `:app:lintDebug`, `:app:testDebugUnitTest`, `:app:assembleDebug` | JDK 17 and the SDK ship with the image; `platforms;android-37.2` and `build-tools;37.0.0` are fetched from Google's index. |

Deliberately **not** in CI, with the reason rather than an omission:

- `portal/test/e2e.sh` and `home.sh` need the `sign-policy` Edge Function, whose signing
  key lives out of band in `supabase/functions/.env.local`. A CI job inventing a key would
  be testing a different product than the one shipped.
- `tools/check-limit.sh` needs a handset that can host an accessibility service.
- The remaining items in the aspirational list above (OpenAPI compatibility, secret scan,
  dependency audit, reproducibility check) are **not implemented**; this table is what
  runs today, and the list above is what should.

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
