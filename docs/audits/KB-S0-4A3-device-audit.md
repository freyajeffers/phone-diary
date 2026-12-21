# KB-S0-4A3 audit: DeviceStore persistence, auth flow, and the RPC contract

**Task:** t_ea40c738. **Parent:** KB-S0-4A3 (t_aeeda78d). **Branch:** `wt/t_ea40c738`.
**Base commit of this audit:** `6b4d4594` (contains the earlier KB-S0-4A3 implementation `fb87eeaa`).
**Nature of this change:** documentation only. No production code, SQL, or tests were modified.

This report is the input for the five downstream cards:

| Card | Title | Sections it needs |
|---|---|---|
| t_83f1f107 | Harden DeviceStore persistence and recover last valid enrollment | §1, §5 |
| t_53e19c69 | Guarantee usable refresh token on sign-in; add distinct error | §2, §5 |
| t_cf02a60f | Add proactive near-expiry refresh with atomic token rotation | §2, §5 |
| t_3c77f9d4 | Distinguish SyncProblem causes; add InstallId-preserving re-pair | §2, §3, §4, §5 |
| t_c5ced757 | Verify test matrix and gates; update CHANGELOG; one atomic commit | §6 |

All file references are relative to the repository root and are line-numbered as of `6b4d4594`.

---

## 0. Hard constraints for every downstream card

These are not advisory. A change that violates one of them is wrong even if it makes a test pass.

1. **Never clear app data.** No `adb shell pm clear`, no `adb uninstall`, no "start over" as a
   debugging step. The diary database is the child's only copy of their diary.
2. **Never uninstall the app.** A reinstall is a *new* installation (`InstallId` is regenerated,
   `docs` in `InstallId.kt:9-17`), which is precisely the state that produces a duplicate device row
   and a lost local diary.
3. **Never replace a server device row.** Recovery means updating the existing row's session/key
   binding (`rpc_consume_device_recovery_v1`), never deleting a row and inserting another. The row
   carries the diary's history, policy revisions, and audit chain.
4. **Never claim physical recovery without server-verified evidence.** "Recovered" means the same
   `device_id` answers an authenticated RPC afterwards. A screenshot of the home screen is not
   evidence; `adb` output alone is not evidence; a log line claiming success is not evidence.
5. Preserve every pre-existing unstaged/untracked file, and use one atomic, logically grouped commit
   per card.

---

## 1. DeviceStore: what is persisted, how, and where it can be lost

### 1.1 The record

`Enrollment` (`android/core-data/src/main/java/com/jeffers/phonediary/data/DeviceStore.kt:27-88`) is one
JSON document holding:

| Field | Line | Notes |
|---|---|---|
| `deviceId`, `familyId`, `familyName`, `deviceName` | 28-33 | identity of the pairing |
| `keyFingerprint`, `publicKeyPem` | 34-35 | the enrolled key's public half |
| `hardwareKeyAlias`, `wrappedPrivateKey`, `privateKeyPkcs8Base64` | 37-41 | legacy software key slot (`privateKeyPkcs8Base64` is migration-only) |
| `accessToken`, `refreshToken` | 50-51 | **in memory only**; blank/null on disk |
| `wrappedAccessToken`, `wrappedRefreshToken` | 53-54 | the on-disk form, Keystore-wrapped |
| `expiresAtEpochSeconds` | 55 | when the access token dies |
| `lastSyncAtEpochMillis`, `policyRevision` | 56, 64 | last successful sync |
| `syncProblem`, `syncProblemAtEpochMillis` | 70-71 | the stored `SyncProblem` string |
| `graduationAt` | 79 | write-once |

`InstallId` (`.../InstallId.kt:19-30`) is **not** in this document. It is a UUID in the `install`
SharedPreferences file (`install_id`, line 25), written with `apply()` (line 27) and accepted only if
`length >= 8`. It is the server-side idempotency key (`p_install_id`), and it deliberately survives a
re-pair (see §4.2) but not a reinstall.

### 1.2 The write mechanism

Yes, `AtomicFileStore` is used, and every access goes through it:

