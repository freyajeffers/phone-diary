# Android client and sync protocol

> Part of the Phone Diary specification. Index: [README](../README.md) · §12.3, §15, §16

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
| Restricted settings (Android 13+, non-Play install) | App info → ⋮ → **Allow restricted settings** | enforcement, notification metadata | explain the three taps, open App info for this package, recheck on return | switch stays greyed out; the guide stays and names the cause |
| Battery optimisation exemption | `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` dialog, or the manufacturer's battery screen | background recording | explain, request the exemption, name this manufacturer's path (`oem-quirks.json`) | gaps between syncs; the guidance stays until the exemption reads as granted |
| Uninstall deterrence (ordinary install) | standard device admin via `ACTION_ADD_DEVICE_ADMIN`, no policies | deterrence only | offer once, say what it does *not* do | Android does not ask before removal; the offer returns on the next launch, and the deactivation is queued as a synced event the parent can read in the diary |
| Notification metadata | `NotificationListenerService` access | notification metadata | explain package/timestamp fields, open Settings | module stays off |
| Location | fine/coarse runtime permission; background only if justified | location | request only if selected | snapshots mark unavailable |
| Sensors | normal/special hardware access as applicable | sensors | explain sampled values | unavailable fields; no fake zeros |
| Domain controls | `VpnService.prepare()` and user approval | domain filtering | disclose VPN, request when selected | domain controls off |
| File metadata | `MANAGE_EXTERNAL_STORAGE` (API 30+, granted only from Settings), media read below it | file_system | explain the full scope, open the all-files Settings page, recheck on return | inventory stays empty; the card names the missing switch |
| Camera | `CAMERA` runtime permission | video/photo | request only when media module selected | media request fails safely |
| Microphone | `RECORD_AUDIO` runtime permission | audio/video | request only when media module selected | media request fails safely |
| Screenshot | MediaProjection user consent | screenshot | request at action time if Android requires it | request expires/fails; no capture |
| Export | Storage Access Framework | cloud/export | system picker on first export or Settings | local encrypted export remains available |

The app must not request special access merely because it exists. It must explain why the selected module needs it, show the data scope, and offer a reduced-functionality path.

The restricted-settings, battery-exemption and uninstall-deterrence rows are the ordinary-install tier of §24.4 in [docs/13-guard-hardening.md](13-guard-hardening.md): Android 13 gates the accessibility and notification switches for anything the Play Store did not install, an OEM battery manager can stop the app between syncs without leaving a symptom, and an ordinary install can narrow the uninstall gap only by asking Android to confirm. None of the three changes what is recorded; all three change whether enforcement and reporting happen at all.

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
- `consent_records`: category, disclosure version, enabled, granted timestamp, native state, source (`onboarding`/`settings`), legal/policy version. Consent is enable-only; Android access loss is represented by the capability state and collection-gap projection, not a consent withdrawal.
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