- `DeviceStore.load()` at `DeviceStore.kt:116` → `AtomicFileStore.withLock(file) { loadLocked() }`.
- `DeviceStore.save()` at `DeviceStore.kt:193-195` → `withLock { saveLocked }`.
- `AtomicFileStore` (`.../AtomicFileStore.kt`) stages the document into a sibling temp file, `fd.sync()`s
  it (line 99), and `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`s it into place (lines 108-126),
  falling back to `renameTo` (128-136) only when the filesystem refuses an atomic move.
- The lock is a per-canonical-path `ReentrantLock` in a process-local `ConcurrentHashMap`
  (`AtomicFileStore.kt:23, 138-141`).

So a **torn write of `device.json` itself is not the failure mode any more** (it was fixed in
`fb87eeaa`; `DeviceStoreTest.kt:63` pins concurrent readers never seeing a torn value). What remains
is everything *around* that guarantee.

### 1.3 Read-modify-write sites

| Site | Lines | Read → write |
|---|---|---|
| `loadLocked` migration write-back | `DeviceStore.kt:118-138` | reads file/.bak, migrates, then `saveLocked(migrated)` inside the same lock (130) |
| `saveLocked` backup rotation | `DeviceStore.kt:197-215` | reads current `device.json` (`updateBackupLocked`, 221-230) before writing the new document |
| `saveLocked` re-pair erase | `DeviceStore.kt:201-210` | `replacesAnotherPhone()` reads the current file (248-259); on a re-pair it erases the primary and `.bak` via `replaceErasingOld` |
| `markSynced` | `DeviceStore.kt:294-312` | `loadLocked()` then `saveLocked(current.copy(...))` |
| `markSyncProblem` | `DeviceStore.kt:319-327` | same |
| `updateSession` | `DeviceStore.kt:329-351` | same, with a stale/identical guard (337-342) |
| `bindGraduationAtOnce` | `DeviceStore.kt:360-369` | same |
| `clear` | `DeviceStore.kt:388-393` | `SecureErase.erase(file)` and `.bak` |

All of them hold the same lock for the whole read-modify-write, so **within one process** there is no
lost-update window. The caveats are below.

### 1.4 Remaining failure modes that can present as "back to setup"

`load()` returns `null` for *any* failure, and `null` means "not paired" to every caller
(`MainScreen.kt:47, 74`; `SyncWorker.kt:218`; `BackupService.kt:299`).

| # | Failure mode | Where | Why it returns to setup |
|---|---|---|---|
| P1 | **Cross-process lock is not a lock.** `AtomicFileStore`'s mutex is a process-local `ReentrantLock` (`AtomicFileStore.kt:23`). The manifest has no `android:process` today (verified: none in `android/`), so a second process is a *configuration* change away, and WorkManager runs in the same process only by that default. | `AtomicFileStore.kt:23,138-141` | Two processes each do read-modify-write on their own copy of the lock: last writer wins, and a stale in-memory enrollment overwrites a rotated token or a newer sync state. |
| P2 | **A failed migration write is swallowed.** `loadLocked` wraps `saveLocked` in `runCatching` and only logs (`DeviceStore.kt:130-132`); the migrated value is still returned, but the on-disk file keeps the old shape, so the next read repeats it. | `DeviceStore.kt:126-137` | Not a setup bounce by itself, but it means the "migration persisted" state can never be trusted from the return value. |
| P3 | **Keystore loss makes the enrollment unreadable → null.** `migrateLegacySession` drops a wrapped token it cannot open (`DeviceStore.kt:479-482, 490-493`), and a legacy plaintext record is refused while the Keystore is down (`DeviceStore.kt:156-158`). | `DeviceStore.kt:126-137, 462-494` | A record whose ciphertext can no longer be opened is indistinguishable at the call site from "never paired". The phone shows setup even though `device.json` exists. |
| P4 | **`backupFile` can be preferred over the primary only when the primary is unreadable** (`DeviceStore.kt:119-125`). If both are unreadable the answer is `null`. | `DeviceStore.kt:118-125` | The `.bak` is a recovery aid, not a guarantee: it is skipped whenever the primary parses. |
| P5 | **`clear()` is a destructive path that is reachable in normal operation**: a parent's `reset_device` command (`CommandApplier.kt:311`), export (`BackupService.kt:160`), and the debug pair receiver. Re-pair from the UI does **not** clear `device.json` (`MainScreen.kt:115-120`, which only nulls the in-memory state). | `DeviceStore.kt:388-393`; `CommandApplier.kt:289-327` | `reset_device` is by design a return to setup. The audit question is whether it is *distinguishable* from an accidental one (§3). |
| P6 | **No durable record of "why" the file is missing.** `device.json` is excluded from backup on purpose (`BackupService.kt:719-727`), and nothing records that the last read failed vs. that a clear ran. | `DeviceStore.kt:116-138` | After the fact, "corrupt", "keystore lost", and "parent reset" all look identical: setup screen, no file. |

### 1.5 A concrete key-lifecycle hazard found while auditing

`HardwareDeviceKeys.create()` (`android/core-security/src/main/java/com/jeffers/phonediary/security/HardwareDeviceKeys.kt:27-37`)
starts with:

```kotlin
if (store.containsAlias(alias)) store.deleteEntry(alias)
```

The alias is derived from `InstallId` (`EnrollmentService.kt:65-67, 160-162`). `create()` is called on
**every** pairing attempt, including a *failed* one, before `rpc_enroll_device_v1` is sent. A failed
attempt (wrong code, no network, expired code) therefore destroys the Keystore key of the *current,
working* enrollment and then may leave nothing behind. Every proof that uses
`enrollment.hardwareKeyAlias` then fails: `HardwareBatchProof.kt:30`, `InventoryProof.kt:41`,
`HardwareDeviceKeys.sign` (`HardwareDeviceKeys.kt:47-57`). The enrollment document still loads, so this
does not itself show setup, but it strands a paired phone with a dead signing identity while
`device.json` still claims it is fine. It also means the "same install re-enrollment" path silently
replaces the key that the server is still pinning (§4.2).

### 1.6 What "recover the last valid enrollment" has to mean (input to t_83f1f107)

- `device.json.bak` already exists (kept by `updateBackupLocked`) and is already tried on load. The gap
  is that a *successful* load of a stale primary silently wins over a newer `.bak`, and that both can
  be unreadable with no third line of defence.
- Any extra copy must stay inside `noBackupFilesDir` and must stay excluded from the app's own backup
  (`BackupService.kt:719-727` already lists both file names; a new name must be added there too), or a
  restore onto another phone could resurrect a previous family's enrollment.
- Recovery must never invent an enrollment. A recovered record whose wrapped key cannot be opened is
  still unpaired, and must be reported as such rather than shown as healthy.

---

## 2. The anonymous sign-in flow, token storage, and refresh/retry

### 2.1 Where the refresh token comes from

`PhoneDiaryApi.signInAnonymously()` (`android/core-data/src/main/java/com/jeffers/phonediary/data/PhoneDiaryApi.kt:206-226`)
POSTs `/auth/v1/signup` and parses the GoTrue session with `parseSession` (246-261), which reads
`access_token`, `refresh_token`, `user.id`, `expires_at`. It then:

- refuses a response with no session at all (213-216, `UNAUTHENTICATED`);
- **refuses a response with no/blank refresh token** (217-223, `AUTH_SESSION_INVALID` with
  `rawCode = "missing_refresh_token"`).

That second guard already exists (it was added by `fb87eeaa`) and is pinned by
`PhoneDiaryApiTest.kt:21-35` ("anonymous sign-in rejects a session without a refresh token"). The
downstream card should verify it is *not bypassable* rather than re-add it: the only other entry into
a session is `restoreSession` (§2.2), and `Session.refreshToken` is nullable.

### 2.2 How tokens are stored

- On disk: `wrappedAccessToken`/`wrappedRefreshToken`, AEAD-sealed by `DeviceKeyVault` with a
  per-slot domain label (`DeviceStore.kt:52-54, 271-292`; labels in
  `android/core-security/src/main/java/com/jeffers/phonediary/security/VaultDomains.kt:24-31`).