**Implemented so far (schema version 1).** Room over SQLCipher now holds the four tables
the running app actually uses: `events` (the upload queue, with the wire payload and the
notification key/content hash the re-post rule needs), `policy` (one row), `captures` (the
child's receipt) and `meta` (migration bookkeeping). The rest of the list above remains the
target schema; it is not present yet, and nothing may assume it is. The schema is exported
to `android/core-data/schemas/`, migrations are explicit (`exportSchema`, no destructive
fallback), and the JSON files this replaced are imported once and erased — see
`android/README.md`, "The local store".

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
3. Device asks the portal for an attestation challenge and creates a Keystore key with it
   (§19.3); `POST /attest` answers a short-lived token, or nothing at all when the phone
   cannot attest, the portal is unreachable, or the build carries no `PORTAL_URL`.
4. Device calls `rpc_enroll_device_v1(code, nickname, publicKeyPem, fingerprint,
   installId, attestationToken?)`.
5. Function validates the code hash, expiry, and single use; inserts the device with `user_id = auth.uid()`,
   recording `attestation_level` when the token verifies.
6. Device stores the refresh token in encrypted storage; the session is the device identity.
   A sign-in answer that carries no usable access/refresh token pair is refused before
   anything is stored (`ApiError.AUTH_SESSION_UNUSABLE`, stored later as
   `SyncProblem.SESSION_UNUSABLE`), rather than kept as a session that dies at the first
   hour.

#### 15.2b Telling the three failure classes apart

A phone that bounces to setup has three different problems, and the screen said the same
thing for all of them. They are now separate values with separate sentences, because the
action each one needs is different:

| Class | Stored as | How it is known | What fixes it |
|---|---|---|---|
| Auth: the session expired or its refresh was refused | `SyncProblem.REAUTH_REQUIRED` | the sync got `PT401`, or the refresh was refused (`ApiError.AUTH_REFRESH_FAILED`) | a fresh sign-in, then a code |
| Auth: the stored session could never be renewed | `SyncProblem.SESSION_UNUSABLE` | `Session.missingToken()` on the stored enrollment | a fresh sign-in, then a code |
| Local: the enrollment record cannot be read | `SyncProblem.ENROLLMENT_UNREADABLE` | `DeviceStore.loadWithOutcome()` reports `UNREADABLE` | a copy that still opens, else a code |
| Server: the family removed this phone | `SyncProblem.DEVICE_REVOKED` | `rpc_verify_device_identity_v1` answered `revoked` | a parent re-adds it with a code |
| Server: the family reset this phone | `SyncProblem.DEVICE_RESET` | the same RPC answered `wiped` | a code |
| Server: unverified refusal | `SyncProblem.DEVICE_UNKNOWN` | any `PT403`, or the RPC answered `family_mismatch`/`unknown` | a parent checks the phone's page |

`DEVICE_UNKNOWN` stays: it is what a refused call *suggests*. `DEVICE_REVOKED` and
`DEVICE_RESET` are what the server *says* when asked directly, and only the verify RPC
produces them. `DEVICE_STORE.load()` still answers a record or null for every existing
caller; `loadWithOutcome()` adds which of `ABSENT`, `PRIMARY`, `RECOVERED` or `UNREADABLE`
the read was, and the setup screen uses it to say that this phone is not a new one.

#### 15.2c Verify-first re-pair

An install that already holds an enrollment re-pairs through
`EnrollmentService.rePair`, not `pair`:

1. sign in anonymously (the old session is exactly what may be dead);
2. `rpc_verify_device_identity_v1(p_install_id, p_device_id, p_family_id)` with the
   `InstallId` and device id this phone remembers. This RPC requires an authenticated
   session but **not** an active device binding, adopts nothing, and names a row only when
   both identifiers match it;
3. the answer decides: `active`, `revoked` or `wiped` re-enrolls against that same row
   through `rpc_enroll_device_v1` (same `install_id`, so the server adopts it);
   `family_mismatch` or `unknown` stops **before the code is spent**, and the screen says
   nothing was changed;
4. the server's `device_id` must equal the remembered one and `reused` must be true. A
   different id means a second row was made, which is reported as a failure and never
   saved over the old enrollment;
5. only then is the same `Enrollment` updated (session, key fingerprint, nickname) and
   written through `DeviceStore.savePaired`. No family-scoped store is cleared, because
   the device id and family id did not change.

`HardwareDeviceKeys.ensure(alias)` is used instead of `create(alias)`: `create` deletes the
existing entry first, so a failed pairing attempt used to destroy the working enrollment's
signing key. `RePair.run` (core-data) is the pure decision core, tested against a
stand-in RPC contract in `DeviceRePairTest`.

#### 15.2a Existing-device recovery

Recovery is a separate parent-authenticated path for a reinstall or lost device session;
it is not first-time pairing and it is not the destructive **Start over** action. On the
device, enter the short-lived code shown by the parent portal's **Recover this existing
phone** section. `rpc_consume_device_recovery_v1` binds the code to the existing
`family_id`, `device_id`, model/nickname target, and the device's unchanged `install_id`.
It replaces only the device session/key material needed to reconnect. It never inserts or
deletes a `devices` row and does not clear Room state, policy, acknowledgements, usage,
pause, bonus, diary, or receipt data. If the install identifier is missing, duplicated, or
belongs to another family, recovery refuses rather than adopting a row by identifier.

The parent action is idempotent: pressing it again returns the existing valid unconsumed
code. **Revoke it and issue a new code** is the explicit replacement path; the old row is
revoked and linked to its successor. A consumed, revoked, or expired code is unusable.
The parent should read the target nickname/model and expiry aloud before the child enters
the code. Recovery requires no service-role credential or agent-minted parent session.

Idempotency: the device sends `p_install_id`, a random per-installation value. Pairing
is keyed on it, not on the account, because every pairing attempt signs in a *fresh*
anonymous user — so an account-keyed guard can never catch a second tap, and the result
was a second device row for one phone. A repeat call adopts the existing row, re-binds it
to the new account, and returns `reused: true`. The response also carries
`family_name`, so the phone can name the family it joined instead of showing an
unchanged screen.

Attestation never blocks pairing. `AttestationEnroller` turns every failure — no challenge,
no Keystore support, a refused chain, a thrown exception — into "enroll unattested", and
the server records `unknown`. A deployment that wants the strict behaviour sets
`app.attestation_required` to `on` and every unattested phone is refused with
`PT422 ATTESTATION_REQUIRED`.

Consequences to design for:

- Clearing app data or reinstalling loses the session *and* the install id; the device must re-enroll and the old row is left behind until a parent removes it.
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
- Applied `bonus_time`, `pause`, and `resume` commands post a plain-language notice on the
  `pd_parent_updates` channel, separate from the guard's *"nothing is being blocked"* notice so a
  family can silence one without the other. The notice follows the local effect, not the
  acknowledgement: if it cannot be posted (notifications denied) the command is still applied and
  acked, and a pause whose deadline already passed posts nothing.
- A limit announces itself five minutes before it closes an app, on every enforcement path
  (overlay and Device Owner suspension alike): one silent notice per app per day on the
  `pd_limit_heads_up` channel, spent against the same usage day the ledger counts into so a clock
  change cannot buy a second warning, and retired when a pause or a removed limit takes the
  countdown away. The block screen says which of four causes closed the app — a spent daily
  limit, bedtime, a parent's pause, or an app set to not available — with its own glyph,
  headline and explanation, and names a pause's or a bedtime's end in the phone's own
  timezone rather than saying "for now" (a pause with no deadline still says so). Its
  ask-for-more-time flow offers five reason chips whose tapped label travels as the
  `time_requests.note` the family page prints — a tap, not a keyboard — and only under a
  daily limit: a pause, a bedtime and an always-blocked app have nothing to negotiate. A
  re-block replaces the whole per-block state (`BlockScreenState.forBlock`), so a second app
  never shows the first app's chip or answer, and the ask's progress is a six-state
  `AskStatus` (`Idle`, `Sending`, `Sent`, `Approved`, `Denied`, `OfflineError`) whose
  failure sentence comes from `ErrorText.forTimeRequest` and re-enables the button; a
  denial, which issues no command, is read from the request row the device may select so
  the child is not left watching "Sent". Bedtime is enforced on overlay-mode phones through
  the same `ScheduleEvaluator` window the Device Owner path uses.
- Every pass — foreground, periodic, push wake, or the phone's own **Check in now** — runs
  inside one process-wide gate, so two envelopes can never interleave.
- A policy the phone refuses is recorded as a sync problem, not a failed sync: the pass
  completes, the queue is preserved, and the setup screen says the new limits were not
  applied while the rules already stored still apply. The refusal is acknowledged with a
  stable reason code — `incomplete_envelope`, `key_changed`, `hash_mismatch`,
  `signature_invalid`, `signature_not_base64`, or `hardening_failed: <platform detail>` —
  and the portal translates the code into a parent's sentence instead of showing it. A
  `key_changed` is the one the phone can name the fix for: only pairing it again replaces
  the pinned key.
- Re-pairing wipes the previous family's pause, queued events and capture receipt after the
  new enrollment is saved and before push registration, so a push wake-up cannot start a
  sync into the old queue. The trusted-clock anchor is not part of the wipe: it is what
  makes a pause deadline survive a clock change, and a re-pair must not reset it.
- A failed RPC never deletes queued data.
- `409`/`412` are terminal for that item: log, drop, surface a diagnostic.
- `429` is retryable with `Retry-After` or exponential backoff.
- `401` triggers one refresh attempt, then surfaces "signed out" and stops.

#### 15.3a Session rotation

The access token lives an hour, so the client renews it *before* it expires rather than
waiting for a 401. Both paths are kept, and both end in the same atomic write.

- **Proactive.** Before any authenticated call, if the stored expiry is within 15 minutes
  (`PhoneDiaryApi.PROACTIVE_REFRESH_LEAD_SECONDS`), the session is refreshed first. The
  `SessionRefreshWorker` does the same on a 15-minute cadence with a 20-minute lead
  (`SESSION_REFRESH_LEAD_SECONDS`), for a phone whose app is not being opened.
- **Reactive.** A `401` still refreshes once and retries once. If the refresh is refused,
  the original `401` is raised unchanged; the session is never cleared or downgraded.
- **One rotation per refresh token.** GoTrue rotates the refresh token on every refresh,
  and a second presentation of a spent token is reuse detection: it revokes the whole token
  family. Every caller in the process that presents the same token therefore shares one
  in-flight request (`RefreshFlight`), and the rotated session is remembered under both the
  token that was spent and the token that was issued, so a late restore of an old
  enrollment takes the successor instead of going back to the server.
- **Atomic persistence.** The rotated access token, refresh token and expiry are handed to
  `DeviceStore.updateSession` together, as one locked read-modify-write over an atomically
  renamed file. There is no code path that writes one
  without the other, and a crash between the auth response and the write leaves the
  previous pair on disk, still valid.
- **Rotation semantics.** `enable_refresh_token_rotation = true` with a 60-second
  `refresh_token_reuse_interval` (`supabase/config.toml.example`): the refresh token is
  single-use, and only that grace window accepts a duplicate. The client does not rely on
  the window; it relies on the single flight.
- **A refused refresh is its own error.** `ApiError.AUTH_REFRESH_FAILED` (mapped to
  `REAUTH_REQUIRED`) means the server refused the refresh token. It is distinct from a
  network failure, which stays retryable, and from `AUTH_SESSION_UNUSABLE`, which means the
  stored session could never be renewed at all.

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

A code is a diagnosis for the developer, never the text a person sees. `data/ErrorText.kt`
maps every `ApiError` to a sentence with an action ("That code has expired. Codes last 15
minutes — ask the parent for a fresh one."), and a unit test fails if any mapping leaks
`PT…`, a `SCREAMING_CONSTANT`, or duplicates another error's sentence.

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
| Five themes x three widths x 100%/200% font still render the same | `:app:verifyRoborazziDebug` (goldens in `app/src/test/screenshots`) |
| A screen never exceeds its window at 200% type | the same test measures every node's right edge |
| Motion collapses when the reader asked for none | `MotionTokensTest`, `CalmSkeletonTest` |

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
| Batch refused forever `PT400`/`PT422` (a poison pill) | bisect the batch, drop the event(s) that cannot be accepted, re-send the rest in the same pass |

The device queue is trimmed for items the server has settled: stored, or discarded for good. `accepted + rejected + blocked` accounts for every event in the batch, so a batch that is fully accounted for leaves the queue even when some of its events were never stored — a replay, a blocked app, or an event the server will never accept would otherwise be re-sent on every cycle for ever. A server that does not report `rejected` predates that column, and a shortfall there cannot be told apart from "not processed", so only the items it explicitly accepted are dropped.

**A row the server will never accept must not stop the queue.** `rpc_ingest_events_v1` parses its batch with `jsonb_to_recordset`, so one event whose `event_id` is not a UUID raises for the whole statement. The client used to read that `PT400` as "this phone is no longer in the family" and return success: the queue never moved, the diary stopped, and the portal blamed a family that had done nothing. A permanent batch refusal is now bisected (`sync/PoisonPill.kt`) until each stored event is either accepted alone or known to be refused; refused rows are dropped with a `SYNC_EVENT_DROPPED` receipt in the child's own log and the survivors are re-sent in the same pass. The search is bounded (32 probes), and a probe that fails transiently — `PT429`, a 5xx, a dropped connection — is *not* a verdict, so nothing is ever dropped on the strength of a bad minute of network. Forgetting an event is the one loss the queue cannot hide, and the receipt says so rather than the diary going quiet.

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
| Policy changes `sync_minutes` | re-arm the periodic request when the policy is stored, so the new interval applies to the next pass instead of the next launch |
| **Check in now** on the phone | one envelope inline, through the same gate; a pass already running finishes first |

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
| App killed after 200 OK, before queue trim | next cycle re-sends; the server reports the replays as settled and the queue drains |

### 16.8 Sneakernet bundles (offline transfer)

A phone with no signal still records; it cannot tell anyone. A bundle carries the queue out
and a signed policy back, over any transport the family has — a USB cable, a camera roll, a
chat attachment. The carrier is not trusted, so the file is not readable to it.

```text
"PDSN" | version(1) | mode(1) | iterations(4 BE) | salt(16) | iv(12) | AES-256-GCM body+tag
```

- **Key** — PBKDF2-HMAC-SHA256, 200 000 iterations, 32 bytes, from a passphrase of at least
  12 characters that the parent types on both ends. The header is the AEAD's associated
  data, so a file whose declared iteration count was edited down fails to open instead of
  opening under a cheaper key.
- **Body** — JSON: `format`/`version`/`kind` (`policy` | `events`), `created_at`,
  `family_id`, `device_id`, and either the six policy fields (`revision`, `canonical`,
  `sha256`, `key_id`, `signing_key`, `signature`) or the event rows.
- **Two implementations, one format** — `android/.../sneakernet/SneakernetFormat.kt` and
  `portal/src/lib/sneakernet.js`. `android/app/src/test/resources/sneakernet-parity-vectors.json`
  pins one passphrase, salt, iv and container; both test suites seal and open it, so a change
  to one side alone fails a test instead of producing files that quietly do not open.
- **The policy is verified, not believed** — the phone runs the same hash, signature, pinned
  key and monotonic-revision checks the network path runs (`PolicyAcceptance`, shared with
  `PolicyApplier`). A bundle for another family is refused by name. One thing a file cannot
  do is acknowledge itself: the policy is applied, and the acknowledgement reaches the portal
  on the next check-in.
- **The queue is not emptied by an export** — a file copied but never delivered must not cost
  the child their diary, so the queue settles normally once a sync reaches the server.
- **The import obeys the same rules as an upload** — `rpc_import_sneakernet_events_v1` is a
  parent-authenticated wrapper over the same core `rpc_ingest_events_v1` calls
  (`ingest_events_for_device`), so consent-gated text, capture blocks, location coarsening,
  the retention window and the hourly budget all apply to a file exactly as they do to the
  network.
- **And the door itself is narrow (`KB-S0-1B1`)** — an `owner` or `parent` (a `viewer` may read
  the diary and may not write into it), a device that is `active` in a family that is not
  already closing, the device row locked `FOR SHARE` the way the sync path locks it, and a
  **proof** on every import: `{device_key_fingerprint, event_count, envelope_version,
  signature?}`. The fingerprint must be the phone's own, the count must match the batch, and the
  hash is computed in SQL over the bytes that are actually stored — never taken from the
  caller. The proof row is written to `device_sync_proofs` with `proof_kind = 'sneakernet'` and
  is immutable. Two consequences worth knowing: the import does **not** stamp
  `last_seen_at` (it records `last_sneakernet_import_at` instead, because a file carried in is
  not the phone checking in and must not silence `DEVICE_SILENT`), and it appends
  `SNEAKERNET_IMPORT` to the family's audit chain. PostgreSQL cannot verify Ed25519 — the
  repository has said so since `20261201130000` — so what the database proves is the binding
  between the batch, the phone's registered key fingerprint and the file the parent carried in;
  a signature travels in `proof_signature` and is verified by whoever holds the device's public
  key.

| Check | Expected |
|---|---|
| Policy bundle opened by the phone, right passphrase | verified, applied, receipt written |
| Wrong passphrase, or a byte changed anywhere | refused; nothing applied |
| Bundle naming another device or family | refused by name; nothing imported |
| Imported bundle replay | accepted 0; no duplicate rows |
| Imported event from a capture-blocked app | counted `blocked`, never written |
| Import with no proof record | refused `PROOF_REQUIRED`; nothing imported |
| Proof naming another phone's key fingerprint | refused `DEVICE_PROOF_MISMATCH` |
| A viewer carrying a bundle in | refused `FORBIDDEN`; the file path is not a write path |
| Import for a revoked phone | refused `DEVICE_NOT_ACTIVE` |
| Import for an offline phone | `last_sneakernet_import_at` set, `last_seen_at` untouched |

### 16.9 School days, place profiles and study windows

The phone has four inputs that all claim to describe "a school day". They resolve in one
place, `guard/DayPlan.kt`, in a fixed order:

```text
manual override  >  calendar exception  >  geofence overlay  >  base weekly schedule
```

- **Manual override** — a one-tap *Snow day* / *Sick day*, stored with the date it was
  pressed (`guard/ProfileState.kt`). It expires at midnight because the date travels with
  the kind; nothing has to clean it up. It outranks everything because it is the parent's
  most recent, most specific decision. The press reaches the phone as a `day_override`
  command (`sync/DayOverrideCommand.kt`): the portal sends only the word, the phone stamps
  its own date, and the ordinary command ledger records the delivery and the
  acknowledgement like any other command.
- **Calendar exception** — a `no_school` or `summer_break` day switches school-hours Focus
  Mode off and leaves bedtime at the base policy; an `early_release` day keeps the focus
  window but ends it at the dismissal time, and only shortens it — a dismissal published
  as 23:00 does not stretch an 08:00–15:00 window.
- **Geofence overlay** — the overlay for the place the platform last reported. A field the
  overlay did not write is not defaulted: an overlay that sets bedtime must not silently
  switch Focus Mode off.
- **Base schedule** — the weekly `bedtime` / `focus_lock_task.schedule`.

**Watching a place without following the child.** The app ships without Google Play
Services, so `location/CoarseGeofenceProfileController.kt` uses the framework's proximity
alerts when precise location was granted, and a single `getLastKnownLocation` read at the
moments the guard already wakes when only approximate location was granted. There is no
location stream in either mode, and what leaves the phone is a profile name in the child's
own receipt (`PROFILE_SWITCHED: School profile`) — never a latitude, a longitude or a
distance. Place work starts only when every gate is open:
`PlaceProfileDecision.decide` requires the policy to enable profiles, at least one place,
the child's `location_coarse` consent, the permission, and the phone's Location switch.

**Study windows** (`guard/StudyPresetComposer.kt`) compose Focus Mode with a shorter
allowlist and, on a Device Owner phone, a camera pause
(`admin/StudySessionController.kt`). The exit is not a countdown: it is the preset's own
end, recomputed from the wall clock on every reconcile, so a reboot or a clock correction
still releases Lock Task at the time the parent chose. A `school_days_only` preset skips
every day the imported calendar closes.

**Boundaries.** `DeviceOwnerScheduleCoordinator.nextBoundary` now also arms the end of a
running or upcoming study window, so the release happens without the child touching
anything.

## Language, plurals and the per-app language list

The phone is written in English and shipped in Spanish, and Android 13+ lets a family pick
the app's language in *Settings → System → Languages → Phone Diary* — but only if the app
declares the languages it has. `android:localeConfig="@xml/locales_config"` on
`<application>` names the tags (`en`, `es`), and each tag named there has a catalog in its
module: `values-es/strings.xml` beside `values/strings.xml` in `:app`, `:core-ui` and
`:feature-admin`. A tag declared without a catalog would be a choice that changes nothing,
so `I18nContractTest` compares the two lists.

**A count is selected, not substituted.** `notification_minutes` is a `<plurals>` entry and
`ParentUpdateCopy.minutes` is the one member of that copy that is a function: Android
resolves the CLDR form through `Resources.getQuantityString`, which is the only place the
plural data exists. English needs two forms; a language with six needs six `<item>` entries
and no Kotlin change at all.

**A clock time is not a format mask.** `ui/LocaleTime.kt` is the one renderer for the pause
deadline on the block screen *and* in the notification tray, and it formats through
`DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)` with the reader's locale — `3:15 PM`
in `en-US`, `15:15` in `es-ES`. A `SimpleDateFormat("HH:mm")` is a decision about who reads
the app, so `I18nContractTest` fails on one anywhere in the main sources, and on any layout
call that names a physical side (`paddingLeft`, `Gravity.RIGHT`, `TextAlign.Left`) instead
of `start`/`end`.

**The build fails on a translation hole.** `android/lint.xml` raises `HardcodedText`,
`ContentDescription`, `RtlHardcoded`, `RtlSymmetry`, `TouchTargetSizeCheck`,
`MissingTranslation` and `ExtraTranslation` to errors, and every module points at it with
`lint { lintConfig = rootProject.file("lint.xml") }`, so the unqualified `lintDebug` the
gates run fails rather than printing a count. `android:supportsRtl="true"` is what makes the
platform mirror a layout at all.

**Not localised, and why:** `setPackagesSuspended` exposes no public overload that takes a
`SuspendDialogInfo`, so the reason sentence a natively suspended app shows is the
platform's own text in the platform's own language — the app cannot supply it through the
public API. That is a limitation of the API, not a missing string.