- `DeviceStore.save` **fails rather than writing plaintext** when the Keystore cannot wrap
  (`DeviceStore.kt:261-292`, tested at `DeviceStoreTokensTest.kt:153`).
- In memory: `PhoneDiaryApi.session` (`PhoneDiaryApi.kt:128-129`), plus two process-wide maps,
  `refreshFlights` and `latestSessions` (151-153), keyed by `baseUrl\0anonKey` (156-157).

### 2.3 Current refresh and 401-retry logic

- **Proactive** refresh before a request when the access token is within
  `PROACTIVE_REFRESH_LEAD_SECONDS = 15 min` of expiry (`PhoneDiaryApi.kt:144, 659-669`).
- **Reactive** retry: `request()` catches `ApiException`, and when it is `UNAUTHENTICATED` **and**
  `session?.refreshToken != null` it refreshes once and retries once (`PhoneDiaryApi.kt:674-691`).
  The comment at 675-676 is explicit that a loop here would hammer the auth endpoint.
- **Single-flight** rotation across instances (`PhoneDiaryApi.kt:548-600`), with the leader doing the
  network call and followers awaiting its `RefreshFlight` (566-571).
- **Rotation persistence**: `adoptRefreshedSession` (602-630) updates the process-wide maps and calls
  `onSessionChanged`, which `persistSessionTo(store)` wires to
  `store.updateSession(...)` (642-646). `updateSession` refuses stale/identical writes
  (`DeviceStore.kt:336-342`).
- **Merging a refresh that omits the refresh token**: `renewed.copy(refreshToken = renewed.refreshToken ?: flight.refreshToken)`
  (`PhoneDiaryApi.kt:582-586`).

### 2.4 Paths that can persist a session without a usable refresh token

| # | Path | Evidence |
|---|---|---|
| S1 | `restoreSession` accepts any `Session`, including one with `refreshToken = null` (`PhoneDiaryApi.kt:176-196`). Callers pass `Enrollment.toSession()` (`DeviceStore.kt:81-87`), which forwards the nullable field. | A stored enrollment whose refresh ciphertext was dropped by the migration (§1.4 P3) restores a tokenless session. |
| S2 | `refreshSession()` returns null when there is nothing to refresh with (`PhoneDiaryApi.kt:549-551`), and `SessionRefreshWorker` treats a null as `Result.retry()` forever (`SyncWorker.kt:119-137`). | Infinite retry hides a permanently unusable session. Nothing escalates it to `REAUTH_REQUIRED`. |
| S3 | On refresh, the server may return a *new* refresh token; the old one is invalidated by GoTrue rotation. If `onSessionChanged` → `updateSession` is dropped by the stale guard (`DeviceStore.kt:337-342` compares `expiresAt` only) or fails to write, the in-memory token is newer than the disk. The next process start restores the **old** refresh token, which GoTrue has already rotated away. | `PhoneDiaryApi.kt:602-630`; `DeviceStore.kt:329-351` |
| S4 | GoTrue reuse detection: presenting an already-rotated refresh token revokes the whole token family (Supabase's behaviour with `enable_refresh_token_rotation = true`). After S3, the next restore can present the old token and destroy the family. | `supabase/config.toml.example:185-190` |

S3/S4 are the most plausible "it worked for an hour, then the phone was signed out" chain. The
in-process registry (`latestSessions`) only protects against this **within one process**; after a
restart, disk is the only source of truth.

### 1 more: the error is not distinct end-to-end

`ApiError.AUTH_SESSION_INVALID` exists (`ApiError.kt:10`) and maps to `RE_AUTHENTICATE`
(`ApiError.kt:49`), but `SyncWorker.classifyFailure` collapses both `RE_AUTHENTICATE` cases into one
stored value, `SyncProblem.REAUTH_REQUIRED` (`SyncWorker.kt:707-710`). So "the sign-in response was
unusable" and "the session expired" are the same string on disk and the same sentence on screen
(`SyncProblem.kt:125-127`).

---

## 3. How SyncProblem and the UI surface auth failures

### 3.1 The problem vocabulary

`SyncProblem` (`.../SyncProblem.kt:13-83`) has five values: `DEVICE_UNKNOWN` (15), `REAUTH_REQUIRED`
(18), `NO_POLICY` (25), `POLICY_REJECTED` (35) plus its `:reason` suffix form (45-48).
Only `DEVICE_UNKNOWN` and `REAUTH_REQUIRED` are blocking (`SyncProblem.kt:62-65`).

### 3.2 Where each is written

| Written value | Trigger | Lines |
|---|---|---|
| `REAUTH_REQUIRED` | `ApiError.UNAUTHENTICATED` or `AUTH_SESSION_INVALID` after the one retry | `SyncWorker.kt:707-709` via `ApiError.kt:49-51` |
| `DEVICE_UNKNOWN` | `FORBIDDEN`/`NOT_FOUND` from any RPC | `SyncWorker.kt:714-716` via `ApiError.kt:63` |
| `POLICY_REJECTED[:reason]` | the phone refused a policy | `SyncWorker.kt:684-691` |
| cleared | a successful sync | `DeviceStore.kt:294-312` |

### 3.3 Conflation: yes

- **Session expiry vs. server revoked/unknown**: distinct values, but both produce the same blocking UI and the same action ("Pair this phone again", `PairedScreen.kt:209-211, 216-235`). The server's `PT403 FORBIDDEN` (device row revoked or `current_device_id()` null) and `PT401` (expired token) are never told apart on screen.
- **Local corruption vs. anything**: `DeviceStore.load() == null` never reaches `SyncProblem` at all. `MainScreen.kt:47,74` goes straight to `OnboardingScreen`. There is **no** UI state for "there is a device.json but it cannot be read" and **no** UI state for "the enrollment's key material is gone". `StorageHealthCard` covers only the SQLCipher database state (`DiaryDatabase.state()`, `StorageState.kt:11-14`), not the enrollment.
- **`AUTH_SESSION_INVALID` vs. `UNAUTHENTICATED`**: identical stored value (§2.1).
- **`DEVICE_UNKNOWN` is also used for `NOT_FOUND` from a *content* RPC**, so a missing policy row can read as "phone removed" (`ApiError.kt:63`).

### 3.4 The pair-again path

`PairedScreen.kt:209-235` shows a confirm dialog ("This forgets what is stored on this phone and takes you back to setup. Anything not exported is lost."), then `MainScreen.kt:102-125` runs `PushEndpointCleanup.prepareForIdentityClear` and sets `enrollment = null`, keeping `device.json` and `InstallId` (the comment at `MainScreen.kt:115-117` says so). A managed (Device Owner) phone cannot re-pair from the screen at all (`DeviceOwnerPairing.rePairAllowed`, `feature-admin/.../DeviceOwnerPairing.kt:18-29`), which is correct but leaves the portal as the only route.

The dialog's text is now inaccurate for the non-managed path: `MainScreen` no longer clears stored state, it only forgets the in-memory view. Downstream should fix the copy when it changes the behaviour.

---

## 4. The server RPC contract

### 4.1 Enrollment: `rpc_enroll_device_v1`

Live definition: `supabase/migrations/20261209223000_s0_2a2_attestation_binding.sql:287-500`
(rebuild of the earlier chain `20261122025014_onboarding.sql`, `20261123040000_enroll_announce.sql`,
`20261123051000_pairing_code_normalisation.sql`, `20261123060000_repair_revokes_previous.sql`,
`20261207090000_device_attestation_verdicts.sql`, `20261209200000_s0_1a2_state_machines.sql`).
Client: `PhoneDiaryApi.enrollDevice` (`PhoneDiaryApi.kt:330-355`), sending `p_code`, `p_nickname`,
`p_public_key_pem`, `p_key_fingerprint`, optional `p_install_id`, optional `p_attestation_token`.

Contract details that matter:

| Aspect | Behaviour | Lines |
|---|---|---|
| Caller identity | `ensure_user('Device')` → `auth.uid()` must exist; `PT401` otherwise | 312; `20261122001357_identity.sql:77-79` |
| Pairing code | looked up by SHA-256 of the normalised code, `for update`; `PT404` if unknown, `PT410` if consumed/expired | 346-355 |
| `install_id` | optional; min 8 chars; **adoption is global** (`where d.install_id = v_install ... for update`), not scoped to the family | 305, 333-336, 361-369 |
| Cross-household adoption | refused with `PT409` if the row is active in another household and no 2-of-2 transfer exists | 371-386 |
| Key swap on a live row | refused with `PT409` unless attested re-enrolment or second parent | 388-401 |
| Attestation | single-use verdict; `PT409` if already spent | 405-410, 461-464 |
| Re-enrolment write | `enrollment_state='active'`, **`policy_state='none'`**, `revoked_at=null` | 412-425 |
| Response | `device_id`, `family_id`, `family_name`, `enrollment_state`, `reused` | 443-448, 489-494 |

**Finding 4a (the one that matters most for a phone "returning to setup"):**
`policy_state='none'` on line 419 is partly undone by the trigger
`devices_preserve_reenrollment_policy` (`supabase/migrations/20261213020000_preserve_same_family_reenrollment_policy.sql:6-29`),
which copies the old state back only when `install_id` is unchanged, the family is unchanged, both
states are `active` and the old policy was not `none` (lines 12-20). A different-family re-pair still
starts unconfigured, which is intended. But the trigger is a patch over the RPC's own reset, and any
future `update` that bypasses it (a direct admin update, a new RPC) reintroduces the loss.

**Finding 4b (no verify-before-pair RPC).** There is **no** device-callable RPC that answers "is my
`device_id` still known/active?" before pairing. The device list is family-scoped and parent-only
(`rpc_household_overview_v1`, `rpc_device_*_v1(p_device)` all require a family member; e.g.
`rpc_device_proof_summary_v1` at `20261215090000_w12_02g_custody_and_proof.sql:926-946` resolves the
caller's own device but is only usable *after* a working session exists, and it raises `PT403`
`FORBIDDEN` when `current_device_id()` is null). A phone with a dead session has exactly no way to ask.

**Finding 4c (attestation single-use + retry).** A `PT409` after `pd_attestation_claim` spends the
verdict; the comment at 282-284 says refusals *above* the claim do not. A network failure after the
claim but before the response is therefore a lost verdict, and the retry fails with "this attestation
verdict has already been used" (408). This is a plausible repeated-pairing-failure mode.

### 4.2 What "the same install" means

- `install_id` is unique per **family**, not globally: `create unique index devices_family_install_id_key on public.devices (family_id, install_id) where install_id is not null`
  (`20261123040000_enroll_announce.sql:25-27`, column added at 17-18).
- Adoption queries by `install_id` alone, ordered by `created_at`, `limit 1 for update`
  (`20261209223000...:361-369`). With duplicates across families it picks the oldest, which is a real ambiguity when the same `install_id` exists in two families (the recovery RPC explicitly refuses duplicates for that reason: `20261213010000_s0_4a4_existing_device_recovery.sql:183-191`).
- `InstallId` lives in SharedPreferences and is cleared only by uninstall / app-data clear (`InstallId.kt:15-17`).

### 4.3 Session and refresh semantics

The server side of the session is GoTrue, configured in `supabase/config.toml.example`:

| Setting | Value | Line |
|---|---|---|
| `jwt_expiry` | 3600 s | 179 |
| `enable_refresh_token_rotation` | true | 185 |
| `refresh_token_reuse_interval` | 60 s grace | 190 |
| `enable_anonymous_sign_ins` | true | 198 |

So the refresh token **is single-use with a 60-second reuse grace window**. That window is what makes a retried refresh after a process restart survivable, and it is exactly why the client's single-flight and stale-write guards exist (`PhoneDiaryApi.kt:146-153`). The hosted deployment's `[auth]` block is not present in `deploy/supabase-hosted/supabase/config.toml.example` (verified: no `jwt_expiry`/rotation keys there), so the hosted values are whatever the project dashboard has, and a report claiming them without reading the dashboard would be guessing. Downstream should verify against the hosted project before asserting the numbers.

### 4.4 Server behaviour when a `device_id` is revoked or unknown

`current_device_id()` (`20261122001405_devices.sql:79-91`) returns the row for `auth.uid()` **only if**
`enrollment_state = 'active'`. So after `rpc_revoke_device_v1`
(`20261123120000_device_revocation.sql:14-70`, latest at `20261215140000_w12_02j_r7_r8_closure.sql:490-530`),
which sets `enrollment_state='revoked'`, `revoked_at`, `revoked_by` (39-45 / 520-526):

- every device RPC raises `PT403 FORBIDDEN` (`rpc_sync_v1` `20261215140000...:378-381`,
  `rpc_fetch_policy_v1` `20261211083000_w12_02b_parent_keys_cosign.sql:1380-1385`,
  `rpc_heartbeat_v1` `20261122020130_ingest.sql:321-325`, `rpc_device_proof_summary_v1`
  `20261215090000...:934-942`);
- the client maps `FORBIDDEN` to `SyncAction.SURFACE_TO_USER`, hence `DEVICE_UNKNOWN`
  (`ApiError.kt:63`, `SyncWorker.kt:714-716`);
- the row is **not deleted**, so its events and history stay readable by the family.

The important subtlety: an unknown/revoked row and a *deleted family* produce the **same** `PT403`
from `current_device_id()` being null, and a phone whose `devices.user_id` was re-bound to another
anonymous user (a re-pair that adopted the row, §4.1) also leaves the *old* install's token pointing
at a session with no active device.

### 4.5 Recovery: `rpc_consume_device_recovery_v1`

Defined at `20261213010000_s0_4a4_existing_device_recovery.sql:136-227` (code issuance at 43-131).
It requires a valid parent-issued single-use code, an `install_id` that **matches the named row**
(176-182), no duplicate `install_id` anywhere (185-191), no duplicate fingerprint in the family
(192-199), then updates the row's `user_id`/key/session binding and sets `enrollment_state='active'`
(201-209) with audit `RECOVER_DEVICE` (215-217). The portal issues codes via
`rpc_create_device_recovery_code_v1` (`portal/src/lib/queries.js:405-412`).

Gaps relevant to this audit:

- Recovery **requires the original `InstallId`**; a reinstall cannot use it (documented at
  `docs/14-incident-runbooks.md:119-121`).
- It requires a parent to act, and the phone must already hold *some* anonymous session to call it
  (`PhoneDiaryApi.rpc` needs `requireSessionToken`, `PhoneDiaryApi.kt:632-635`; `EnrollmentService.recover`
  signs in anonymously first at `EnrollmentService.kt:157-158`).
- `rpc_create_device_recovery_code_v1` refuses a `wiped`/`revoked` device (`20261213010000...:73-75`,
  redefined at `20261218120000_unified_code_alphabet.sql:56-86`), so a revoked phone can only be
  re-paired through the pairing-code flow (which adopts its row by `install_id`, §4.1).

---

## 5. The failure modes that plausibly explain phones returning to setup

Ranked by how much of the observed symptom each explains. Each row names the code and the card that should own the fix.

| Rank | Failure mode | Mechanism | Evidence | Owner |
|---|---|---|---|---|
| 1 | **Refresh-token lineage lost across process restart** | a rotated refresh token is in memory but the disk write was skipped (stale guard) or failed; the next start restores the old token; GoTrue reuse detection revokes the family; the phone gets `PT401` forever | `PhoneDiaryApi.kt:602-630`, `DeviceStore.kt:329-351`, `config.toml.example:185-190` | t_cf02a60f, t_53e19c69 |
| 2. | **`device.json` unreadable → null → setup** | Keystore entry gone (key deleted, lock-screen/attestation change, OS update), wrapped token cannot be opened, load returns null; the UI cannot tell this from "never paired" | `DeviceStore.kt:126-137, 462-494`, `MainScreen.kt:47/74` | t_83f1f107, t_3c77f9d4 |
| 2 | **Keystore signing key destroyed by a failed pairing attempt** | `HardwareDeviceKeys.create` deletes the existing alias before generating | `HardwareDeviceKeys.kt:27-30`, `EnrollmentService.kt:64-67` | t_3c77f9d4 |
| 3 | **Server row revoked or session family deleted** | parent removed the phone, or the family was deleted/reset; every RPC is `PT403`; UI says "needs setting up again" | `20261122001405_devices.sql:79-91`, `SyncWorker.kt:714-716` | t_3c77f9d4 |
| 4 | **Re-pair resets policy to none** | `policy_state='none'` on every re-enrolment; the preserve trigger only covers same-family + same-install | `20261209223000...:419`, `20261213020000...:12-20` | t_3c77f9d4 (or a follow-up server card) |
| 5 | **`reset_device` command** | parent-initiated wipe clears `device.json` and all prefs by design | `CommandApplier.kt:289-327`, `BackupService.kt:504-580` | t_3c77f9d4 (distinguish in UI/logs) |
| 6 | **Cross-process lost update** | process-local lock only; a second process would clobber | `AtomicFileStore.kt:23` | t_83f1f107 |

Explicitly **not** a current cause: torn writes of `device.json` (fixed and tested), and Android backup/restore of `device.json` (excluded both by `allowBackup=false` + `dataExtractionRules` (`AndroidManifest.xml:110-114`) and by the app's own backup confinement (`BackupService.kt:719-727`)).

---

## 6. Scope-to-code map

| Scope item | Primary code | Tests today |
|---|---|---|
| (1) DeviceStore crash safety | `DeviceStore.kt:116-393`, `AtomicFileStore.kt:22-142` | `DeviceStoreTest.kt:63` (torn writes), `PreviousEnrollmentWipeTest.kt:139-249` |
| (1) stale concurrent saves | `DeviceStore.kt:294-369`, `AtomicFileStore.kt:23` | `PreviousEnrollmentWipeTest.kt:221` |
| (1) last-valid recovery | `DeviceStore.kt:118-138`, `:221-230` | `DeviceStoreTest.kt:19-61` |
| (2) refresh token guaranteed | `PhoneDiaryApi.kt:206-226, 246-261` | `PhoneDiaryApiTest.kt:21-35` (partial: only a missing token, not blank/malformed) |
| (2) distinct error | `ApiError.kt:10,49`, `SyncWorker.kt:707-710`, `SyncProblem.kt:18` | `SyncProblemTest.kt` (no case for AUTH_SESSION_INVALID vs UNAUTHENTICATED) |
| (2) proactive refresh + rotation | `PhoneDiaryApi.kt:144, 548-630, 642-646, 652-691`, `SyncWorker.kt:112-137` | `PhoneDiaryApiTest.kt:133-236` (single-flight, late restore) |
| (3) SyncProblem distinction | `SyncProblem.kt:13-83`, `SyncWorker.kt:694-721`, `PairedScreen.kt:134-160, 207-243`, `MainScreen.kt:44-131` | `SyncProblemTest.kt`, `ManualSyncResultTest.kt`, `ChildTransparencyCopyTest.kt` |
| (3) local corruption | `MainScreen.kt:47/74`, `DiaryDatabase.state()` (`StorageState.kt:11-14`) | `StorageHealthCardTest.kt` (database only) |
| (4) enrollment RPC | `20261209223000...:287-500`, `PhoneDiaryApi.kt:330-355` | `07_onboarding.sql`, `33_enroll_announce.sql`, `35_pairing_code_normalisation.sql`, `36_repair_revokes_previous.sql` |
| (4) recovery RPC | `20261213010000...:43-227`, `EnrollmentService.kt:149-196` | `71_existing_device_recovery.sql` |
| (4) refresh semantics | GoTrue config (`config.toml.example:179-190`) | none in-repo |

---

## 7. What this audit did not establish

- No live server or device was touched. Every claim above is from source; the hosted GoTrue settings (§4.3) are unverified.
- The actual cause of any specific handset's bounce was not determined: that needs the phone's `device.json` state and logcat, and this task is explicitly forbidden from claiming physical recovery without server-verified evidence.
- Whether `InstallId` can be duplicated across families on a real install was not checked against the live database.
